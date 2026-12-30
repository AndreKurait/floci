package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.Volume;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update that changes the {@code BlockDeviceMappings} of an {@code AWS::EC2::Instance}: the running instance takes a
 * {@code DeleteOnTermination}, anything else launches another one. The change set says the same beforehand.
 */
@QuarkusTest
class CloudFormationInstanceBlockDevicesUpdateIntegrationTest {

    private static final Region REGION = Region.AP_SOUTH_1;
    private static final String DATA = "/dev/sdf";
    private static final String ROOT = "/dev/xvda";

    /** An instance with a data volume, its size and flag from parameters and its image from Parameter Store. */
    private static final String TEMPLATE = """
            {"Parameters": {"Size": {"Type": "Number"}, "Delete": {"Type": "String"}},
             "Resources": {
               "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                 "ImageId": "{{resolve:ssm:%s}}", "InstanceType": "t3.micro",
                 "BlockDeviceMappings": [{"DeviceName": "/dev/sdf", "Ebs": {
                   "VolumeSize": {"Ref": "Size"}, "DeleteOnTermination": {"Ref": "Delete"}}}%s]}}%s}}
            """;

    private final String name = "cfn-devices-" + Long.toString(System.nanoTime(), 36);
    private CloudFormationClient cfn;
    private Ec2Client ec2;

    @BeforeEach
    void setUp() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", REGION);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", REGION);
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), "test", REGION)) {
            ssm.putParameter(request -> request.name(name).type(ParameterType.STRING).value("ami-12345678"));
        }
    }

    @AfterEach
    void cleanUp() {
        try {
            CfnStackWaits.deleteStack(cfn, name);
        } finally {
            cfn.close();
            ec2.close();
        }
    }

    @Test
    void aRunningInstanceTakesDeleteOnTermination() {
        String server = create(8, true);
        String volume = volume(server, DATA).volumeId();

        assertEquals("False", update(8, false, "", ""));

        assertEquals(server, server());
        assertEquals(volume, volume(server, DATA).volumeId());
        assertFalse(deletedOnTermination(server, DATA));

        // A device named for its flag alone, here the root the image gives, is no other device.
        String root = ", {\"DeviceName\": \"xvda\", \"Ebs\": {\"DeleteOnTermination\": false}}";
        assertEquals("False", update(8, false, root, ""));

        assertEquals(server, server());
        assertFalse(deletedOnTermination(server, ROOT));

        failedUpdate(8, true, root);

        assertEquals(server, server());
        assertFalse(deletedOnTermination(server, DATA));
        assertFalse(deletedOnTermination(server, ROOT));

        // The volumes the instance would leave behind go with the stack.
        assertEquals("False", update(8, true, root.replace("false", "true"), ""));
        assertTrue(deletedOnTermination(server, ROOT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherVolumeReplacesTheInstance(boolean deleted) {
        String before = create(8, deleted);
        String volume = volume(before, DATA).volumeId();

        assertEquals("True", update(16, true, "", ""));

        String after = server();
        assertNotEquals(before, after);
        assertEquals(16, volume(after, DATA).size());
        assertEquals(InstanceStateName.TERMINATED, instance(before).state().name());
        if (deleted) {
            AwsSdkErrors.assertAwsError("InvalidVolume.NotFound", 400, "The volume '" + volume + "' does not exist.",
                    () -> ec2.describeVolumes(request -> request.volumeIds(volume)));
        } else {
            assertEquals("available", state(volume));
            ec2.deleteVolume(request -> request.volumeId(volume));
        }
    }

    @Test
    void aFailedUpdateKeepsTheInstanceAndItsVolume() {
        String server = create(8, true);
        String volume = volume(server, DATA).volumeId();

        failedUpdate(16, true, "");

        assertEquals(server, server());
        assertEquals(InstanceStateName.RUNNING, instance(server).state().name());
        assertEquals(volume, volume(server, DATA).volumeId());
    }

    /** An update that is not rolled back replaces nothing, and the next one compares with the volume that is there. */
    @Test
    void anUpdateThatIsNotRolledBackKeepsTheVolume() {
        String server = create(8, true);
        String volume = volume(server, DATA).volumeId();
        String failsFirst = TEMPLATE.formatted(name, "", CfnStackWaits.failingResourceAfter("Server"))
                .replace("\"DependsOn\": \"Server\", ", "")
                .replace("\"Server\": {", "\"Server\": {\"DependsOn\": \"Later\", ");

        pausableUpdate(failsFirst, 16, "UPDATE_FAILED");
        pausableUpdate(TEMPLATE.formatted(name, "", ""), 16, "UPDATE_FAILED");
        pausableUpdate(TEMPLATE.formatted(name, "", ""), 8, "UPDATE_COMPLETE");

        assertEquals(server, server());
        assertEquals(volume, volume(server, DATA).volumeId());
        assertEquals("in-use", state(volume));
    }

    private void pausableUpdate(String template, int size, String status) {
        cfn.updateStack(request -> request.stackName(name).templateBody(template)
                .parameters(parameters(size, true)).disableRollback(true));
        CfnStackWaits.awaitStatus(cfn, name, status);
    }

    private String create(int size, boolean deleted) {
        cfn.createStack(request -> request.stackName(name).templateBody(TEMPLATE.formatted(name, "", ""))
                .parameters(parameters(size, deleted)));
        CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
        return server();
    }

    /** Updates the stack through a change set and returns what that said about replacing the instance. */
    private String update(int size, boolean deleted, String moreDevices, String moreResources) {
        String changeSet = "c" + System.nanoTime();
        CfnStackTestSupport.createUpdateChangeSet(cfn, name, changeSet,
                TEMPLATE.formatted(name, moreDevices, moreResources), parameters(size, deleted));
        List<String> replacement = CfnStackTestSupport.replacement(cfn, name, changeSet, "Server");
        CfnStackTestSupport.executeAndAwaitUpdate(cfn, name, changeSet);
        assertEquals(1, replacement.size(), replacement.toString());
        return replacement.getFirst();
    }

    private void failedUpdate(int size, boolean deleted, String moreDevices) {
        cfn.updateStack(request -> request.stackName(name).parameters(parameters(size, deleted)).templateBody(
                TEMPLATE.formatted(name, moreDevices, CfnStackWaits.failingResourceAfter("Server"))));
        CfnStackWaits.awaitStatus(cfn, name, "UPDATE_ROLLBACK_COMPLETE");
    }

    private static Parameter[] parameters(int size, boolean deleted) {
        return new Parameter[] {
                Parameter.builder().parameterKey("Size").parameterValue(String.valueOf(size)).build(),
                Parameter.builder().parameterKey("Delete").parameterValue(String.valueOf(deleted)).build()};
    }

    private String server() {
        return CfnStackTestSupport.physicalId(cfn, name, "Server");
    }

    private Instance instance(String id) {
        return ec2.describeInstances(request -> request.instanceIds(id)).reservations().getFirst().instances()
                .getFirst();
    }

    private Volume volume(String instanceId, String device) {
        return ec2.describeVolumes(request -> request.filters(
                        filter -> filter.name("attachment.instance-id").values(instanceId),
                        filter -> filter.name("attachment.device").values(device))).volumes().getFirst();
    }

    private String state(String volumeId) {
        return ec2.describeVolumes(request -> request.volumeIds(volumeId)).volumes().getFirst().stateAsString();
    }

    private boolean deletedOnTermination(String instanceId, String device) {
        return volume(instanceId, device).attachments().getFirst().deleteOnTermination();
    }
}
