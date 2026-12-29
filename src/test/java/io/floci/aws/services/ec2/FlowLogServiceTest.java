package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FlowLogServiceTest {

    private FlowLogService flowLogService;

    @BeforeEach
    void setUp() {
        flowLogService = serviceCallingAs("000000000000");
    }

    /** A service whose EC2 dependency resolves the caller to {@code accountId}. */
    private FlowLogService serviceCallingAs(String accountId) {
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(ec2Service.callerAccountId()).thenReturn(accountId);
        when(ec2Service.describeInstances(any(), any(), anyMap())).thenReturn(List.of());
        when(ec2Service.endpointNetworkInterfaces(any())).thenReturn(List.of());
        return new FlowLogService(ec2Service, mock(FlowLogBucketAccess.class), new InMemoryStorage<>());
    }

    @Test
    void createFlowLogRecordsTheCallingAccountNotTheDefault() {
        // The account lands in the delivered record's account-id field and in the S3 key prefix
        // (AWSLogs/{account}/vpcflowlogs/...), so a flow log created by a non-default caller must
        // carry that caller. Before issue #3775 this was pinned to the configured default account.
        FlowLog fl = serviceCallingAs("444444444444").createFlowLog("us-east-1", "vpc-123", "VPC",
                "ALL", "s3", "arn:aws:s3:::flow-bucket", null, null, 600);

        assertEquals("444444444444", fl.getAccountId());
    }

    @Test
    void aFlowLogThatNamesTheDefaultAccountIsDeliveredForTheAccountThatHasIt() {
        AccountAwareStorageBackend<FlowLog> store = AccountAwareStorageBackend.inMemory("000000000000");
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(ec2Service.callerAccountId()).thenReturn("000000000000");
        FlowLogBucketAccess bucketAccess = mock(FlowLogBucketAccess.class);
        FlowLogService service = new FlowLogService(ec2Service, bucketAccess, store);
        FlowLog created = service.createFlowLog("us-east-1", "vpc-123", "VPC", "ALL", "s3",
                "arn:aws:s3:::flow-bucket", null, null, 600);
        store.delete(created.getFlowLogId());
        store.putForAccount("444444444444", created.getFlowLogId(), created);
        when(ec2Service.describeInstances(any(), any(), anyMap())).thenReturn(List.of(reservation("us-east-1")));

        service.generateForAll();

        verify(bucketAccess).write(ofBucket("flow-bucket"), contains("AWSLogs/444444444444/"), any());
    }

    @Test
    void deleteFlowLogsIsScopedToTheRequestRegion() {
        FlowLog fl = flowLogService.createFlowLog("us-east-1", "vpc-123", "VPC", "ALL",
                "s3", "arn:aws:s3:::flow-bucket", null, null, 600);

        List<String> otherRegion = flowLogService.deleteFlowLogs("eu-west-1", List.of(fl.getFlowLogId()));

        assertTrue(otherRegion.isEmpty(), "delete must not cross regions");
        assertEquals(1, flowLogService.describeFlowLogs("us-east-1", List.of()).size());

        List<String> sameRegion = flowLogService.deleteFlowLogs("us-east-1", List.of(fl.getFlowLogId()));

        assertEquals(List.of(fl.getFlowLogId()), sameRegion);
        assertTrue(flowLogService.describeFlowLogs("us-east-1", List.of()).isEmpty());
    }

    @Test
    void createFlowLogKeepsTheDeliverLogsPermissionArn() {
        FlowLog fl = flowLogService.createFlowLog("us-east-1", "vpc-123", "VPC", "ALL",
                "cloud-watch-logs", "arn:aws:logs:us-east-1:000000000000:log-group:flows",
                "arn:aws:iam::000000000000:role/flow-logs-role", null, 600);

        FlowLog described = flowLogService.describeFlowLogs("us-east-1", List.of(fl.getFlowLogId())).get(0);

        assertEquals("arn:aws:iam::000000000000:role/flow-logs-role", described.getDeliverLogsPermissionArn());
    }

    @Test
    void deleteFlowLogsIgnoresUnknownIds() {
        assertTrue(flowLogService.deleteFlowLogs("us-east-1", List.of("fl-doesnotexist")).isEmpty());
    }

    /**
     * The delivered records follow the flow log's LogFormat.
     *
     * <p>record used to emit all 29 available fields in alphabetical order whatever the format
     * said, so a custom format produced a short header line above long rows and a reader following
     * the header took the wrong value for every column.
     */
    @Test
    void aCustomFormatDeliversThoseFieldsInThatOrder() throws Exception {
        List<String> lines = deliver("${srcaddr} ${dstaddr} ${action}");

        assertEquals("srcaddr dstaddr action", lines.get(0));
        for (String row : records(lines)) {
            assertEquals(3, row.split(" ").length, "row does not match the header: " + row);
            assertTrue(row.endsWith(" ACCEPT"), "action is not the last field: " + row);
        }
    }

    /** A flow log with no LogFormat delivers the version 2 fields, and reports version 2. */
    @Test
    void noCustomFormatDeliversTheVersion2Default() throws Exception {
        List<String> lines = deliver(null);

        assertEquals(String.join(" ", FlowLogService.DEFAULT_FIELDS), lines.get(0));
        for (String row : records(lines)) {
            String[] columns = row.split(" ");
            assertEquals(FlowLogService.DEFAULT_FIELDS.size(), columns.length,
                    "row does not match the header: " + row);
            assertEquals("2", columns[0], "version is not the version 2 default: " + row);
        }
    }

    /** The version a record reports is the highest its fields belong to, not a fixed 5. */
    @Test
    void aVersion5FieldRaisesTheReportedVersion() throws Exception {
        List<String> lines = deliver("${version} ${flow-direction}");

        assertEquals("version flow-direction", lines.get(0));
        for (String row : records(lines)) {
            assertEquals("5", row.split(" ")[0], "version did not follow the fields: " + row);
        }
    }

    /**
     * A field this emulator carries no value for keeps its column and reads "-".
     *
     * <p>Dropping it would shift every later value one place left against the header the caller
     * asked for, which is worse than saying the field does not apply.
     */
    @Test
    void anUnsupportedFieldKeepsItsColumnAsADash() throws Exception {
        List<String> lines = deliver("${srcaddr} ${ecs-cluster-arn} ${action}");

        assertEquals("srcaddr ecs-cluster-arn action", lines.get(0));
        for (String row : records(lines)) {
            assertEquals("-", row.split(" ")[1], "unsupported field is not a dash: " + row);
        }
    }

    /**
     * A token spelled in a way this emulator does not recognise still holds its column.
     *
     * <p>The token pattern once matched lowercase names only, so a format naming ${DSTADDR} lost
     * that column from both the header and every row, delivering a narrower file than the caller
     * asked for.
     */
    @Test
    void anUnrecognisedTokenSpellingKeepsItsColumn() throws Exception {
        List<String> lines = deliver("${srcaddr} ${DSTADDR} ${action}");

        assertEquals("srcaddr DSTADDR action", lines.get(0));
        for (String row : records(lines)) {
            assertEquals(3, row.split(" ").length, "row does not match the header: " + row);
            assertEquals("-", row.split(" ")[1], "unrecognised token is not a dash: " + row);
        }
    }

    /**
     * A field outside the version table counts as the highest version that table defines.
     *
     * <p>The table is complete through version 5, so an unlisted field belongs to a later one.
     * Counting it as version 2 would label a record that plainly is not a version 2 record.
     */
    @Test
    void anUnlistedFieldDoesNotReportVersionTwo() throws Exception {
        List<String> lines = deliver("${version} ${ecs-cluster-arn}");

        assertEquals("version ecs-cluster-arn", lines.get(0));
        for (String row : records(lines)) {
            assertEquals("5", row.split(" ")[0], "version fell back to 2: " + row);
        }
    }

    /**
     * A record's az-id is the zone id subnets and DescribeAvailabilityZones publish for the same
     * zone. FlowLogService once derived its own, with a different rule ({@code cnnorth1-az1} for
     * China), so the two did not agree.
     */
    @Test
    void azIdMatchesTheZoneIdEc2PublishesForTheZone() throws Exception {
        for (String region : List.of("us-east-1", "cn-north-1", "us-gov-west-1")) {
            List<String> lines = deliver(region, "${az-id}");

            assertEquals("az-id", lines.get(0));
            for (String row : records(lines)) {
                assertEquals(AvailabilityZoneIds.forZoneName(region, region + "a"), row, "in " + region);
            }
        }
    }

    /** The record lines of a delivered file, which must not be empty. */
    private static List<String> records(List<String> lines) {
        assertFalse(lines.size() < 2, "delivery carried a header and no records");
        return lines.subList(1, lines.size());
    }

    /** Deliver one file for a flow log with this LogFormat and return its lines. */
    private List<String> deliver(String logFormat) throws Exception {
        return deliver("us-east-1", logFormat);
    }

    /** Deliver one file for a flow log in {@code region} with this LogFormat and return its lines. */
    private List<String> deliver(String region, String logFormat) throws Exception {
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(ec2Service.callerAccountId()).thenReturn("000000000000");
        when(ec2Service.describeInstances(any(), any(), anyMap()))
                .thenReturn(List.of(reservation(region)));
        when(ec2Service.endpointNetworkInterfaces(any())).thenReturn(List.of());
        FlowLogBucketAccess bucketAccess = mock(FlowLogBucketAccess.class);
        FlowLogService service =
                new FlowLogService(ec2Service, bucketAccess, new InMemoryStorage<>());

        FlowLog fl = service.createFlowLog(region, "vpc-123", "VPC", "ALL", "s3",
                "arn:aws:s3:::flow-bucket", null, logFormat, 600);
        service.generateAndDeliver(fl);

        // createFlowLog delivers once on creation, so take the file from the explicit call.
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(bucketAccess, atLeastOnce()).write(ofBucket("flow-bucket"), anyString(), body.capture());
        return List.of(gunzip(body.getValue()).split("\n"));
    }

    private static FlowLog ofBucket(String bucket) {
        return argThat(log -> bucket.equals(log.getBucketName()));
    }

    private static Reservation reservation(String region) {
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(instance("i-aaa", "10.0.0.4", region), instance("i-bbb", "10.0.0.5", region)));
        return reservation;
    }

    private static Instance instance(String instanceId, String privateIp, String region) {
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        instance.setPrivateIpAddress(privateIp);
        instance.setVpcId("vpc-123");
        instance.setSubnetId("subnet-123");
        Placement placement = new Placement();
        placement.setAvailabilityZone(region + "a");
        instance.setPlacement(placement);
        return instance;
    }

    private static String gunzip(byte[] gz) throws Exception {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
    }

    @Test
    void anS3PrefixContainingLogGroupStaysS3AndDelivers() {
        // Only a logs ARN names a log group; an S3 prefix may contain ":log-group:" too.
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(ec2Service.callerAccountId()).thenReturn("000000000000");
        when(ec2Service.describeInstances(any(), any(), anyMap()))
                .thenReturn(List.of(reservation("us-east-1")));
        when(ec2Service.endpointNetworkInterfaces(any())).thenReturn(List.of());
        FlowLogBucketAccess bucketAccess = mock(FlowLogBucketAccess.class);
        FlowLogService service = new FlowLogService(ec2Service, bucketAccess, new InMemoryStorage<>());

        FlowLog fl = service.createFlowLog("us-east-1", "vpc-123", "VPC", "ALL", null,
                "arn:aws:s3:::bkt/archive:log-group:daily/", null, null, 600);

        FlowLog stored = service.describeFlowLogs("us-east-1", List.of(fl.getFlowLogId())).get(0);
        assertEquals("s3", stored.getLogDestinationType());
        assertNull(stored.getLogGroupName());
        verify(bucketAccess).write(ofBucket("bkt"), anyString(), any(byte[].class));
    }

    @Test
    void theFilesGoUnderTheFolderTheDestinationNames() {
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(ec2Service.callerAccountId()).thenReturn("000000000000");
        when(ec2Service.describeInstances(any(), any(), anyMap()))
                .thenReturn(List.of(reservation("us-east-1")));
        when(ec2Service.endpointNetworkInterfaces(any())).thenReturn(List.of());
        FlowLogBucketAccess bucketAccess = mock(FlowLogBucketAccess.class);
        FlowLogService service = new FlowLogService(ec2Service, bucketAccess, new InMemoryStorage<>());

        service.createFlowLog("us-east-1", "vpc-123", "VPC", "ALL", "s3",
                "arn:aws:s3:::bkt/network/flows/", null, null, 600);
        service.createFlowLog("us-east-1", "vpc-123", "VPC", "ALL", "s3",
                "arn:aws:s3:::plain", null, null, 600);

        ArgumentCaptor<String> inFolder = ArgumentCaptor.forClass(String.class);
        verify(bucketAccess).write(ofBucket("bkt"), inFolder.capture(), any(byte[].class));
        assertTrue(inFolder.getValue().startsWith("network/flows/AWSLogs/000000000000/vpcflowlogs/us-east-1/"),
                inFolder.getValue());
        ArgumentCaptor<String> atTheRoot = ArgumentCaptor.forClass(String.class);
        verify(bucketAccess).write(ofBucket("plain"), atTheRoot.capture(), any(byte[].class));
        assertTrue(atTheRoot.getValue().startsWith("AWSLogs/000000000000/vpcflowlogs/us-east-1/"),
                atTheRoot.getValue());
    }

    @ParameterizedTest
    @CsvSource({
            "false, false, 'AWSLogs/000000000000/vpcflowlogs/us-east-1/\\d{4}/\\d\\d/\\d\\d/'",
            "false, true, 'AWSLogs/000000000000/vpcflowlogs/us-east-1/\\d{4}/\\d\\d/\\d\\d/\\d\\d/'",
            "true, false, 'AWSLogs/aws-account-id=000000000000/aws-service=vpcflowlogs/aws-region=us-east-1/"
                    + "year=\\d{4}/month=\\d\\d/day=\\d\\d/'",
            "true, true, 'AWSLogs/aws-account-id=000000000000/aws-service=vpcflowlogs/aws-region=us-east-1/"
                    + "year=\\d{4}/month=\\d\\d/day=\\d\\d/hour=\\d\\d/'"})
    void theFilesGoWhereTheDestinationOptionsPutThem(boolean hive, boolean perHour, String folder) {
        Ec2Service ec2Service = mock(Ec2Service.class);
        when(ec2Service.callerAccountId()).thenReturn("000000000000");
        when(ec2Service.describeInstances(any(), any(), anyMap())).thenReturn(List.of(reservation("us-east-1")));
        when(ec2Service.endpointNetworkInterfaces(any())).thenReturn(List.of());
        FlowLogBucketAccess bucketAccess = mock(FlowLogBucketAccess.class);

        FlowLog log = new FlowLogService(ec2Service, bucketAccess, new InMemoryStorage<>()).createFlowLog("us-east-1",
                "vpc-123", "VPC", "ALL", "s3", "arn:aws:s3:::bkt", null, null, null, 600, null, hive, perHour);

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(bucketAccess).write(ofBucket("bkt"), key.capture(), any(byte[].class));
        assertTrue(key.getValue().matches(folder + "000000000000_vpcflowlogs_us-east-1_" + log.getFlowLogId()
                + "_\\d{8}T\\d{4}Z_[0-9a-f]{8}\\.log\\.gz"), key.getValue());
    }

    @Test
    void aLogsArnNamesItsLogGroup() {
        assertEquals("/aws/flows", FlowLogService.logGroupFromArn("arn:aws:logs:us-east-1:000000000000:log-group:/aws/flows:*"));
        assertEquals("flows", FlowLogService.logGroupFromArn("arn:aws-cn:logs:cn-north-1:000000000000:log-group:flows"));
        assertNull(FlowLogService.logGroupFromArn("arn:aws:s3:::bkt/archive:log-group:daily/"));
    }

    @Test
    void aLogsArnWithNoGroupNameIsNotACloudWatchDestination() {
        assertNull(FlowLogService.logGroupFromArn("arn:aws:logs:us-east-1:000000000000:log-group:"));
        assertNull(FlowLogService.logGroupFromArn("arn:aws:logs:us-east-1:000000000000:log-group::*"));
        assertEquals("s3", FlowLogService.effectiveLogDestinationType(null,
                "arn:aws:logs:us-east-1:000000000000:log-group:", null));
    }

    @Test
    void bucketComesFromTheS3ArnEvenWhenThePrefixHasAColon() {
        assertEquals("bkt", FlowLogService.bucketFromArn("arn:aws:s3:::bkt/logs:2024/"));
        assertEquals("bkt", FlowLogService.bucketFromArn("arn:aws-cn:s3:::bkt"));
        assertEquals("bkt", FlowLogService.bucketFromArn("bkt/prefix"));
    }
}
