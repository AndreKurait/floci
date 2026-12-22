package io.floci.aws.services.ec2;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2SecurityGroupIamIntegrationTest {

    private static final String ADMIN = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Test
    void scopedPrincipalChangesRulesAndTagsOnlyOnItsTargetGroup() throws Exception {
        Ec2Client admin = client(ADMIN);
        String vpc = vpc(admin);
        String target = group(admin, vpc);
        String peer = group(admin, vpc);
        String prefix = admin.createManagedPrefixList(request -> request.prefixListName("sdk-" + UUID.randomUUID())
                .addressFamily("IPv4").maxEntries(1)
                .entries(entry -> entry.cidr("192.0.2.0/24"))).prefixList().prefixListId();
        cleanup.register(() -> admin.deleteManagedPrefixList(request -> request.prefixListId(prefix)));
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["ec2:AuthorizeSecurityGroupIngress","ec2:RevokeSecurityGroupIngress",
                            "ec2:AuthorizeSecurityGroupEgress","ec2:RevokeSecurityGroupEgress",
                            "ec2:CreateTags","ec2:DeleteTags"],
                  "Resource":"%s"}]}""".formatted(arn(admin, target)));
        IpPermission incoming = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .prefixListIds(item -> item.prefixListId(prefix)).build();
        actor.authorizeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(incoming));
        assertEquals(prefix, describe(admin, target).ipPermissions().getFirst().prefixListIds().getFirst().prefixListId());
        denied(() -> actor.authorizeSecurityGroupIngress(request -> request.groupId(peer).ipPermissions(incoming)));
        assertTrue(describe(admin, peer).ipPermissions().isEmpty());
        actor.revokeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(incoming));
        IpPermission referencedPeer = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .userIdGroupPairs(item -> item.groupId(peer)).build();
        actor.authorizeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(referencedPeer));
        actor.revokeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(referencedPeer));
        IpPermission outgoing = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .ipRanges(item -> item.cidrIp("192.0.2.0/24")).build();
        actor.authorizeSecurityGroupEgress(request -> request.groupId(target).ipPermissions(outgoing));
        actor.revokeSecurityGroupEgress(request -> request.groupId(target).ipPermissions(outgoing));
        actor.createTags(request -> request.resources(target).tags(tag -> tag.key("Managed").value("yes")));
        assertTrue(describe(admin, target).tags().stream().anyMatch(tag -> tag.key().equals("Managed")));
        actor.deleteTags(request -> request.resources(target).tags(tag -> tag.key("Managed")));
        assertTrue(describe(admin, target).tags().stream().noneMatch(tag -> tag.key().equals("Managed")));
        assertTrue(describe(admin, target).ipPermissions().isEmpty());
    }

    @Test
    void anExplicitGroupDenyOverridesAnUnscopedAllow() throws Exception {
        Ec2Client admin = client(ADMIN);
        String vpc = vpc(admin);
        String target = group(admin, vpc);
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:*","Resource":"%s"}]}""".formatted(arn(admin, target)));
        IpPermission rule = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .ipRanges(item -> item.cidrIp("192.0.2.0/24")).build();
        denied(() -> actor.authorizeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(rule)));
        denied(() -> actor.createTags(request -> request.resources(target).tags(tag -> tag.key("Denied").value("yes"))));
        assertTrue(describe(admin, target).ipPermissions().isEmpty());
        assertTrue(describe(admin, target).tags().stream().noneMatch(tag -> tag.key().equals("Denied")));
    }

    @Test
    void aGroupNamedByNameAloneIsAuthorizedAsTheGroupItNames() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = admin.createSecurityGroup(request -> request.groupName(name)
                .description("Named in the default VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(target)));
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:*","Resource":"%s"}]}""".formatted(arn(admin, target)));
        IpPermission rule = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .ipRanges(item -> item.cidrIp("192.0.2.0/24")).build();
        denied(() -> actor.authorizeSecurityGroupIngress(request -> request.groupName(name).ipPermissions(rule)));
        denied(() -> actor.deleteSecurityGroup(request -> request.groupName(name)));
        assertTrue(describe(admin, target).ipPermissions().isEmpty());
    }

    @Test
    void aResourceTagDenyAppliesToAGroupNamedByNameAlone() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = admin.createSecurityGroup(request -> request.groupName(name)
                .description("Tagged in the default VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(target)));
        admin.createTags(request -> request.resources(target).tags(tag -> tag.key("Protected").value("yes")));
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":["ec2:AuthorizeSecurityGroupIngress","ec2:DeleteSecurityGroup"],
                   "Resource":"*","Condition":{"StringEquals":{"aws:ResourceTag/Protected":"yes"}}}]}""");
        IpPermission rule = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .ipRanges(item -> item.cidrIp("192.0.2.0/24")).build();
        denied(() -> actor.authorizeSecurityGroupIngress(request -> request.groupName(name).ipPermissions(rule)));
        denied(() -> actor.deleteSecurityGroup(request -> request.groupName(name)));
        assertTrue(describe(admin, target).ipPermissions().isEmpty());
    }

    @Test
    void aGroupNamedByNameAloneIsAuthorizedByAnAllowScopedToItsArn() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = admin.createSecurityGroup(request -> request.groupName(name)
                .description("Named in the default VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(target)));
        String other = admin.createSecurityGroup(request -> request.groupName("sdk-" + UUID.randomUUID())
                .description("Another group of the default VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(other)));
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ec2:AuthorizeSecurityGroupIngress","Resource":"%s"}]}""".formatted(arn(admin, target)));
        IpPermission rule = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .ipRanges(item -> item.cidrIp("192.0.2.0/24")).build();

        actor.authorizeSecurityGroupIngress(request -> request.groupName(name).ipPermissions(rule));

        assertEquals("192.0.2.0/24", describe(admin, target).ipPermissions().getFirst().ipRanges().getFirst().cidrIp());
        denied(() -> actor.authorizeSecurityGroupIngress(request -> request.groupId(other).ipPermissions(rule)));
        assertTrue(describe(admin, other).ipPermissions().isEmpty());
    }

    @Test
    void aDeleteNamingAGroupByNameAloneIsAuthorizedByAnAllowScopedToItsArn() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = admin.createSecurityGroup(request -> request.groupName(name)
                .description("Deleted by name")).groupId();
        String other = admin.createSecurityGroup(request -> request.groupName("sdk-" + UUID.randomUUID())
                .description("Another group of the default VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(other)));
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ec2:DeleteSecurityGroup","Resource":"%s"}]}""".formatted(arn(admin, target)));

        denied(() -> actor.deleteSecurityGroup(request -> request.groupId(other)));
        actor.deleteSecurityGroup(request -> request.groupName(name));

        assertTrue(admin.describeSecurityGroups(request -> request.filters(filter -> filter.name("group-id")
                .values(target))).securityGroups().isEmpty());
        assertEquals(other, describe(admin, other).groupId());
    }

    /**
     * A RevokeSecurityGroupIngress naming its group by GroupName alone ("[Default VPC] The name of the security
     * group") is authorized as that group, by an Allow scoped to its ARN, and revokes the rule from it, the group the
     * default VPC holds under the name; a call naming another group by id is refused, and that group keeps its rule.
     */
    @Test
    void aRevokeNamingAGroupByNameAloneIsAuthorizedByAnAllowScopedToItsArn() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = describedGroup(admin, name);
        String other = describedGroup(admin, "sdk-" + UUID.randomUUID());
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ec2:RevokeSecurityGroupIngress","Resource":"%s"}]}""".formatted(arn(admin, target)));

        denied(() -> actor.revokeSecurityGroupIngress(request -> request.groupId(other)
                .ipPermissions(described(22, null))));
        actor.revokeSecurityGroupIngress(request -> request.groupName(name).ipPermissions(described(22, null)));

        assertTrue(describe(admin, target).ipPermissions().stream()
                .noneMatch(permission -> Integer.valueOf(22).equals(permission.fromPort())));
        assertEquals("original", description(describe(admin, other).ipPermissions(), 22));
    }

    /**
     * An aws:ResourceTag Deny applies to a RevokeSecurityGroupIngress naming its group by GroupName alone, and to one
     * sending GroupId blank beside the name, which the handler reads as the name: IAM reads the named group as the
     * request's GroupId, its tags with it, as for the other calls taking a group by name. The rule stays.
     */
    @Test
    void aResourceTagDenyAppliesToARevokeNamingItsGroupByName() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = describedGroup(admin, name);
        admin.createTags(request -> request.resources(target).tags(tag -> tag.key("Protected").value("yes")));
        SignedIamUsers.User actor = user("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:RevokeSecurityGroupIngress","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/Protected":"yes"}}}]}""");
        Map<String, String> byName = new LinkedHashMap<>();
        byName.put("GroupName", name);
        byName.putAll(rule("IpPermissions.1.", 22, null));

        assertEquals(403, ec2(actor, "RevokeSecurityGroupIngress", byName).statusCode());
        assertEquals(403, ec2(actor, "RevokeSecurityGroupIngress",
                emptyIdBeside(name, rule("IpPermissions.1.", 22, null))).statusCode());
        assertEquals("original", description(describe(admin, target).ipPermissions(), 22));
    }

    /**
     * A call naming by GroupName a group the default VPC holds none of is checked on the type's open ARN, never on
     * another group's: an Allow scoped to an existing group's ARN refuses it, and an Allow on every group lets it
     * through to the handler, which answers that the default VPC holds no such group. No group gets the rule.
     */
    @Test
    void aNameNamingNoGroupIsNotAuthorizedAsAnotherGroup() throws Exception {
        Ec2Client admin = client(ADMIN);
        String target = describedGroup(admin, "sdk-" + UUID.randomUUID());
        String missing = "sdk-missing-" + UUID.randomUUID();
        IpPermission rule = IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                .ipRanges(item -> item.cidrIp("198.51.100.0/24")).build();
        Ec2Client scoped = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ec2:AuthorizeSecurityGroupIngress","Resource":"%s"}]}""".formatted(arn(admin, target)));
        Ec2Client open = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ec2:AuthorizeSecurityGroupIngress","Resource":"arn:aws:ec2:*:*:security-group/*"}]}""");

        denied(() -> scoped.authorizeSecurityGroupIngress(request -> request.groupName(missing).ipPermissions(rule)));
        Ec2Exception notFound = assertThrows(Ec2Exception.class, () -> open.authorizeSecurityGroupIngress(request ->
                request.groupName(missing).ipPermissions(rule)));

        assertEquals(400, notFound.statusCode());
        assertEquals("InvalidGroup.NotFound", notFound.awsErrorDetails().errorCode());
        assertTrue(describe(admin, target).ipPermissions().stream()
                .noneMatch(permission -> Integer.valueOf(8080).equals(permission.fromPort())));
    }

    @Test
    void aCreateNamingAGroupNameTheDefaultVpcHoldsIsCheckedOnTheNewGroupNotTheExistingOne() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String existing = admin.createSecurityGroup(request -> request.groupName(name)
                .description("Named in the default VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(existing)));
        admin.createTags(request -> request.resources(existing).tags(tag -> tag.key("Protected").value("yes")));
        String vpc = vpc(admin);
        // Denied on the existing group's ARN and on its tags: neither is the group a create into another VPC makes.
        String existingArn = arn(admin, existing);
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:CreateSecurityGroup","Resource":"%s"},
                  {"Effect":"Deny","Action":"ec2:CreateSecurityGroup","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/Protected":"yes"}}}]}""".formatted(existingArn));

        String created = actor.createSecurityGroup(request -> request.vpcId(vpc).groupName(name)
                .description("The same name in another VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(created)));

        assertEquals(vpc, describe(admin, created).vpcId());
        assertEquals(name, describe(admin, created).groupName());
    }

    /**
     * A GroupId sent blank beside a GroupName, which IAM authorizes, is then refused as AWS refuses it (measured in
     * us-east-1): Authorize, Revoke and Delete as a malformed id, the rule-description updates as
     * a combination of both. The group keeps its rules.
     */
    @Test
    void aGroupIdSentBlankBesideAGroupNameIsRefusedAsAwsRefusesIt() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = describedGroup(admin, name);
        SignedIamUsers.User actor = user("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:*","Resource":"*"}]}""");
        String malformed = "The security-group ID &apos;&apos; is malformed";
        String combination = "The parameter &apos;groupId&apos; may not be used in combination with &apos;groupName&apos;.";

        refusedWith(ec2(actor, "AuthorizeSecurityGroupIngress", emptyIdBeside(name, rule("IpPermissions.1.", 3389,
                null))), "InvalidGroupId.Malformed", malformed);
        refusedWith(ec2(actor, "RevokeSecurityGroupIngress", emptyIdBeside(name, rule("IpPermissions.1.", 22, null))),
                "InvalidGroupId.Malformed", malformed);
        refusedWith(ec2(actor, "DeleteSecurityGroup", emptyIdBeside(name, Map.of())), "InvalidGroupId.Malformed",
                malformed);
        refusedWith(ec2(actor, "UpdateSecurityGroupRuleDescriptionsIngress",
                emptyIdBeside(name, rule("IpPermissions.1.", 22, "changed"))), "InvalidParameterCombination",
                combination);
        refusedWith(ec2(actor, "UpdateSecurityGroupRuleDescriptionsEgress",
                emptyIdBeside(name, rule("IpPermissions.1.", 443, "changed"))), "InvalidParameterCombination",
                combination);

        SecurityGroup after = describe(admin, target);
        assertEquals(1, after.ipPermissions().size());
        assertEquals("original", description(after.ipPermissions(), 22));
        assertEquals("original", description(after.ipPermissionsEgress(), 443));
    }

    private static void refusedWith(Response response, String code, String message) {
        assertEquals(400, response.statusCode(), response.asString());
        assertTrue(response.asString().contains("<Code>" + code + "</Code>"), response.asString());
        assertTrue(response.asString().contains(message) || response.asString().contains(message
                .replace("&apos;", "'")), response.asString());
    }

    @Test
    void aGroupIdSentEmptyBesideAGroupNameIsAuthorizedAsTheGroupItNames() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = describedGroup(admin, name);
        SignedIamUsers.User actor = user("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:*","Resource":"%s"}]}""".formatted(arn(admin, target)));
        everyNameFormIsRefusedAndNothingChanges(admin, actor, name, target);
    }

    @Test
    void aResourceTagDenyAppliesToAGroupIdSentEmptyBesideAGroupName() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = describedGroup(admin, name);
        admin.createTags(request -> request.resources(target).tags(tag -> tag.key("Protected").value("yes")));
        SignedIamUsers.User actor = user("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":["ec2:AuthorizeSecurityGroupIngress","ec2:DeleteSecurityGroup",
                     "ec2:UpdateSecurityGroupRuleDescriptionsIngress","ec2:UpdateSecurityGroupRuleDescriptionsEgress"],
                   "Resource":"*","Condition":{"StringEquals":{"aws:ResourceTag/Protected":"yes"}}}]}""");
        everyNameFormIsRefusedAndNothingChanges(admin, actor, name, target);
    }

    @Test
    void aRuleDescriptionUpdateNamingAGroupByNameAloneIsAuthorizedAsTheGroupItNames() throws Exception {
        Ec2Client admin = client(ADMIN);
        String name = "sdk-" + UUID.randomUUID();
        String target = describedGroup(admin, name);
        Ec2Client scoped = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["ec2:UpdateSecurityGroupRuleDescriptionsIngress",
                            "ec2:UpdateSecurityGroupRuleDescriptionsEgress"],
                  "Resource":"%s"}]}""".formatted(arn(admin, target)));
        // Allowed only on the group's own ARN, so each call by name is authorized as that group, not as "*".
        scoped.updateSecurityGroupRuleDescriptionsIngress(request -> request.groupName(name)
                .ipPermissions(described(22, "ingress by name")));
        scoped.updateSecurityGroupRuleDescriptionsEgress(request -> request.groupName(name)
                .ipPermissions(described(443, "egress by name")));
        assertEquals("ingress by name", description(describe(admin, target).ipPermissions(), 22));
        assertEquals("egress by name", description(describe(admin, target).ipPermissionsEgress(), 443));
        Ec2Client denied = client("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:*","Resource":"%s"}]}""".formatted(arn(admin, target)));
        denied(() -> denied.updateSecurityGroupRuleDescriptionsIngress(request -> request.groupName(name)
                .ipPermissions(described(22, "changed"))));
        denied(() -> denied.updateSecurityGroupRuleDescriptionsEgress(request -> request.groupName(name)
                .ipPermissions(described(443, "changed"))));
        assertEquals("ingress by name", description(describe(admin, target).ipPermissions(), 22));
        assertEquals("egress by name", description(describe(admin, target).ipPermissionsEgress(), 443));
    }

    @Test
    void aMixedTagRequestNeedsPermissionForEveryGroupBeforeAnyMutation() throws Exception {
        Ec2Client admin = client(ADMIN);
        String vpc = vpc(admin);
        String target = group(admin, vpc);
        String denied = group(admin, vpc);
        Ec2Client actor = client("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ec2:CreateTags","Resource":"%s"}]}""".formatted(arn(admin, target)));
        denied(() -> actor.createTags(request -> request.resources(target, denied)
                .tags(tag -> tag.key("Batch").value("yes"))));
        assertTrue(describe(admin, target).tags().stream().noneMatch(tag -> tag.key().equals("Batch")));
        assertTrue(describe(admin, denied).tags().stream().noneMatch(tag -> tag.key().equals("Batch")));
    }

    /**
     * Sends, as raw Query forms the SDK would not build, each operation that accepts a group by name with
     * {@code GroupId} present but empty beside {@code GroupName}; the handlers read the empty id as absent and act
     * on the name, so IAM must evaluate the named group. Each is refused, and the group keeps its rules.
     */
    private void everyNameFormIsRefusedAndNothingChanges(Ec2Client admin, SignedIamUsers.User actor, String name,
                                                         String target) throws Exception {
        Map<String, String> ingress = rule("IpPermissions.1.", 3389, null);
        assertEquals(403, ec2(actor, "AuthorizeSecurityGroupIngress", emptyIdBeside(name, ingress)).statusCode());
        assertEquals(403, ec2(actor, "UpdateSecurityGroupRuleDescriptionsIngress",
                emptyIdBeside(name, rule("IpPermissions.1.", 22, "changed"))).statusCode());
        assertEquals(403, ec2(actor, "UpdateSecurityGroupRuleDescriptionsEgress",
                emptyIdBeside(name, rule("IpPermissions.1.", 443, "changed"))).statusCode());
        assertEquals(403, ec2(actor, "DeleteSecurityGroup", emptyIdBeside(name, Map.of())).statusCode());
        SecurityGroup after = describe(admin, target);
        assertEquals(1, after.ipPermissions().size());
        assertEquals("original", description(after.ipPermissions(), 22));
        assertEquals("original", description(after.ipPermissionsEgress(), 443));
    }

    /** A group in the default VPC named {@code name}, with a described ingress rule on 22 and egress rule on 443. */
    private String describedGroup(Ec2Client admin, String name) {
        String target = admin.createSecurityGroup(request -> request.groupName(name)
                .description("Named in the default VPC")).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(request -> request.groupId(target)));
        admin.authorizeSecurityGroupIngress(request -> request.groupId(target)
                .ipPermissions(described(22, "original")));
        admin.authorizeSecurityGroupEgress(request -> request.groupId(target)
                .ipPermissions(described(443, "original")));
        return target;
    }

    private static IpPermission described(int port, String description) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(port).toPort(port)
                .ipRanges(item -> item.cidrIp("192.0.2.0/24").description(description)).build();
    }

    private static String description(List<IpPermission> permissions, int port) {
        return permissions.stream().filter(permission -> Integer.valueOf(port).equals(permission.fromPort()))
                .findFirst().orElseThrow().ipRanges().getFirst().description();
    }

    private static Map<String, String> rule(String prefix, int port, String description) {
        Map<String, String> members = new LinkedHashMap<>();
        members.put(prefix + "IpProtocol", "tcp");
        members.put(prefix + "FromPort", String.valueOf(port));
        members.put(prefix + "ToPort", String.valueOf(port));
        members.put(prefix + "IpRanges.1.CidrIp", "192.0.2.0/24");
        if (description != null) {
            members.put(prefix + "IpRanges.1.Description", description);
        }
        return members;
    }

    private static Map<String, String> emptyIdBeside(String name, Map<String, String> members) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("GroupId", "");
        form.put("GroupName", name);
        form.putAll(members);
        return form;
    }

    @Test
    void modifyingMaxRulesNeedsItsOwnActionAndTheGroupsCallerIsDeniedWithout() throws Exception {
        SignedIamUsers.User root = user(ADMIN);
        Ec2Client admin = client(ADMIN);
        String target = group(admin, vpc(admin));
        SignedIamUsers.User rulesOnly = user(RULES_ONLY);
        assertEquals(403, ec2(rulesOnly, "ModifySecurityGroupAttribute",
                Map.of("GroupId", target, "MaxRules", "5")).statusCode());
        assertNull(maxRulesAsDescribed(root, target));

        SignedIamUsers.User modifyOnly = user(MODIFY_ONLY);
        assertEquals(200, ec2(modifyOnly, "ModifySecurityGroupAttribute",
                Map.of("GroupId", target, "MaxRules", "5")).statusCode());
        assertEquals("5", maxRulesAsDescribed(root, target));
    }

    @Test
    void resettingMaxRulesNeedsItsOwnActionAndTheGroupsCallerIsDeniedWithout() throws Exception {
        SignedIamUsers.User root = user(ADMIN);
        Ec2Client admin = client(ADMIN);
        String target = group(admin, vpc(admin));
        SignedIamUsers.User modifyOnly = user(MODIFY_ONLY);
        assertEquals(200, ec2(modifyOnly, "ModifySecurityGroupAttribute",
                Map.of("GroupId", target, "MaxRules", "5")).statusCode());

        assertEquals(403, ec2(modifyOnly, "ResetSecurityGroupAttribute",
                Map.of("GroupId", target, "Attribute", "maxRules")).statusCode());
        assertEquals("5", maxRulesAsDescribed(root, target));

        SignedIamUsers.User resetOnly = user(RESET_ONLY);
        assertEquals(200, ec2(resetOnly, "ResetSecurityGroupAttribute",
                Map.of("GroupId", target, "Attribute", "maxRules")).statusCode());
        assertNull(maxRulesAsDescribed(root, target));
    }

    /** The group's MaxRules as DescribeSecurityGroups reports it, or null when the group has none. */
    private String maxRulesAsDescribed(SignedIamUsers.User admin, String group) throws Exception {
        Response response = ec2(admin, "DescribeSecurityGroups", Map.of("GroupId.1", group));
        assertEquals(200, response.statusCode());
        Matcher matcher = Pattern.compile("<maxRules>(\\d+)</maxRules>").matcher(response.asString());
        return matcher.find() ? matcher.group(1) : null;
    }

    private static final String RULES_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["ec2:AuthorizeSecurityGroupIngress","ec2:AuthorizeSecurityGroupEgress"],
              "Resource":"*"}]}""";

    private static final String MODIFY_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["ec2:ModifySecurityGroupAttribute"],"Resource":"*"}]}""";

    private static final String RESET_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["ec2:ResetSecurityGroupAttribute"],"Resource":"*"}]}""";

    /** One EC2 Query action, signed as {@code user}, with {@code parameters} sent as given, empty values too. */
    private Response ec2(SignedIamUsers.User user, String action, Map<String, String> parameters) throws Exception {
        String body = "Action=" + action + "&Version=2016-11-15&" + parameters.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return given().headers(user.signer("ec2")
                        .headersFor("POST", endpoint, Map.of(), body.getBytes(StandardCharsets.UTF_8)))
                .contentType("application/x-www-form-urlencoded; charset=UTF-8").body(body).post(endpoint);
    }

    private SignedIamUsers.User user(String policy) throws Exception {
        SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "sg-iam-", "test", policy);
        cleanup.register(() -> {
            try {
                user.close();
            } catch (Exception error) {
                throw new IllegalStateException("Cannot retire the owned IAM test user", error);
            }
        });
        return user;
    }

    private Ec2Client client(String policy) throws Exception {
        SignedIamUsers.User user = user(policy);
        Ec2Client client = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()))).build();
        cleanup.register(client::close);
        return client;
    }

    private String vpc(Ec2Client client) {
        String id = client.createVpc(request -> request.cidrBlock("10.41.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(id)));
        return id;
    }

    private String group(Ec2Client client, String vpc) {
        String id = client.createSecurityGroup(request -> request.vpcId(vpc).groupName("sdk-" + UUID.randomUUID())
                .description("Scoped SDK authorization")).groupId();
        cleanup.register(() -> client.deleteSecurityGroup(request -> request.groupId(id)));
        return id;
    }

    private SecurityGroup describe(Ec2Client client, String group) {
        return client.describeSecurityGroups(request -> request.groupIds(group)).securityGroups().getFirst();
    }

    private String arn(Ec2Client client, String group) {
        return "arn:aws:ec2:us-east-1:" + describe(client, group).ownerId() + ":security-group/" + group;
    }

    private void denied(Runnable action) {
        assertEquals(403, assertThrows(Ec2Exception.class, action::run).statusCode());
    }
}
