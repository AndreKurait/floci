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
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ReplicationGroupUpdate;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Ported from the fork's own replica auto scaling implementation: the permissions of the two actions are independent and
 * scoped to the exact table, whichever way the table is named. The tables are provisioned global tables and every update gives
 * both bounds and a scaling policy, which AWS needs.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReplicaAutoScalingIamIntegrationTest {
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void updateAndDescribePermissionsAreIndependentAndScopedToTheExactTable() {
        String account = "000000000000";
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
                        "Action":"dynamodb:UpdateTableReplicaAutoScaling","Resource":"%s"}]}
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
