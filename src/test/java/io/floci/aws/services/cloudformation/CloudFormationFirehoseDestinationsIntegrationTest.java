package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.firehose.model.DeliveryStreamDescription;
import software.amazon.awssdk.services.firehose.model.ExtendedS3DestinationDescription;
import software.amazon.awssdk.services.firehose.model.HttpEndpointDestinationDescription;
import software.amazon.awssdk.services.firehose.model.RedshiftDestinationDescription;
import software.amazon.awssdk.services.firehose.model.ResourceNotFoundException;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Kinesis source, the HTTP endpoint and Redshift destinations and the encryption of a stack's delivery stream. */
@QuarkusTest
class CloudFormationFirehoseDestinationsIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/delivery";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
    private static final String S3 = "{\"BucketARN\": \"arn:aws:s3:::delivery\", \"RoleARN\": \"%s\"}".formatted(ROLE);
    private static final String TO_S3 = "\"S3DestinationConfiguration\": " + S3;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-firehose-dest");

    @Test
    void aStreamReadsItsKinesisStreamAndIsReplacedWhenTheSourceGoes() {
        String source = """
                "DeliveryStreamType": "KinesisStreamAsSource", "KinesisStreamSourceConfiguration": {
                  "KinesisStreamARN": {"Fn::GetAtt": ["Source", "Arn"]}, "RoleARN": "%s"}, """.formatted(ROLE);
        Stack created = stack.create(template(source + TO_S3, ""));

        DeliveryStreamDescription stream = describe(output(created, "Name"));
        assertEquals("KinesisStreamAsSource", stream.deliveryStreamTypeAsString());
        assertEquals(output(created, "SourceArn"),
                stream.source().kinesisStreamSourceDescription().kinesisStreamARN());
        assertEquals(ROLE, stream.source().kinesisStreamSourceDescription().roleARN());

        Stack changed = stack.update(template("\"DeliveryStreamType\": \"DirectPut\", " + TO_S3, ""), "UPDATE_COMPLETE");

        assertNotEquals(output(created, "Name"), output(changed, "Name"));
        assertEquals("DirectPut", describe(output(changed, "Name")).deliveryStreamTypeAsString());
        assertThrows(ResourceNotFoundException.class, () -> describe(output(created, "Name")));
    }

    @Test
    void aFailedUpdateKeepsTheStreamItWouldHaveReplaced() {
        Stack created = stack.create(template(TO_S3, ""));

        Stack failed = stack.update(template("\"DeliveryStreamType\": \"DirectPut\", " + TO_S3,
                CfnStackWaits.failingResourceAfter("Stream")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(output(created, "Name"), output(failed, "Name"));
        assertEquals(output(created, "Name"), describe(output(created, "Name")).deliveryStreamName());
        assertEquals(1, firehose().listDeliveryStreams(request -> request.limit(100)).deliveryStreamNames().stream()
                .filter(name -> name.startsWith(stack.name())).count());
    }

    @Test
    void anHttpEndpointDestinationTakesTheTemplatesSettingsAndItsUpdates() {
        Stack created = stack.create(template(http("https://one.example.com/hook", "60"), ""));
        HttpEndpointDestinationDescription first = describe(output(created, "Name")).destinations().getFirst()
                .httpEndpointDestinationDescription();
        assertEquals("https://one.example.com/hook", first.endpointConfiguration().url());
        assertEquals("receiver", first.endpointConfiguration().name());
        assertEquals(60, first.bufferingHints().intervalInSeconds());
        assertEquals("GZIP", first.requestConfiguration().contentEncodingAsString());
        assertEquals("3", first.requestConfiguration().commonAttributes().getFirst().attributeValue());
        assertEquals(0, first.retryOptions().durationInSeconds());
        assertEquals("arn:aws:s3:::delivery", first.s3DestinationDescription().bucketARN());

        Stack changed = stack.update(template(http("https://two.example.com/hook", "90"), ""), "UPDATE_COMPLETE");

        assertEquals(output(created, "Name"), output(changed, "Name"));
        HttpEndpointDestinationDescription second = describe(output(changed, "Name")).destinations().getFirst()
                .httpEndpointDestinationDescription();
        assertEquals("https://two.example.com/hook", second.endpointConfiguration().url());
        assertEquals(90, second.bufferingHints().intervalInSeconds());
    }

    @Test
    void aRedshiftDestinationTakesTheTemplatesSettingsAndItsUpdates() {
        Stack created = stack.create(template(redshift("events"), ""));
        RedshiftDestinationDescription first = describe(output(created, "Name")).destinations().getFirst()
                .redshiftDestinationDescription();
        assertEquals("events", first.copyCommand().dataTableName());
        assertEquals("loader", first.username());
        assertEquals("arn:aws:s3:::delivery", first.s3DestinationDescription().bucketARN());

        Stack changed = stack.update(template(redshift("other"), ""), "UPDATE_COMPLETE");

        assertEquals(output(created, "Name"), output(changed, "Name"));
        assertEquals("other", describe(output(changed, "Name")).destinations().getFirst()
                .redshiftDestinationDescription().copyCommand().dataTableName());
    }

    @Test
    void anUpdateChangesTheDestinationType() {
        Stack created = stack.create(template(TO_S3, ""));

        stack.update(template(redshift("events"), ""), "UPDATE_COMPLETE");
        assertEquals("events", describe(output(created, "Name")).destinations().getFirst()
                .redshiftDestinationDescription().copyCommand().dataTableName());

        stack.update(template(http("https://one.example.com/hook", "60"), ""), "UPDATE_COMPLETE");
        assertEquals("https://one.example.com/hook", describe(output(created, "Name")).destinations().getFirst()
                .httpEndpointDestinationDescription().endpointConfiguration().url());
    }

    /** iam:PassRole is asked for the role of S3Configuration, the only one the type defines. */
    @Test
    void anUpdateTakesNoRoleFromAMemberTheTypeDoesNotDefine() {
        Stack created = stack.create(template(http("https://one.example.com/hook", "60"), ""));

        stack.update(template(http("https://two.example.com/hook", "60").replace("S3Configuration", "S3Update")
                .replace(S3, S3.replace("role/delivery", "role/unasked")), ""), "UPDATE_COMPLETE");

        HttpEndpointDestinationDescription changed = describe(output(created, "Name")).destinations().getFirst()
                .httpEndpointDestinationDescription();
        assertEquals("https://two.example.com/hook", changed.endpointConfiguration().url());
        assertEquals(ROLE, changed.s3DestinationDescription().roleARN());
    }

    @Test
    void encryptionStartsWithTheStreamAndStopsWhenTheTemplateDropsIt() {
        String encryption = """
                "DeliveryStreamEncryptionConfigurationInput": {"KeyType": "CUSTOMER_MANAGED_CMK", "KeyARN": "%s"}, """
                .formatted(KEY);
        Stack created = stack.create(template(encryption + TO_S3, ""));
        DeliveryStreamDescription encrypted = describe(output(created, "Name"));
        assertEquals("ENABLED", encrypted.deliveryStreamEncryptionConfiguration().statusAsString());
        assertEquals(KEY, encrypted.deliveryStreamEncryptionConfiguration().keyARN());

        stack.update(template(TO_S3, ""), "UPDATE_COMPLETE");
        assertEquals("DISABLED", describe(output(created, "Name")).deliveryStreamEncryptionConfiguration()
                .statusAsString());
    }

    @Test
    void anS3DestinationTakesItsEncryptionAndFormatConversion() {
        Stack created = stack.create(template("""
                "ExtendedS3DestinationConfiguration": {"BucketARN": "arn:aws:s3:::delivery", "RoleARN": "%s",
                  "BufferingHints": {"SizeInMBs": 64, "IntervalInSeconds": 60},
                  "EncryptionConfiguration": {"KMSEncryptionConfig": {"AWSKMSKeyARN": "%s"}},
                  "DataFormatConversionConfiguration": {"Enabled": true,
                    "InputFormatConfiguration": {"Deserializer": {"OpenXJsonSerDe": {}}},
                    "OutputFormatConfiguration": {"Serializer": {"ParquetSerDe": {"Compression": "GZIP"}}},
                    "SchemaConfiguration": {"DatabaseName": "logs", "TableName": "events", "RoleARN": "%s",
                      "Region": "us-east-1"}}}""".formatted(ROLE, KEY, ROLE), ""));

        ExtendedS3DestinationDescription s3 = describe(output(created, "Name")).destinations().getFirst()
                .extendedS3DestinationDescription();
        assertEquals(KEY, s3.encryptionConfiguration().kmsEncryptionConfig().awskmsKeyARN());
        assertTrue(s3.dataFormatConversionConfiguration().enabled());
        assertEquals("events", s3.dataFormatConversionConfiguration().schemaConfiguration().tableName());
    }

    /** "If backup is enabled, you can't update the Firehose stream to disable it." */
    @Test
    void anS3DestinationTakesItsSourceRecordBackupAndItsUpdates() {
        Stack created = stack.create(template(backup("Disabled", ""), ""));
        ExtendedS3DestinationDescription first = extendedS3(created);
        assertEquals("Disabled", first.s3BackupModeAsString());
        assertEquals("arn:aws:s3:::backup", first.s3BackupDescription().bucketARN());
        assertEquals("UNCOMPRESSED", first.s3BackupDescription().compressionFormatAsString());

        stack.update(template(backup("Enabled", ", \"Prefix\": \"source/\", \"CompressionFormat\": \"GZIP\""), ""),
                "UPDATE_COMPLETE");
        ExtendedS3DestinationDescription second = extendedS3(created);
        assertEquals("Enabled", second.s3BackupModeAsString());
        assertEquals("source/", second.s3BackupDescription().prefix());
        assertEquals("GZIP", second.s3BackupDescription().compressionFormatAsString());

        stack.update(template(backup("Disabled", ""), ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(second, extendedS3(created));
    }

    @Test
    void aRefusedEncryptionLeavesNoStreamBehind() {
        try {
            CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name(), template("""
                    "DeliveryStreamEncryptionConfigurationInput": {"KeyType": "CUSTOMER_MANAGED_CMK"}, """ + TO_S3, ""),
                    "ROLLBACK_COMPLETE");

            assertTrue(firehose().listDeliveryStreams(request -> request.limit(100)).deliveryStreamNames().stream()
                    .noneMatch(name -> name.startsWith(stack.name())));
        } finally {
            CfnStackWaits.deleteStack(stack.name());
        }
    }

    private static String backup(String mode, String more) {
        return """
                "ExtendedS3DestinationConfiguration": {"BucketARN": "arn:aws:s3:::delivery", "RoleARN": "%s",
                  "S3BackupMode": "%s", "S3BackupConfiguration": {"BucketARN": "arn:aws:s3:::backup", "RoleARN": "%s"%s}}"""
                .formatted(ROLE, mode, ROLE, more);
    }

    private ExtendedS3DestinationDescription extendedS3(Stack created) {
        return describe(output(created, "Name")).destinations().getFirst().extendedS3DestinationDescription();
    }

    private static String http(String url, String interval) {
        return """
                "HttpEndpointDestinationConfiguration": {
                  "EndpointConfiguration": {"Url": "%s", "Name": "receiver"},
                  "BufferingHints": {"SizeInMBs": 1, "IntervalInSeconds": "%s"},
                  "RequestConfiguration": {"ContentEncoding": "GZIP",
                    "CommonAttributes": [{"AttributeName": "level", "AttributeValue": 3}]}, "RetryOptions": {"DurationInSeconds": "0"},
                  "RoleARN": "%s", "S3Configuration": %s}""".formatted(url, interval, ROLE, S3);
    }

    private static String redshift(String table) {
        return """
                "RedshiftDestinationConfiguration": {
                  "ClusterJDBCURL": "jdbc:redshift://warehouse.abc123.us-east-1.redshift.amazonaws.com:5439/dev", "RoleARN": "%s",
                  "CopyCommand": {"DataTableName": "%s"}, "Username": "loader", "Password": "Password1",
                  "S3Configuration": %s}""".formatted(ROLE, table, S3);
    }

    private static String template(String properties, String more) {
        return """
                {"Resources": {
                  "Source": {"Type": "AWS::Kinesis::Stream", "Properties": {"ShardCount": 1}},
                  "Stream": {"Type": "AWS::KinesisFirehose::DeliveryStream", "Properties": {%s}}%s
                }, "Outputs": {"Name": {"Value": {"Ref": "Stream"}},
                  "SourceArn": {"Value": {"Fn::GetAtt": ["Source", "Arn"]}}}}
                """.formatted(properties, more);
    }

    private DeliveryStreamDescription describe(String name) {
        return firehose().describeDeliveryStream(request -> request.deliveryStreamName(name))
                .deliveryStreamDescription();
    }

    private FirehoseClient firehose() {
        return stack.client(FirehoseClient.builder());
    }
}
