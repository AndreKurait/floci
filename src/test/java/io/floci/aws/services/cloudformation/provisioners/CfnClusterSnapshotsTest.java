package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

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

    @Test
    void aSnapshotAlreadyTakenIsLeftAsItIs() {
        AtomicInteger attempts = new AtomicInteger();

        assertDoesNotThrow(() -> CfnClusterSnapshots.take("DocumentDB", "orders", "orders-abc", () -> {
            attempts.incrementAndGet();
            throw new AwsException("DBClusterSnapshotAlreadyExistsFault", "taken", 400);
        }));

        assertEquals(1, attempts.get());
    }

    @Test
    void aSnapshotThatCannotBeTakenPropagatesSoTheClusterIsKept() {
        AwsException failure = new AwsException("InvalidDBClusterStateFault", "not available", 400);

        assertSame(failure, assertThrows(AwsException.class,
                () -> CfnClusterSnapshots.take("Neptune", "orders", "orders-abc", () -> {
                    throw failure;
                })));
    }
}
