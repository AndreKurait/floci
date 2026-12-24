package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.Volume;
import software.amazon.awssdk.services.ec2.model.VolumeAttachment;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::EC2::Volume} and its {@code AWS::EC2::VolumeAttachment} through the AWS SDK. */
@QuarkusTest
class CloudFormationEc2VolumeIntegrationTest {

    private static final String GP3 = "\"AvailabilityZone\":\"us-east-1a\",\"Size\":20,\"VolumeType\":\"gp3\","
            + "\"Tags\":[{\"Key\":\"kept\",\"Value\":\"1\"},{\"Key\":\"dropped\",\"Value\":\"x\"}]";
    private static final String IO2 = "\"AvailabilityZone\":\"us-east-1a\",\"Size\":40,\"VolumeType\":\"io2\","
            + "\"Iops\":4000,\"Tags\":[{\"Key\":\"kept\",\"Value\":\"2\"}]";

    private final String stackName = "cfn-ec2-volume-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private boolean stackLive = true;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        try {
            if (stackLive) {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void aVolumeIsMadeAttachedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, mounted("ami-12345678"), "CREATE_COMPLETE");
        String volumeId = CfnStackWaits.output(stack, "VolumeId");
        String instanceId = CfnStackWaits.output(stack, "InstanceId");

        Volume volume = volume(volumeId);
        assertEquals("gp2", volume.volumeTypeAsString());
        assertEquals(20, volume.size());
        VolumeAttachment attachment = volume.attachments().getFirst();
        assertEquals(instanceId, attachment.instanceId());
        assertEquals("/dev/sdh", attachment.device());
        assertEquals(volumeId + "|" + instanceId, CfnStackWaits.output(stack, "Mount"));

        CfnStackWaits.deleteStack(cfn, stackName);
        stackLive = false;

        assertEquals("InvalidVolume.NotFound", assertThrows(Ec2Exception.class, () -> volume(volumeId))
                .awsErrorDetails().errorCode());
    }

    /** What makes DeleteVolume refuse the volume is found before the snapshot, so a failed delete leaves none. */
    @Test
    void aStackDeleteUnderSnapshotLeavesOneSnapshotHoweverOftenItIsTried() {
        String volumeId = physicalId(CfnStackWaits.createStack(cfn, stackName,
                template(GP3, "").replace("\"Properties\"", "\"DeletionPolicy\":\"Snapshot\",\"Properties\""),
                "CREATE_COMPLETE"));
        String instanceId = ec2.runInstances(request -> request.imageId("ami-12345678").instanceType("t3.micro")
                .minCount(1).maxCount(1).placement(placement -> placement.availabilityZone("us-east-1a")))
                .instances().getFirst().instanceId();
        try {
            ec2.waiter().waitUntilInstanceRunning(request -> request.instanceIds(instanceId));
            ec2.attachVolume(request -> request.volumeId(volumeId).instanceId(instanceId).device("/dev/sdh"));

            cfn.deleteStack(request -> request.stackName(stackName));
            CfnStackWaits.awaitStatus(cfn, stackName, "DELETE_FAILED");
            assertEquals("in-use", volume(volumeId).stateAsString());
            assertEquals(0, snapshots(volumeId));

            ec2.detachVolume(request -> request.volumeId(volumeId));
            CfnStackWaits.deleteStack(cfn, stackName);
            stackLive = false;

            assertEquals(1, snapshots(volumeId));
        } finally {
            ec2.terminateInstances(request -> request.instanceIds(instanceId));
        }
    }

    private int snapshots(String volumeId) {
        return ec2.describeSnapshots(request -> request.filters(
                filter -> filter.name("volume-id").values(volumeId))).snapshots().size();
    }

    /** The volume can't be attached to the new instance before it is detached from the one replaced, on AWS too. */
    @Test
    void anUpdateThatReplacesTheInstanceDoesNotLeaveTheNewOneWithoutTheVolume() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, mounted("ami-12345678"), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(cfn, stackName, mounted("ami-87654321"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString("already attached"));
        assertEquals(CfnStackWaits.output(stack, "InstanceId"),
                volume(CfnStackWaits.output(stack, "VolumeId")).attachments().getFirst().instanceId());
    }

    @Test
    void anUpdateModifiesTheVolumeInPlaceAndARollbackKeepsOnlyItsSize() {
        String volumeId = physicalId(CfnStackWaits.createStack(cfn, stackName, template(GP3, ""), "CREATE_COMPLETE"));
        ec2.createTags(request -> request.resources(volumeId).tags(Tag.builder().key("outside").value("y").build()));

        CfnStackWaits.updateStack(cfn, stackName, template(IO2, CfnStackWaits.failingResourceAfter("Data")),
                "UPDATE_ROLLBACK_COMPLETE");

        Volume rolledBack = volume(volumeId);
        assertEquals("gp3", rolledBack.volumeTypeAsString());
        assertEquals(3000, rolledBack.iops());
        assertEquals(125, rolledBack.throughput());
        assertEquals(40, rolledBack.size(), "a volume can't be made smaller");
        assertEquals(Map.of("kept", "1", "dropped", "x", "outside", "y"), tags(rolledBack));

        CfnStackWaits.updateStack(cfn, stackName, template(IO2, ""), "UPDATE_COMPLETE");

        Volume modified = volume(volumeId);
        assertEquals("io2", modified.volumeTypeAsString());
        assertEquals(4000, modified.iops());
        assertEquals(Map.of("kept", "2", "outside", "y"), tags(modified));
    }

    /** The volume's own template stays the same. */
    @Test
    void aSizeChangedAtItsSourceIsApplied() {
        String template = template("\"AvailabilityZone\":\"us-east-1a\",\"Size\":{\"Fn::GetAtt\":[\"Size\",\"Value\"]}",
                ",\"Size\":{\"Type\":\"AWS::SSM::Parameter\",\"Properties\":{\"Type\":\"String\",\"Value\":\"%d\"}}");
        String volumeId = physicalId(CfnStackWaits.createStack(cfn, stackName, template.formatted(20),
                "CREATE_COMPLETE"));

        CfnStackWaits.updateStack(cfn, stackName, template.formatted(30), "UPDATE_COMPLETE");

        assertEquals(30, volume(volumeId).size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'\"AvailabilityZone\":\"us-east-1b\",\"Size\":20,\"VolumeType\":\"gp3\"' | for property AvailabilityZone",
        "'\"AvailabilityZone\":\"us-east-1a\",\"Size\":20,\"VolumeType\":\"gp3\",\"Encrypted\":true' | for property Encrypted",
        "'\"AvailabilityZone\":\"us-east-1a\",\"Size\":10,\"VolumeType\":\"gp3\"' | New size cannot be smaller"})
    void anUpdateAVolumeCannotTakeFailsAndChangesNothing(String properties, String reason) {
        String volumeId = physicalId(CfnStackWaits.createStack(cfn, stackName, template(GP3, ""), "CREATE_COMPLETE"));

        CfnStackWaits.updateStack(cfn, stackName, template(properties, ""), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString(reason));
        Volume kept = volume(volumeId);
        assertEquals("us-east-1a", kept.availabilityZone());
        assertEquals(20, kept.size());
        assertEquals(Map.of("kept", "1", "dropped", "x"), tags(kept));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'\"Size\":20' | requires either AvailabilityZone or AvailabilityZoneId",
        "'\"AvailabilityZone\":\"us-east-1a\"' | size/snapshot",
        "'\"AvailabilityZoneId\":\"use1-az1\",\"SourceVolumeId\":\"vol-1\",\"Size\":20' | cannot copy a volume",
        "'\"AvailabilityZoneId\":\"use1-az1\",\"Size\":20,\"KmsKeyId\":\"alias/aws/ebs\"' | requires Encrypted: true"})
    void aVolumeThatWouldNotBeWhatTheTemplateAsksForIsNotMade(String properties, String reason) {
        long before = ec2.describeVolumes().volumes().size();

        CfnStackWaits.createStack(cfn, stackName, template(properties, ""), "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString(reason));
        assertTrue(ec2.describeVolumes().volumes().size() <= before);
    }

    private static String mounted(String imageId) {
        return """
                {"Resources": {
                    "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                        "ImageId": "%s", "InstanceType": "t3.micro", "AvailabilityZone": "us-east-1a"}},
                    "Data": {"Type": "AWS::EC2::Volume", "Properties": {
                        "AvailabilityZone": "us-east-1a", "Size": 20}},
                    "Mount": {"Type": "AWS::EC2::VolumeAttachment", "Properties": {
                        "Device": "/dev/sdh", "VolumeId": {"Ref": "Data"}, "InstanceId": {"Ref": "Server"}}}},
                 "Outputs": {
                    "VolumeId": {"Value": {"Fn::GetAtt": ["Data", "VolumeId"]}},
                    "InstanceId": {"Value": {"Ref": "Server"}},
                    "Mount": {"Value": {"Ref": "Mount"}}}}""".formatted(imageId);
    }

    private static String template(String properties, String more) {
        return "{\"Resources\":{\"Data\":{\"Type\":\"AWS::EC2::Volume\",\"Properties\":{" + properties + "}}" + more
                + "},\"Outputs\":{\"VolumeId\":{\"Value\":{\"Ref\":\"Data\"}}}}";
    }

    private static String physicalId(Stack stack) {
        return CfnStackWaits.output(stack, "VolumeId");
    }

    private Volume volume(String volumeId) {
        return ec2.describeVolumes(request -> request.volumeIds(volumeId)).volumes().getFirst();
    }

    private static Map<String, String> tags(Volume volume) {
        return volume.tags().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
