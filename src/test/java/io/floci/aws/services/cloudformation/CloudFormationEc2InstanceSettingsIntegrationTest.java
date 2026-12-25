package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.InstanceLifecycleType;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a stack's {@code AWS::EC2::Instance} is launched with and has changed in place. */
@QuarkusTest
class CloudFormationEc2InstanceSettingsIntegrationTest {

    private static final String ACCOUNT = "555566668177";
    private static final Region REGION = Region.US_WEST_2;
    /** "echo first" and "echo second". */
    private static final String FIRST = "ZWNobyBmaXJzdA==";
    private static final String SECOND = "ZWNobyBzZWNvbmQ=";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private CloudFormationClient cfn;

    @BeforeEach
    void clients() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
        cleanup.register(cfn::close);
    }

    @Test
    void theSettingsOfItsLaunchTemplateApplyWhereItDeclaresNone() {
        String template = """
                {"Resources": {
                  "Template": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {"LaunchTemplateData": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.small", "UserData": {"Fn::Base64": "echo first"},
                    "InstanceInitiatedShutdownBehavior": "terminate", "InstanceMarketOptions": {"MarketType": "spot"},
                    "Placement": {"AvailabilityZone": "us-west-2c"}}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {%s"LaunchTemplate": {
                    "LaunchTemplateId": {"Ref": "Template"},
                    "Version": {"Fn::GetAtt": ["Template", "LatestVersionNumber"]}}}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """;
        String name = "cfn-instance-settings";
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, name, template.formatted(""),
                "CREATE_COMPLETE"), "InstanceId");
        Instance launched = instance(id);
        assertEquals(InstanceLifecycleType.SPOT, launched.instanceLifecycle());
        assertEquals("us-west-2c", launched.placement().availabilityZone());
        assertEquals(FIRST, userData(id));
        assertEquals("terminate", ec2.describeInstanceAttribute(request -> request.instanceId(id)
                .attribute(InstanceAttributeName.INSTANCE_INITIATED_SHUTDOWN_BEHAVIOR))
                .instanceInitiatedShutdownBehavior().value());

        String own = "\"UserData\": {\"Fn::Base64\": \"echo second\"}, ";
        assertEquals(id, CfnStackWaits.output(CfnStackWaits.updateStack(cfn, name, template.formatted(own),
                "UPDATE_COMPLETE"), "InstanceId"));
        assertEquals(SECOND, userData(id));
        CfnStackWaits.updateStack(cfn, name, template.formatted(""), "UPDATE_COMPLETE");
        assertEquals(FIRST, userData(id));
    }

    private Instance instance(String id) {
        return ec2.describeInstances(request -> request.instanceIds(id)).reservations().getFirst().instances()
                .getFirst();
    }

    private String userData(String id) {
        return ec2.describeInstanceAttribute(request -> request.instanceId(id)
                .attribute(InstanceAttributeName.USER_DATA)).userData().value();
    }
}
