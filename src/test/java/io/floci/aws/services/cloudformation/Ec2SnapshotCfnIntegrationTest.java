package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Snapshot;
import software.amazon.awssdk.services.ec2.model.VolumeType;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack's snapshot of a volume, as EC2 reports it. */
@QuarkusTest
class Ec2SnapshotCfnIntegrationTest {

    private static final List<String> ATTRIBUTES = List.of("Arn", "SnapshotId", "OwnerId", "VolumeSize", "Encrypted",
            "Progress", "State", "StorageTier", "StartTime");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ec2-snapshot");

    @Test
    void theSnapshotFollowsTheStack() {
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        String volume = ec2.createVolume(request -> request.availabilityZone("us-east-1a").size(1)
                .volumeType(VolumeType.GP3)).volumeId();
        try {
            Stack created = stack.create(template(volume, "one", "before", ""));
            assertHeld(ec2, created, volume, "one", "before");

            stack.update(template(volume, "two", "after", CfnStackWaits.failingResourceAfter("Snap")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertHeld(ec2, created, volume, "one", "before");

            Stack updated = stack.update(template(volume, "one", "after", ""), "UPDATE_COMPLETE");
            assertEquals(output(created, "Snap"), output(updated, "Snap"));
            assertHeld(ec2, updated, volume, "one", "after");

            Stack replaced = stack.update(template(volume, "two", "after", ""), "UPDATE_COMPLETE");
            assertNotEquals(output(updated, "Snap"), output(replaced, "Snap"));
            assertHeld(ec2, replaced, volume, "two", "after");

            CfnStackWaits.deleteStack(stack.name());
            assertEquals(List.of(), snapshotsOf(ec2, volume));
            String gone = output(replaced, "SnapshotId");
            assertAwsError("InvalidSnapshot.NotFound", 400, "The snapshot '" + gone + "' does not exist.",
                    () -> ec2.describeSnapshots(request -> request.snapshotIds(gone)));
        } finally {
            ec2.deleteVolume(request -> request.volumeId(volume));
        }
    }

    /** The volume has the stack's snapshot and no other. */
    private static void assertHeld(Ec2Client ec2, Stack current, String volume, String description, String stage) {
        List<Snapshot> held = snapshotsOf(ec2, volume);
        assertEquals(1, held.size(), held::toString);
        Snapshot snapshot = held.getFirst();
        assertEquals(description, snapshot.description());
        assertEquals(List.of(stage), snapshot.tags().stream().filter(tag -> "stage".equals(tag.key()))
                .map(tag -> tag.value()).toList());
        String arn = "arn:aws:ec2:us-east-1:" + snapshot.ownerId() + ":snapshot/" + snapshot.snapshotId();
        assertEquals(arn, output(current, "Snap"));
        assertEquals(List.of(arn, snapshot.snapshotId(), snapshot.ownerId(), "1", "false", "100%", "completed",
                        "standard"),
                ATTRIBUTES.stream().filter(name -> !"StartTime".equals(name)).map(name -> output(current, name))
                        .toList());
    }

    private static List<Snapshot> snapshotsOf(Ec2Client ec2, String volume) {
        return ec2.describeSnapshots(request -> request.ownerIds("self")
                .filters(filter -> filter.name("volume-id").values(volume))).snapshots();
    }

    private static String template(String volume, String description, String stage, String more) {
        StringBuilder attributes = new StringBuilder();
        for (String attribute : ATTRIBUTES) {
            attributes.append(", \"%1$s\": {\"Value\": {\"Fn::GetAtt\": [\"Snap\", \"%1$s\"]}}".formatted(attribute));
        }
        return """
                {"Resources": {
                   "Snap": {"Type": "AWS::EC2::Snapshot", "Properties": {"VolumeId": "%s", "Description": "%s",
                     "Tags": [{"Key": "stage", "Value": "%s"}]}}%s},
                 "Outputs": {"Snap": {"Value": {"Ref": "Snap"}}%s}}"""
                .formatted(volume, description, stage, more, attributes);
    }
}
