package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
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
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a request that names a stack set by its ID is checked as one that names it. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationStackSetByIdIamIntegrationTest {

    private static final String ACCOUNT = "444444444410";
    private static final String TEMPLATE = """
            {"Resources":{"Handle":{"Type":"AWS::CloudFormation::WaitConditionHandle"}}}""";
    private static final String DEFAULT_ROLE = "arn:aws:iam::" + ACCOUNT
            + ":role/AWSCloudFormationStackSetAdministrationRole";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("by-id-");
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private String user;
    private String id;

    @BeforeEach
    void createStackSet() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        id = root.createStackSet(request -> request.stackSetName(name).templateBody(TEMPLATE)).stackSetId();
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void deleteStackSet() {
        root.deleteStackSet(request -> request.stackSetName(id));
        root.close();
        caller.close();
    }

    @Test
    void theStackSetsArnDecides() {
        allow(statement("Allow", "cloudformation:*", arn(id)));
        for (String given : new String[] {name, id}) {
            assertEquals(id, caller.describeStackSet(request -> request.stackSetName(given)).stackSet().stackSetId());
        }

        allow(statement("Allow", "cloudformation:*", "*") + ","
                + statement("Deny", "cloudformation:DescribeStackSet", arn(id)));
        for (String given : new String[] {name, id}) {
            assertRefused("cloudformation:DescribeStackSet on resource: " + arn(id),
                    () -> caller.describeStackSet(request -> request.stackSetName(given)));
        }
    }

    @Test
    void anUpdateThatNamesNoAdministrationRolePassesTheDefaultOne() {
        allow(statement("Allow", "cloudformation:*", "*"));
        for (String given : new String[] {name, id}) {
            assertRefused("iam:PassRole on resource: " + DEFAULT_ROLE, () -> caller.updateStackSet(
                    request -> request.stackSetName(given).usePreviousTemplate(true)));
        }

        allow(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "iam:PassRole", DEFAULT_ROLE));
        caller.updateStackSet(request -> request.stackSetName(id).usePreviousTemplate(true).description("by ID"));
        assertEquals("by ID", root.describeStackSet(request -> request.stackSetName(name)).stackSet().description());
    }

    private static String arn(String id) {
        return "arn:aws:cloudformation:us-east-1:" + ACCOUNT + ":stackset/" + id;
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stack-sets",
                policyOf(statements));
    }

    private static void assertRefused(String what, Runnable call) {
        CloudFormationException refusal = assertThrows(CloudFormationException.class, call::run);
        assertEquals(403, refusal.statusCode());
        assertTrue(refusal.getMessage().contains("is not authorized to perform: " + what), refusal.getMessage());
    }
}
