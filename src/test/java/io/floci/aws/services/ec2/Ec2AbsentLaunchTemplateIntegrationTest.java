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

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.dryRun;
import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.QueryRequests.request;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Launch templates and versions that are not there, or whose name or version cannot exist, with the codes and texts
 * AWS's evaluation suite records for the calls that name them.
 */
@QuarkusTest
class Ec2AbsentLaunchTemplateIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(415_700_000_000L);
    private static final String LAUNCH = "MinCount=1&MaxCount=1&LaunchTemplate.";
    private static final String TEMPLATE_OF_FLEET = "LaunchTemplateConfigs.1.LaunchTemplateSpecification.";
    private static final String FLEET = "Type=instant&TargetCapacitySpecification.TotalTargetCapacity=1"
            + "&TargetCapacitySpecification.DefaultTargetCapacityType=on-demand&" + TEMPLATE_OF_FLEET;

    private String account;
    private String template;

    @BeforeEach
    void aTemplateInAnAccountOfItsOwn() {
        account = Long.toString(ACCOUNTS.incrementAndGet());
        template = ec2(account, "CreateLaunchTemplate", "LaunchTemplateName", "web",
                "LaunchTemplateData.ImageId", "ami-amazonlinux2023", "LaunchTemplateData.InstanceType", "t3.micro")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DescribeLaunchTemplateVersions |
            CreateLaunchTemplateVersion    | LaunchTemplateData.InstanceType=t3.small&
            ModifyLaunchTemplate           | SetDefaultVersion=1&
            DeleteLaunchTemplate           |
            RunInstances                   | {LAUNCH}
            CreateFleet                    | {FLEET}Version=1&{OF_FLEET}
            """)
    void anAbsentTemplateIsNamed(String action, String others) {
        String asked = others == null ? "" : spelledOut(others);

        assertRefused(action, asked + "LaunchTemplateId=lt-0abc", "InvalidLaunchTemplateId.NotFound",
                "The specified launch template, with template ID lt-0abc, does not exist.");
        assertRefused(action, asked + "LaunchTemplateName=web-2", "InvalidLaunchTemplateName.NotFoundException",
                "The specified launch template, with template name web-2, does not exist.");
        assertRefused(action, asked + "LaunchTemplateName=web server", "InvalidLaunchTemplateName.MalformedException",
                "A launch template name must be between 3 and 128 characters, and may contain letters, numbers, and "
                        + "the following characters: - ( ) . / _.");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DescribeLaunchTemplateVersions | LaunchTemplateId={ID}&LaunchTemplateVersion.1=1&LaunchTemplateVersion.2=
            RunInstances                   | {LAUNCH}LaunchTemplateId={ID}&LaunchTemplate.Version=
            RunInstances                   | {LAUNCH}LaunchTemplateName=web&LaunchTemplate.Version=
            CreateFleet                    | {FLEET}LaunchTemplateId={ID}&{OF_FLEET}Version=
            """)
    void anAbsentVersionIsNamedWithItsTemplate(String action, String others) {
        String asked = spelledOut(others);

        assertRefused(action, asked + "99", "InvalidLaunchTemplateId.VersionNotFound",
                "Could not find the specified version 99 for the launch template with ID " + template + ".");
        for (String malformed : List.of("latest", "$latest", "v1", "9".repeat(20))) {
            assertRefused(action, asked + malformed, "InvalidParameterValue", "Invalid launch template version: either "
                    + "'$Default', '$Latest', or a numeric version are allowed.");
        }
        assertEquals("", ec2(account, "DescribeInstances").getString("DescribeInstancesResponse.reservationSet"));
    }

    @Test
    void theCallsThatChangeATemplateHaveTextsOfTheirOwn() {
        assertRefused("CreateLaunchTemplateVersion", "LaunchTemplateId=" + template + "&SourceVersion=7"
                        + "&LaunchTemplateData.InstanceType=t3.small", "InvalidLaunchTemplateId.VersionNotFound",
                "Launch template version does not exist.");
        assertRefused("ModifyLaunchTemplate", "LaunchTemplateId=" + template + "&SetDefaultVersion=999",
                "InvalidLaunchTemplateId.VersionNotFound",
                "The launch template version 999 is not found for the specified launch template.");
        assertRefused("DescribeLaunchTemplateVersions", "LaunchTemplateId=" + template + "&LaunchTemplateVersion.1=",
                "MissingParameter", "The launch template version number cannot be empty.");

        XmlPath kept = ec2(account, "DescribeLaunchTemplates");
        assertEquals("1", kept.getString("DescribeLaunchTemplatesResponse.launchTemplates.item.latestVersionNumber"));
        assertEquals("1", kept.getString("DescribeLaunchTemplatesResponse.launchTemplates.item.defaultVersionNumber"));
    }

    @Test
    void aVersionNumberNeedsATemplate() {
        assertRefused("DescribeLaunchTemplateVersions", "LaunchTemplateVersion.1=$Latest&LaunchTemplateVersion.2=1",
                "InvalidParameterValue", "To describe the launch template data for all your launch templates, for "
                        + "‘--versions’ specify ‘$Latest’, ‘$Default’, or both, and omit ‘--launch-template-id’, "
                        + "‘--launch-template-name’, and version numbers. To describe the launch template data for a "
                        + "specific launch template, specify ‘--launch-template-id’ or ‘--launch-template-name’, and "
                        + "for ‘--versions’ specify one or more of the following values: ‘$Latest’, ‘$Default’, or one "
                        + "or more version numbers.");

        assertEquals(template, ec2(account, "DescribeLaunchTemplateVersions", "LaunchTemplateVersion.1", "$Latest")
                .getString("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateId"));
    }

    /** RunInstances takes the default version where none is given. */
    @Test
    void aFleetNeedsAVersion() {
        String asked = FLEET + "LaunchTemplateId=" + template;

        assertRefused("CreateFleet", asked, "MissingParameter",
                "Version in LaunchTemplateSpecification is missing.");
        dryRun(account, "CreateFleet", asked).then().statusCode(412);
        ec2(account, "RunInstances", "MinCount", "1", "MaxCount", "1", "LaunchTemplate.LaunchTemplateId", template);
    }

    @Test
    void aStackAndTheSdkReadTheSame() {
        String message = "Could not find the specified version 5 for the launch template with ID " + template + ".";
        try (CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), account,
                Region.US_EAST_1);
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            CfnStackWaits.createStack(cloudFormation, "absent-version", """
                    {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                      "LaunchTemplate": {"LaunchTemplateId": "%s", "Version": "5"}}}}}""".formatted(template),
                    "ROLLBACK_COMPLETE");

            assertTrue(cloudFormation.describeStackEvents(asked -> asked.stackName("absent-version")).stackEvents()
                    .stream().anyMatch(event -> event.resourceStatusReason() != null
                            && event.resourceStatusReason().contains(message)));
            assertAwsError("InvalidLaunchTemplateId.VersionNotFound", 400, message, () -> client.runInstances(asked ->
                    asked.minCount(1).maxCount(1)
                            .launchTemplate(from -> from.launchTemplateId(template).version("5"))));
        }
    }

    private String spelledOut(String asked) {
        return asked.replace("{LAUNCH}", LAUNCH).replace("{FLEET}", FLEET).replace("{OF_FLEET}", TEMPLATE_OF_FLEET)
                .replace("{ID}", template);
    }

    private void assertRefused(String action, String asked, String code, String message) {
        XmlPath refused = request(account, "ec2", action).formParams(params(asked)).post("/").then().statusCode(400)
                .extract().xmlPath();

        assertEquals(code, refused.getString("Response.Errors.Error.Code"), asked);
        assertEquals(message, refused.getString("Response.Errors.Error.Message"), asked);
    }
}
