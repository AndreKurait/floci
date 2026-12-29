package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which policies bind an account is changed by a stack only as the caller of its operation may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationOrganizationsAccessIntegrationTest {

    private static final String ACCOUNT = "757600000001";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final String stack = uniqueName("cfn-organizations-");
    private final String user = uniqueName("deployer-");
    private CloudFormationClient deployer;
    private CloudFormationClient root;
    private String first;
    private String second;

    @BeforeEach
    void anOrganizationWithTwoUnits() {
        String organizationRoot = organizations.createWithTrustedAccess(ACCOUNT);
        organizations.request(ACCOUNT, "EnablePolicyType",
                "{\"RootId\":\"" + organizationRoot + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}")
                .post("/").then().statusCode(200);
        first = organizations.createOu(ACCOUNT, organizationRoot, "First");
        second = organizations.createOu(ACCOUNT, organizationRoot, "Second");
        String key = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        deployer = AwsTestClients.create(CloudFormationClient.builder(), key, Region.US_EAST_1);
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void removeTheOrganization() {
        if (root.describeStacks().stacks().stream().anyMatch(each -> stack.equals(each.stackName()))) {
            CfnStackWaits.deleteStack(root, stack);
        }
        deployer.close();
        root.close();
        organizations.cleanup();
    }

    @Test
    void aPolicyIsAttachedAndDetachedOnlyByWhoMayDoEach() {
        grant("organizations:CreatePolicy", "organizations:DeletePolicy");
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "organizations:AttachPolicy");
        CfnStackWaits.deleteStack(root, stack);

        grant("organizations:CreatePolicy", "organizations:AttachPolicy");
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, policy("ec2:*", second), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "organizations:DetachPolicy");
        CfnStackWaits.updateStack(deployer, stack, policy("ec2:*"), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(first), targets());

        CfnStackWaits.updateStack(deployer, stack, policy("s3:*", first, second), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "organizations:UpdatePolicy");
        assertEquals(List.of(first), targets());

        grant("organizations:AttachPolicy", "organizations:DetachPolicy", "organizations:UpdatePolicy");
        CfnStackWaits.updateStack(deployer, stack, policy("s3:*", second), "UPDATE_COMPLETE");
        assertEquals(List.of(second), targets());
    }

    /** An account is made at the root, so putting it elsewhere is a request of its own. */
    @Test
    void anAccountIsMadeInAUnitOnlyByWhoMayMoveIt() {
        grant("organizations:CreateAccount", "organizations:CloseAccount");
        CfnStackWaits.createStack(deployer, stack, member(first), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "organizations:MoveAccount");
        CfnStackWaits.deleteStack(root, stack);

        grant("organizations:CreateAccount", "organizations:MoveAccount");
        CfnStackWaits.createStack(deployer, stack, member(first), "CREATE_COMPLETE");
    }

    /** The policy and what it is attached to are both resources of each request. */
    @Test
    void aPolicyIsAttachedAndDetachedOnlyWhereItsCallerMayDoThat() {
        String attach = "organizations:AttachPolicy";
        String detach = "organizations:DetachPolicy";
        String policies = "arn:aws:organizations::" + ACCOUNT + ":policy/*";
        String create = statement("Allow", "organizations:CreatePolicy", "*") + ","
                + statement("Allow", "organizations:DeletePolicy", "*");
        grantStatements(create, statement("Allow", attach, "*"), statement("Deny", attach, arn(first)));
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", attach + " on resource: " + arn(first));
        CfnStackWaits.deleteStack(root, stack);
        grantStatements(create, statement("Allow", attach, policies), statement("Allow", attach, arn(first)));
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "CREATE_COMPLETE");

        grantStatements(statement("Allow", attach, "*"), statement("Allow", detach, "*"),
                statement("Deny", detach, arn(first)));
        CfnStackWaits.updateStack(deployer, stack, policy("ec2:*", second), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", detach + " on resource: " + arn(first));
        assertEquals(List.of(first), targets());

        String delete = statement("Allow", "organizations:DeletePolicy", policies);
        grantStatements(delete, statement("Allow", detach, policies), statement("Allow", detach, arn(second)));
        deployer.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(root, stack, "DELETE_FAILED");
        assertReason("DELETE_FAILED", detach + " on resource: " + arn(first));
        grantStatements(delete, statement("Allow", detach, policies), statement("Allow", detach, arn(first)));
        CfnStackWaits.deleteStack(deployer, stack);
    }

    /** Each request on the policy carries the type of the policy: the template's, then that of the one it names. */
    @Test
    void aPolicyIsMadeAndAttachedOnlyOfATypeItsCallerMayUse() {
        grantStatements(ofType("Allow", "organizations:*", "StringLikeIfExists", "TAG_POLICY"));
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*"), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "organizations:CreatePolicy");
        CfnStackWaits.deleteStack(root, stack);

        String attach = "organizations:AttachPolicy";
        grantStatements(statement("Allow", "organizations:*", "*"),
                ofType("Deny", attach, "StringEquals", "SERVICE_CONTROL_POLICY"));
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", attach);
        CfnStackWaits.deleteStack(root, stack);

        grantStatements(ofType("Allow", "organizations:*", "StringEquals", "SERVICE_CONTROL_POLICY"));
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, policy("s3:*", second), "UPDATE_COMPLETE");
        assertEquals(List.of(second), targets());
        grantStatements(statement("Allow", "organizations:*", "*"),
                ofType("Deny", "organizations:UpdatePolicy", "StringEquals", "SERVICE_CONTROL_POLICY"));
        CfnStackWaits.updateStack(deployer, stack, policy("ec2:*", second), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "organizations:UpdatePolicy");
    }

    private static String ofType(String effect, String action, String operator, String type) {
        return "{\"Effect\": \"" + effect + "\", \"Action\": \"" + action + "\", \"Resource\": \"*\", \"Condition\": "
                + EnforcementFixtures.condition(operator, "organizations:PolicyType", type) + "}";
    }

    @Test
    void aPolicyIsPutBackWhenALaterResourceFails() {
        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "CREATE_COMPLETE");
        String before = describePolicy();
        String changed = failing(policy("s3:*", second), "Policy").replace("\"Name\": \"cfn-access\"", """
                "Name": "renamed", "Description": "changed", "Tags": [{"Key": "k", "Value": "v"}]""");
        CfnStackWaits.updateStack(deployer, stack, changed, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", refusalOf("sns:CreateTopic"));
        assertEquals(before, describePolicy());
        assertEquals(List.of(first), targets());
        assertEquals(List.of(), tags(physicalId("Policy")));
    }

    /** The rollback takes the policy off what the update attached it to, so it asks for that. */
    @Test
    void aPolicyIsTakenOffAgainOnlyByWhoMayDetachItThere() {
        String detach = "organizations:DetachPolicy";
        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "organizations:*", "*"), statement("Deny", detach, arn(second)));
        CfnStackWaits.updateStack(deployer, stack, failing(policy("ec2:*", first, second), "Policy"),
                "UPDATE_ROLLBACK_FAILED");
        assertReason("UPDATE_FAILED", detach + " on resource: " + arn(second));
        assertEquals(Set.of(first, second), Set.copyOf(targets()));

        grant("organizations:*");
        deployer.continueUpdateRollback(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(root, stack, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(first), targets());
    }

    /** An update attaches and detaches only what the template changed, and asks for no more than that. */
    @Test
    void aPolicyStaysAsItWasAttachedAndDetachedOutsideTheTemplate() {
        String third = organizations.createOu(ACCOUNT, first, "Third");
        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "CREATE_COMPLETE");
        outsideTheTemplate("AttachPolicy", second);
        grantStatements(statement("Allow", "organizations:*", "*"),
                statement("Deny", "organizations:DetachPolicy", arn(second)));

        CfnStackWaits.updateStack(deployer, stack, policy("s3:*", first), "UPDATE_COMPLETE");
        assertEquals(Set.of(first, second), Set.copyOf(targets()));

        CfnStackWaits.updateStack(deployer, stack, failing(policy("ec2:*", third), "Policy"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", refusalOf("sns:CreateTopic"));
        assertEquals(Set.of(first, second), Set.copyOf(targets()));

        CfnStackWaits.updateStack(deployer, stack, policy("ec2:*", third), "UPDATE_COMPLETE");
        assertEquals(Set.of(second, third), Set.copyOf(targets()));

        outsideTheTemplate("DetachPolicy", third);
        CfnStackWaits.updateStack(deployer, stack, policy("s3:*", third), "UPDATE_COMPLETE");
        assertEquals(List.of(second), targets());
        outsideTheTemplate("DetachPolicy", second);
    }

    /** The delete takes the policy off the targets of the template, and asks for no more than that. */
    @Test
    void aPolicyIsNotDeletedWhileItIsAttachedOutsideTheTemplate() {
        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, policy("ec2:*", first), "CREATE_COMPLETE");
        outsideTheTemplate("AttachPolicy", second);
        grantStatements(statement("Allow", "organizations:*", "*"),
                statement("Deny", "organizations:DetachPolicy", arn(second)));

        deployer.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(root, stack, "DELETE_FAILED");

        assertReason("DELETE_FAILED", "The policy " + physicalId("Policy") + " is still attached to 1 target(s).");
        assertEquals(List.of(second), targets());

        outsideTheTemplate("DetachPolicy", second);
        CfnStackWaits.deleteStack(deployer, stack);
    }

    private void outsideTheTemplate(String action, String target) {
        organizations.request(ACCOUNT, action, "{\"PolicyId\":\"" + physicalId("Policy") + "\",\"TargetId\":\""
                + target + "\"}").post("/").then().statusCode(200);
    }

    @Test
    void aUnitGetsItsNameAndTagsBackWhenALaterResourceFails() {
        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, unit("before", "kept"), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, failing(unit("after", "added"), "Unit"), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", refusalOf("sns:CreateTopic"));
        String id = physicalId("Unit");
        assertEquals("before", organizations.request(ACCOUNT, "DescribeOrganizationalUnit",
                "{\"OrganizationalUnitId\":\"" + id + "\"}").post("/").then().statusCode(200).extract()
                .path("OrganizationalUnit.Name"));
        assertEquals(List.of("kept"), tags(id));
    }

    @Test
    void aResourcePolicyGetsItsContentAndTagsBackWhenALaterResourceFails() {
        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, delegation("Describe*", "kept"), "CREATE_COMPLETE");
        String before = describeResourcePolicy();
        CfnStackWaits.updateStack(deployer, stack, failing(delegation("List*", "added"), "Delegation"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", refusalOf("sns:CreateTopic"));
        assertEquals(before, describeResourcePolicy());
        assertEquals(List.of("kept"), tags(physicalId("Delegation")));
    }

    /** An update writes the settings that the template changed, and asks for no more than that. */
    @Test
    void theSettingsThatAnUpdateLeavesStayAsTheyWereChangedOutsideTheTemplate() {
        String outside = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"iam:*\","
                + "\"Resource\":\"*\"}]}";
        String update = "\",\"Content\":\"" + outside.replace("\"", "\\\"") + "\"}";
        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, tagged(policy("ec2:*", first)), "CREATE_COMPLETE");
        change("UpdatePolicy", "{\"PolicyId\":\"" + physicalId("Policy") + update);
        String before = describePolicy();
        grant("organizations:TagResource", "organizations:UntagResource");
        CfnStackWaits.updateStack(deployer, stack, tagged(policy("ec2:*", first)).replace("kept", "other"),
                "UPDATE_COMPLETE");
        assertEquals(before, describePolicy());
        assertEquals(List.of("other"), tags(physicalId("Policy")));
        CfnStackWaits.deleteStack(root, stack);

        grant("organizations:*");
        CfnStackWaits.createStack(deployer, stack, delegation("Describe*", "kept"), "CREATE_COMPLETE");
        change("PutResourcePolicy", "{\"Content\":\"" + outside.replace("\"Deny\"", "\"Deny\",\"Principal\":\"*\"")
                .replace("\"", "\\\"") + "\"}");
        before = describeResourcePolicy();
        grant("organizations:TagResource", "organizations:UntagResource");
        CfnStackWaits.updateStack(deployer, stack, delegation("Describe*", "other"), "UPDATE_COMPLETE");
        assertEquals(before, describeResourcePolicy());
        assertEquals(List.of("other"), tags(physicalId("Delegation")));
    }

    private void change(String operation, String request) {
        organizations.request(ACCOUNT, operation, request).post("/").then().statusCode(200);
    }

    /** An update that drops {@code Tags} takes those away and no others, and one that fails gives them back. */
    @Test
    void droppedTagsGoAndComeBackWhenALaterResourceFails() {
        grant("organizations:*");
        assertDroppedTags(unit("same", "kept"), "Unit");
        assertDroppedTags(tagged(policy("ec2:*", first)), "Policy");
        assertDroppedTags(delegation("Describe*", "kept"), "Delegation");
        assertDroppedTags(tagged(member(first)), "Member");
    }

    private void assertDroppedTags(String template, String logicalId) {
        ObjectNode parsed = (ObjectNode) JacksonConfig.jsonMapper().readTree(template);
        ((ObjectNode) parsed.at("/Resources/" + logicalId + "/Properties")).remove("Tags");
        String untagged = parsed.toString().replaceFirst("\"Resources\":", "\"Resources\": ");
        CfnStackWaits.createStack(deployer, stack, template, "CREATE_COMPLETE");
        String id = physicalId(logicalId);
        assertEquals(List.of("kept"), tags(id), logicalId);
        organizations.request(ACCOUNT, "TagResource", "{\"ResourceId\":\"" + id
                + "\",\"Tags\":[{\"Key\":\"outside\",\"Value\":\"v\"}]}").post("/").then().statusCode(200);

        CfnStackWaits.updateStack(deployer, stack, failing(untagged, logicalId), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", refusalOf("sns:CreateTopic"));
        assertEquals(Set.of("kept", "outside"), Set.copyOf(tags(id)), logicalId);

        CfnStackWaits.updateStack(deployer, stack, untagged, "UPDATE_COMPLETE");
        assertEquals(List.of("outside"), tags(id), logicalId);
        assertEquals(id, physicalId(logicalId));
        CfnStackWaits.deleteStack(root, stack);
    }

    private static String tagged(String template) {
        return template.replace("\"Properties\": {",
                "\"Properties\": {\"Tags\": [{\"Key\": \"kept\", \"Value\": \"v\"}],");
    }

    private static String delegation(String action, String tag) {
        return """
                {"Resources": {"Delegation": {"Type": "AWS::Organizations::ResourcePolicy", "Properties": {
                 "Tags": [{"Key": "%s", "Value": "v"}],
                 "Content": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                     "Principal": {"AWS": "*"}, "Action": "organizations:%s", "Resource": "*"}]}}}}}
                """.formatted(tag, action);
    }

    private String describeResourcePolicy() {
        return organizations.request(ACCOUNT, "DescribeResourcePolicy", "{}").post("/").then().statusCode(200)
                .extract().asString();
    }

    private String unit(String name, String tag) {
        return """
                {"Resources": {"Unit": {"Type": "AWS::Organizations::OrganizationalUnit", "Properties": {
                 "Name": "%s", "ParentId": "%s", "Tags": [{"Key": "%s", "Value": "v"}]}}}}
                """.formatted(name, first, tag);
    }

    /** The template with a topic besides that nobody here may create, once {@code after} is done. */
    private static String failing(String template, String after) {
        return template.replace("{\"Resources\": {", "{\"Resources\": {\"Later\": {\"Type\": \"AWS::SNS::Topic\","
                + " \"DependsOn\": \"" + after + "\"}, ");
    }

    private List<String> tags(String id) {
        return organizations.request(ACCOUNT, "ListTagsForResource", "{\"ResourceId\":\"" + id + "\"}").post("/")
                .then().statusCode(200).extract().jsonPath()
                .getList("Tags.findAll { !it.Key.startsWith('aws:') }.Key", String.class);
    }

    private String describePolicy() {
        return organizations.request(ACCOUNT, "DescribePolicy", "{\"PolicyId\":\"" + physicalId("Policy") + "\"}")
                .post("/").then().statusCode(200).extract().asString();
    }

    /** A move names the unit an account leaves and the one it goes to. */
    @Test
    void anAccountIsMovedOnlyByWhoMayTakeItFromOneUnitToTheOther() {
        String move = "organizations:MoveAccount";
        String create = statement("Allow", "organizations:CreateAccount", "*") + ","
                + statement("Allow", "organizations:CloseAccount", "*");
        grantStatements(create, statement("Allow", move, "*"), statement("Deny", move, arn(first)));
        CfnStackWaits.createStack(deployer, stack, member(first), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", move + " on resource: " + arn(first));
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, member(second), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(deployer, stack, member(first), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", move + " on resource: " + arn(first));
        grantStatements(statement("Allow", move, "arn:aws:organizations::" + ACCOUNT + ":account/*"),
                statement("Allow", move, arn(first)), statement("Allow", move, arn(second)));
        CfnStackWaits.updateStack(deployer, stack, member(first), "UPDATE_COMPLETE");
    }

    private String member(String unit) {
        return """
                {"Resources": {"Member": {"Type": "AWS::Organizations::Account", "DeletionPolicy": "Delete",
                 "Properties": {"AccountName": "Member", "Email": "%s@example.com", "ParentIds": ["%s"]}}}}
                """.formatted(stack, unit);
    }

    private String arn(String unit) {
        return organizations.request(ACCOUNT, "DescribeOrganizationalUnit",
                "{\"OrganizationalUnitId\":\"" + unit + "\"}").post("/").then().statusCode(200).extract()
                .path("OrganizationalUnit.Arn");
    }

    private static String policy(String denied, String... targets) {
        return """
                {"Resources": {"Policy": {"Type": "AWS::Organizations::Policy", "Properties": {
                 "Name": "cfn-access", "Type": "SERVICE_CONTROL_POLICY", "TargetIds": [%s],
                 "Content": {"Version": "2012-10-17", "Statement": [
                     {"Effect": "Deny", "Action": "%s", "Resource": "*"}]}}}}}
                """.formatted(Arrays.stream(targets).map(target -> "\"" + target + "\"")
                .collect(Collectors.joining(",")), denied);
    }

    private List<String> targets() {
        return organizations.request(ACCOUNT, "ListTargetsForPolicy",
                "{\"PolicyId\":\"" + physicalId("Policy") + "\"}").post("/").then().statusCode(200).extract().jsonPath().getList("Targets.TargetId", String.class);
    }

    private String physicalId(String logicalId) {
        return root.describeStackResource(request -> request.stackName(stack).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    private void grant(String... actions) {
        grantStatements(Stream.of(actions).map(action -> statement("Allow", action, "*")).toArray(String[]::new));
    }

    private void grantStatements(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "p", policyOf(
                Stream.concat(Stream.of(statement("Allow", "cloudformation:*", "*")), Stream.of(statements))
                        .collect(Collectors.joining(","))));
    }

    private void assertReason(String status, String action) {
        List<String> reasons = root.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> status.equals(event.resourceStatusAsString()))
                .map(event -> String.valueOf(event.resourceStatusReason())).toList();
        assertTrue(reasons.stream().anyMatch(reason -> reason.contains(action)), reasons::toString);
    }
}
