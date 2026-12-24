package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnClusterSnapshotsTest {

    @Test
    void theIdIsTheClusterNameAndItsResourceIdWithoutTheClusterPrefix() {
        assertEquals("orders-abc123", CfnClusterSnapshots.idOf("orders", () -> "cluster-ABC123"));
    }

    @Test
    void aClusterWithoutAResourceIdGetsAFixedSuffix() {
        assertEquals("orders-replaced", CfnClusterSnapshots.idOf("orders", () -> null));
    }

    @Test
    void aLongNameIsCutToFitAndKeepsItsResourceId() {
        String id = CfnClusterSnapshots.idOf("n".repeat(80), () -> "cluster-" + "A".repeat(26));

        assertEquals(63, id.length());
        assertTrue(id.endsWith("-" + "a".repeat(26)), id);
    }

    @Test
    void aNameCutAtAHyphenLeavesNoDoubleHyphen() {
        String id = CfnClusterSnapshots.idOf("a".repeat(37) + "-" + "b".repeat(20), () -> "cluster-" + "A".repeat(24));

        assertEquals("a".repeat(37) + "-" + "a".repeat(24), id);
    }

    @Test
    void aClusterThatIsGoneHasNoSnapshotId() {
        assertNull(CfnClusterSnapshots.idOf("orders", () -> {
            throw new AwsException("DBClusterNotFoundFault", "gone", 404);
        }));
    }

    @Test
    void anyOtherFailureToReadTheClusterPropagates() {
        AwsException failure = new AwsException("InternalFailure", "boom", 500);

        assertSame(failure, assertThrows(AwsException.class, () -> CfnClusterSnapshots.idOf("orders", () -> {
            throw failure;
        })));
    }

    private static final Runnable NO_DISCARD = () -> {
        throw new AssertionError("no snapshot is to be discarded");
    };

    private static Runnable alreadyTaken(AtomicInteger attempts) {
        return () -> {
            attempts.incrementAndGet();
            throw new AwsException("DBClusterSnapshotAlreadyExistsFault", "taken", 400);
        };
    }

    @Test
    void aSnapshotAlreadyTakenIsKeptWhileTheClusterIsBeingDeleted() {
        AtomicInteger attempts = new AtomicInteger();

        assertDoesNotThrow(() -> CfnClusterSnapshots.take("DocumentDB", "orders", "orders-abc",
                alreadyTaken(attempts), () -> true, NO_DISCARD));

        assertEquals(1, attempts.get());
    }

    @Test
    void aSnapshotLeftByADeleteThatFailedIsReplacedByAFreshOne() {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger discarded = new AtomicInteger();
        Runnable firstTakenThenFree = () -> {
            if (attempts.incrementAndGet() == 1) {
                throw new AwsException("DBClusterSnapshotAlreadyExistsFault", "taken", 400);
            }
        };

        CfnClusterSnapshots.take("DocumentDB", "orders", "orders-abc", firstTakenThenFree, () -> false,
                discarded::incrementAndGet);

        assertEquals(1, discarded.get());
        assertEquals(2, attempts.get());
    }

    @Test
    void aSnapshotThatCannotBeTakenAgainPropagatesSoTheClusterIsKept() {
        AtomicInteger discarded = new AtomicInteger();

        AwsException failure = assertThrows(AwsException.class, () -> CfnClusterSnapshots.take("DocumentDB", "orders",
                "orders-abc", alreadyTaken(new AtomicInteger()), () -> false, discarded::incrementAndGet));

        assertEquals("DBClusterSnapshotAlreadyExistsFault", failure.getErrorCode());
        assertEquals(1, discarded.get());
    }

    @Test
    void aSnapshotThatCannotBeTakenPropagatesSoTheClusterIsKept() {
        AwsException failure = new AwsException("InvalidDBClusterStateFault", "not available", 400);

        assertSame(failure, assertThrows(AwsException.class,
                () -> CfnClusterSnapshots.take("Neptune", "orders", "orders-abc", () -> {
                    throw failure;
                }, () -> true, NO_DISCARD)));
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
