package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ReplicationGroupUpdate;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from the fork's own replica auto scaling implementation: the permissions of the two actions are independent and
 * scoped to the exact table, whichever way the table is named, and an update also needs Application Auto Scaling's. The tables are provisioned global tables and every update gives
 * both bounds and a scaling policy, which AWS needs.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReplicaAutoScalingIamIntegrationTest {

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final String targets = "arn:aws:application-autoscaling:*:" + account.id() + ":scalable-target/*";
    private final DynamoDbClient root = account.client(DynamoDbClient.builder());
    private final ApplicationAutoScalingClient home = account.client(ApplicationAutoScalingClient.builder());
    private final ApplicationAutoScalingClient replica =
            account.client(ApplicationAutoScalingClient.builder(), Region.US_EAST_2);
    private AccessKey key;
    private DynamoDbClient user;

    @BeforeEach
    void makeUser() {
        key = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        user = account.client(DynamoDbClient.builder(), key);
    }

    @Test
    void updateAndDescribePermissionsAreIndependentAndScopedToTheExactTable() {
        String allowed = "replica-autoscale-iam";
        String denied = allowed + "-denied";
        String allowedArn = createGlobal(allowed);
        String deniedArn = createGlobal(denied);
        policy(allow("dynamodb:UpdateTableReplicaAutoScaling", allowedArn), allow("application-autoscaling:*", "*"));
        assertEquals(4L, user.updateTableReplicaAutoScaling(b -> b.tableName(allowedArn)
                .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(4L).maximumUnits(40L)
                        .scalingPolicyUpdate(p -> p.targetTrackingScalingPolicyConfiguration(
                                t -> t.targetValue(50.0)))))
                .tableAutoScalingDescription().replicas().getFirst()
                .replicaProvisionedWriteCapacityAutoScalingSettings().minimumUnits());
        denied(() -> user.updateTableReplicaAutoScaling(b -> b.tableName(deniedArn)
                .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(99L).maximumUnits(990L)
                        .scalingPolicyUpdate(p -> p.targetTrackingScalingPolicyConfiguration(
                                t -> t.targetValue(50.0))))));
        denied(() -> user.describeTableReplicaAutoScaling(b -> b.tableName(allowed)));
        denied(() -> user.describeTable(b -> b.tableName(allowed)));
        policy(allow("dynamodb:DescribeTableReplicaAutoScaling", allowedArn));
        assertEquals(4L, user.describeTableReplicaAutoScaling(b -> b.tableName(allowedArn))
                .tableAutoScalingDescription().replicas().getFirst()
                .replicaProvisionedWriteCapacityAutoScalingSettings().minimumUnits());
        denied(() -> user.describeTableReplicaAutoScaling(b -> b.tableName(deniedArn)));
        denied(() -> user.updateTableReplicaAutoScaling(b -> b.tableName(allowed)
                .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(99L).maximumUnits(990L)
                        .scalingPolicyUpdate(p -> p.targetTrackingScalingPolicyConfiguration(
                                t -> t.targetValue(50.0))))));
        assertTrue(root.describeTableReplicaAutoScaling(b -> b.tableName(denied))
                .tableAutoScalingDescription().replicas().getFirst()
                .replicaProvisionedWriteCapacityAutoScalingSettings()
                .autoScalingDisabled(), "never configured is reported as turned off");
    }

    /**
     * An update needs what DynamoDB asks of Application Auto Scaling for it, in the Region of each replica and before
     * anything is written: the reads, the registration and the policy of each target it sets, and the removal of what
     * it takes the place of or turns off.
     */
    @Test
    void anUpdateNeedsWhatItAsksOfApplicationAutoScaling() {
        String table = "replica-autoscale-needs";
        String tableArn = createGlobal(table);
        String own = allow("dynamodb:UpdateTableReplicaAutoScaling", tableArn);
        String reads = allow("application-autoscaling:Describe*", "*");
        String register = allow("application-autoscaling:RegisterScalableTarget", targets);
        String put = allow("application-autoscaling:PutScalingPolicy", targets);

        policy(own);
        refused("DescribeScalableTargets", "*", () -> setWrite(table, "first"));
        policy(own, allowIf("application-autoscaling:Describe*", "*", "StringEquals", "aws:RequestedRegion",
                "us-east-1"), register, put);
        refused("DescribeScalableTargets", "*", () -> setWrite(table, "first"));
        // None of the actions is on the table, which the developer guide names.
        policy(own, reads, allow("application-autoscaling:*", tableArn));
        refused("RegisterScalableTarget", newTarget("us-east-1"), () -> setWrite(table, "first"));
        policy(own, reads, allow("application-autoscaling:*", newTarget("us-east-1")));
        refused("RegisterScalableTarget", newTarget("us-east-2"), () -> setWrite(table, "first"));
        policy(own, reads, register);
        refused("PutScalingPolicy", newTarget("us-east-1"), () -> setWrite(table, "first"));
        assertEquals(List.of(), targetArns(home, table), "a refused update writes nothing");

        policy(own, reads, allowIf("application-autoscaling:RegisterScalableTarget", targets,
                        "ForAnyValue:StringEquals", "aws:CalledVia", "dynamodb.amazonaws.com"),
                allowIf("application-autoscaling:PutScalingPolicy", targets, "StringEquals",
                        "application-autoscaling:scalable-dimension", "dynamodb:table:WriteCapacityUnits"));
        setWrite(table, "first");
        String homeTarget = targetArns(home, table).getFirst();
        String replicaTarget = targetArns(replica, table).getFirst();
        // Setting the same policy again removes none; another in its place needs the former's removal.
        setWrite(table, "first");
        refused("DeleteScalingPolicy", homeTarget, () -> setWrite(table, "second"));
        assertEquals(List.of("first"), policyNames(home, table));
        String delete = allow("application-autoscaling:DeleteScalingPolicy", targets);
        policy(own, reads, register, put, delete);
        setWrite(table, "second");
        assertEquals(List.of("second"), policyNames(home, table));
        assertEquals(List.of("second"), policyNames(replica, table));

        refused("DeregisterScalableTarget", homeTarget, () -> turnOffWrite(table));
        policy(own, reads, delete, allow("application-autoscaling:DeregisterScalableTarget", homeTarget));
        refused("DeregisterScalableTarget", replicaTarget, () -> turnOffWrite(table));
        assertEquals(List.of(homeTarget), targetArns(home, table), "a refused update writes nothing");
        policy(own, reads, allow("application-autoscaling:DeregisterScalableTarget", targets));
        refused("DeleteScalingPolicy", homeTarget, () -> turnOffWrite(table));
        policy(own, reads, delete, allow("application-autoscaling:DeregisterScalableTarget", targets));
        turnOffWrite(table);
        assertEquals(List.of(), targetArns(home, table));
        assertEquals(List.of(), targetArns(replica, table));
        // With nothing to turn off, the reads are all it asks.
        policy(own, reads);
        turnOffWrite(table);
    }

    /** AmazonDynamoDBFullAccess_v2 allows Application Auto Scaling's actions on DynamoDB's targets, enough for an update. */
    @Test
    void theFullAccessPolicyAllowsAnUpdate() {
        String table = "replica-autoscale-full";
        createGlobal(table);
        account.client(IamClient.builder()).attachUserPolicy(b -> b.userName(key.userName())
                .policyArn("arn:aws:iam::aws:policy/AmazonDynamoDBFullAccess_v2"));
        setWrite(table, "first");
        setWrite(table, "second");
        assertEquals(List.of("second"), policyNames(replica, table));
        turnOffWrite(table);
        assertEquals(List.of(), targetArns(replica, table));
    }

    /**
     * An UpdateGlobalTableSettings needs no permission of Application Auto Scaling's to set a scaling policy where
     * there is none, and the ones removing it where there is, in the Region of each replica.
     */
    @Test
    void aSettingsUpdateNeedsTheRemovalOfAPolicyThatIsThere() {
        String table = "replica-autoscale-settings";
        createGlobal(table);
        String own = allow("dynamodb:UpdateGlobalTableSettings", "*");
        policy(own);
        setWriteOfSettings(table, "first");
        assertEquals(List.of("first"), policyNames(replica, table));

        String homeTarget = targetArns(home, table).getFirst();
        refused("DeleteScalingPolicy", homeTarget, () -> setWriteOfSettings(table, "second"));
        String delete = allow("application-autoscaling:DeleteScalingPolicy", targets);
        policy(own, delete);
        refused("DeregisterScalableTarget", homeTarget, () -> setWriteOfSettings(table, "second"));
        policy(own, delete, allow("application-autoscaling:DeregisterScalableTarget", homeTarget));
        refused("DeregisterScalableTarget", targetArns(replica, table).getFirst(),
                () -> setWriteOfSettings(table, "second"));
        assertEquals(List.of("first"), policyNames(home, table), "a refused update writes nothing");
        policy(own, delete, allow("application-autoscaling:DeregisterScalableTarget", targets));
        setWriteOfSettings(table, "second");
        assertEquals(List.of("second"), policyNames(home, table));
        assertEquals(List.of("second"), policyNames(replica, table));

        policy(own);
        refused("DeleteScalingPolicy", homeTarget, () -> turnOffWriteOfSettings(table));
        policy(own, delete, allow("application-autoscaling:DeregisterScalableTarget", targets));
        turnOffWriteOfSettings(table);
        assertEquals(List.of(), targetArns(home, table));
        assertEquals(List.of(), targetArns(replica, table));
    }

    private void setWriteOfSettings(String table, String policy) {
        user.updateGlobalTableSettings(b -> b.globalTableName(table)
                .globalTableProvisionedWriteCapacityAutoScalingSettingsUpdate(s -> s.minimumUnits(4L).maximumUnits(40L)
                        .scalingPolicyUpdate(p -> p.policyName(policy)
                                .targetTrackingScalingPolicyConfiguration(t -> t.targetValue(50.0)))));
    }

    private void turnOffWriteOfSettings(String table) {
        user.updateGlobalTableSettings(b -> b.globalTableName(table)
                .globalTableProvisionedWriteCapacityAutoScalingSettingsUpdate(s -> s.autoScalingDisabled(true)));
    }

    /** Leaves the user {@code statements} alone. */
    private void policy(String... statements) {
        account.setPolicy(key, EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    private static String allow(String action, String resource) {
        return EnforcementFixtures.statement("Allow", action, resource);
    }

    private static String allowIf(String action, String resource, String operator, String key, String value) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"%s","Condition":{"%s":{"%s":"%s"}}}
                """.formatted(action, resource, operator, key, value);
    }

    /** What a target Application Auto Scaling has not given an id yet is checked on. */
    private String newTarget(String region) {
        return "arn:aws:application-autoscaling:" + region + ":" + account.id() + ":scalable-target/*";
    }

    private void setWrite(String table, String policy) {
        user.updateTableReplicaAutoScaling(b -> b.tableName(table).provisionedWriteCapacityAutoScalingUpdate(s -> s
                .minimumUnits(4L).maximumUnits(40L).scalingPolicyUpdate(p -> p.policyName(policy)
                        .targetTrackingScalingPolicyConfiguration(t -> t.targetValue(50.0)))));
    }

    private void turnOffWrite(String table) {
        user.updateTableReplicaAutoScaling(b -> b.tableName(table)
                .provisionedWriteCapacityAutoScalingUpdate(s -> s.autoScalingDisabled(true)));
    }

    private static void refused(String operation, String resource, Executable update) {
        DynamoDbException refusal = assertThrows(DynamoDbException.class, update);
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode());
        String message = refusal.awsErrorDetails().errorMessage();
        assertTrue(message.contains("is not authorized to perform: application-autoscaling:" + operation
                + " on resource: \"" + resource + "\" because"), message);
    }

    private static List<String> targetArns(ApplicationAutoScalingClient client, String table) {
        return client.describeScalableTargets(b -> b.serviceNamespace("dynamodb").resourceIds("table/" + table))
                .scalableTargets().stream().map(ScalableTarget::scalableTargetARN).toList();
    }

    private static List<String> policyNames(ApplicationAutoScalingClient client, String table) {
        return client.describeScalingPolicies(b -> b.serviceNamespace("dynamodb").resourceId("table/" + table))
                .scalingPolicies().stream().map(ScalingPolicy::policyName).toList();
    }

    private static void denied(Executable action) {
        assertAwsError("AccessDeniedException", 400, action);
    }

    private String createGlobal(String name) {
        String tableArn = create(name);
        root.updateTable(b -> b.tableName(name).replicaUpdates(
                ReplicationGroupUpdate.builder().create(c -> c.regionName("us-east-2")).build()));
        return tableArn;
    }

    private String create(String name) {
        return root.createTable(b -> b.tableName(name).billingMode(BillingMode.PROVISIONED)
                .provisionedThroughput(t -> t.readCapacityUnits(5L).writeCapacityUnits(5L))
                .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                .attributeDefinitions(AttributeDefinition.builder().attributeName("pk")
                .attributeType(ScalarAttributeType.S).build()))
                .tableDescription().tableArn();
    }
}
