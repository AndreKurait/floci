package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2SecurityGroupIamIntegrationTest extends Ec2IamFixture {

    private static final String NAME = "named";
    private static final String PROTECTED = "aws:ResourceTag/Protected";
    private static final IpPermission SSH = described(22, null);

    @TestHTTPResource
    URI endpoint;

    @Test
    void scopedPrincipalChangesRulesAndTagsOnlyOnItsTargetGroup() {
        String vpc = vpc();
        String target = securityGroup("target", vpc);
        String peer = securityGroup("peer", vpc);
        String prefix = admin.createManagedPrefixList(request -> request.prefixListName("list").addressFamily("IPv4")
                .maxEntries(1).entries(entry -> entry.cidr("192.0.2.0/24"))).prefixList().prefixListId();
        Ec2Client actor = user(allow(each("ec2:AuthorizeSecurityGroupIngress", "ec2:RevokeSecurityGroupIngress",
                "ec2:AuthorizeSecurityGroupEgress", "ec2:RevokeSecurityGroupEgress", "ec2:CreateTags",
                "ec2:DeleteTags"), arn(target)));
        IpPermission incoming = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .prefixListIds(item -> item.prefixListId(prefix)).build();
        actor.authorizeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(incoming));
        assertEquals(prefix, describe(target).ipPermissions().getFirst().prefixListIds().getFirst().prefixListId());
        refused(() -> actor.authorizeSecurityGroupIngress(request -> request.groupId(peer).ipPermissions(incoming)));
        assertTrue(describe(peer).ipPermissions().isEmpty());
        actor.revokeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(incoming));
        IpPermission referencedPeer = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .userIdGroupPairs(item -> item.groupId(peer)).build();
        actor.authorizeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(referencedPeer));
        actor.revokeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(referencedPeer));
        IpPermission outgoing = described(443, null);
        actor.authorizeSecurityGroupEgress(request -> request.groupId(target).ipPermissions(outgoing));
        actor.revokeSecurityGroupEgress(request -> request.groupId(target).ipPermissions(outgoing));
        tag(actor, "Managed", target);
        assertTrue(hasTag(target, "Managed"));
        actor.deleteTags(request -> request.resources(target).tags(tag -> tag.key("Managed")));
        assertFalse(hasTag(target, "Managed"));
        assertTrue(describe(target).ipPermissions().isEmpty());
    }

    @Test
    void anExplicitGroupDenyOverridesAnUnscopedAllow() {
        String target = securityGroup("target", vpc());
        Ec2Client actor = user(allow("ec2:*"), deny("ec2:*", arn(target)));
        refused(() -> actor.authorizeSecurityGroupIngress(request -> request.groupId(target).ipPermissions(SSH)));
        refused(() -> tag(actor, "Denied", target));
        assertTrue(describe(target).ipPermissions().isEmpty());
        assertFalse(hasTag(target, "Denied"));
    }

    @Test
    void aGroupNamedByNameAloneIsAuthorizedAsTheGroupItNames() {
        String target = group(NAME);
        Ec2Client actor = user(allow("ec2:*"), deny("ec2:*", arn(target)));
        refused(() -> actor.authorizeSecurityGroupIngress(request -> request.groupName(NAME).ipPermissions(SSH)));
        refused(() -> actor.deleteSecurityGroup(request -> request.groupName(NAME)));
        assertTrue(describe(target).ipPermissions().isEmpty());
    }

    @Test
    void aResourceTagDenyAppliesToAGroupNamedByNameAlone() {
        String target = group(NAME);
        tag(admin, "Protected", target);
        Ec2Client actor = user(allow("ec2:*"),
                denyProtected(each("ec2:AuthorizeSecurityGroupIngress", "ec2:DeleteSecurityGroup")));
        refused(() -> actor.authorizeSecurityGroupIngress(request -> request.groupName(NAME).ipPermissions(SSH)));
        refused(() -> actor.deleteSecurityGroup(request -> request.groupName(NAME)));
        assertTrue(describe(target).ipPermissions().isEmpty());
    }

    @Test
    void aGroupNamedByNameAloneIsAuthorizedByAnAllowScopedToItsArn() {
        String target = group(NAME);
        String other = group("other");
        Ec2Client actor = user(allow("ec2:AuthorizeSecurityGroupIngress", arn(target)));

        actor.authorizeSecurityGroupIngress(request -> request.groupName(NAME).ipPermissions(SSH));

        assertEquals("192.0.2.0/24", describe(target).ipPermissions().getFirst().ipRanges().getFirst().cidrIp());
        refused(() -> actor.authorizeSecurityGroupIngress(request -> request.groupId(other).ipPermissions(SSH)));
        assertTrue(describe(other).ipPermissions().isEmpty());
    }

    @Test
    void aDeleteNamingAGroupByNameAloneIsAuthorizedByAnAllowScopedToItsArn() {
        String target = group(NAME);
        String other = group("other");
        Ec2Client actor = user(allow("ec2:DeleteSecurityGroup", arn(target)));

        refused(() -> actor.deleteSecurityGroup(request -> request.groupId(other)));
        actor.deleteSecurityGroup(request -> request.groupName(NAME));

        assertTrue(admin.describeSecurityGroups(request -> request.filters(filter -> filter.name("group-id")
                .values(target))).securityGroups().isEmpty());
        assertEquals(other, describe(other).groupId());
    }

    /**
     * A RevokeSecurityGroupIngress naming its group by GroupName alone ("[Default VPC] The name of the security
     * group") is authorized as that group, by an Allow scoped to its ARN, and revokes the rule from it, the group the
     * default VPC holds under the name; a call naming another group by id is refused, and that group keeps its rule.
     */
    @Test
    void aRevokeNamingAGroupByNameAloneIsAuthorizedByAnAllowScopedToItsArn() {
        String target = describedGroup(NAME);
        String other = describedGroup("other");
        Ec2Client actor = user(allow("ec2:RevokeSecurityGroupIngress", arn(target)));

        refused(() -> actor.revokeSecurityGroupIngress(request -> request.groupId(other).ipPermissions(SSH)));
        actor.revokeSecurityGroupIngress(request -> request.groupName(NAME).ipPermissions(SSH));

        assertTrue(hasNoRuleFor(target, 22));
        assertEquals("original", description(describe(other).ipPermissions(), 22));
    }

    /**
     * An aws:ResourceTag Deny applies to a RevokeSecurityGroupIngress naming its group by GroupName alone, and to one
     * sending GroupId blank beside the name, which the handler reads as the name: IAM reads the named group as the
     * request's GroupId, its tags with it, as for the other calls taking a group by name. The rule stays.
     */
    @Test
    void aResourceTagDenyAppliesToARevokeNamingItsGroupByName() throws Exception {
        String target = describedGroup(NAME);
        tag(admin, "Protected", target);
        AwsRequestSigner actor = signer(allow("ec2:*"), denyProtected("ec2:RevokeSecurityGroupIngress"));
        Map<String, String> byName = rule(22, null);
        byName.put("GroupName", NAME);

        assertEquals(403, ec2(actor, "RevokeSecurityGroupIngress", byName).statusCode());
        assertEquals(403, ec2(actor, "RevokeSecurityGroupIngress", emptyIdBesideName(rule(22, null))).statusCode());
        assertEquals("original", description(describe(target).ipPermissions(), 22));
    }

    /**
     * A call naming by GroupName a group the default VPC holds none of is checked on the type's open ARN, never on
     * another group's: an Allow scoped to an existing group's ARN refuses it, and an Allow on every group lets it
     * through to the handler, which answers that the default VPC holds no such group. No group gets the rule.
     */
    @Test
    void aNameNamingNoGroupIsNotAuthorizedAsAnotherGroup() {
        String target = describedGroup(NAME);
        IpPermission rule = IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                .ipRanges(item -> item.cidrIp("198.51.100.0/24")).build();
        Ec2Client scoped = user(allow("ec2:AuthorizeSecurityGroupIngress", arn(target)));
        Ec2Client open = user(allow("ec2:AuthorizeSecurityGroupIngress", "security-group/*"));

        refused(() -> scoped.authorizeSecurityGroupIngress(request -> request.groupName("missing")
                .ipPermissions(rule)));
        assertAwsError("InvalidGroup.NotFound", 400, () -> open.authorizeSecurityGroupIngress(request -> request
                .groupName("missing").ipPermissions(rule)));

        assertTrue(hasNoRuleFor(target, 8080));
    }

    @Test
    void aCreateNamingAGroupNameTheDefaultVpcHoldsIsCheckedOnTheNewGroupNotTheExistingOne() {
        String existing = group(NAME);
        tag(admin, "Protected", existing);
        String vpc = vpc();
        // Denied on the existing group's ARN and on its tags: neither is the group a create into another VPC makes.
        Ec2Client actor = user(allow("ec2:*"), deny("ec2:CreateSecurityGroup", arn(existing)),
                denyProtected("ec2:CreateSecurityGroup"));

        String created = actor.createSecurityGroup(request -> request.vpcId(vpc).groupName(NAME)
                .description("The same name in another VPC")).groupId();

        assertEquals(vpc, describe(created).vpcId());
        assertEquals(NAME, describe(created).groupName());
    }

    /**
     * A GroupId sent blank beside a GroupName, which IAM authorizes, is then refused as AWS refuses it (measured in
     * us-east-1): Authorize, Revoke and Delete as a malformed id, the rule-description updates as
     * a combination of both. The group keeps its rules.
     */
    @Test
    void aGroupIdSentBlankBesideAGroupNameIsRefusedAsAwsRefusesIt() throws Exception {
        String target = describedGroup(NAME);
        AwsRequestSigner actor = signer(allow("ec2:*"));
        String malformed = "The security-group ID '' is malformed";
        String combination = "The parameter 'groupId' may not be used in combination with 'groupName'.";

        refusedWith(ec2(actor, "AuthorizeSecurityGroupIngress", emptyIdBesideName(rule(3389, null))),
                "InvalidGroupId.Malformed", malformed);
        refusedWith(ec2(actor, "RevokeSecurityGroupIngress", emptyIdBesideName(rule(22, null))),
                "InvalidGroupId.Malformed", malformed);
        refusedWith(ec2(actor, "DeleteSecurityGroup", emptyIdBesideName(Map.of())), "InvalidGroupId.Malformed",
                malformed);
        refusedWith(ec2(actor, "UpdateSecurityGroupRuleDescriptionsIngress", emptyIdBesideName(rule(22, "changed"))),
                "InvalidParameterCombination", combination);
        refusedWith(ec2(actor, "UpdateSecurityGroupRuleDescriptionsEgress", emptyIdBesideName(rule(443, "changed"))),
                "InvalidParameterCombination", combination);

        assertRulesAsMade(target);
    }

    private static void refusedWith(Response response, String code, String message) {
        String body = response.asString();
        assertEquals(400, response.statusCode(), body);
        assertTrue(body.contains("<Code>" + code + "</Code>"), body);
        assertTrue(body.replace("&apos;", "'").contains(message), body);
    }

    @Test
    void aGroupIdSentEmptyBesideAGroupNameIsAuthorizedAsTheGroupItNames() throws Exception {
        String target = describedGroup(NAME);
        everyNameFormIsRefusedAndNothingChanges(signer(allow("ec2:*"), deny("ec2:*", arn(target))), target);
    }

    @Test
    void aResourceTagDenyAppliesToAGroupIdSentEmptyBesideAGroupName() throws Exception {
        String target = describedGroup(NAME);
        tag(admin, "Protected", target);
        everyNameFormIsRefusedAndNothingChanges(signer(allow("ec2:*"), denyProtected(each(
                "ec2:AuthorizeSecurityGroupIngress", "ec2:DeleteSecurityGroup",
                "ec2:UpdateSecurityGroupRuleDescriptionsIngress",
                "ec2:UpdateSecurityGroupRuleDescriptionsEgress"))), target);
    }

    @Test
    void aRuleDescriptionUpdateNamingAGroupByNameAloneIsAuthorizedAsTheGroupItNames() {
        String target = describedGroup(NAME);
        // Allowed only on the group's own ARN, so each call by name is authorized as that group, not as "*".
        Ec2Client scoped = user(allow(each("ec2:UpdateSecurityGroupRuleDescriptionsIngress",
                "ec2:UpdateSecurityGroupRuleDescriptionsEgress"), arn(target)));
        scoped.updateSecurityGroupRuleDescriptionsIngress(request -> request.groupName(NAME)
                .ipPermissions(described(22, "ingress by name")));
        scoped.updateSecurityGroupRuleDescriptionsEgress(request -> request.groupName(NAME)
                .ipPermissions(described(443, "egress by name")));
        assertDescriptions("ingress by name", "egress by name", target);
        Ec2Client denied = user(allow("ec2:*"), deny("ec2:*", arn(target)));
        refused(() -> denied.updateSecurityGroupRuleDescriptionsIngress(request -> request.groupName(NAME)
                .ipPermissions(described(22, "changed"))));
        refused(() -> denied.updateSecurityGroupRuleDescriptionsEgress(request -> request.groupName(NAME)
                .ipPermissions(described(443, "changed"))));
        assertDescriptions("ingress by name", "egress by name", target);
    }

    @Test
    void aMixedTagRequestNeedsPermissionForEveryGroupBeforeAnyMutation() {
        String vpc = vpc();
        String target = securityGroup("target", vpc);
        String denied = securityGroup("denied", vpc);
        Ec2Client actor = user(allow("ec2:CreateTags", arn(target)));
        refused(() -> tag(actor, "Batch", target, denied));
        assertFalse(hasTag(target, "Batch"));
        assertFalse(hasTag(denied, "Batch"));
    }

    @Test
    void modifyingMaxRulesNeedsItsOwnActionAndTheGroupsCallerIsDeniedWithout() throws Exception {
        String target = securityGroup("target", vpc());
        AwsRequestSigner rulesOnly = signer(allow("ec2:AuthorizeSecurityGroupIngress"),
                allow("ec2:AuthorizeSecurityGroupEgress"));
        assertEquals(403, setMaxRules(rulesOnly, target));
        assertNull(maxRulesAsDescribed(target));

        assertEquals(200, setMaxRules(signer(allow("ec2:ModifySecurityGroupAttribute")), target));
        assertEquals("5", maxRulesAsDescribed(target));
    }

    @Test
    void resettingMaxRulesNeedsItsOwnActionAndTheGroupsCallerIsDeniedWithout() throws Exception {
        String target = securityGroup("target", vpc());
        Map<String, String> reset = Map.of("GroupId", target, "Attribute", "maxRules");
        AwsRequestSigner modifyOnly = signer(allow("ec2:ModifySecurityGroupAttribute"));
        assertEquals(200, setMaxRules(modifyOnly, target));

        assertEquals(403, ec2(modifyOnly, "ResetSecurityGroupAttribute", reset).statusCode());
        assertEquals("5", maxRulesAsDescribed(target));

        assertEquals(200, ec2(signer(allow("ec2:ResetSecurityGroupAttribute")), "ResetSecurityGroupAttribute", reset)
                .statusCode());
        assertNull(maxRulesAsDescribed(target));
    }

    /**
     * Sends, as raw Query forms the SDK would not build, each operation that accepts a group by name with
     * {@code GroupId} present but empty beside {@code GroupName}; the handlers read the empty id as absent and act
     * on the name, so IAM must evaluate the named group. Each is refused, and the group keeps its rules.
     */
    private void everyNameFormIsRefusedAndNothingChanges(AwsRequestSigner actor, String target) throws Exception {
        assertEquals(403, ec2(actor, "AuthorizeSecurityGroupIngress", emptyIdBesideName(rule(3389, null)))
                .statusCode());
        assertEquals(403, ec2(actor, "UpdateSecurityGroupRuleDescriptionsIngress",
                emptyIdBesideName(rule(22, "changed"))).statusCode());
        assertEquals(403, ec2(actor, "UpdateSecurityGroupRuleDescriptionsEgress",
                emptyIdBesideName(rule(443, "changed"))).statusCode());
        assertEquals(403, ec2(actor, "DeleteSecurityGroup", emptyIdBesideName(Map.of())).statusCode());
        assertRulesAsMade(target);
    }

    private void assertRulesAsMade(String target) {
        assertEquals(1, describe(target).ipPermissions().size());
        assertDescriptions("original", "original", target);
    }

    private void assertDescriptions(String ingress, String egress, String target) {
        SecurityGroup group = describe(target);
        assertEquals(ingress, description(group.ipPermissions(), 22));
        assertEquals(egress, description(group.ipPermissionsEgress(), 443));
    }

    /** A group in the default VPC, where alone a group can be named by its name. */
    private String group(String name) {
        return securityGroup(name, null);
    }

    /** A group in the default VPC named {@code name}, with a described ingress rule on 22 and egress rule on 443. */
    private String describedGroup(String name) {
        String target = group(name);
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

    private boolean hasNoRuleFor(String group, int port) {
        return describe(group).ipPermissions().stream()
                .noneMatch(permission -> Integer.valueOf(port).equals(permission.fromPort()));
    }

    private static Map<String, String> rule(int port, String description) {
        Map<String, String> members = new LinkedHashMap<>(Map.of("IpPermissions.1.IpProtocol", "tcp",
                "IpPermissions.1.FromPort", String.valueOf(port), "IpPermissions.1.ToPort", String.valueOf(port),
                "IpPermissions.1.IpRanges.1.CidrIp", "192.0.2.0/24"));
        if (description != null) {
            members.put("IpPermissions.1.IpRanges.1.Description", description);
        }
        return members;
    }

    private static Map<String, String> emptyIdBesideName(Map<String, String> members) {
        Map<String, String> form = new LinkedHashMap<>(members);
        form.put("GroupId", "");
        form.put("GroupName", NAME);
        return form;
    }

    private int setMaxRules(AwsRequestSigner user, String group) throws Exception {
        return ec2(user, "ModifySecurityGroupAttribute", Map.of("GroupId", group, "MaxRules", "5")).statusCode();
    }

    /** The group's MaxRules as DescribeSecurityGroups reports it, or null when the group has none. */
    private String maxRulesAsDescribed(String group) throws Exception {
        Response response = ec2(account.signer("ec2"), "DescribeSecurityGroups", Map.of("GroupId.1", group));
        assertEquals(200, response.statusCode());
        Matcher matcher = Pattern.compile("<maxRules>(\\d+)</maxRules>").matcher(response.asString());
        return matcher.find() ? matcher.group(1) : null;
    }

    /** One EC2 Query action, signed by {@code user}, with {@code parameters} sent as given, empty values too. */
    private Response ec2(AwsRequestSigner user, String action, Map<String, String> parameters) throws Exception {
        return SignedRestRequests.query(endpoint, user, action, "2016-11-15", parameters);
    }

    private AwsRequestSigner signer(String... statements) {
        return account.userSigner("ec2", policy(statements));
    }

    private static String denyProtected(String action) {
        return deny(action, "*", "StringEquals", PROTECTED, "yes");
    }

    private String vpc() {
        return admin.createVpc(request -> request.cidrBlock("10.41.0.0/16")).vpc().vpcId();
    }

    private static void tag(Ec2Client user, String key, String... groups) {
        user.createTags(request -> request.resources(groups).tags(tag -> tag.key(key).value("yes")));
    }

    private boolean hasTag(String group, String key) {
        return describe(group).tags().stream().anyMatch(tag -> tag.key().equals(key));
    }

    private SecurityGroup describe(String group) {
        return admin.describeSecurityGroups(request -> request.groupIds(group)).securityGroups().getFirst();
    }

    private String arn(String group) {
        return "arn:aws:ec2:us-east-1:" + account.id() + ":security-group/" + group;
    }
}
