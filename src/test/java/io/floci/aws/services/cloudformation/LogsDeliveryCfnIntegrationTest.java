package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.Delivery;
import software.amazon.awssdk.services.cloudwatchlogs.model.DeliveryDestination;
import software.amazon.awssdk.services.cloudwatchlogs.model.DeliverySource;
import software.amazon.awssdk.services.cloudwatchlogs.model.QueryDefinition;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stack's {@code AWS::Logs::DeliverySource}, {@code AWS::Logs::DeliveryDestination} and the delivery between, and an
 * {@code AWS::Logs::QueryDefinition} on the log group they deliver to.
 */
@QuarkusTest
class LogsDeliveryCfnIntegrationTest {

    private static final String BUS = "arn:aws:events:us-east-1:000000000000:event-bus/orders";
    private static final String BEFORE = """
            "RecordFields":["event_id","details"],"S3SuffixPath":"{yyyy}/",""";
    private static final String AFTER = """
            "RecordFields":["event_id"],"FieldDelimiter":",","S3EnableHiveCompatiblePath":true,""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-logs-delivery");

    @Test
    void anUpdateInPlaceKeepsAllAndANewDestinationReplacesTheDelivery() {
        Stack created = stack.create(template("ERROR_LOGS", "one", BEFORE, ""));
        DeliverySource source = source();
        DeliveryDestination destination = destination("one");
        Delivery delivery = delivery(created);
        assertEquals(Map.of("SourceRef", stack.name(), "SourceArn", source.arn(), "Sends", BUS, "Service", "events",
                        "DestinationRef", stack.name() + "-one", "DestinationArn", destination.arn(),
                        "DeliveryRef", delivery.id(), "DeliveryId", delivery.id(), "DeliveryArn", delivery.arn(),
                        "Type", "CWL"),
                outputs(created, "SourceRef", "SourceArn", "Sends", "Service", "DestinationRef", "DestinationArn",
                        "DeliveryRef", "DeliveryId", "DeliveryArn", "Type"));
        assertEquals("ERROR_LOGS", source.logType());
        assertEquals("json", destination.outputFormatAsString());
        assertEquals(output(created, "GroupArn"),
                destination.deliveryDestinationConfiguration().destinationResourceArn());
        assertEquals(stack.name(), delivery.deliverySourceName());
        assertEquals(destination.arn(), delivery.deliveryDestinationArn());
        assertEquals(List.of("event_id", "details"), delivery.recordFields());
        assertTagged("ERROR_LOGS", source.arn(), destination.arn(), delivery.arn());
        QueryDefinition query = queries().getFirst();
        assertEquals(Map.of("QueryRef", query.queryDefinitionId(), "QueryId", query.queryDefinitionId()),
                outputs(created, "QueryRef", "QueryId"));
        assertEquals("fields ERROR_LOGS", query.queryString());
        assertEquals(List.of(stack.name()), query.logGroupNames());

        Stack updated = stack.update(template("INFO_LOGS", "one", AFTER, ""), "UPDATE_COMPLETE");
        assertEquals("INFO_LOGS", source().logType());
        Delivery changed = delivery(updated);
        assertEquals(delivery.id(), changed.id());
        assertEquals(List.of("event_id"), changed.recordFields());
        assertEquals(",", changed.fieldDelimiter());
        assertTrue(changed.s3DeliveryConfiguration().enableHiveCompatiblePath());
        assertEquals("{yyyy}/", changed.s3DeliveryConfiguration().suffixPath());
        assertTagged("INFO_LOGS", source.arn(), destination.arn(), delivery.arn());
        assertEquals(query.queryDefinitionId(), queries().getFirst().queryDefinitionId());
        assertEquals("fields INFO_LOGS", queries().getFirst().queryString());

        Stack replaced = stack.update(template("INFO_LOGS", "two", AFTER, ""), "UPDATE_COMPLETE");
        assertNotEquals(delivery.id(), delivery(replaced).id());
        assertEquals(destination("two").arn(), delivery(replaced).deliveryDestinationArn());
        assertThrows(ResourceNotFoundException.class, () -> delivery(updated));
        assertThrows(ResourceNotFoundException.class, () -> destination("one"));

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(ResourceNotFoundException.class, () -> delivery(replaced));
        assertThrows(ResourceNotFoundException.class, () -> destination("two"));
        assertThrows(ResourceNotFoundException.class, this::source);
        assertEquals(List.of(), queries());
    }

    @Test
    void aFailedUpdatePutsAllBack() {
        Stack created = stack.create(template("ERROR_LOGS", "one", BEFORE, ""));
        DeliverySource source = source();
        DeliveryDestination destination = destination("one");
        Delivery delivery = delivery(created);
        List<QueryDefinition> queries = queries();

        for (String name : List.of("one", "two")) {
            stack.update(template("INFO_LOGS", name, AFTER, CfnStackWaits.failingResourceAfter("Query")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(source, source());
            assertEquals(destination, destination("one"));
            assertEquals(delivery, delivery(created));
            assertTagged("ERROR_LOGS", source.arn(), destination.arn(), delivery.arn());
            assertEquals(queries, queries());
        }
        assertThrows(ResourceNotFoundException.class, () -> destination("two"));
    }

    private static Map<String, String> outputs(Stack held, String... keys) {
        return Stream.of(keys).collect(Collectors.toMap(key -> key, key -> output(held, key)));
    }

    private DeliverySource source() {
        return logs().getDeliverySource(request -> request.name(stack.name())).deliverySource();
    }

    private DeliveryDestination destination(String name) {
        return logs().getDeliveryDestination(request -> request.name(stack.name() + "-" + name))
                .deliveryDestination();
    }

    private Delivery delivery(Stack held) {
        return logs().getDelivery(request -> request.id(output(held, "DeliveryRef"))).delivery();
    }

    private List<QueryDefinition> queries() {
        return logs().describeQueryDefinitions(request -> request.queryDefinitionNamePrefix(stack.name()))
                .queryDefinitions();
    }

    /** Each of the three has the tag {@code level} with {@code value}. */
    private void assertTagged(String value, String... arns) {
        for (String arn : arns) {
            assertEquals(value, logs().listTagsForResource(request -> request.resourceArn(arn)).tags().get("level"));
        }
    }

    private CloudWatchLogsClient logs() {
        return stack.client(CloudWatchLogsClient.builder());
    }

    private String template(String logType, String destination, String settings, String more) {
        return """
                {
                  "Resources":{
                    "Group":{"Type":"AWS::Logs::LogGroup","Properties":{"LogGroupName":"%1$s"}},
                    "Source":{"Type":"AWS::Logs::DeliverySource","Properties":{
                      "Name":"%1$s","ResourceArn":"%2$s","LogType":"%3$s","Tags":[{"Key":"level","Value":"%3$s"}]}},
                    "Destination":{"Type":"AWS::Logs::DeliveryDestination","Properties":{
                      "Name":"%1$s-%4$s","OutputFormat":"json","Tags":[{"Key":"level","Value":"%3$s"}],
                      "DeliveryDestinationType":"CWL",
                      "DestinationResourceArn":{"Fn::GetAtt":["Group","Arn"]}}},
                    "Delivery":{"Type":"AWS::Logs::Delivery","Properties":{%5$s
                      "DeliverySourceName":{"Ref":"Source"},"Tags":[{"Key":"level","Value":"%3$s"}],
                      "DeliveryDestinationArn":{"Fn::GetAtt":["Destination","Arn"]}}},
                    "Query":{"Type":"AWS::Logs::QueryDefinition","DependsOn":"Delivery","Properties":{
                      "Name":"%1$s/errors","QueryString":"fields %3$s","LogGroupNames":[{"Ref":"Group"}]}}%6$s
                  },
                  "Outputs":{
                    "SourceRef":{"Value":{"Ref":"Source"}},
                    "SourceArn":{"Value":{"Fn::GetAtt":["Source","Arn"]}},
                    "Sends":{"Value":{"Fn::Select":[0,{"Fn::GetAtt":["Source","ResourceArns"]}]}},
                    "Service":{"Value":{"Fn::GetAtt":["Source","Service"]}},
                    "GroupArn":{"Value":{"Fn::GetAtt":["Group","Arn"]}},
                    "DestinationRef":{"Value":{"Ref":"Destination"}},
                    "DestinationArn":{"Value":{"Fn::GetAtt":["Destination","Arn"]}},
                    "DeliveryRef":{"Value":{"Ref":"Delivery"}},
                    "DeliveryId":{"Value":{"Fn::GetAtt":["Delivery","DeliveryId"]}},
                    "DeliveryArn":{"Value":{"Fn::GetAtt":["Delivery","Arn"]}},
                    "Type":{"Value":{"Fn::GetAtt":["Delivery","DeliveryDestinationType"]}},
                    "QueryRef":{"Value":{"Ref":"Query"}},
                    "QueryId":{"Value":{"Fn::GetAtt":["Query","QueryDefinitionId"]}}
                  }
                }
                """.formatted(stack.name(), BUS, logType, destination, settings, more);
    }
}
