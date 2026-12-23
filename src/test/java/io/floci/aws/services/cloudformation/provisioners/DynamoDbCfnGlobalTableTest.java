package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the replica in the stack's Region gets of a global table's properties. */
class DynamoDbCfnGlobalTableTest {

    private static final String SCALED = """
            {"TableName": "orders", "Replicas": [{"Region": "us-east-1",
               "ReadProvisionedThroughputSettings": {"ReadCapacityUnits": "7"}}],
             "WriteProvisionedThroughputSettings": {"WriteCapacityAutoScalingSettings":
               {"MinCapacity": 2, "MaxCapacity": 10%s}},
             "GlobalSecondaryIndexes": [
               {"IndexName": "scaled", "WriteProvisionedThroughputSettings": {"WriteCapacityAutoScalingSettings":
                 {"MinCapacity": 3, "MaxCapacity": 20}}},
               {"IndexName": "plain"}]}
            """;

    @Test
    void theOwnReplicasSettingsBecomeTheTables() {
        JsonNode table = asTable("""
                {"TableName": "orders", "BillingMode": "PAY_PER_REQUEST",
                 "WriteOnDemandThroughputSettings": {"MaxWriteRequestUnits": 20},
                 "ReadOnDemandThroughputSettings": {"MaxReadRequestUnits": 1},
                 "Replicas": [{"Region": "us-east-1", "TableClass": "STANDARD_INFREQUENT_ACCESS",
                   "DeletionProtectionEnabled": true, "Tags": [{"Key": "a", "Value": "b"}],
                   "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true},
                   "ContributorInsightsSpecification": {"Enabled": true},
                   "ReadOnDemandThroughputSettings": {"MaxReadRequestUnits": 10},
                   "GlobalSecondaryIndexes": [{"IndexName": "byDate",
                     "ReadOnDemandThroughputSettings": {"MaxReadRequestUnits": 5},
                     "ContributorInsightsSpecification": {"Enabled": true}}]}],
                 "GlobalSecondaryIndexes": [{"IndexName": "byDate",
                   "WriteOnDemandThroughputSettings": {"MaxWriteRequestUnits": 6}}]}
                """, null);

        assertEquals("STANDARD_INFREQUENT_ACCESS", table.path("TableClass").asString());
        assertTrue(table.path("DeletionProtectionEnabled").asBoolean());
        assertEquals("a", table.at("/Tags/0/Key").asString());
        assertTrue(table.at("/PointInTimeRecoverySpecification/PointInTimeRecoveryEnabled").asBoolean());
        assertTrue(table.at("/ContributorInsightsSpecification/Enabled").asBoolean());
        assertEquals("{\"MaxReadRequestUnits\":10,\"MaxWriteRequestUnits\":20}",
                table.path("OnDemandThroughput").toString());
        JsonNode index = table.at("/GlobalSecondaryIndexes/0");
        assertEquals("{\"MaxReadRequestUnits\":5,\"MaxWriteRequestUnits\":6}",
                index.path("OnDemandThroughput").toString());
        assertTrue(index.at("/ContributorInsightsSpecification/Enabled").asBoolean());
        assertFalse(table.has("ProvisionedThroughput"));
    }

    @Test
    void aNewTableStartsWithTheSeedOrTheLeastCapacityThatScales() {
        assertCapacities(asTable(SCALED.formatted(""), null), "7/2", "7/3", "7/2");
        assertCapacities(asTable(SCALED.formatted(", \"SeedCapacity\": 4"), null), "7/4", "7/3", "7/4");
    }

    @Test
    void anUpdateKeepsACapacityWithinTheLimitsAndMovesOneOutsideThem() {
        assertCapacities(asTable(SCALED.formatted(", \"SeedCapacity\": 4"), table(6, 1)), "7/6", "7/3", "7/6");
        assertCapacities(asTable(SCALED.formatted(", \"SeedCapacity\": 4"), table(60, 60)), "7/10", "7/20", "7/10");
    }

    @Test
    void aTableThatDeclaresNoCapacityKeepsTheDefaultAndOneWithoutLimitsIsRefused() {
        assertFalse(asTable("""
                {"TableName": "orders", "GlobalSecondaryIndexes": [{"IndexName": "plain"}]}
                """, null).has("ProvisionedThroughput"));

        AwsException refused = assertThrows(AwsException.class, () -> asTable("""
                {"WriteProvisionedThroughputSettings": {"WriteCapacityAutoScalingSettings": {"MinCapacity": 2}}}
                """, null));
        assertEquals("Required property [MaxCapacity] not found", refused.getMessage());
    }

    private static void assertCapacities(JsonNode table, String own, String scaled, String plain) {
        assertEquals(own, capacity(table));
        assertEquals(scaled, capacity(table.at("/GlobalSecondaryIndexes/0")));
        assertEquals(plain, capacity(table.at("/GlobalSecondaryIndexes/1")));
    }

    private static String capacity(JsonNode owner) {
        JsonNode capacity = owner.path("ProvisionedThroughput");
        return capacity.path("ReadCapacityUnits").asLong() + "/" + capacity.path("WriteCapacityUnits").asLong();
    }

    private static TableDefinition table(long write, long scaledWrite) {
        TableDefinition table = new TableDefinition();
        table.setProvisionedThroughput(new ProvisionedThroughput(1, write));
        GlobalSecondaryIndex scaled = new GlobalSecondaryIndex();
        scaled.setIndexName("scaled");
        scaled.setProvisionedThroughput(new ProvisionedThroughput(1, scaledWrite));
        table.setGlobalSecondaryIndexes(List.of(scaled));
        return table;
    }

    private static JsonNode asTable(String properties, TableDefinition current) {
        JsonNode props = JacksonConfig.jsonMapper().readTree(properties);
        return DynamoDbCfnGlobalTable.asTable(props, props.path("Replicas").get(0),
                ProvisionContexts.passthroughEngine(), current);
    }
}
