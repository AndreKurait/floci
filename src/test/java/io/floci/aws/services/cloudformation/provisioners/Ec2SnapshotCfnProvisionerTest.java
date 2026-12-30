package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** {@code AWS::EC2::Snapshot} over the real EC2 service. */
class Ec2SnapshotCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::EC2::Snapshot";

    private final Ec2Service ec2 = spy(Ec2ServiceFixtures.mockModeService());
    private final Ec2SnapshotCfnProvisioner provisioner = new Ec2SnapshotCfnProvisioner(ec2);
    private final String volume = volume(true);

    @Test
    void aSnapshotIsTakenOfTheVolumeAndNamedByItsArn() {
        StackResource created = provisioned("one", "a");

        Snapshot taken = snapshots().getFirst();
        String arn = "arn:aws:ec2:us-east-1:" + Ec2ServiceFixtures.ACCOUNT + ":snapshot/" + taken.getSnapshotId();
        assertEquals(arn, created.getPhysicalId());
        assertEquals(List.of(volume, "one"), List.of(taken.getVolumeId(), taken.getDescription()));
        assertEquals(Map.of("stage", "a"), tags(created));
        Map<String, String> attributes = new TreeMap<>(created.getAttributes());
        attributes.keySet().removeIf(name -> name.startsWith("__Floci"));
        assertEquals(Map.of("Arn", arn, "SnapshotId", taken.getSnapshotId(), "VolumeSize", "3", "Encrypted", "true",
                "OwnerId", Ec2ServiceFixtures.ACCOUNT, "Progress", "100%", "StartTime", taken.getStartTime().toString(),
                "State", "completed", "StorageTier", "standard"), attributes);
    }

    @Test
    void otherTagsStayAndARollbackPutsTheStacksOwnBack() {
        StackResource created = provisioned("one", "a");
        ec2.createTags(REGION, List.of(created.getAttributes().get("SnapshotId")), List.of(new Tag("hand", "made")));

        StackResource updated = updated(created, volume, "one", "b");

        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals(Map.of("stage", "b", "hand", "made"), tags(updated));

        provisioner.rollbackUpdate(updated);

        assertEquals(Map.of("stage", "a", "hand", "made"), tags(created));
        assertEquals(created.getAttributes(), updated.getAttributes());
    }

    @Test
    void anUpdateWhoseTagsFailPutsTheFormerOnesBack() {
        StackResource created = provisioned("one", "a");
        doThrow(new AwsException("RequestLimitExceeded", "later", 503)).doCallRealMethod()
                .when(ec2).createTags(any(), any(), any());

        assertEquals("CREATE_FAILED", updated(created, volume, "one", "b").getStatus());

        assertEquals(Map.of("stage", "a"), tags(created));
    }

    @ParameterizedTest
    @CsvSource({"true, one", "false, two"})
    void anotherVolumeOrDescriptionTakesASecondSnapshot(boolean otherVolume, String description) {
        StackResource created = provisioned("one", "a");
        String source = otherVolume ? volume(false) : volume;

        StackResource replaced = updated(created, source, description, "b");

        assertNotEquals(created.getPhysicalId(), replaced.getPhysicalId());
        assertEquals(2, snapshots().size());
        provisioner.rollbackUpdate(replaced);
        assertEquals(created.getPhysicalId(), replaced.getPhysicalId());
        assertEquals(List.of(created.getAttributes().get("SnapshotId")), ids());
        assertEquals(Map.of("stage", "a"), tags(created));

        replaced = updated(created, source, description, "b");
        provisioner.completeUpdate(replaced);
        Snapshot left = snapshots().getFirst();
        assertEquals(List.of(replaced.getAttributes().get("SnapshotId")), ids());
        assertEquals(List.of(source, description), List.of(left.getVolumeId(), left.getDescription()));

        provisioner.delete(replaced, REGION);
        provisioner.delete(replaced, REGION);
        assertEquals(List.of(), ids());
    }

    @Test
    void theCreateEndsOnceTheVolumesDataIsCopied() {
        doReturn(List.of(inState("pending")), List.of(inState("pending"))).doCallRealMethod()
                .when(ec2).describeSnapshots(any(), any(), any(), anyMap());

        assertEquals("completed", provisioned("one", "a").getAttributes().get("State"));
    }

    @Test
    void aSnapshotWhoseCopyFailsIsNotLeftBehind() {
        doReturn(List.of(inState("pending")), List.of(inState("error"))).doCallRealMethod()
                .when(ec2).describeSnapshots(any(), any(), any(), anyMap());

        AwsException failure = assertThrows(AwsException.class, () -> provisioned("one", "a"));

        assertEquals("NotStabilized", failure.getErrorCode());
        assertTrue(failure.getMessage().endsWith("did not stabilize: it is error."), failure::getMessage);
        assertEquals(List.of(), ids());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"Description":"one"} | InvalidRequest | \
            Model validation failed (#: required key [VolumeId] not found)
            {"VolumeId":"vol-0123456789abcdef0"} | InvalidVolume.NotFound | \
            The volume 'vol-0123456789abcdef0' does not exist.
            """)
    void aTemplateEc2DoesNotTakeMakesNothing(String properties, String code, String message) {
        AwsRefusals.assertRefused(code, message,
                () -> ProvisionContexts.provisioned(provisioner, TYPE, properties));

        assertEquals(List.of(), ids());
    }

    /** A stack from before the type had a provisioner names no snapshot. */
    @Test
    void aStubGetsASnapshotThatARollbackTakesAway() {
        StackResource stub = new StackResource();
        stub.setLogicalId("Snap");
        stub.setResourceType(TYPE);
        stub.setPhysicalId("Snap-0123abcd");
        stub.getAttributes().put("Arn", "arn:aws:stub:::Snap");

        StackResource updated = updated(stub, volume, "one", "a");
        assertEquals(1, snapshots().size());

        provisioner.rollbackUpdate(updated);

        assertEquals("Snap-0123abcd", updated.getPhysicalId());
        assertEquals(List.of(), ids());
        provisioner.delete(updated, REGION);
    }

    private String volume(boolean encrypted) {
        return ec2.createVolume(REGION, "us-east-1a", "gp3", 3, encrypted, 0, null, null, List.of()).getVolumeId();
    }

    private static Snapshot inState(String state) {
        Snapshot snapshot = new Snapshot();
        snapshot.setState(state);
        return snapshot;
    }

    private List<Snapshot> snapshots() {
        return ec2.describeSnapshots(REGION, List.of(), List.of("self"), Map.of());
    }

    private List<String> ids() {
        return snapshots().stream().map(Snapshot::getSnapshotId).toList();
    }

    private Map<String, String> tags(StackResource r) {
        return new TreeMap<>(Ec2Tags.current(ec2, REGION, r.getAttributes().get("SnapshotId")));
    }

    private static String properties(String volumeId, String description, String stage) {
        return """
                {"VolumeId":"%s","Description":"%s","Tags":[{"Key":"stage","Value":"%s"}]}"""
                .formatted(volumeId, description, stage);
    }

    private StackResource provisioned(String description, String stage) {
        return ProvisionContexts.provisioned(provisioner, TYPE, properties(volume, description, stage));
    }

    /** What {@code created}, taken as "one" with stage "a", is after an update to the other values. */
    private StackResource updated(StackResource created, String volumeId, String description, String stage) {
        return ProvisionContexts.updated(provisioner, created, properties(volume, "one", "a"),
                properties(volumeId, description, stage));
    }
}
