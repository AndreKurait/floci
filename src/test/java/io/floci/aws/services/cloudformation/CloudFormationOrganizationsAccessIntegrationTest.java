package io.floci.aws.services.cloudformation;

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

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
        CfnStackWaits.deleteStack(root, stack);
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
        String member = """
                {"Resources": {"Member": {"Type": "AWS::Organizations::Account", "DeletionPolicy": "Delete",
                 "Properties": {"AccountName": "Member", "Email": "%s@example.com", "ParentIds": ["%s"]}}}}
                """.formatted(stack, first);

        grant("organizations:CreateAccount", "organizations:CloseAccount");
        CfnStackWaits.createStack(deployer, stack, member, "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "organizations:MoveAccount");
        CfnStackWaits.deleteStack(root, stack);

        grant("organizations:CreateAccount", "organizations:MoveAccount");
        CfnStackWaits.createStack(deployer, stack, member, "CREATE_COMPLETE");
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
        String id = root.describeStackResource(request -> request.stackName(stack).logicalResourceId("Policy"))
                .stackResourceDetail().physicalResourceId();
        return organizations.request(ACCOUNT, "ListTargetsForPolicy", "{\"PolicyId\":\"" + id + "\"}").post("/")
                .then().statusCode(200).extract().jsonPath().getList("Targets.TargetId", String.class);
    }

    private void grant(String... actions) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "p", policyOf(
                Stream.concat(Stream.of("cloudformation:*"), Stream.of(actions))
                        .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","))));
    }

    private void assertReason(String status, String action) {
        List<String> reasons = root.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> status.equals(event.resourceStatusAsString()))
                .map(event -> String.valueOf(event.resourceStatusReason())).toList();
        assertTrue(reasons.stream().anyMatch(reason -> reason.contains(action)), reasons::toString);
    }
}
