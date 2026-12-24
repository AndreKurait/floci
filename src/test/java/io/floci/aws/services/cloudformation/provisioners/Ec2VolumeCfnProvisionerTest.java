package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeListResult;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The snapshot {@code DeletionPolicy: Snapshot} takes of an {@code AWS::EC2::Volume} before its stack deletes it. */
class Ec2VolumeCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String VOLUME_ID = "vol-0123456789abcdef0";
    private static final String[] MAY_SNAPSHOT_AND_DELETE = {"ec2:CreateSnapshot", "ec2:DeleteVolume"};

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Volume volume = new Volume();
    private final StackResource resource = new StackResource();

    Ec2VolumeCfnProvisionerTest() {
        volume.setVolumeId(VOLUME_ID);
        volume.setState("available");
        when(ec2.describeVolumes(eq(REGION), eq(List.of(VOLUME_ID)), any(), any(), any()))
                .thenReturn(new VolumeListResult(List.of(volume), null));
        resource.setResourceType("AWS::EC2::Volume");
        resource.setLogicalId("Data");
        resource.setPhysicalId(VOLUME_ID);
        resource.setDeletionPolicy("Snapshot");
    }

    /** The stack's delete of the volume by a caller whose policy allows {@code actions} alone. */
    private void deleteAs(String... actions) {
        String policy = """
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")));
        Ec2VolumeCfnProvisioner provisioner = new Ec2VolumeCfnProvisioner(ec2, mock(CfnResourceAccess.class));
        new CfnResourceDispatcher(JacksonConfig.jsonMapper(), new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, CfnResourceAccesses.enforcing(policy))
                .delete(resource, REGION);
    }

    private void holdSnapshot(String id) {
        when(ec2.describeSnapshots(REGION, List.of(), List.of(), Map.of("snapshot-id", List.of(id))))
                .thenReturn(List.of(new Snapshot()));
    }

    @Test
    void theVolumeIsSnapshotBeforeItIsDeleted() {
        when(ec2.createFinalSnapshot(eq(REGION), eq(VOLUME_ID), anyString())).thenReturn("snap-1");

        deleteAs(MAY_SNAPSHOT_AND_DELETE);

        InOrder order = inOrder(ec2);
        order.verify(ec2).createFinalSnapshot(eq(REGION), eq(VOLUME_ID), anyString());
        order.verify(ec2).deleteVolume(REGION, VOLUME_ID);
        verify(ec2, never()).deleteSnapshot(any(), any(), anyBoolean());
    }

    @Test
    void aVolumeWhoseSnapshotFailsIsKeptWithTheReason() {
        when(ec2.createFinalSnapshot(any(), any(), any()))
                .thenThrow(new AwsException("IncorrectState", "the copy failed", 400));

        AwsException failure = assertThrows(AwsException.class, () -> deleteAs(MAY_SNAPSHOT_AND_DELETE));

        assertEquals("Could not take the final snapshot of volume " + VOLUME_ID
                + ", so it was not deleted: the copy failed", failure.getMessage());
        verify(ec2, never()).deleteVolume(any(), any());
    }

    @Test
    void aRetryTakesAFreshSnapshotAndOnlyThenRemovesTheEarlierOne() {
        when(ec2.createFinalSnapshot(any(), any(), any())).thenReturn("snap-1", "snap-2");
        doThrow(new AwsException("VolumeInUse", "attached meanwhile", 400)).doNothing()
                .when(ec2).deleteVolume(REGION, VOLUME_ID);
        assertThrows(AwsException.class, () -> deleteAs(MAY_SNAPSHOT_AND_DELETE));
        holdSnapshot("snap-1");

        deleteAs(MAY_SNAPSHOT_AND_DELETE);

        InOrder order = inOrder(ec2);
        order.verify(ec2, times(2)).createFinalSnapshot(any(), any(), any());
        order.verify(ec2).deleteSnapshot(REGION, "snap-1", false);
        order.verify(ec2).deleteVolume(REGION, VOLUME_ID);
        verify(ec2, never()).deleteSnapshot(REGION, "snap-2", false);
    }

    @Test
    void aRetryOnAVolumeBeingDeletedKeepsItsSnapshotAndTakesNoSecondOne() {
        when(ec2.createFinalSnapshot(any(), any(), any())).thenReturn("snap-1");
        doThrow(new AwsException("InternalError", "no answer", 500)).doNothing()
                .when(ec2).deleteVolume(REGION, VOLUME_ID);
        assertThrows(AwsException.class, () -> deleteAs(MAY_SNAPSHOT_AND_DELETE));
        holdSnapshot("snap-1");
        volume.setState("deleting");

        deleteAs(MAY_SNAPSHOT_AND_DELETE);

        verify(ec2).createFinalSnapshot(any(), any(), any());
        verify(ec2, never()).deleteSnapshot(any(), any(), anyBoolean());
        verify(ec2, times(2)).deleteVolume(REGION, VOLUME_ID);
    }

    @Test
    void theDeleteIsRefusedBeforeTheSnapshotWhenTheCallerMayNotTakeIt() {
        AwsException refused = assertThrows(AwsException.class, () -> deleteAs("ec2:DeleteVolume"));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("ec2:CreateSnapshot"), refused.getMessage());
        verify(ec2, never()).deleteVolume(any(), any());

        resource.setDeletionPolicy(null);
        deleteAs("ec2:DeleteVolume");
        verify(ec2).deleteVolume(REGION, VOLUME_ID);
        verify(ec2, never()).createFinalSnapshot(any(), any(), any());
    }

    @Test
    void aVolumeAlreadyGoneTakesNoSnapshotAndAsksForNone() {
        when(ec2.describeVolumes(eq(REGION), eq(List.of(VOLUME_ID)), any(), any(), any()))
                .thenThrow(new AwsException("InvalidVolume.NotFound", "gone", 400));
        doThrow(new AwsException("InvalidVolume.NotFound", "gone", 400)).when(ec2).deleteVolume(REGION, VOLUME_ID);

        deleteAs("ec2:DeleteVolume");

        verify(ec2, never()).createFinalSnapshot(any(), any(), any());
    }
}
