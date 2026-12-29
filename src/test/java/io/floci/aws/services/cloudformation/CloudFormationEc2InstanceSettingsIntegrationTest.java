package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.InstanceLifecycleType;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.LicenseConfiguration;
import software.amazon.awssdk.services.ec2.model.PrivateDnsNameOptionsResponse;
import software.amazon.awssdk.services.ec2.model.VolumeAttachment;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.Association;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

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
    private SsmClient ssm;

    @BeforeEach
    void clients() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
        cleanup.register(cfn::close);
        ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, REGION);
        cleanup.register(ssm::close);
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

    /**
     * "In order for CloudFormation to update a secretsmanager dynamic reference, you must perform a stack update that
     * updates the resource containing the dynamic reference, either by updating the resource property that contains the
     * secretsmanager dynamic reference, or updating another of the resource's properties"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/dynamic-references-secretsmanager.html).
     */
    @Test
    void itsUserDataFollowsTheSecretItReadsAndNothingElseRestartsIt() {
        String name = "cfn-instance-secret";
        SecretsManagerClient secrets =
                AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, REGION);
        cleanup.register(secrets::close);
        secrets.createSecret(request -> request.name(name).secretString("first"));
        cleanup.register(() -> secrets.deleteSecret(request -> request.secretId(name)
                .forceDeleteWithoutRecovery(true)));
        String encoded = "{\"Fn::Base64\": \"echo {{resolve:secretsmanager:" + name + "}}\"}";
        String template = """
                {"Resources": {
                  "Template": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {"VersionDescription": "%%1$s",
                    "LaunchTemplateData": {"ImageId": "ami-12345678", "UserData": %1$s}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {"ImageId": "ami-12345678",
                    "UserData": %1$s, "Tags": [{"Key": "step", "Value": "%%1$s"}]}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}},
                   "TemplateId": {"Value": {"Ref": "Template"}}}}""".formatted(encoded);
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        Stack stack = CfnStackWaits.createStack(cfn, name, template.formatted("one"), "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "InstanceId");
        String templateId = CfnStackWaits.output(stack, "TemplateId");
        assertEquals(FIRST, userData(id));
        ec2.stopInstances(request -> request.instanceIds(id));
        ec2.modifyInstanceAttribute(request -> request.instanceId(id).userData(data -> data.value(
                SdkBytes.fromUtf8String("echo outside"))));
        ec2.startInstances(request -> request.instanceIds(id));
        protect(id, true);

        // The secret has the value it had, so the instance is not stopped for its user data.
        CfnStackWaits.updateStack(cfn, name, template.formatted("two"), "UPDATE_COMPLETE");
        assertEquals("ZWNobyBvdXRzaWRl", userData(id));

        protect(id, false);
        secrets.putSecretValue(request -> request.secretId(name).secretString("second"));
        assertEquals(id, CfnStackWaits.output(CfnStackWaits.updateStack(cfn, name, template.formatted("three"),
                "UPDATE_COMPLETE"), "InstanceId"));
        assertEquals(SECOND, userData(id));
        assertEquals(InstanceStateName.RUNNING, instance(id).state().name());
        assertEquals(SECOND, ec2.describeLaunchTemplateVersions(request -> request.launchTemplateId(templateId)
                .versions("$Latest")).launchTemplateVersions().getFirst().launchTemplateData().userData());
    }

    /** Whether StopInstances is refused for the instance. */
    private void protect(String id, boolean protect) {
        ec2.modifyInstanceAttribute(request -> request.instanceId(id).disableApiStop(stop -> stop.value(protect)));
    }

    @Test
    void itsKernelAndRamDiskChangeInPlaceAndGoBackWithTheStack() {
        String template = """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {"ImageId": "ami-12345678"%s}}%s},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """;
        String name = "cfn-instance-kernel";
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, name, template.formatted(
                ", \"KernelId\": \"aki-0a1b2c3d\"", ""), "CREATE_COMPLETE"), "InstanceId");
        assertKernel("aki-0a1b2c3d", null, id);

        String changed = ", \"KernelId\": \"aki-4d3c2b1a\", \"RamdiskId\": \"ari-4d3c2b1a\"";
        CfnStackWaits.updateStack(cfn, name, template.formatted(changed,
                CfnStackWaits.failingResourceAfter("Server")), "UPDATE_ROLLBACK_COMPLETE");
        assertKernel("aki-0a1b2c3d", null, id);

        Stack updated = CfnStackWaits.updateStack(cfn, name, template.formatted(changed, ""), "UPDATE_COMPLETE");
        assertEquals(id, CfnStackWaits.output(updated, "InstanceId"));
        assertKernel("aki-4d3c2b1a", "ari-4d3c2b1a", id);

        // What the template no longer gives stays.
        CfnStackWaits.updateStack(cfn, name, template.formatted("", ""), "UPDATE_COMPLETE");
        assertKernel("aki-4d3c2b1a", "ari-4d3c2b1a", id);
    }

    /** A property whose change AWS replaces the instance for, and one Floci can't honor, whose stack fails. */
    @Test
    void itIsLaunchedUnderItsLicenseConfigurationsAndInNoHostResourceGroup() {
        String template = """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {"ImageId": "ami-12345678"%s}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """;
        String licensed = ", \"LicenseSpecifications\": [{\"LicenseConfigurationArn\": \"%s\"}]";
        String licenses = "arn:aws:license-manager:us-west-2:" + ACCOUNT + ":license-configuration:";
        String license = licenses + "lic-0123456789abcdef0123456789abcdef";
        String other = licenses + "lic-fedcba9876543210fedcba9876543210";
        String name = "cfn-instance-licensed";
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, name,
                template.formatted(licensed.formatted(license)), "CREATE_COMPLETE"), "InstanceId");
        assertEquals(List.of(license), licenses(id));

        String replaced = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, name,
                template.formatted(licensed.formatted(other)), "UPDATE_COMPLETE"), "InstanceId");
        assertNotEquals(id, replaced);
        assertEquals(List.of(other), licenses(replaced));

        String grouped = ", \"HostResourceGroupArn\": \"arn:aws:resource-groups:us-west-2:" + ACCOUNT
                + ":group/hosts\"";
        assertEquals(replaced, CfnStackWaits.output(CfnStackWaits.updateStack(cfn, name, template.formatted(grouped),
                "UPDATE_ROLLBACK_COMPLETE"), "InstanceId"));
        assertEquals(InstanceStateName.RUNNING, instance(replaced).state().name());
    }

    private List<String> licenses(String instanceId) {
        return instance(instanceId).licenses().stream().map(LicenseConfiguration::licenseConfigurationArn).toList();
    }

    private void assertKernel(String kernelId, String ramdiskId, String instanceId) {
        Instance instance = instance(instanceId);
        assertEquals(kernelId, instance.kernelId());
        assertEquals(ramdiskId, instance.ramdiskId());
        assertEquals(InstanceStateName.RUNNING, instance.state().name());
    }

    @Test
    void itsHostNamesChangeInPlaceAndGoBackWithTheStack() {
        String template = """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {"ImageId": "ami-12345678"%s}}%s},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}},
                   "Name": {"Value": {"Fn::GetAtt": ["Server", "PrivateDnsName"]}}}}
                """;
        String options = ", \"PrivateDnsNameOptions\": {%s}";
        String name = "cfn-instance-host-names";
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        Stack stack = CfnStackWaits.createStack(cfn, name, template.formatted(options.formatted(
                "\"EnableResourceNameDnsAAAARecord\": \"true\""), ""), "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "InstanceId");
        assertHostNames("ip-name", false, true, id);
        String ipName = CfnStackWaits.output(stack, "Name");
        assertEquals(instance(id).privateDnsName(), ipName);

        String byId = template.formatted(options.formatted(
                "\"HostnameType\": \"resource-name\", \"EnableResourceNameDnsARecord\": true"), "%s");
        CfnStackWaits.updateStack(cfn, name, byId.formatted(CfnStackWaits.failingResourceAfter("Server")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHostNames("ip-name", false, true, id);
        assertEquals(ipName, instance(id).privateDnsName());

        stack = CfnStackWaits.updateStack(cfn, name, byId.formatted(""), "UPDATE_COMPLETE");
        assertEquals(id, CfnStackWaits.output(stack, "InstanceId"));
        assertEquals(id + ".us-west-2.compute.internal", CfnStackWaits.output(stack, "Name"));
        assertHostNames("resource-name", true, true, id);
        assertEquals(InstanceStateName.RUNNING, instance(id).state().name());

        // What the template no longer gives stays.
        CfnStackWaits.updateStack(cfn, name, template.formatted("", ""), "UPDATE_COMPLETE");
        assertHostNames("resource-name", true, true, id);
        CfnStackWaits.updateStack(cfn, name, template.formatted(options.formatted(
                "\"HostnameType\": \"host-name\""), ""), "UPDATE_ROLLBACK_COMPLETE");
        assertHostNames("resource-name", true, true, id);
    }

    @Test
    void itsVolumesAndDocumentsChangeInPlaceAndGoBackWithTheStack() {
        String template = """
                {"Resources": {
                  "Data": {"Type": "AWS::EC2::Volume", "Properties": {"AvailabilityZone": "us-west-2a", "Size": 1}},
                  "Logs": {"Type": "AWS::EC2::Volume", "Properties": {"AvailabilityZone": "us-west-2a", "Size": 1}},
                  "Setup": {"Type": "AWS::SSM::Document", "Properties": {"DocumentType": "Command", "Content": {
                    "schemaVersion": "2.2", "description": "says something",
                    "parameters": {"message": {"type": "String", "default": "none"}},
                    "mainSteps": [{"action": "aws:runShellScript", "name": "say",
                      "inputs": {"runCommand": ["echo {{ message }}"]}}]}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                    "ImageId": "ami-12345678", "AvailabilityZone": "us-west-2a"%s}}%s},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}, "Document": {"Value": {"Ref": "Setup"}},
                   "Data": {"Value": {"Ref": "Data"}}, "Logs": {"Value": {"Ref": "Logs"}}}}
                """;
        String joined = """
                , "Volumes": [%s], "SsmAssociations": [{"DocumentName": {"Ref": "Setup"},
                  "AssociationParameters": [{"Key": "message", "Value": ["%s"]}]}]""";
        String name = "cfn-instance-joins";
        cleanup.register(() -> CfnStackWaits.deleteStack(cfn, name));
        Stack stack = CfnStackWaits.createStack(cfn, name, template.formatted(joined.formatted(
                volume("Data", "/dev/sdf"), "one"), ""), "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "InstanceId");
        String document = CfnStackWaits.output(stack, "Document");
        String data = CfnStackWaits.output(stack, "Data");
        String logs = CfnStackWaits.output(stack, "Logs");
        assertEquals(Map.of(data, "/dev/sdf"), attached(id, data, logs));
        assertEquals(Map.of(document, List.of("one")), associated(id));

        String changed = template.formatted(joined.formatted(
                volume("Logs", "/dev/sdf") + ", " + volume("Data", "/dev/sdg"), "two"), "%s");
        CfnStackWaits.updateStack(cfn, name, changed.formatted(CfnStackWaits.failingResourceAfter("Server")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of(data, "/dev/sdf"), attached(id, data, logs));
        assertEquals(Map.of(document, List.of("one")), associated(id));

        stack = CfnStackWaits.updateStack(cfn, name, changed.formatted(""), "UPDATE_COMPLETE");
        assertEquals(id, CfnStackWaits.output(stack, "InstanceId"));
        assertEquals(Map.of(logs, "/dev/sdf", data, "/dev/sdg"), attached(id, data, logs));
        assertEquals(Map.of(document, List.of("two")), associated(id));

        CfnStackWaits.updateStack(cfn, name, template.formatted("", ""), "UPDATE_COMPLETE");
        assertEquals(Map.of(), attached(id, data, logs));
        assertEquals(Map.of(), associated(id));
    }

    private static String volume(String logicalId, String device) {
        return "{\"VolumeId\": {\"Ref\": \"%s\"}, \"Device\": \"%s\"}".formatted(logicalId, device);
    }

    /** The device of each of {@code volumes} that is attached to the instance. */
    private Map<String, String> attached(String id, String... volumes) {
        return ec2.describeVolumes(request -> request.volumeIds(volumes)).volumes().stream()
                .flatMap(volume -> volume.attachments().stream()).filter(each -> id.equals(each.instanceId()))
                .collect(Collectors.toMap(VolumeAttachment::volumeId, VolumeAttachment::device));
    }

    /** The {@code message} each document is associated with the instance with. */
    private Map<String, List<String>> associated(String id) {
        return ssm.listAssociations().associations().stream().filter(each -> id.equals(each.instanceId()))
                .collect(Collectors.toMap(Association::name, each -> ssm.describeAssociation(request -> request
                        .associationId(each.associationId())).associationDescription().parameters().get("message")));
    }

    private void assertHostNames(String type, boolean aRecord, boolean aaaaRecord, String id) {
        PrivateDnsNameOptionsResponse options = instance(id).privateDnsNameOptions();
        assertEquals(type, options.hostnameTypeAsString());
        assertEquals(aRecord, options.enableResourceNameDnsARecord());
        assertEquals(aaaaRecord, options.enableResourceNameDnsAAAARecord());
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
