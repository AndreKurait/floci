package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateLaunchTemplateRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.services.ec2.Ec2QueryCalls.dryRun;
import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.QueryRequests.request;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Values of a launch template that AWS refuses, with the codes and texts its evaluation suite records for
 * CreateLaunchTemplate and CreateLaunchTemplateVersion, and that nothing is stored for them.
 */
@QuarkusTest
class Ec2LaunchTemplateValuesIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(415_600_000_000L);
    private static final String CREATED = "CreateLaunchTemplateResponse.launchTemplate.launchTemplateId";
    private static final String VERSION =
            "DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData";

    private String account;

    @BeforeEach
    void newAccount() {
        account = Long.toString(ACCOUNTS.incrementAndGet());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            MetadataOptions.HttpTokens=mandatory     | mandatory | http-tokens | ‘optional’ or ‘required’
            MetadataOptions.HttpEndpoint=Enabled     | Enabled | http-endpoint | ‘enabled’ or ‘disabled’
            MetadataOptions.HttpProtocolIpv6=on      | on | http-protocol-ipv6 | ‘enabled’ or ‘disabled’
            PrivateDnsNameOptions.HostnameType=instance-name \
                                    | instance-name | host-name-type | ‘ip-name’ or ‘resource-name’
            MaintenanceOptions.AutoRecovery=disable  | disable | auto-recovery | ‘default’ or ‘disabled’
            {ATTRIBUTES}.InstanceGeneration.1=next   | next | instance-generation | ‘current’ or ‘previous’
            {ATTRIBUTES}.BurstablePerformance=sometimes \
                                    | sometimes | burstable-performance | ‘included’, ‘required’, or ‘excluded’
            {ATTRIBUTES}.BareMetal=include | include | bare-metal | ‘included’, ‘required’, or ’excluded’
            {ATTRIBUTES}.AcceleratorManufacturer.1=NVIDIA \
                    | NVIDIA | accelerator-manufacturer | ‘nvidia’, ‘amd’, ‘amazon-web-services’, or ‘xilinx’
            {ATTRIBUTES}.AcceleratorName.1=t5 | t5 | accelerator-name \
                    | ‘a100’, ‘v100’, ‘k80’, ‘t4’, ‘m60’, ‘radeon-pro-v520’, ‘vu9p’, ‘inferentia’ or ‘k520’
            """)
    void aValueThatIsNoneOfAFewIsRefused(String asked, String value, String option, String valid) {
        assertRefused(asked, "InvalidParameterValue",
                "A value of ‘" + value + "’ is not valid for " + option + ". Valid values are " + valid + ".");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            CpuOptions.AmdSevSnp=Enabled | InvalidParameterValue \
                    | A value of 'Enabled' is not valid for AmdSevSnp. Valid values: enabled,disabled
            CpuOptions.NestedVirtualization=required | InvalidParameterValue \
                    | A value of 'required' is not valid for Nested Virtualization
            {ATTRIBUTES}.ExcludedInstanceType.1=m5a_large | InvalidParameterValue \
                    | The value 'm5a_large' is not valid for InstanceRequirements.ExcludedInstanceTypes. Specify one \
            instance type only.
            {ATTRIBUTES}.AllowedInstanceType.1=m5.**************************** | InvalidParameterValue \
                    | The value 'm5.****************************' is not valid for \
            InstanceRequirements.AllowedInstanceTypes. Specify one instance type only.
            ImageId=None | InvalidAMIID.Malformed \
                    | The image ID 'None' is not valid. The expected format is ami-xxxxxxxx or ami-xxxxxxxxxxxxxxxxx.
            UserData=#!/bin/sh | InvalidUserData.Malformed | Invalid BASE64 encoding of user data.
            AssociatePublicIpAddress=true | UnknownParameter \
                    | The parameter AssociatePublicIpAddress is not recognized
            LaunchTemplateData.ImageId=ami-12345678 | UnknownParameter \
                    | The parameter LaunchTemplateData is not recognized
            Placement.AvailabilityZone=us-east-1a&Placement.AvailabilityZoneId=use1-az1 | InvalidParameterCombination \
                    | You cannot specify a value for AvailabilityZone and AvailabilityZoneId in the same request. \
            Specify either a AvailabilityZoneId or an AvailabilityZone and try again.
            """)
    void aMalformedMemberIsRefused(String asked, String code, String message) {
        assertRefused(asked, code, message.replaceAll("\\s+", " "));
    }

    @Test
    void aListOfMoreThan400InstanceTypesIsRefused() {
        String most = IntStream.rangeClosed(1, 400)
                .mapToObj("InstanceRequirements.AllowedInstanceType.%d=c5.*"::formatted)
                .collect(Collectors.joining("&", "InstanceRequirements.VCpuCount.Min=1"
                        + "&InstanceRequirements.MemoryMiB.Min=512&", ""));

        assertRefused(most + "&InstanceRequirements.AllowedInstanceType.401=c5.*", "InvalidParameterValue",
                "AllowedInstanceTypes contains more than the maximum allowed number of items (400).");
        create("most", most, 200);
    }

    @Test
    void aDescriptionHasAtMost255Characters() {
        XmlPath refused = send("CreateLaunchTemplate", Map.of("LaunchTemplateName", "described",
                "VersionDescription", "d".repeat(256)), "InstanceType=t3.micro", 400);

        assertEquals("InvalidParameterValue", refused.getString("Response.Errors.Error.Code"));
        assertEquals("Launch template version description must be less than 256 characters.",
                refused.getString("Response.Errors.Error.Message"));
        String template = send("CreateLaunchTemplate", Map.of("LaunchTemplateName", "described",
                "VersionDescription", "d".repeat(255)), "InstanceType=t3.micro", 200).getString(CREATED);
        send("CreateLaunchTemplateVersion", Map.of("LaunchTemplateId", template,
                "VersionDescription", "d".repeat(256)), "InstanceType=t3.small", 400);
    }

    @ParameterizedTest
    @CsvSource({"lt", "web server", "web:v1", "{129}"})
    void aMalformedNameIsRefused(String name) {
        XmlPath refused = create(name.replace("{129}", "n".repeat(129)), "InstanceType=t3.micro", 400);

        assertEquals("InvalidLaunchTemplateName.MalformedException", refused.getString("Response.Errors.Error.Code"));
        assertEquals("A launch template name must be between 3 and 128 characters, and may contain letters, numbers, "
                + "and the following characters: - ( ) . / _.", refused.getString("Response.Errors.Error.Message"));
    }

    /** AWS stores these, with a warning at most, and refuses the launch. The last ones are documented. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            InstanceType=t3.colossal                             | instanceType                      | t3.colossal
            Placement.Tenancy=shared                             | placement.tenancy                 | shared
            InstanceMarketOptions.MarketType=Spot                | instanceMarketOptions.marketType  | Spot
            ImageId=resolve:ssm:/images/web                      | imageId                 | resolve:ssm:/images/web
            ImageId=ami-amazonlinux2023                          | imageId                 | ami-amazonlinux2023
            CpuOptions.NestedVirtualization=enabled              | cpuOptions.nestedVirtualization   | enabled
            CpuOptions.AmdSevSnp=enabled                         | cpuOptions.amdSevSnp              | enabled
            {ATTRIBUTES}.AcceleratorManufacturer.1=habana \
                    | instanceRequirements.acceleratorManufacturerSet.item | habana
            {ATTRIBUTES}.AcceleratorName.1=trainium2 | instanceRequirements.acceleratorNameSet.item | trainium2
            """)
    void aValueAwsStoresIsStored(String asked, String member, String value) {
        String template = create("stored", asked, 200).getString(CREATED);

        assertEquals(value, ec2(account, "DescribeLaunchTemplateVersions", "LaunchTemplateId", template)
                .getString(VERSION + "." + member));
    }

    /** AWS answers a dry run before it looks at the values, but not before it knows the members. */
    @Test
    void aDryRunRefusesAnUnknownMemberAlone() {
        dryRun(account, "CreateLaunchTemplate", "LaunchTemplateName=dry&LaunchTemplateData.ImageId=None")
                .then().statusCode(412);
        dryRun(account, "CreateLaunchTemplate", "LaunchTemplateName=dry&LaunchTemplateData.Image=ami-12345678")
                .then().statusCode(400);
    }

    @Test
    void aLaunchRefusesNestedVirtualizationThatIsNeitherOnNorOff() {
        XmlPath refused = request(account, "ec2", "RunInstances").formParams(params("ImageId=ami-amazonlinux2023"
                        + "&MinCount=1&MaxCount=1&InstanceType=t3.micro&CpuOptions.NestedVirtualization=Enabled"))
                .post("/").then().statusCode(400).extract().xmlPath();

        assertEquals("InvalidParameterValue", refused.getString("Response.Errors.Error.Code"));
        assertEquals("The value specified for Nested Virtualization in CpuOptions is not valid. Specify a valid value "
                + "and try again.", refused.getString("Response.Errors.Error.Message"));
    }

    @Test
    void aRefusedValueFailsTheStack() {
        try (CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), account,
                Region.US_EAST_1)) {
            CfnStackWaits.createStack(cloudFormation, "template-values", """
                    {"Resources": {"Template": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {
                      "LaunchTemplateData": {"InstanceType": "t3.micro",
                        "MaintenanceOptions": {"AutoRecovery": "disable"}}}}}}""", "ROLLBACK_COMPLETE");

            assertTrue(cloudFormation.describeStackEvents(asked -> asked.stackName("template-values")).stackEvents()
                    .stream().anyMatch(event -> event.resourceStatusReason() != null && event.resourceStatusReason()
                            .contains("A value of ‘disable’ is not valid for auto-recovery.")));
        }
        assertEquals(List.of(), templates());
    }

    @Test
    void theSdkReadsTheRefusal() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            CreateLaunchTemplateRequest asked = CreateLaunchTemplateRequest.builder().launchTemplateName("sdk")
                    .launchTemplateData(data -> data.maintenanceOptions(options -> options.autoRecovery("disable")))
                    .build();

            assertAwsError("InvalidParameterValue", 400, "A value of ‘disable’ is not valid for auto-recovery. Valid "
                    + "values are ‘default’ or ‘disabled’.", () -> client.createLaunchTemplate(asked));
        }
    }

    /** Asks for a template and for a version of one that is there; neither is made. */
    private void assertRefused(String asked, String code, String message) {
        XmlPath refused = create("refused", asked, 400);

        assertEquals(code, refused.getString("Response.Errors.Error.Code"));
        assertEquals(message, refused.getString("Response.Errors.Error.Message"));
        assertEquals(List.of(), templates());

        String template = create("kept", "InstanceType=t3.micro", 200).getString(CREATED);
        XmlPath refusedVersion = send("CreateLaunchTemplateVersion", Map.of("LaunchTemplateId", template), asked, 400);
        assertEquals(message, refusedVersion.getString("Response.Errors.Error.Message"));
        assertEquals("1", ec2(account, "DescribeLaunchTemplates")
                .getString("DescribeLaunchTemplatesResponse.launchTemplates.item.latestVersionNumber"));
        ec2(account, "DeleteLaunchTemplate", "LaunchTemplateId", template);
    }

    private List<String> templates() {
        return ec2(account, "DescribeLaunchTemplates")
                .getList("DescribeLaunchTemplatesResponse.launchTemplates.item.launchTemplateId");
    }

    private XmlPath create(String name, String data, int status) {
        return send("CreateLaunchTemplate", Map.of("LaunchTemplateName", name), data, status);
    }

    /** A request with the members of the template data {@code data} names, each without its prefix. */
    private XmlPath send(String action, Map<String, String> others, String data, int status) {
        Map<String, String> members = new LinkedHashMap<>(others);
        params(data.replace("{ATTRIBUTES}", "InstanceRequirements.VCpuCount.Min=1"
                + "&InstanceRequirements.MemoryMiB.Min=512&InstanceRequirements"))
                .forEach((member, value) -> members.put("LaunchTemplateData." + member, value));
        return request(account, "ec2", action).formParams(members).post("/").then().statusCode(status)
                .extract().xmlPath();
    }
}
