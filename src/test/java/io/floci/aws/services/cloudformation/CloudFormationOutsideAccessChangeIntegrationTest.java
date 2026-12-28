package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.rolesanywhere.RolesAnywhereService;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.DmsTestCertificate;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.GetOpenIdConnectProviderResponse;
import software.amazon.awssdk.services.organizations.OrganizationsClient;
import software.amazon.awssdk.services.organizations.model.PolicyTargetSummary;
import software.amazon.awssdk.services.organizations.model.PolicyType;
import software.amazon.awssdk.services.ram.RamClient;
import software.amazon.awssdk.services.ram.model.ResourceOwner;
import software.amazon.awssdk.services.ram.model.ResourceShareAssociation;
import software.amazon.awssdk.services.ram.model.ResourceShareAssociationStatus;
import software.amazon.awssdk.services.ram.model.ResourceShareAssociationType;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Tag;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Who may reach or do something is changed outside the stack. An update of the stack that does not change that leaves
 * it so, and its caller needs no right to it. An update that does change it takes what the template says.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationOutsideAccessChangeIntegrationTest extends CloudFormationEnforcementFixture {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";

    @Inject
    RolesAnywhereService rolesAnywhere;

    @Test
    void aSecurityGroupKeepsItsRulesRevoked() {
        String template = """
                {"Resources": {"Resource": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                  "GroupDescription": "outside", "Tags": [{"Key": "team", "Value": "blue"}],
                  "SecurityGroupIngress": [
                    {"IpProtocol": "tcp", "FromPort": 22, "ToPort": 22, "CidrIp": "192.0.2.0/24"},
                    {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "192.0.2.0/24"}],
                  "SecurityGroupEgress": [
                    {"IpProtocol": "tcp", "FromPort": 25, "ToPort": 25, "CidrIp": "198.51.100.0/24"},
                    {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "198.51.100.0/24"}]}}},
                 "Outputs": {"Id": {"Value": {"Fn::GetAtt": ["Resource", "GroupId"]}}}}""";
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            String id = created(template, "Id");
            ec2.revokeSecurityGroupIngress(request -> request.groupId(id).ipPermissions(tcp(22, "192.0.2.0/24")));
            ec2.revokeSecurityGroupEgress(request -> request.groupId(id).ipPermissions(tcp(25, "198.51.100.0/24")));

            retagged(template, "ec2:CreateTags", "ec2:DeleteTags");
            assertEquals(Set.of(443), ports(ec2, id, SecurityGroup::ipPermissions));
            assertEquals(Set.of(443), ports(ec2, id, SecurityGroup::ipPermissionsEgress));

            deploy("UpdateStack", root, template.replace("\"FromPort\": 443, \"ToPort\": 443, \"CidrIp\": \"192",
                    "\"FromPort\": 8443, \"ToPort\": 8443, \"CidrIp\": \"192"), "UPDATE_COMPLETE");
            assertEquals(Set.of(22, 8443), ports(ec2, id, SecurityGroup::ipPermissions));
            assertEquals(Set.of(443), ports(ec2, id, SecurityGroup::ipPermissionsEgress));
        }
    }

    @Test
    void anOidcProviderKeepsTheClientsAndCertificatesItWasGiven() {
        String template = resource("AWS::IAM::OIDCProvider", """
                "Url": "https://%s.example.com", "ClientIdList": ["one", "two"],
                "ThumbprintList": ["%s"], "Tags": [{"Key": "team", "Value": "blue"}]"""
                .formatted(suffix, "a".repeat(40)));
        String arn = "arn:aws:iam::" + account + ":oidc-provider/" + suffix + ".example.com";
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), account, Region.AWS_GLOBAL)) {
            deploy("CreateStack", root, template, "CREATE_COMPLETE");
            iam.removeClientIDFromOpenIDConnectProvider(request -> request.openIDConnectProviderArn(arn)
                    .clientID("one"));
            iam.updateOpenIDConnectProviderThumbprint(request -> request.openIDConnectProviderArn(arn)
                    .thumbprintList("b".repeat(40)));

            retagged(template, "iam:TagOpenIDConnectProvider", "iam:UntagOpenIDConnectProvider");
            assertProvider(iam, arn, List.of("two"), "b");

            deploy("UpdateStack", root, template.replace("\"a", "\"c"), "UPDATE_COMPLETE");
            assertProvider(iam, arn, List.of("two"), "c" + "a".repeat(39));
        }
    }

    private static void assertProvider(IamClient iam, String arn, List<String> clients, String thumbprint) {
        GetOpenIdConnectProviderResponse provider =
                iam.getOpenIDConnectProvider(request -> request.openIDConnectProviderArn(arn));
        assertEquals(clients, provider.clientIDList());
        assertEquals(List.of(thumbprint.length() == 1 ? thumbprint.repeat(40) : thumbprint),
                provider.thumbprintList());
    }

    @Test
    void aSamlProviderKeepsTheMetadataItWasGiven() {
        String template = resource("AWS::IAM::SAMLProvider", "\"Name\": \"idp-" + suffix
                + "\", \"SamlMetadataDocument\": " + MAPPER.valueToTree(metadata("first"))
                + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"blue\"}]");
        String arn = "arn:aws:iam::" + account + ":saml-provider/idp-" + suffix;
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), account, Region.AWS_GLOBAL)) {
            deploy("CreateStack", root, template, "CREATE_COMPLETE");
            iam.updateSAMLProvider(request -> request.samlProviderArn(arn).samlMetadataDocument(metadata("outside")));

            retagged(template, "iam:TagSAMLProvider", "iam:UntagSAMLProvider");
            assertThat(iam.getSAMLProvider(request -> request.samlProviderArn(arn)).samlMetadataDocument(),
                    containsString("https://outside.example.com"));

            deploy("UpdateStack", root, template.replace("first", "third"), "UPDATE_COMPLETE");
            assertThat(iam.getSAMLProvider(request -> request.samlProviderArn(arn)).samlMetadataDocument(),
                    containsString("https://third.example.com"));
        }
    }

    private static String metadata(String host) {
        return SamlMetadata.forEntity("https://" + host + ".example.com");
    }

    @Test
    void aPolicyOfAnOrganizationStaysOffTheTargetItWasTakenFrom() {
        OrganizationsFixture organization = new OrganizationsFixture();
        try (OrganizationsClient organizations =
                AwsTestClients.create(OrganizationsClient.builder(), account, Region.US_EAST_1)) {
            organization.request(account, "CreateOrganization", "{\"FeatureSet\": \"ALL\"}")
                    .post("/").then().statusCode(200);
            String top = organizations.listRoots().roots().getFirst().id();
            organizations.enablePolicyType(request -> request.rootId(top)
                    .policyType(PolicyType.SERVICE_CONTROL_POLICY));
            String one = organization.createOu(account, top, "One");
            String two = organization.createOu(account, top, "Two");
            String three = organization.createOu(account, top, "Three");
            String template = """
                    {"Resources": {"Resource": {"Type": "AWS::Organizations::Policy", "Properties": {
                      "Name": "outside", "Type": "SERVICE_CONTROL_POLICY", "TargetIds": ["%s", "%s"],
                      "Content": {"Version": "2012-10-17", "Statement": [
                        {"Effect": "Deny", "Action": "sqs:*", "Resource": "*"}]},
                      "Tags": [{"Key": "team", "Value": "blue"}]}}},
                     "Outputs": {"Id": {"Value": {"Ref": "Resource"}}}}""".formatted(one, two);
            String policy = created(template, "Id");
            organizations.detachPolicy(request -> request.policyId(policy).targetId(one));

            retagged(template, "organizations:TagResource", "organizations:UntagResource");
            assertEquals(Set.of(two), targets(organizations, policy));

            deploy("UpdateStack", root, template.replace(two, three), "UPDATE_COMPLETE");
            assertEquals(Set.of(three), targets(organizations, policy));
        } finally {
            organization.cleanup();
        }
    }

    private static Set<String> targets(OrganizationsClient organizations, String policy) {
        return organizations.listTargetsForPolicy(request -> request.policyId(policy)).targets().stream()
                .map(PolicyTargetSummary::targetId).collect(Collectors.toSet());
    }

    @Test
    void aResourceShareStaysClosedToWhoWasTakenOff() {
        String subnet = "arn:aws:ec2:" + REGION + ":" + account + ":subnet/subnet-";
        String template = """
                {"Resources": {"Resource": {"Type": "AWS::RAM::ResourceShare", "Properties": {
                  "Name": "outside", "Principals": ["111111111111", "222222222222"],
                  "ResourceArns": ["%1$sone", "%1$stwo"], "Tags": [{"Key": "team", "Value": "blue"}]}}},
                 "Outputs": {"Id": {"Value": {"Ref": "Resource"}}}}""".formatted(subnet);
        try (RamClient ram = AwsTestClients.create(RamClient.builder(), account, Region.US_EAST_1)) {
            String share = created(template, "Id");
            ram.disassociateResourceShare(request -> request.resourceShareArn(share).principals("111111111111")
                    .resourceArns(subnet + "one"));

            retagged(template, "ram:TagResource", "ram:UntagResource");
            assertEquals(Set.of("222222222222"), associated(ram, share, ResourceShareAssociationType.PRINCIPAL));
            assertEquals(Set.of(subnet + "two"), associated(ram, share, ResourceShareAssociationType.RESOURCE));

            deploy("UpdateStack", root, template.replace("222222222222", "333333333333"), "UPDATE_COMPLETE");
            assertEquals(Set.of("111111111111", "333333333333"),
                    associated(ram, share, ResourceShareAssociationType.PRINCIPAL));
            assertEquals(Set.of(subnet + "two"), associated(ram, share, ResourceShareAssociationType.RESOURCE));
            assertEquals("outside", ram.getResourceShares(request -> request.resourceOwner(ResourceOwner.SELF)
                    .resourceShareArns(share)).resourceShares().getFirst().name());
        }
    }

    private static Set<String> associated(RamClient ram, String share, ResourceShareAssociationType type) {
        return ram.getResourceShareAssociations(request -> request.associationType(type).resourceShareArns(share))
                .resourceShareAssociations().stream()
                .filter(association -> association.status() == ResourceShareAssociationStatus.ASSOCIATED)
                .map(ResourceShareAssociation::associatedEntity).collect(Collectors.toSet());
    }

    @Test
    void aTrustAnchorStaysDisabledAndAProfileKeepsTheRolesItWasGiven() {
        String role = "arn:aws:iam::" + account + ":role/";
        String template = """
                {"Resources": {
                  "Anchor": {"Type": "AWS::RolesAnywhere::TrustAnchor", "Properties": {
                    "Name": "anchor", "Enabled": true, "Tags": [{"Key": "team", "Value": "blue"}],
                    "Source": {"SourceType": "CERTIFICATE_BUNDLE", "SourceData": {"X509CertificateData": "%s"}}}},
                  "Profile": {"Type": "AWS::RolesAnywhere::Profile", "Properties": {
                    "Name": "profile", "Enabled": true, "Tags": [{"Key": "team", "Value": "blue"}],
                    "RoleArns": ["%sfirst"], "ManagedPolicyArns": ["arn:aws:iam::aws:policy/ReadOnlyAccess"]}}}}"""
                .formatted(DmsTestCertificate.PEM_JSON, role);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        inAccount(() -> rolesAnywhere.disableTrustAnchor(anchor().getTrustAnchorId(), REGION));
        inAccount(() -> rolesAnywhere.updateProfile(profile().getProfileId(), MAPPER.readTree("""
                {"roleArns": ["%soutside"], "managedPolicyArns": ["arn:aws:iam::aws:policy/SecurityAudit"]}"""
                .formatted(role)), REGION));

        // The role of the template is asked for with every update of the profile.
        retagged(template, "rolesanywhere:TagResource", "rolesanywhere:UntagResource", "iam:PassRole");
        assertEquals(false, anchor().isEnabled());
        assertEquals(List.of(role + "outside"), profile().getRoleArns());
        assertEquals(List.of("arn:aws:iam::aws:policy/SecurityAudit"), profile().getManagedPolicyArns());

        deploy("UpdateStack", root, template.replace("first", "third").replace("\"anchor\"", "\"another\""),
                "UPDATE_COMPLETE");
        assertEquals("another", anchor().getName());
        assertEquals(false, anchor().isEnabled());
        assertEquals(List.of(role + "third"), profile().getRoleArns());
        assertEquals(List.of("arn:aws:iam::aws:policy/SecurityAudit"), profile().getManagedPolicyArns());
    }

    /** The tags of a resource decide who may use it, too. */
    @Test
    void aTopicThatLostATagGetsItBackOnlyWithAnotherOne() {
        String template = resource("AWS::SNS::Topic", """
                "TopicName": "t-%s", "Tags": [{"Key": "team", "Value": "blue"}, {"Key": "cost", "Value": "1"}]"""
                .formatted(suffix));
        String arn = "arn:aws:sns:us-east-1:" + account + ":t-" + suffix;
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), account, Region.US_EAST_1)) {
            deploy("CreateStack", root, template, "CREATE_COMPLETE");
            sns.untagResource(request -> request.resourceArn(arn).tagKeys("team"));

            deploy("UpdateStack", caller(STACKS_ONLY, allow("sns:UntagResource")), withoutCost(template),
                    "UPDATE_COMPLETE");
            assertEquals(Set.of(), given(sns.listTagsForResource(request -> request.resourceArn(arn)).tags()));

            deploy("UpdateStack", caller(STACKS_ONLY, allow("sns:TagResource")), template, "UPDATE_COMPLETE");
            assertEquals(Set.of("team", "cost"),
                    given(sns.listTagsForResource(request -> request.resourceArn(arn)).tags()));
        }
    }

    private static Set<String> given(List<Tag> tags) {
        return tags.stream().map(Tag::key).filter(key -> !key.startsWith("aws:")).collect(Collectors.toSet());
    }

    private static String withoutCost(String template) {
        String without = template.replace(", {\"Key\": \"cost\", \"Value\": \"1\"}", "");
        assertNotEquals(template, without);
        return without;
    }

    /** Its update gives a stack set the whole list of its tags. */
    @Test
    void aStackSetLosesATagFromOutsideTheStackOnlyToWhoMayTakeOne() {
        String name = "s-" + suffix;
        String body = "Resources: {Handle: {Type: 'AWS::CloudFormation::WaitConditionHandle'}}";
        String template = resource("AWS::CloudFormation::StackSet", """
                "StackSetName": "%s", "PermissionModel": "SELF_MANAGED", "TemplateBody": "%s",
                "Tags": [{"Key": "team", "Value": "blue"}, {"Key": "cost", "Value": "1"}]""".formatted(name, body));
        try (CloudFormationClient stackSets = AwsTestClients.create(CloudFormationClient.builder(), account,
                Region.US_EAST_1)) {
            Supplier<Set<String>> tags = () -> stackSets.describeStackSet(request -> request.stackSetName(name))
                    .stackSet().tags().stream().map(tag -> tag.key()).filter(key -> !key.startsWith("aws:"))
                    .collect(Collectors.toSet());
            deploy("CreateStack", root, withoutCost(template), "CREATE_COMPLETE");
            stackSets.updateStackSet(request -> request.stackSetName(name).templateBody(body)
                    .tags(tag -> tag.key("team").value("blue"), tag -> tag.key("owner").value("one")));
            assertEquals(Set.of("team", "owner"), tags.get());

            deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:PassRole"),
                    statement("Deny", "cloudformation:UntagResource", "*")), template, "UPDATE_ROLLBACK_COMPLETE");
            assertThat(stackEvents(), containsString("perform: cloudformation:UntagResource"));
            assertEquals(Set.of("team", "owner"), tags.get());

            deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:PassRole")), template, "UPDATE_COMPLETE");
            assertEquals(Set.of("team", "cost"), tags.get());
        }
    }

    /** Its update gives a log group exactly the tags of the template. */
    @Test
    void aLogGroupThatLostATagGetsItBackOnlyFromWhoMayGiveOne() {
        String template = resource("AWS::Logs::LogGroup", """
                "LogGroupName": "g-%s", "Tags": [{"Key": "team", "Value": "blue"}, {"Key": "cost", "Value": "1"}]"""
                .formatted(suffix));
        String arn = "arn:aws:logs:us-east-1:" + account + ":log-group:g-" + suffix;
        try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account,
                Region.US_EAST_1)) {
            deploy("CreateStack", root, template, "CREATE_COMPLETE");
            logs.untagResource(request -> request.resourceArn(arn).tagKeys("team"));
            Supplier<Set<String>> tags = () -> logs.listTagsForResource(request -> request.resourceArn(arn)).tags()
                    .keySet().stream().filter(key -> !key.startsWith("aws:")).collect(Collectors.toSet());

            // Giving back the one the update takes needs the same right, so the caller can't have it undone either.
            deploy("UpdateStack", caller(STACKS_ONLY, allow("logs:UntagResource")), withoutCost(template),
                    "UPDATE_ROLLBACK_FAILED");
            assertThat(stackEvents(), containsString("perform: logs:TagResource"));
            assertEquals(Set.of("cost"), tags.get());
            continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Set.of("cost"), tags.get());

            deploy("UpdateStack", caller(STACKS_ONLY, allow("logs:UntagResource", "logs:TagResource")),
                    withoutCost(template), "UPDATE_COMPLETE");
            assertEquals(Set.of("team"), tags.get());
        }
    }

    private TrustAnchor anchor() {
        return inAccount(() -> rolesAnywhere.listTrustAnchors(REGION, null, null)).items().getFirst();
    }

    private Profile profile() {
        return inAccount(() -> rolesAnywhere.listProfiles(REGION, null, null)).items().getFirst();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private String created(String template, String output) {
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        return CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), output);
    }

    /** Changes the tags of {@code template} as a caller who may do nothing else than {@code actions}. */
    private void retagged(String template, String... actions) {
        deploy("UpdateStack", caller(STACKS_ONLY, allow(actions)), template.replace("blue", "red"),
                "UPDATE_COMPLETE");
    }

    private static IpPermission tcp(int port, String range) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(port).toPort(port)
                .ipRanges(ranges -> ranges.cidrIp(range)).build();
    }

    private static Set<Integer> ports(Ec2Client ec2, String id, Function<SecurityGroup, List<IpPermission>> rules) {
        SecurityGroup group = ec2.describeSecurityGroups(request -> request.groupIds(id)).securityGroups().getFirst();
        return rules.apply(group).stream().map(IpPermission::fromPort).collect(Collectors.toSet());
    }
}
