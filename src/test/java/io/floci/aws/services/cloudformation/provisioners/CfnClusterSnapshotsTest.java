package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnClusterSnapshotsTest {

    @Test
    void theNameIsTheClusterNameAndItsResourceIdWithoutTheClusterPrefix() {
        assertEquals("orders-abc123", CfnClusterSnapshots.nameOf("orders", () -> "cluster-ABC123"));
    }

    @Test
    void aClusterWithoutAResourceIdGetsAFixedSuffix() {
        assertEquals("orders-replaced", CfnClusterSnapshots.nameOf("orders", () -> null));
    }

    @Test
    void aLongNameIsCutToLeaveRoomForANumberAndKeepsItsResourceId() {
        String name = CfnClusterSnapshots.nameOf("n".repeat(80), () -> "cluster-" + "A".repeat(26));

        assertEquals(60, name.length(), "the 63 characters of an id, less a number after it");
        assertTrue(name.endsWith("-" + "a".repeat(26)), name);
    }

    @Test
    void aNameCutAtAHyphenLeavesNoDoubleHyphen() {
        String name = CfnClusterSnapshots.nameOf("a".repeat(34) + "-" + "b".repeat(20),
                () -> "cluster-" + "A".repeat(24));

        assertEquals("a".repeat(34) + "-" + "a".repeat(24), name);
    }

    @Test
    void aClusterThatIsGoneHasNoSnapshotName() {
        assertNull(CfnClusterSnapshots.nameOf("orders", () -> {
            throw new AwsException("DBClusterNotFoundFault", "gone", 404);
        }));
    }

    @Test
    void anyOtherFailureToReadTheClusterPropagates() {
        AwsException failure = new AwsException("InternalFailure", "boom", 500);

        assertSame(failure, assertThrows(AwsException.class, () -> CfnClusterSnapshots.nameOf("orders", () -> {
            throw failure;
        })));
    }

    @Test
    void theRequestForAClusterSnapshotNamesTheClusterAndTheSnapshot() {
        Map<String, JsonNode> request = CfnClusterSnapshots.request("orders", "orders-abc");

        assertEquals(Set.of("rds:CreateDBClusterSnapshot"), request.keySet());
        JsonNode members = request.get("rds:CreateDBClusterSnapshot");
        assertEquals("orders", members.path("DBClusterIdentifier").asString());
        assertEquals("orders-abc", members.path("DBClusterSnapshotIdentifier").asString());
    }
}
