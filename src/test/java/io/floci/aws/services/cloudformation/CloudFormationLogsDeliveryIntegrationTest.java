package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.Delivery;
import software.amazon.awssdk.services.cloudwatchlogs.model.DeliverySource;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A delivery source, a delivery destination and the delivery between them in one stack, read through the SDK. */
@QuarkusTest
class CloudFormationLogsDeliveryIntegrationTest {

    private static final String BUS = "arn:aws:events:us-east-1:000000000000:event-bus/orders";

    private final String id = UUID.randomUUID().toString().substring(0, 8);
    private final String stackName = "cfn-logs-delivery-" + id;
    private CloudFormationClient cfn;
    private CloudWatchLogsClient logs;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        logs.close();
        cfn.close();
    }

    @Test
    void logsAreDeliveredAsTheStackSaysUntilItIsDeleted() {
        String before = template("ERROR_LOGS", "\"DeliverySourceConfiguration\": {\"level\": \"one\"},", "one",
                "\"RecordFields\": [\"event_id\", \"details\"], \"S3SuffixPath\": \"{yyyy}/\",", "");
        Stack stack = CfnStackWaits.createStack(cfn, stackName, before, "CREATE_COMPLETE");
        DeliverySource source = source();
        assertEquals("source-" + id, CfnStackWaits.output(stack, "SourceRef"));
        assertEquals(source.arn(), CfnStackWaits.output(stack, "SourceArn"));
        assertEquals("events", CfnStackWaits.output(stack, "Service"));
        assertEquals(BUS, CfnStackWaits.output(stack, "Sends"));
        assertEquals("ERROR_LOGS", source.logType());
        assertEquals(Map.of("level", "one"), source.deliverySourceConfiguration());
        assertEquals("json", logs.getDeliveryDestination(r -> r.name("one-" + id)).deliveryDestination()
                .outputFormatAsString());
        String delivery = CfnStackWaits.output(stack, "DeliveryRef");
        assertEquals("CWL", CfnStackWaits.output(stack, "Type"));
        Delivery made = delivery(delivery);
        assertEquals("source-" + id, made.deliverySourceName());
        assertEquals(CfnStackWaits.output(stack, "DestinationArn"), made.deliveryDestinationArn());
        assertEquals(List.of("event_id", "details"), made.recordFields());
        assertEquals("{yyyy}/", made.s3DeliveryConfiguration().suffixPath());
        assertEquals(Map.of("stage", "one"), tags(made.arn()));

        String fields = "\"RecordFields\": [\"event_id\"], \"FieldDelimiter\": \",\","
                + "\"S3EnableHiveCompatiblePath\": true,";
        CfnStackWaits.updateStack(cfn, stackName, template("INFO_LOGS", "", "one", fields,
                CfnStackWaits.failingResourceAfter("Delivery")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(source, source());
        assertEquals(made, delivery(delivery));
        assertEquals(Map.of("stage", "one"), tags(made.arn()));

        CfnStackWaits.updateStack(cfn, stackName, template("INFO_LOGS", "", "one", fields, "")
                .replace("\"stage\"", "\"team\""), "UPDATE_COMPLETE");
        assertEquals("INFO_LOGS", source().logType());
        assertEquals(Map.of(), source().deliverySourceConfiguration());
        Delivery changed = delivery(delivery);
        assertEquals(List.of("event_id"), changed.recordFields());
        assertEquals(",", changed.fieldDelimiter());
        assertEquals(true, changed.s3DeliveryConfiguration().enableHiveCompatiblePath());
        assertEquals("{yyyy}/", changed.s3DeliveryConfiguration().suffixPath());
        assertEquals(Map.of("team", "one"), tags(made.arn()));

        stack = CfnStackWaits.updateStack(cfn, stackName, template("INFO_LOGS", "", "two", fields, ""),
                "UPDATE_COMPLETE");
        assertEquals(CfnStackWaits.output(stack, "DestinationArn"),
                delivery(CfnStackWaits.output(stack, "DeliveryRef")).deliveryDestinationArn());
        assertThrows(ResourceNotFoundException.class, () -> delivery(delivery));
        assertThrows(ResourceNotFoundException.class, () -> logs.getDeliveryDestination(r -> r.name("one-" + id)));

        CfnStackWaits.deleteStack(cfn, stackName);
        assertThrows(ResourceNotFoundException.class, this::source);
        assertThrows(ResourceNotFoundException.class, () -> logs.getDeliveryDestination(r -> r.name("two-" + id)));
    }

    @Test
    void aStackLeavesASourceThatHasTheName() {
        DeliverySource kept = logs.putDeliverySource(r -> r.name("source-" + id).resourceArn(BUS)
                .logType("TRACE_LOGS")).deliverySource();

        CfnStackWaits.createStack(cfn, stackName, template("ERROR_LOGS", "", "one", "", ""), "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString("already exists"));
        assertEquals(kept, source());
        logs.deleteDeliverySource(r -> r.name("source-" + id));
        CfnStackWaits.deleteStack(cfn, stackName);
    }

    private DeliverySource source() {
        return logs.getDeliverySource(r -> r.name("source-" + id)).deliverySource();
    }

    private Delivery delivery(String deliveryId) {
        return logs.getDelivery(r -> r.id(deliveryId)).delivery();
    }

    private Map<String, String> tags(String arn) {
        return StackTags.others(logs.listTagsForResource(r -> r.resourceArn(arn)).tags());
    }

    private String template(String logType, String source, String destination, String delivery, String more) {
        return """
                {"Resources": {
                  "Source": {"Type": "AWS::Logs::DeliverySource", "Properties": {"Name": "source-%1$s",
                    "ResourceArn": "%2$s", %4$s "LogType": "%3$s"}},
                  "Destination": {"Type": "AWS::Logs::DeliveryDestination", "Properties": {"Name": "%5$s-%1$s",
                    "OutputFormat": "json",
                    "DestinationResourceArn": "arn:aws:logs:us-east-1:000000000000:log-group:/orders"}},
                  "Delivery": {"Type": "AWS::Logs::Delivery", "Properties": {%6$s
                    "DeliverySourceName": {"Ref": "Source"},
                    "DeliveryDestinationArn": {"Fn::GetAtt": ["Destination", "Arn"]},
                    "Tags": [{"Key": "stage", "Value": "one"}]}}%7$s},
                 "Outputs": {"SourceRef": {"Value": {"Ref": "Source"}},
                  "SourceArn": {"Value": {"Fn::GetAtt": ["Source", "Arn"]}},
                  "Service": {"Value": {"Fn::GetAtt": ["Source", "Service"]}},
                  "Sends": {"Value": {"Fn::Select": [0, {"Fn::GetAtt": ["Source", "ResourceArns"]}]}},
                  "DestinationArn": {"Value": {"Fn::GetAtt": ["Destination", "Arn"]}},
                  "DeliveryRef": {"Value": {"Ref": "Delivery"}},
                  "Type": {"Value": {"Fn::GetAtt": ["Delivery", "DeliveryDestinationType"]}}}}"""
                .formatted(id, BUS, logType, source, destination, delivery, more);
    }
}
