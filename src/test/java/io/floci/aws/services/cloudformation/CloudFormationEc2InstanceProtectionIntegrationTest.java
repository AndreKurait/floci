package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.Volume;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code DisableApiTermination} and {@code PropagateTagsToVolumeOnCreation} of an
 * {@code AWS::EC2::Instance} through the AWS SDK: a create sets the protection and tags the
 * volumes, TerminateInstances and a stack delete refuse the protected instance, and an update that
 * drops the property lifts the protection on the same instance. The protections its launch template
 * gives hold as well.
 */
@QuarkusTest
class CloudFormationEc2InstanceProtectionIntegrationTest {

    private static final Region REGION = Region.of("ap-southeast-2");
    private static final String PROTECTED = """
            ,"DisableApiTermination": true, "PropagateTagsToVolumeOnCreation": true""";

    private final String stackName = "cfn-ec2-protect-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private String stackId;
    private String protectedInstanceId;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", REGION);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", REGION);
    }

    @AfterEach
    void cleanUp() {
        try {
            if (protectedInstanceId != null) {
                ec2.modifyInstanceAttribute(request -> request.instanceId(protectedInstanceId)
                        .disableApiTermination(value -> value.value(false)));
            }
            if (stackId != null) {
                CfnStackWaits.deleteStack(cfn, stackId);
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void theProtectionAndTheVolumeTagsFollowTheTemplate() {
        Stack created = CfnStackWaits.createStack(cfn, stackName, template(PROTECTED), "CREATE_COMPLETE");
        stackId = created.stackId();
        String id = CfnStackWaits.output(created, "InstanceId");
        protectedInstanceId = id;

        assertTrue(protectedAgainstTermination(id));
        Volume root = ec2.describeVolumes(request -> request.volumeIds(rootVolumeId(id))).volumes().getFirst();
        assertTrue(root.tags().stream().anyMatch(tag -> "team".equals(tag.key()) && "blue".equals(tag.value())),
                root.tags().toString());
        Ec2Exception refused = assertThrows(Ec2Exception.class,
                () -> ec2.terminateInstances(request -> request.instanceIds(id)));
        assertEquals("OperationNotPermitted", refused.awsErrorDetails().errorCode());
        assertFalse(ending(describe(id)), describe(id).state().nameAsString());

        Stack updated = CfnStackWaits.updateStack(cfn, stackName, template(""), "UPDATE_COMPLETE");

        assertEquals(id, CfnStackWaits.output(updated, "InstanceId"));
        assertFalse(protectedAgainstTermination(id));
    }

    @Test
    void aStackDeleteWaitsForTheProtectionToBeLifted() {
        Stack created = CfnStackWaits.createStack(cfn, stackName, template(PROTECTED), "CREATE_COMPLETE");
        stackId = created.stackId();
        String id = CfnStackWaits.output(created, "InstanceId");
        protectedInstanceId = id;

        cfn.deleteStack(request -> request.stackName(stackName));
        CfnStackWaits.awaitStatus(cfn, stackId, "DELETE_FAILED");
        assertFalse(ending(describe(id)), describe(id).state().nameAsString());

        ec2.modifyInstanceAttribute(request -> request.instanceId(id)
                .disableApiTermination(value -> value.value(false)));
        cfn.deleteStack(request -> request.stackName(stackId));
        CfnStackWaits.awaitStatus(cfn, stackId, "DELETE_COMPLETE");
        stackId = null;
        protectedInstanceId = null;
    }

    @Test
    void theProtectionsOfItsLaunchTemplateHoldForTheInstance() {
        String body = """
                {"Resources": {
                  "Template": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {"LaunchTemplateData": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.micro", "DisableApiTermination": true,
                    "DisableApiStop": true}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {"LaunchTemplate": {
                    "LaunchTemplateId": {"Ref": "Template"},
                    "Version": {"Fn::GetAtt": ["Template", "LatestVersionNumber"]}}}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """;
        Stack created = CfnStackWaits.createStack(cfn, stackName, body, "CREATE_COMPLETE");
        stackId = created.stackId();
        String id = CfnStackWaits.output(created, "InstanceId");
        protectedInstanceId = id;

        assertTrue(protectedAgainstTermination(id));
        for (Runnable end : List.<Runnable>of(() -> ec2.terminateInstances(request -> request.instanceIds(id)),
                () -> ec2.stopInstances(request -> request.instanceIds(id)))) {
            Ec2Exception refused = assertThrows(Ec2Exception.class, end::run);
            assertEquals("OperationNotPermitted", refused.awsErrorDetails().errorCode());
        }
        assertEquals("running", describe(id).state().nameAsString());

        ec2.modifyInstanceAttribute(request -> request.instanceId(id).disableApiStop(value -> value.value(false)));
    }

    private boolean protectedAgainstTermination(String instanceId) {
        return ec2.describeInstanceAttribute(request -> request.instanceId(instanceId)
                .attribute(InstanceAttributeName.DISABLE_API_TERMINATION)).disableApiTermination().value();
    }

    private static boolean ending(Instance instance) {
        return Set.of("shutting-down", "terminated").contains(instance.state().nameAsString());
    }

    private String rootVolumeId(String instanceId) {
        return describe(instanceId).blockDeviceMappings().getFirst().ebs().volumeId();
    }

    private Instance describe(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId))
                .reservations().getFirst().instances().getFirst();
    }

    private static String template(String instanceProperties) {
        return """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                  "ImageId": "ami-12345678", "InstanceType": "t3.micro",
                  "Tags": [{"Key": "team", "Value": "blue"}]%s}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """.formatted(instanceProperties);
    }
}
