package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AutoScalingPolicyUpdate;
import software.amazon.awssdk.services.dynamodb.model.AutoScalingSettingsDescription;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ReplicaAutoScalingDescription;
import software.amazon.awssdk.services.dynamodb.model.ReplicaGlobalSecondaryIndexAutoScalingUpdate;
import software.amazon.awssdk.services.dynamodb.model.ReplicationGroupUpdate;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableAutoScalingDescription;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

/**
 * What the fork's own replica auto scaling implementation asserted, kept on top of the one backed by Application Auto
 * Scaling: the SDK round trip, account, Region and partition ownership, the three wire protocols and nothing else
 * changed by an update. AWS needs a global table, and a minimum, a maximum and a scaling policy in every settings update
 * unless auto scaling is being disabled, so the tables here are global and the updates complete.
 * Every bound has to fit the 32-bit capacity Application Auto Scaling holds, so the values here do. What that implementation answers differently (an absent replica, duplicate
 * entries, minimum above maximum, a table that is deleted and made again, a configured role) is not asserted here.
 */
@QuarkusTest
class DynamoDbReplicaAutoScalingForkParityIntegrationTest {
    private static final String ACCOUNT = "111111111111";
    private static final Consumer<AutoScalingPolicyUpdate.Builder> POLICY =
            p -> p.targetTrackingScalingPolicyConfiguration(t -> t.targetValue(50.0));
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbClient client;
    private String table;
    private String arn;

    @BeforeEach
    void createOwnedTable() {
        client = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
        table = "replica-autoscale-" + UUID.randomUUID();
        arn = createGlobal(client, table, "us-east-2");
    }

    @AfterEach
    void deleteOwnedTable() {
        try (DynamoDbClient owned = client) {
            owned.deleteTable(b -> b.tableName(table));
        }
    }

    @Test
    void populatedSdkSettingsRoundTripAcrossReplicasAndIndexes() {
        TableDescription before = client.describeTable(b -> b.tableName(table)).table();
        TableAutoScalingDescription initial = describe();
        assertEquals(List.of("us-east-1", "us-east-2"), initial.replicas().stream()
                .map(ReplicaAutoScalingDescription::regionName).toList());
        assertTurnedOff(initial.replicas().getFirst().replicaProvisionedWriteCapacityAutoScalingSettings());
        TableAutoScalingDescription updated = client.updateTableReplicaAutoScaling(b -> b.tableName(arn)
                .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(3L).maximumUnits(40L)
                        .autoScalingDisabled(false)
                        .scalingPolicyUpdate(p -> p.policyName("explicit-policy")
                                .targetTrackingScalingPolicyConfiguration(t -> t.targetValue(65.5)
                                        .disableScaleIn(false).scaleInCooldown(0).scaleOutCooldown(0))))
                .globalSecondaryIndexUpdates(g -> g.indexName("by-category")
                        .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(2L).maximumUnits(20L)
                                .scalingPolicyUpdate(POLICY)))
                .replicaUpdates(r -> r.regionName("us-east-2")
                        .replicaProvisionedReadCapacityAutoScalingUpdate(s -> s.minimumUnits(4L).maximumUnits(30L)
                                .scalingPolicyUpdate(POLICY))
                        .replicaGlobalSecondaryIndexUpdates(ReplicaGlobalSecondaryIndexAutoScalingUpdate.builder()
                                .indexName("by-category")
                                .provisionedReadCapacityAutoScalingUpdate(s -> s.minimumUnits(5L).maximumUnits(50L)
                                        .scalingPolicyUpdate(POLICY))
                                .build()))).tableAutoScalingDescription();
        assertEquals(updated, describe());
        for (ReplicaAutoScalingDescription replica : updated.replicas()) {
            assertEquals("ACTIVE", replica.replicaStatusAsString());
            AutoScalingSettingsDescription write = replica.replicaProvisionedWriteCapacityAutoScalingSettings();
            assertEquals(3L, write.minimumUnits());
            assertEquals(40L, write.maximumUnits());
            assertEquals("explicit-policy", write.scalingPolicies().getFirst().policyName());
            assertEquals(65.5, write.scalingPolicies().getFirst().targetTrackingScalingPolicyConfiguration().targetValue());
            assertFalse(write.scalingPolicies().getFirst().targetTrackingScalingPolicyConfiguration().disableScaleIn());
            assertEquals(0, write.scalingPolicies().getFirst().targetTrackingScalingPolicyConfiguration().scaleInCooldown());
            assertEquals(2L, replica.globalSecondaryIndexes().getFirst()
                    .provisionedWriteCapacityAutoScalingSettings().minimumUnits());
        }
        assertTurnedOff(updated.replicas().getFirst().replicaProvisionedReadCapacityAutoScalingSettings());
        assertEquals(4L, updated.replicas().get(1).replicaProvisionedReadCapacityAutoScalingSettings().minimumUnits());
        assertEquals(5L, updated.replicas().get(1).globalSecondaryIndexes().getFirst()
                .provisionedReadCapacityAutoScalingSettings().minimumUnits());
        TableDescription after = client.describeTable(b -> b.tableName(table)).table();
        assertEquals(before.provisionedThroughput(), after.provisionedThroughput(), "settings do not drive capacity");
        assertEquals(before.replicas(), after.replicas());
        assertEquals(before.globalSecondaryIndexes(), after.globalSecondaryIndexes());
    }

    @Test
    void accountRegionAndFullArnOwnershipAreEnforcedEvenForMatchingTableNames() {
        try (DynamoDbClient otherAccount = AwsTestClients.create(DynamoDbClient.builder(), "222222222222", Region.US_EAST_1);
             DynamoDbClient otherRegion = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            // The owner's replica is in us-east-2, so the same-named table in us-west-2 collides with nothing.
            createGlobal(otherAccount, table, "us-east-2");
            createGlobal(otherRegion, table, "eu-west-1");
            try {
                client.updateTableReplicaAutoScaling(b -> b.tableName(table)
                        .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(7L).maximumUnits(70L)
                                .scalingPolicyUpdate(POLICY)));
                assertTurnedOff(otherAccount.describeTableReplicaAutoScaling(b -> b.tableName(table))
                        .tableAutoScalingDescription().replicas().getFirst().replicaProvisionedWriteCapacityAutoScalingSettings());
                assertTurnedOff(otherRegion.describeTableReplicaAutoScaling(b -> b.tableName(table))
                        .tableAutoScalingDescription().replicas().getFirst().replicaProvisionedWriteCapacityAutoScalingSettings());
                assertError("AccessDeniedException", () -> otherAccount.describeTableReplicaAutoScaling(b -> b.tableName(arn)));
                assertError("AccessDeniedException", () -> client.updateTableReplicaAutoScaling(b -> b
                        .tableName(arn.replace(ACCOUNT, "222222222222"))
                        .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(99L).maximumUnits(990L)
                                .scalingPolicyUpdate(POLICY))));
                assertError("ResourceNotFoundException", () -> client.describeTableReplicaAutoScaling(b -> b
                        .tableName(arn + "-missing")));
                assertError("ResourceNotFoundException", () -> client.updateTableReplicaAutoScaling(b -> b
                        .tableName(arn + "-missing")
                        .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(99L).maximumUnits(990L)
                                .scalingPolicyUpdate(POLICY))));
                assertError("ValidationException", () -> otherRegion.describeTableReplicaAutoScaling(b -> b.tableName(arn)));
                // The fork's own implementation answered ResourceNotFoundException here. AWS answers a partition that
                // is not the Region's with ValidationException "Invalid AWS partition".
                assertError("ValidationException", () -> client.describeTableReplicaAutoScaling(b -> b
                        .tableName(arn.replace("arn:aws:", "arn:aws-us-gov:"))));
                assertEquals(7L, describe().replicas().getFirst().replicaProvisionedWriteCapacityAutoScalingSettings().minimumUnits());
            } finally {
                otherAccount.deleteTable(b -> b.tableName(table));
                otherRegion.deleteTable(b -> b.tableName(table));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"aws,us-east-1,us-east-2", "aws-cn,cn-north-1,cn-northwest-1", "aws-us-gov,us-gov-west-1,us-gov-east-1"})
    void exactPartitionTableArnWorks(String partition, String region, String replicaRegion) {
        String ownedName = table + "-partition";
        try (DynamoDbClient regional = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.of(region))) {
            String ownedArn = createGlobal(regional, ownedName, replicaRegion);
            try {
                assertTrue(ownedArn.startsWith("arn:" + partition + ":dynamodb:" + region + ":" + ACCOUNT + ":table/"));
                assertEquals(11L, regional.updateTableReplicaAutoScaling(b -> b.tableName(ownedArn)
                        .provisionedWriteCapacityAutoScalingUpdate(s -> s.minimumUnits(11L).maximumUnits(110L)
                                .scalingPolicyUpdate(POLICY)))
                        .tableAutoScalingDescription().replicas().getFirst()
                        .replicaProvisionedWriteCapacityAutoScalingSettings().minimumUnits());
                assertEquals(ownedName, regional.describeTableReplicaAutoScaling(b -> b.tableName(ownedArn))
                        .tableAutoScalingDescription().tableName());
            } finally {
                regional.deleteTable(b -> b.tableName(ownedName));
            }
        }
    }

    @Test
    void jsonCborAndRpcV2PreserveIntegerAndBooleanTypes() throws Exception {
        for (String protocol : List.of("json", "cbor", "rpc-v2-cbor")) {
            ObjectMapper codec = "json".equals(protocol) ? mapper : JacksonConfig.cborMapper();
            boolean rpc = "rpc-v2-cbor".equals(protocol);
            // Turned on, then off: a target that is on reports its integer bounds, one that is off the boolean.
            Map<String, Object> on = Map.of("TableName", table,
                    "ProvisionedWriteCapacityAutoScalingUpdate", Map.of("MinimumUnits", 9, "MaximumUnits", 99,
                            "ScalingPolicyUpdate", Map.of("TargetTrackingScalingPolicyConfiguration",
                                    Map.of("TargetValue", 50))));
            Map<String, Object> off = Map.of("TableName", table,
                    "ProvisionedWriteCapacityAutoScalingUpdate", Map.of("AutoScalingDisabled", true));
            for (Map<String, Object> request : List.of(on, off)) {
                boolean disabled = request == off;
                for (String operation : List.of("UpdateTableReplicaAutoScaling", "DescribeTableReplicaAutoScaling")) {
                    RequestSpecification call = given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                            + "/20260101/us-east-1/dynamodb/aws4_request, SignedHeaders=host, Signature=test");
                    if (rpc) {
                        call.header("smithy-protocol", "rpc-v2-cbor").contentType("application/cbor");
                    } else {
                        call.header("X-Amz-Target", "DynamoDB_20120810." + operation)
                                .contentType("json".equals(protocol) ? "application/x-amz-json-1.0" : "application/x-amz-cbor-1.1");
                    }
                    byte[] result = call.body(codec.writeValueAsBytes(operation.startsWith("Update") ? request
                                    : Map.of("TableName", table)))
                            .post(rpc ? "/service/DynamoDB_20120810/operation/" + operation : "/")
                            .then().statusCode(200).extract().asByteArray();
                    JsonNode settings = codec.readTree(result).path("TableAutoScalingDescription").path("Replicas").get(0)
                            .path("ReplicaProvisionedWriteCapacityAutoScalingSettings");
                    if (disabled) {
                        assertTrue(settings.path("AutoScalingDisabled").isBoolean());
                        assertTrue(settings.path("AutoScalingDisabled").booleanValue());
                        assertTrue(settings.path("ScalingPolicies").isArray());
                    } else {
                        assertEquals(9L, settings.path("MinimumUnits").longValue());
                        assertTrue(settings.path("MinimumUnits").isIntegralNumber());
                        assertTrue(settings.path("AutoScalingDisabled").isMissingNode());
                    }
                }
            }
        }
    }

    /** A dimension with no target is reported as turned off, with no policy (AWS, measured). */
    private static void assertTurnedOff(AutoScalingSettingsDescription settings) {
        assertNotNull(settings);
        assertTrue(settings.autoScalingDisabled());
        assertTrue(settings.scalingPolicies().isEmpty());
        assertNull(settings.minimumUnits());
    }

    private TableAutoScalingDescription describe() {
        return client.describeTableReplicaAutoScaling(b -> b.tableName(table)).tableAutoScalingDescription();
    }

    /** A provisioned table made a global table with one replica, which AWS needs for either replica auto scaling call. */
    private static String createGlobal(DynamoDbClient client, String name, String replicaRegion) {
        String tableArn = create(client, name);
        client.updateTable(b -> b.tableName(name).replicaUpdates(
                ReplicationGroupUpdate.builder().create(c -> c.regionName(replicaRegion)).build()));
        return tableArn;
    }

    private static String create(DynamoDbClient client, String name) {
        return client.createTable(b -> b.tableName(name).billingMode(BillingMode.PROVISIONED)
                .provisionedThroughput(t -> t.readCapacityUnits(5L).writeCapacityUnits(5L))
                .attributeDefinitions(AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("category").attributeType(ScalarAttributeType.S).build())
                .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder().indexName("by-category")
                        .keySchema(KeySchemaElement.builder().attributeName("category").keyType(KeyType.HASH).build())
                        .projection(p -> p.projectionType("ALL"))
                        .provisionedThroughput(t -> t.readCapacityUnits(5L).writeCapacityUnits(5L)).build()))
                .tableDescription().tableArn();
    }

    private static void assertError(String code, Executable action) {
        DynamoDbException exception = assertThrows(DynamoDbException.class, action);
        assertEquals(400, exception.statusCode());
        assertEquals(code, exception.awsErrorDetails().errorCode());
    }
}
