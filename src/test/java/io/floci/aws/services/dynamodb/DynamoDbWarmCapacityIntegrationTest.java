package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.DynamoDbCapacityTargetFixture;
import io.quarkus.test.junit.QuarkusTest;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@Timeout(90)
class DynamoDbWarmCapacityIntegrationTest extends DynamoDbCapacityTargetFixture {
    private static final Logger LOG = Logger.getLogger(DynamoDbWarmCapacityIntegrationTest.class);

    DynamoDbWarmCapacityIntegrationTest() {
        super("ddb-warm-capacity-", "DDB_WARM_CAPACITY", false);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void provisionedIncreasesRaiseWarmFloorAndDecreasesRetainIt(Target target) {
        create(target, 3);
        ObjectNode before = activeTable();
        changeCapacity(target, 31);
        ObjectNode increased = activeTable();
        changeCapacity(target, 7);
        ObjectNode decreased = activeTable();
        long initialWarm = selectedWarm(before, target);
        long increasedWarm = selectedWarm(increased, target);
        long decreasedWarm = selectedWarm(decreased, target);
        ObjectNode expectedIncrease = (ObjectNode) before.deepCopy();
        selectedThroughput(expectedIncrease, target).put(target.field(), 31);
        ObjectNode expectedDecrease = (ObjectNode) increased.deepCopy();
        selectedThroughput(expectedDecrease, target).put(target.field(), 7);
        LOG.infov("DDB_WARM_CAPACITY_CASE marker={0} dimension={1} before={2} increased={3} decreased={4}",
                marker, target.dimension(), before, increased, decreased);
        assertAll("Provisioned warm floor and retained peak preserve every opposite and sibling member",
                () -> assertTrue(initialWarm >= 3, "Initial warm throughput is at least provisioned capacity"),
                () -> assertTrue(increasedWarm >= Math.max(initialWarm, 31),
                        "Warm throughput reaches the provisioned increase without losing an older peak"),
                () -> assertTrue(decreasedWarm >= Math.max(increasedWarm, 7),
                        "A provisioned decrease does not reduce the observed warm peak"),
                () -> assertEquals(stableTable(expectedIncrease, target), stableTable(increased, target)),
                () -> assertEquals(stableTable(expectedDecrease, target), stableTable(decreased, target)));
    }

    private static long selectedWarm(ObjectNode description, Target target) {
        JsonNode selected = description;
        if (target.index()) {
            selected = null;
            for (JsonNode index : description.path("GlobalSecondaryIndexes")) {
                if (INDEX.equals(index.path("IndexName").asString())) {
                    selected = index;
                    break;
                }
            }
        }
        assertNotNull(selected, "Selected resource is present in the whole Table");
        JsonNode warm = selected.path("WarmThroughput");
        assertTrue(warm.isObject());
        assertEquals("ACTIVE", warm.path("Status").asString());
        JsonNode units = warm.path(target.read() ? "ReadUnitsPerSecond" : "WriteUnitsPerSecond");
        assertTrue(units.isIntegralNumber());
        return units.longValue();
    }
}
