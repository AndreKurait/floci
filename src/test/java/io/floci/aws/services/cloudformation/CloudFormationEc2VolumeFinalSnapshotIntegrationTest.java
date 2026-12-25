package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2VolumeBlockDeviceManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Snapshot;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code DeletionPolicy: Snapshot} of a volume with volume block devices on, so that it may hold data. The block device
 * manager is mocked: what a snapshot's copy answers decides whether the volume may go.
 */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
class CloudFormationEc2VolumeFinalSnapshotIntegrationTest {

    @InjectMock
    Ec2VolumeBlockDeviceManager blockDevices;

    private final String stackName = "cfn-ec2-volume-final-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;

    @BeforeEach
    void blockDevicesOn() {
        installWorkingBlockDevices();
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    /**
     * A block device manager is never stubbed once the server can call it, because a timer thread
     * that calls it between {@code when} and {@code thenAnswer} takes the stubbing over: a test that
     * needs another answer, at its start or half way, installs a new manager with it.
     */
    private void installBlockDevices(Consumer<Ec2VolumeBlockDeviceManager> overrides) {
        blockDevices = StubbedMocks.install(Ec2VolumeBlockDeviceManager.class, mock -> {
            when(mock.isAvailable()).thenReturn(true);
            when(mock.copiesSnapshotData()).thenReturn(true);
            when(mock.pinForSnapshot(anyString(), any(), anyString())).thenReturn(true);
            when(mock.snapshotVolume(anyString(), any(), anyString(), anyInt())).thenReturn(true);
            when(mock.deleteSnapshotData(anyString())).thenReturn(true);
            when(mock.deleteVolume(anyString())).thenReturn(true);
            overrides.accept(mock);
        });
    }

    private void installWorkingBlockDevices() {
        installBlockDevices(mock -> { });
    }

    @AfterEach
    void closeClients() {
        ec2.close();
        cfn.close();
    }

    @Test
    void theVolumeStaysUntilItsDataIsInTheSnapshot() throws Exception {
        CountDownLatch copying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        installBlockDevices(mock -> when(mock.snapshotVolume(anyString(), any(), anyString(), anyInt()))
                .thenAnswer(call -> {
                    copying.countDown();
                    return release.await(60, TimeUnit.SECONDS);
                }));
        String volumeId = createVolumeStack();

        cfn.deleteStack(request -> request.stackName(stackName));
        try {
            assertTrue(copying.await(10, TimeUnit.SECONDS));
            assertEquals("available", volumeState(volumeId));
            verify(blockDevices, never()).deleteVolume(volumeId);
        } finally {
            release.countDown();
        }
        CfnStackWaits.awaitStackDeleted(stackName);

        assertEquals("InvalidVolume.NotFound", assertThrows(Ec2Exception.class, () -> volumeState(volumeId))
                .awsErrorDetails().errorCode());
        Snapshot snapshot = onlySnapshot(volumeId);
        assertEquals("completed", snapshot.stateAsString());
        assertEquals("Final snapshot of " + volumeId, snapshot.description());
        InOrder order = inOrder(blockDevices);
        order.verify(blockDevices).snapshotVolume(volumeId, null, snapshot.snapshotId(), 2);
        order.verify(blockDevices).deleteVolume(volumeId);
    }

    /** With {@code copies} the copy starts and fails; without it, EC2 answers with a snapshot that holds no data. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aVolumeWhoseDataCannotBeCopiedIsKeptAndTheDeleteFailsWithTheReason(boolean copies) {
        installBlockDevices(mock -> {
            when(mock.copiesSnapshotData()).thenReturn(copies);
            when(mock.snapshotVolume(anyString(), any(), anyString(), anyInt())).thenReturn(false);
        });
        String volumeId = createVolumeStack();

        failDelete();

        String reason = deleteFailure();
        assertThat(reason, containsString("Could not take the final snapshot of volume " + volumeId));
        assertThat(reason, containsString(copies ? "Floci could not copy the volume's data into the snapshot"
                : "Floci cannot copy the volume's data now"));
        assertEquals("available", volumeState(volumeId));
        assertTrue(snapshots(volumeId).isEmpty(), "a snapshot without the data is no copy to keep");
        verify(blockDevices, never()).deleteVolume(volumeId);

        cfn.deleteStack(request -> request.stackName(stackName).retainResources("Data"));
        CfnStackWaits.awaitStackDeleted(stackName);
        ec2.deleteVolume(request -> request.volumeId(volumeId));
    }

    /** The file may be gone by then, so the snapshot taken before is the one to keep. */
    @Test
    void aRetryAfterTheVolumesFileCouldNotBeRemovedKeepsTheSnapshot() {
        installBlockDevices(mock -> when(mock.deleteVolume(anyString())).thenReturn(false));
        String volumeId = createVolumeStack();
        failDelete();
        String taken = onlySnapshot(volumeId).snapshotId();
        assertEquals("deleting", volumeState(volumeId));
        assertEquals("IncorrectState", assertThrows(Ec2Exception.class,
                () -> ec2.createSnapshot(request -> request.volumeId(volumeId))).awsErrorDetails().errorCode());
        installWorkingBlockDevices();

        CfnStackWaits.deleteStack(cfn, stackName);

        assertEquals(taken, onlySnapshot(volumeId).snapshotId());
    }

    @Test
    void aRetryAfterADeleteRefusedForAVolumeInUseReplacesTheSnapshot() {
        installBlockDevices(mock -> when(mock.deleteVolume(anyString()))
                .thenThrow(new AwsException("VolumeInUse", "still held", 400)));
        String volumeId = createVolumeStack();
        failDelete();
        String taken = onlySnapshot(volumeId).snapshotId();
        assertEquals("available", volumeState(volumeId));
        installWorkingBlockDevices();

        CfnStackWaits.deleteStack(cfn, stackName);

        assertNotEquals(taken, onlySnapshot(volumeId).snapshotId());
    }

    private String createVolumeStack() {
        return CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, """
                {"Resources": {"Data": {"Type": "AWS::EC2::Volume", "DeletionPolicy": "Snapshot", "Properties": {
                    "AvailabilityZone": "us-east-1a", "Size": 2}}},
                 "Outputs": {"VolumeId": {"Value": {"Ref": "Data"}}}}""", "CREATE_COMPLETE"), "VolumeId");
    }

    private void failDelete() {
        cfn.deleteStack(request -> request.stackName(stackName));
        CfnStackWaits.awaitStatus(cfn, stackName, "DELETE_FAILED");
    }

    private String deleteFailure() {
        return cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents().stream()
                .filter(event -> "Data".equals(event.logicalResourceId())
                        && "DELETE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse("");
    }

    private String volumeState(String volumeId) {
        return ec2.describeVolumes(request -> request.volumeIds(volumeId)).volumes().getFirst().stateAsString();
    }

    private Snapshot onlySnapshot(String volumeId) {
        List<Snapshot> snapshots = snapshots(volumeId);
        assertEquals(1, snapshots.size());
        return snapshots.getFirst();
    }

    private List<Snapshot> snapshots(String volumeId) {
        return ec2.describeSnapshots(request -> request.filters(
                Filter.builder().name("volume-id").values(volumeId).build())).snapshots();
    }
}
