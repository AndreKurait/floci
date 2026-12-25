package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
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

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Ported from the fork's own replica auto scaling implementation: the permissions of the two actions are independent and
 * scoped to the exact table, whichever way the table is named, and an update also needs Application Auto Scaling's. The tables are provisioned global tables and every update gives
 * both bounds and a scaling policy, which AWS needs.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReplicaAutoScalingIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String TARGETS = "arn:aws:application-autoscaling:*:" + ACCOUNT + ":scalable-target/*";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void updateAndDescribePermissionsAreIndependentAndScopedToTheExactTable() {
        String account = ACCOUNT;
        String allowed = "replica-autoscale-iam-" + UUID.randomUUID();
        String denied = allowed + "-denied";
        try (DynamoDbClient root = AwsTestClients.create(DynamoDbClient.builder(), account, Region.US_EAST_1)) {
            String allowedArn = createGlobal(root, allowed);
            String deniedArn = createGlobal(root, denied);
            try {
                String name = "replica-updater-" + UUID.randomUUID();
                EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                        cleanup, RestAssured.port, auth(account, "iam"), name);
                EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), name, "update-one", """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Action":"dynamodb:UpdateTableReplicaAutoScaling","Resource":"%s"},{"Effect":"Allow",
                        "Action":"application-autoscaling:*","Resource":"*"}]}
                        """.formatted(allowedArn));
                try (DynamoDbClient user = AwsTestClients.create(DynamoDbClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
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
                    EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), name, "update-one", """
                            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                            "Action":"dynamodb:DescribeTableReplicaAutoScaling","Resource":"%s"}]}
                            """.formatted(allowedArn));
                    assertEquals(4L, user.describeTableReplicaAutoScaling(b -> b.tableName(allowedArn))
                            .tableAutoScalingDescription().replicas().getFirst()
                            .replicaProvisionedWriteCapacityAutoScalingSettings().minimumUnits());
                    denied(() -> user.describeTableReplicaAutoScaling(b -> b.tableName(deniedArn)));
                    denied(() -> user.updateTableReplicaAutoScaling(b -> b.tableName(allowed)
                            .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(99L).maximumUnits(990L)
                                    .scalingPolicyUpdate(p -> p.targetTrackingScalingPolicyConfiguration(
                                            t -> t.targetValue(50.0))))));
                }
                assertTrue(root.describeTableReplicaAutoScaling(b -> b.tableName(denied))
                        .tableAutoScalingDescription().replicas().getFirst().replicaProvisionedWriteCapacityAutoScalingSettings()
                        .autoScalingDisabled(), "never configured is reported as turned off");
            } finally {
                root.deleteTable(b -> b.tableName(allowed));
                root.deleteTable(b -> b.tableName(denied));
            }
        }
    }

    /**
     * An update needs what DynamoDB asks of Application Auto Scaling for it, in the Region of each replica and before
     * anything is written: the reads, the registration and the policy of each target it sets, and the removal of what
     * it takes the place of or turns off.
     */
    @Test
    void anUpdateNeedsWhatItAsksOfApplicationAutoScaling() {
        String table = "replica-autoscale-needs-" + UUID.randomUUID();
        String name = "replica-needs-" + UUID.randomUUID();
        try (DynamoDbClient root = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
                ApplicationAutoScalingClient home = scaling(Region.US_EAST_1);
                ApplicationAutoScalingClient replica = scaling(Region.US_EAST_2);
                DynamoDbClient user = user(name)) {
            String tableArn = createGlobal(root, table);
            cleanup.register(() -> deleteTable(table));
            String own = allow("dynamodb:UpdateTableReplicaAutoScaling", tableArn);
            String reads = allow("application-autoscaling:Describe*", "*");
            String register = allow("application-autoscaling:RegisterScalableTarget", TARGETS);
            String put = allow("application-autoscaling:PutScalingPolicy", TARGETS);

            policy(name, own);
            refused("DescribeScalableTargets", "*", () -> setWrite(user, table, "first"));
            policy(name, own, allowIf("application-autoscaling:Describe*", "*", "StringEquals", "aws:RequestedRegion",
                    "us-east-1"), register, put);
            refused("DescribeScalableTargets", "*", () -> setWrite(user, table, "first"));
            // None of the actions is on the table, which the developer guide names.
            policy(name, own, reads, allow("application-autoscaling:*", tableArn));
            refused("RegisterScalableTarget", newTarget("us-east-1"), () -> setWrite(user, table, "first"));
            policy(name, own, reads, allow("application-autoscaling:*", newTarget("us-east-1")));
            refused("RegisterScalableTarget", newTarget("us-east-2"), () -> setWrite(user, table, "first"));
            policy(name, own, reads, register);
            refused("PutScalingPolicy", newTarget("us-east-1"), () -> setWrite(user, table, "first"));
            assertEquals(List.of(), targetArns(home, table), "a refused update writes nothing");

            policy(name, own, reads, allowIf("application-autoscaling:RegisterScalableTarget", TARGETS,
                            "ForAnyValue:StringEquals", "aws:CalledVia", "dynamodb.amazonaws.com"),
                    allowIf("application-autoscaling:PutScalingPolicy", TARGETS, "StringEquals",
                            "application-autoscaling:scalable-dimension", "dynamodb:table:WriteCapacityUnits"));
            setWrite(user, table, "first");
            String homeTarget = targetArns(home, table).getFirst();
            String replicaTarget = targetArns(replica, table).getFirst();
            // Setting the same policy again removes none; another in its place needs the former's removal.
            setWrite(user, table, "first");
            refused("DeleteScalingPolicy", homeTarget, () -> setWrite(user, table, "second"));
            assertEquals(List.of("first"), policyNames(home, table));
            String delete = allow("application-autoscaling:DeleteScalingPolicy", TARGETS);
            policy(name, own, reads, register, put, delete);
            setWrite(user, table, "second");
            assertEquals(List.of("second"), policyNames(home, table));
            assertEquals(List.of("second"), policyNames(replica, table));

            refused("DeregisterScalableTarget", homeTarget, () -> turnOffWrite(user, table));
            policy(name, own, reads, delete, allow("application-autoscaling:DeregisterScalableTarget", homeTarget));
            refused("DeregisterScalableTarget", replicaTarget, () -> turnOffWrite(user, table));
            assertEquals(List.of(homeTarget), targetArns(home, table), "a refused update writes nothing");
            policy(name, own, reads, allow("application-autoscaling:DeregisterScalableTarget", TARGETS));
            refused("DeleteScalingPolicy", homeTarget, () -> turnOffWrite(user, table));
            policy(name, own, reads, delete, allow("application-autoscaling:DeregisterScalableTarget", TARGETS));
            turnOffWrite(user, table);
            assertEquals(List.of(), targetArns(home, table));
            assertEquals(List.of(), targetArns(replica, table));
            // With nothing to turn off, the reads are all it asks.
            policy(name, own, reads);
            turnOffWrite(user, table);
        }
    }

    /** AmazonDynamoDBFullAccess_v2 allows Application Auto Scaling's actions on DynamoDB's targets, enough for an update. */
    @Test
    void theFullAccessPolicyAllowsAnUpdate() {
        String table = "replica-autoscale-full-" + UUID.randomUUID();
        String name = "replica-full-" + UUID.randomUUID();
        try (DynamoDbClient root = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
                ApplicationAutoScalingClient replica = scaling(Region.US_EAST_2);
                IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1);
                DynamoDbClient user = user(name)) {
            createGlobal(root, table);
            cleanup.register(() -> deleteTable(table));
            iam.attachUserPolicy(b -> b.userName(name)
                    .policyArn("arn:aws:iam::aws:policy/AmazonDynamoDBFullAccess_v2"));
            setWrite(user, table, "first");
            setWrite(user, table, "second");
            assertEquals(List.of("second"), policyNames(replica, table));
            turnOffWrite(user, table);
            assertEquals(List.of(), targetArns(replica, table));
        }
    }

    /**
     * An UpdateGlobalTableSettings needs no permission of Application Auto Scaling's to set a scaling policy where
     * there is none, and the ones removing it where there is, in the Region of each replica.
     */
    @Test
    void aSettingsUpdateNeedsTheRemovalOfAPolicyThatIsThere() {
        String table = "replica-autoscale-settings-" + UUID.randomUUID();
        String name = "replica-settings-" + UUID.randomUUID();
        try (DynamoDbClient root = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
                ApplicationAutoScalingClient home = scaling(Region.US_EAST_1);
                ApplicationAutoScalingClient replica = scaling(Region.US_EAST_2);
                DynamoDbClient user = user(name)) {
            createGlobal(root, table);
            cleanup.register(() -> deleteTable(table));
            String own = allow("dynamodb:UpdateGlobalTableSettings", "*");
            policy(name, own);
            setWriteOfSettings(user, table, "first");
            assertEquals(List.of("first"), policyNames(replica, table));

            String homeTarget = targetArns(home, table).getFirst();
            refused("DeleteScalingPolicy", homeTarget, () -> setWriteOfSettings(user, table, "second"));
            String delete = allow("application-autoscaling:DeleteScalingPolicy", TARGETS);
            policy(name, own, delete);
            refused("DeregisterScalableTarget", homeTarget, () -> setWriteOfSettings(user, table, "second"));
            policy(name, own, delete, allow("application-autoscaling:DeregisterScalableTarget", homeTarget));
            refused("DeregisterScalableTarget", targetArns(replica, table).getFirst(),
                    () -> setWriteOfSettings(user, table, "second"));
            assertEquals(List.of("first"), policyNames(home, table), "a refused update writes nothing");
            policy(name, own, delete, allow("application-autoscaling:DeregisterScalableTarget", TARGETS));
            setWriteOfSettings(user, table, "second");
            assertEquals(List.of("second"), policyNames(home, table));
            assertEquals(List.of("second"), policyNames(replica, table));

            policy(name, own);
            refused("DeleteScalingPolicy", homeTarget, () -> turnOffWriteOfSettings(user, table));
            policy(name, own, delete, allow("application-autoscaling:DeregisterScalableTarget", TARGETS));
            turnOffWriteOfSettings(user, table);
            assertEquals(List.of(), targetArns(home, table));
            assertEquals(List.of(), targetArns(replica, table));
        }
    }

    private static void setWriteOfSettings(DynamoDbClient client, String table, String policy) {
        client.updateGlobalTableSettings(b -> b.globalTableName(table)
                .globalTableProvisionedWriteCapacityAutoScalingSettingsUpdate(s -> s.minimumUnits(4L).maximumUnits(40L)
                        .scalingPolicyUpdate(p -> p.policyName(policy)
                                .targetTrackingScalingPolicyConfiguration(t -> t.targetValue(50.0)))));
    }

    private static void turnOffWriteOfSettings(DynamoDbClient client, String table) {
        client.updateGlobalTableSettings(b -> b.globalTableName(table)
                .globalTableProvisionedWriteCapacityAutoScalingSettingsUpdate(s -> s.autoScalingDisabled(true)));
    }

    private DynamoDbClient user(String name) {
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), name);
        return AwsTestClients.create(DynamoDbClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    private static void policy(String user, String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "update",
                EnforcementFixtures.policyOf(String.join(",", statements)));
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
    private static String newTarget(String region) {
        return "arn:aws:application-autoscaling:" + region + ":" + ACCOUNT + ":scalable-target/*";
    }

    private static void setWrite(DynamoDbClient client, String table, String policy) {
        client.updateTableReplicaAutoScaling(b -> b.tableName(table).provisionedWriteCapacityAutoScalingUpdate(s -> s
                .minimumUnits(4L).maximumUnits(40L).scalingPolicyUpdate(p -> p.policyName(policy)
                        .targetTrackingScalingPolicyConfiguration(t -> t.targetValue(50.0)))));
    }

    private static void turnOffWrite(DynamoDbClient client, String table) {
        client.updateTableReplicaAutoScaling(b -> b.tableName(table)
                .provisionedWriteCapacityAutoScalingUpdate(s -> s.autoScalingDisabled(true)));
    }

    private static void refused(String operation, String resource, Executable update) {
        DynamoDbException refusal = assertThrows(DynamoDbException.class, update);
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode());
        String message = refusal.awsErrorDetails().errorMessage();
        assertTrue(message.contains("is not authorized to perform: application-autoscaling:" + operation
                + " on resource: \"" + resource + "\" because"), message);
    }

    private static ApplicationAutoScalingClient scaling(Region region) {
        return AwsTestClients.create(ApplicationAutoScalingClient.builder(), ACCOUNT, region);
    }

    private static List<String> targetArns(ApplicationAutoScalingClient client, String table) {
        return client.describeScalableTargets(b -> b.serviceNamespace("dynamodb").resourceIds("table/" + table))
                .scalableTargets().stream().map(ScalableTarget::scalableTargetARN).toList();
    }

    private static List<String> policyNames(ApplicationAutoScalingClient client, String table) {
        return client.describeScalingPolicies(b -> b.serviceNamespace("dynamodb").resourceId("table/" + table))
                .scalingPolicies().stream().map(ScalingPolicy::policyName).toList();
    }

    private static void deleteTable(String name) {
        try (DynamoDbClient client = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            client.deleteTable(b -> b.tableName(name));
        }
    }

    private static void denied(Executable action) {
        DynamoDbException exception = assertThrows(DynamoDbException.class, action);
        assertEquals("AccessDeniedException", exception.awsErrorDetails().errorCode());
    }

    private static String createGlobal(DynamoDbClient client, String name) {
        String tableArn = create(client, name);
        client.updateTable(b -> b.tableName(name).replicaUpdates(
                ReplicationGroupUpdate.builder().create(c -> c.regionName("us-east-2")).build()));
        return tableArn;
    }

    private static String create(DynamoDbClient client, String name) {
        return client.createTable(b -> b.tableName(name).billingMode(BillingMode.PROVISIONED)
                .provisionedThroughput(t -> t.readCapacityUnits(5L).writeCapacityUnits(5L))
                .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                .attributeDefinitions(AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build()))
                .tableDescription().tableArn();
    }
}
