package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
}
