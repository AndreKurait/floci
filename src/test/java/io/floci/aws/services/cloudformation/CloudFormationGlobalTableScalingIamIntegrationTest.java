package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack scales a global table's capacity only as whoever runs it may do so with Application Auto Scaling. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationGlobalTableScalingIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGISTER = "application-autoscaling:RegisterScalableTarget";
    private static final String DEREGISTER = "application-autoscaling:DeregisterScalableTarget";
    private static final String PUT = "application-autoscaling:PutScalingPolicy";
    private static final String DELETE_POLICY = "application-autoscaling:DeleteScalingPolicy";

    private final String table = "scaled-" + suffix;
    private DynamoDbClient dynamoDb;
    private ApplicationAutoScalingClient scaling;

    @BeforeEach
    void open() {
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), account, Region.US_EAST_1, baseUri);
        scaling = AwsTestClients.create(ApplicationAutoScalingClient.builder(), account, Region.US_EAST_1, baseUri);
    }

    @AfterEach
    void close() {
        dynamoDb.close();
        scaling.close();
    }

    @Test
    void aGlobalTableScalesOnlyAsTheCallerMay() {
        String create = home("dynamodb:CreateTable");
        String newTarget = "arn:aws:application-autoscaling:us-east-1:" + account + ":scalable-target/*";
        assertCreateRefused(caller(STACKS_ONLY, create), scaled(10, 70, ""), REGISTER, newTarget);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, create, target(REGISTER)), scaled(10, 70, ""), PUT, newTarget);
        deleteStack(root);
        assertEquals(List.of(), dynamoDb.listTables().tableNames());
        deploy("CreateStack", caller(STACKS_ONLY, create, only(REGISTER, "ForAnyValue:StringEquals", "aws:CalledVia",
                "cloudformation.amazonaws.com"), only(PUT, "StringEquals",
                "application-autoscaling:scalable-dimension", "dynamodb:table:WriteCapacityUnits")),
                scaled(10, 70, ""), "CREATE_COMPLETE");
        assertEquals(List.of("2-10 at 70.0"), targets());

        String update = home("dynamodb:UpdateTable");
        String tags = ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]";
        deploy("UpdateStack", caller(STACKS_ONLY, update, home("dynamodb:TagResource")), scaled(10, 70, tags),
                "UPDATE_COMPLETE");
        assertUpdateRefused(scaled(12, 70, tags), REGISTER, update, target(PUT));
        assertEquals(List.of("2-10 at 70.0"), targets());
        deploy("UpdateStack", caller(STACKS_ONLY, update, target(REGISTER)), scaled(12, 70, tags), "UPDATE_COMPLETE");
        assertUpdateRefused(scaled(12, 50, tags), PUT, update, target(REGISTER));
        assertEquals(List.of("2-12 at 70.0"), targets());
        deploy("UpdateStack", caller(STACKS_ONLY, update, target(PUT)), scaled(12, 50, tags), "UPDATE_COMPLETE");
        assertEquals(List.of("2-12 at 50.0"), targets());

        assertUpdateRefused(onDemand(tags), DELETE_POLICY, update, target(DEREGISTER));
        assertUpdateRefused(onDemand(tags), DEREGISTER, update, target(DELETE_POLICY));
        assertEquals(List.of("2-12 at 50.0"), targets());
        deploy("UpdateStack", caller(STACKS_ONLY, update, target(DELETE_POLICY), target(DEREGISTER)), onDemand(tags),
                "UPDATE_COMPLETE");
        assertEquals(List.of(), targets());
        deleteStack(caller(STACKS_ONLY, home("dynamodb:DeleteTable")));
    }

    @Test
    void aGlobalTableIsDeletedOnlyByWhoMayEndItsScaling() {
        deploy("CreateStack", root, scaled(10, 70, ""), "CREATE_COMPLETE");
        String delete = home("dynamodb:DeleteTable");

        assertDeleteRefused(DELETE_POLICY, delete, target(DEREGISTER));
        assertDeleteRefused(DEREGISTER, delete, target(DELETE_POLICY));

        deleteStack(caller(STACKS_ONLY, delete, target(DELETE_POLICY), target(DEREGISTER)));
        assertEquals(List.of(), targets());
        assertEquals(List.of(), dynamoDb.listTables().tableNames());
    }

    /** The caller may end the scaling and not set it, which putting it back takes. */
    @Test
    void aRollbackPutsTheScalingBackOnlyAsTheCallerMay() {
        deploy("CreateStack", root, scaled(10, 70, ""), "CREATE_COMPLETE");
        String failing = onDemand("").replaceFirst("\\{\"Resources\":\\{",
                "{\"Resources\":{\"Refused\":{\"Type\":\"AWS::SSM::Parameter\",\"DependsOn\":\"Resource\","
                        + "\"Properties\":{\"Type\":\"String\",\"Value\":\"v\"}},");
        String end = String.join(",", home("dynamodb:UpdateTable"), target(DELETE_POLICY), target(DEREGISTER));

        deploy("UpdateStack", caller(STACKS_ONLY, end, target(REGISTER)), failing, "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + PUT));
        assertEquals(List.of(), targets());

        cfn("ContinueUpdateRollback", caller(STACKS_ONLY, end, target(REGISTER), target(PUT))).when().post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(List.of("2-10 at 70.0"), targets());
        deleteStack(root);
    }

    private void assertUpdateRefused(String template, String action, String... statements) {
        deploy("UpdateStack", caller(STACKS_ONLY, String.join(",", statements)), template,
                "UPDATE_ROLLBACK_COMPLETE");
        assertRefused(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), action);
    }

    private void assertDeleteRefused(String action, String... statements) {
        cfn("DeleteStack", caller(STACKS_ONLY, String.join(",", statements))).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertRefused(stackEvents(), action);
        assertEquals(List.of("2-10 at 70.0"), targets());
        assertEquals(List.of(table), dynamoDb.listTables().tableNames());
    }

    private void assertRefused(String reasons, String action) {
        assertThat(reasons, containsString("is not authorized to perform: " + action + " on resource: arn:aws:"
                + "application-autoscaling:us-east-1:" + account + ":scalable-target/"));
    }

    /** The table with a write capacity that scales from 2 to {@code max}, and {@code settings} for its one replica. */
    private String scaled(int max, int target, String settings) {
        return globalTable("\"PROVISIONED\",\"WriteProvisionedThroughputSettings\":{"
                + "\"WriteCapacityAutoScalingSettings\":{\"MinCapacity\":2,\"MaxCapacity\":" + max
                + ",\"TargetTrackingScalingPolicyConfiguration\":{\"TargetValue\":" + target + "}}}",
                ",\"ReadProvisionedThroughputSettings\":{\"ReadCapacityUnits\":5}" + settings);
    }

    private String onDemand(String settings) {
        return globalTable("\"PAY_PER_REQUEST\"", settings);
    }

    private String globalTable(String billing, String settings) {
        return resource("AWS::DynamoDB::GlobalTable", "\"TableName\":\"" + table + "\",\"BillingMode\":" + billing
                + ",\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}],"
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],"
                + "\"Replicas\":[{\"Region\":\"us-east-1\"" + settings + "}]");
    }

    private String home(String action) {
        return statement("Allow", action, "arn:aws:dynamodb:us-east-1:" + account + ":table/" + table);
    }

    private String target(String action) {
        return statement("Allow", action,
                "arn:aws:application-autoscaling:us-east-1:" + account + ":scalable-target/*");
    }

    /** What {@link #target} allows, for a request whose condition {@code key} is {@code value} alone. */
    private String only(String action, String operator, String key, String value) {
        return target(action).replaceFirst("}$", ",\"Condition\":{\"" + operator + "\":{\"" + key + "\":\"" + value
                + "\"}}}");
    }

    /** The limits of each scalable target of the table, with the target value of its policy. */
    private List<String> targets() {
        return scaling.describeScalableTargets(request -> request.serviceNamespace("dynamodb")
                        .resourceIds("table/" + table)).scalableTargets().stream()
                .map(target -> target.minCapacity() + "-" + target.maxCapacity() + " at "
                        + scaling.describeScalingPolicies(request -> request.serviceNamespace("dynamodb")
                                .resourceId(target.resourceId())).scalingPolicies().getFirst()
                        .targetTrackingScalingPolicyConfiguration().targetValue())
                .toList();
    }
}
