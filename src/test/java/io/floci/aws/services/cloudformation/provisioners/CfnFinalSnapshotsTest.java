package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnFinalSnapshotsTest {

    private static StackResource under(String deletionPolicy) {
        StackResource resource = new StackResource();
        resource.setDeletionPolicy(deletionPolicy);
        return resource;
    }

    @Test
    void aSnapshotIsOwedOnlyUnderTheSnapshotPolicy() {
        assertTrue(CfnFinalSnapshots.owed(under("Snapshot")));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"Delete", "Retain", "RetainExceptOnCreate", "snapshot", ""})
    void noOtherPolicyOwesASnapshot(String policy) {
        assertFalse(CfnFinalSnapshots.owed(under(policy)));
    }

    @Test
    void aSnapshotThatIsTakenLetsTheDeleteGoOnAndOneThatIsNotFailsItWithTheReason() {
        AtomicInteger taken = new AtomicInteger();
        CfnFinalSnapshots.take("DB instance", "orders", "orders-abc", taken::incrementAndGet);
        assertEquals(1, taken.get());

        AwsException failure = assertThrows(AwsException.class,
                () -> CfnFinalSnapshots.take("Neptune cluster", "orders", "orders-abc", () -> {
                    throw new AwsException("InvalidDBClusterStateFault", "not available", 400);
                }));

        assertEquals("InvalidDBClusterStateFault", failure.getErrorCode());
        assertEquals("Could not take the final snapshot orders-abc of Neptune cluster orders, so it was not "
                + "deleted: not available", failure.getMessage());
    }

    @Test
    void aFailedSnapshotKeepsTheCodeAndNamesTheSnapshotAndTheEntity() {
        AwsException failure = CfnFinalSnapshots.refused("DB instance", "orders", "orders-abc",
                new AwsException("InvalidDBInstanceState", "not supported", 400));

        assertEquals("InvalidDBInstanceState", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals("Could not take the final snapshot orders-abc of DB instance orders, so it was not deleted: "
                + "not supported", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void aFailedSnapshotIsNeverANotFoundThatTheStackWouldTakeForAnEntityAlreadyGone() {
        AwsException failure = CfnFinalSnapshots.refused("DB instance", "orders", "orders-abc",
                new AwsException("DBInstanceNotFound", "gone", 404));

        assertEquals("DBInstanceNotFound", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
    }

    @Test
    void aFailedSnapshotKeepsAServerErrorStatus() {
        AwsException failure = CfnFinalSnapshots.refused("DB instance", "orders", "orders-abc",
                new AwsException("InternalFailure", "broke", 500));

        assertEquals(500, failure.getHttpStatus());
    }

    private static CfnFinalSnapshots.Numbered next(boolean deleting, String... taken) {
        return CfnFinalSnapshots.Numbered.next("orders-abc", deleting, Stream.of(taken));
    }

    @Test
    void theFirstSnapshotHasTheNameAndTheNextOnesTheFirstNumberThatIsFree() {
        assertEquals(new CfnFinalSnapshots.Numbered("orders-abc", List.of()), next(false));
        assertEquals(new CfnFinalSnapshots.Numbered("orders-abc-2", List.of("orders-abc")), next(false, "orders-abc"));
        assertEquals(new CfnFinalSnapshots.Numbered("orders-abc-3", List.of("orders-abc-2", "orders-abc")),
                next(false, "orders-abc-2", "orders-abc"));
        assertEquals(new CfnFinalSnapshots.Numbered("orders-abc", List.of("orders-abc-2")),
                next(false, "orders-abc-2"));
    }

    @Test
    void aSnapshotTheUserTookIsNeitherAnEarlierOneNorTheFinalOne() {
        String[] others = {"orders-abc-before-upgrade", "orders-abc-2-copy", "orders-abcd", "my-orders-abc", "orders"};

        assertEquals(new CfnFinalSnapshots.Numbered("orders-abc", List.of()), next(false, others));
        assertEquals(new CfnFinalSnapshots.Numbered("orders-abc", List.of()), next(true, others));
    }

    @Test
    void aServiceThatKeepsNamesInAnotherCaseStillHasTheEarlierOneFound() {
        assertEquals(new CfnFinalSnapshots.Numbered("Orders-abc-2", List.of("orders-abc")),
                CfnFinalSnapshots.Numbered.next("Orders-abc", false, Stream.of("orders-abc")));
    }

    @Test
    void anEntityBeingDeletedKeepsTheSnapshotItHasAndGetsOneWhenItHasNone() {
        assertNull(next(true, "orders-abc"));
        assertNull(next(true, "orders-abc-2"));
        assertEquals("orders-abc", next(true).id());
    }

    @Test
    void theEarlierSnapshotsGoOnceTheFreshOneExistsAndNotBefore() {
        List<String> calls = new ArrayList<>();

        next(false, "orders-abc", "orders-abc-2").take("DB instance", "orders",
                id -> calls.add("create " + id), id -> calls.add("discard " + id));

        assertEquals(List.of("create orders-abc-3", "discard orders-abc", "discard orders-abc-2"), calls);
    }

    @Test
    void aFreshSnapshotThatFailsLeavesTheEarlierOneAndFailsTheDelete() {
        List<String> discarded = new ArrayList<>();

        AwsException failure = assertThrows(AwsException.class,
                () -> next(false, "orders-abc").take("DB instance", "orders", id -> {
                    throw new AwsException("InvalidDBInstanceState", "not available", 400);
                }, discarded::add));

        assertEquals("Could not take the final snapshot orders-abc-2 of DB instance orders, so it was not deleted: "
                + "not available", failure.getMessage());
        assertEquals(List.of(), discarded);
    }
}
