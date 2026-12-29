package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.DynamoDbCapacityTargetFixture;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(90)
class DynamoDbWarmCapacityIntegrationTest extends DynamoDbCapacityTargetFixture {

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
        assertTrue(initialWarm >= 3, "Initial warm throughput is at least provisioned capacity");
        assertTrue(increasedWarm >= Math.max(initialWarm, 31),
                "Warm throughput reaches the provisioned increase without losing an older peak");
        assertTrue(selectedWarm(decreased, target) >= increasedWarm,
                "A provisioned decrease does not reduce the observed warm peak");
        assertEquals(withCapacity(before, target, 31), stableTable(increased, target));
        assertEquals(withCapacity(increased, target, 7), stableTable(decreased, target));
    }

    private static ObjectNode withCapacity(ObjectNode description, Target target, int capacity) {
        ObjectNode expected = stableTable(description, target);
        selectedThroughput(expected, target).put(target.field(), capacity);
        return expected;
    }

    private static long selectedWarm(ObjectNode description, Target target) {
        JsonNode warm = selected(description, target).path("WarmThroughput");
        assertEquals("ACTIVE", warm.path("Status").asString());
        JsonNode units = warm.path(target.read() ? "ReadUnitsPerSecond" : "WriteUnitsPerSecond");
        assertTrue(units.isIntegralNumber());
        return units.longValue();
    }
}
