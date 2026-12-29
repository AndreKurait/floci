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
import software.amazon.awssdk.services.ec2.model.CreateFlowLogsRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.QueryRequests.request;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Settings of a flow log that AWS refuses, with the codes and texts its evaluation suite records for
 * CreateFlowLogs, and that nothing is stored for them.
 */
@QuarkusTest
class Ec2FlowLogSettingsIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(415_500_000_000L);
    private static final String ROLE = "arn:aws:iam::000000000000:role/flow-logs-role";
    private static final String TO_BUCKET = "LogDestinationType=s3&LogDestination=arn:aws:s3:::flow-settings";
    private static final String TO_GROUP = "LogGroupName=flow-settings&DeliverLogsPermissionArn=" + ROLE;

    private String account;
    private String vpc;

    @BeforeEach
    void makeVpc() {
        account = Long.toString(ACCOUNTS.incrementAndGet());
        vpc = ec2(account, "CreateVpc", "CidrBlock", "10.61.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {S3}&TrafficType=all            | trafficType                   | all
            {S3}&ResourceType=vpc           | resourceType                  | vpc
            {S3}&DestinationOptions.FileFormat=PARQUET | destinationOptions.fileFormat | PARQUET
            {S3}&ResourceId.1=vpc-bogus     | resourceId                    | [vpc-bogus]
            {S3}&LogFormat=version srcaddr  | logFormat                     | version srcaddr
            {S3}&LogFormat=${srcaddr},${dstaddr} | logFormat                | ${srcaddr},${dstaddr}
            LogDestinationType=s3&LogDestination=flow-settings | logDestination | flow-settings
            LogDestinationType=S3&LogDestination=arn:aws:s3:::flow-settings | logDestinationType | S3
            {CWL}&TagFieldSpecification.1.ResourceType=instance&TagFieldSpecification.1.TagKey.1= \
                                            | tagFieldSpecifications.1.member.tagKeys | []
            {CWL}&TagFieldSpecification.1.ResourceType=instance&TagFieldSpecification.1.TagKey.1={129} \
                                            | tagFieldSpecifications.1.member.tagKeys | [{129}]
            """)
    void aMemberThatIsNotOfItsFormIsRefused(String asked, String member, String value) {
        assertRefused(asked, "InvalidParameterValue", "1 validation error detected: Value '"
                + filled(value) + "' at '" + member + "' has an invalid format");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {S3}&MaxAggregationInterval=300 | Invalid Flow Log Max Aggregation Interval.
            LogGroupName=flows | DeliverLogsPermissionArn can't be empty if LogDestinationType is cloud-watch-logs.
            LogDestinationType=cloud-watch-logs&LogGroupName=flows \
                    | DeliverLogsPermissionArn can't be empty if LogDestinationType is cloud-watch-logs.
            LogDestinationType=cloud-watch-logs&LogDestination=arn:aws:s3:::absent&DeliverLogsPermissionArn={ROLE} \
                    | Invalid cloud-watch-logs destination: arn:aws:s3:::absent
            {CWL}&DestinationOptions.FileFormat=parquet \
                    | DestinationOptions is not supported when LogDestinationType is cloud-watch-logs
            LogDestinationType=s3 | LogDestination can't be empty if LogGroupName is not provided.
            {S3}&LogGroupName=flows | Please only provide LogGroupName or only provide LogDestination.
            {S3}&DeliverLogsPermissionArn={ROLE} | DeliverLogsPermissionArn is not applicable for s3 delivery
            {S3}&LogFormat=${version} ${unknown-field} | Unknown fields provided: 'unknown-field'
            {S3}&LogFormat=${srcAddr} ${dstaddr} | Unknown fields provided: 'srcAddr'
            {S3}&LogFormat=${foo} ${version} ${bar} | Unknown fields provided: 'bar', 'foo'
            LogDestinationType=kinesis-data-firehose&LogGroupName=flows \
                    | LogDestination type must be cloud-watch-logs if LogGroupName is provided.
            LogDestinationType=kinesis-data-firehose&LogDestination=arn:aws:s3:::absent \
                    | Invalid Kinesis Data Firehose LogDestination: arn:aws:s3:::absent
            LogDestinationType=kinesis-data-firehose&LogDestination={STREAM}&DestinationOptions.FileFormat=parquet \
                    | DestinationOptions is not supported when LogDestinationType is kinesis-data-firehose
            LogDestinationType=kinesis-data-firehose&LogDestination={STREAM}&DeliverLogsPermissionArn={ROLE} \
                    | When providing a role for cross-account delivery, both the DeliverLogsPermissionArn and \
            DeliverCrossAccountRole fields must be set.
            LogDestinationType=kinesis-data-firehose&\
            LogDestination=arn:aws:firehose:eu-west-1:000000000000:deliverystream/absent \
                    | Invalid Kinesis Data Firehose LogDestination \
            arn:aws:firehose:eu-west-1:000000000000:deliverystream/absent. Cross-region delivery not supported.
            """)
    void settingsThatDoNotGoTogetherAreRefused(String asked, String message) {
        assertRefused(asked, "InvalidParameter", message.replaceAll("\\s+", " "));
    }

    /** AWS answers {@code InvalidVpcId.NotFound} to this request, though it has no role either. */
    @Test
    void aVpcThatIsNotThereIsNamedBeforeTheMissingRole() {
        assertRefused("ResourceId.1=vpc-0123456789abcdef0&LogGroupName=flows", "InvalidVpcId.NotFound",
                "Unknown resource vpc-0123456789abcdef0");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {S3}&LogFormat=${srcaddr} ${srcaddr}
            {S3}&LogFormat=${srcaddr} ${tgw-id}
            {S3}&LogFormat=${version} ${ecs-task-id} ${reject-reason} ${eks-pod-name}&MaxAggregationInterval=60
            {S3}&DestinationOptions.FileFormat=parquet
            {CWL}&TagFieldSpecification.1.ResourceType=instance&TagFieldSpecification.1.TagKey.1={128}
            LogDestination=arn:aws:logs:us-east-1:000000000000:log-group:flows&DeliverLogsPermissionArn={ROLE}
            """)
    void aSettingAwsTakesIsTaken(String asked) {
        String made = send(asked, 200).getString("CreateFlowLogsResponse.flowLogIdSet.item");

        assertEquals(List.of(made), flowLogs());
    }

    @Test
    void aRefusedSettingFailsTheStack() {
        try (CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), account,
                Region.US_EAST_1)) {
            CfnStackWaits.createStack(cloudFormation, "flow-settings", """
                    {"Resources": {"Flow": {"Type": "AWS::EC2::FlowLog", "Properties": {
                      "ResourceId": "%s", "ResourceType": "VPC", "TrafficType": "ALL",
                      "LogGroupName": "flow-settings"}}}}""".formatted(vpc), "ROLLBACK_COMPLETE");

            assertTrue(cloudFormation.describeStackEvents(request -> request.stackName("flow-settings")).stackEvents()
                    .stream().anyMatch(event -> event.resourceStatusReason() != null && event.resourceStatusReason()
                            .contains("DeliverLogsPermissionArn can't be empty")));
        }
        assertEquals(List.of(), flowLogs());
    }

    @Test
    void theSdkReadsTheRefusal() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            CreateFlowLogsRequest asked = CreateFlowLogsRequest.builder().resourceIds(vpc).resourceType("VPC")
                    .trafficType("ALL").logGroupName("flow-settings").build();

            assertAwsError("InvalidParameter", 400, () -> client.createFlowLogs(asked));
        }
    }

    private void assertRefused(String asked, String code, String message) {
        XmlPath refused = send(asked, 400);

        assertEquals(code, refused.getString("Response.Errors.Error.Code"));
        assertEquals(message, refused.getString("Response.Errors.Error.Message"));
        assertEquals(List.of(), flowLogs());
    }

    private List<String> flowLogs() {
        return ec2(account, "DescribeFlowLogs").getList("DescribeFlowLogsResponse.flowLogSet.item.flowLogId");
    }

    /** A request for the test's VPC with the members {@code asked} names, over those it leaves out. */
    private XmlPath send(String asked, int status) {
        Map<String, String> members = new LinkedHashMap<>(
                Map.of("ResourceId.1", vpc, "ResourceType", "VPC", "TrafficType", "ALL"));
        members.putAll(params(filled(asked)));
        return request(account, "ec2", "CreateFlowLogs").formParams(members).post("/").then().statusCode(status)
                .extract().xmlPath();
    }

    private String filled(String text) {
        return text.replace("{S3}", TO_BUCKET).replace("{CWL}", TO_GROUP).replace("{ROLE}", ROLE)
                .replace("{STREAM}", "arn:aws:firehose:us-east-1:000000000000:deliverystream/absent")
                .replace("{128}", "t".repeat(128)).replace("{129}", "t".repeat(129));
    }
}
