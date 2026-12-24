package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the SDK's requests to a table did is in CloudWatch after the minute, as an alarm on it reads it. */
@QuarkusTest
class DynamoDbRequestMetricsIntegrationTest {

    @Inject
    DynamoDbRequestMetrics metrics;

    @Test
    void requestsOfTheSdkAreCounted() {
        String table = "request-metrics-" + UUID.randomUUID();
        Instant start = Instant.now();
        Region region = Region.US_EAST_1;
        try (DynamoDbClient dynamo = AwsTestClients.create(DynamoDbClient.builder(), "test", region);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", region)) {
            dynamo.createTable(request -> request.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(pk -> pk.attributeName("pk").attributeType(ScalarAttributeType.S))
                    .keySchema(pk -> pk.attributeName("pk").keyType(KeyType.HASH)));
            for (String pk : List.of("a", "b")) {
                dynamo.putItem(request -> request.tableName(table).item(Map.of("pk", AttributeValue.fromS(pk))));
            }
            assertThrows(ConditionalCheckFailedException.class, () -> dynamo.putItem(request -> request.tableName(table)
                    .item(Map.of("pk", AttributeValue.fromS("a"))).conditionExpression("attribute_not_exists(pk)")));
            assertEquals(2, dynamo.scan(request -> request.tableName(table)).count());

            dynamo.deleteTable(request -> request.tableName(table));

            metrics.publish(Instant.now().plusSeconds(90));

            Dimension name = Dimension.builder().name("TableName").value(table).build();
            List<Datapoint> puts =
                    datapoints(cloudWatch, start, "SuccessfulRequestLatency", name, operation("PutItem"));
            assertEquals(2, puts.stream().mapToDouble(Datapoint::sampleCount).sum());
            assertTrue(puts.stream().allMatch(minute -> minute.maximum() > 0));
            assertEquals(2, datapoints(cloudWatch, start, "ReturnedItemCount", name, operation("Scan"))
                    .stream().mapToDouble(Datapoint::sum).sum());
            assertEquals(1, datapoints(cloudWatch, start, "ConditionalCheckFailedRequests", name)
                    .stream().mapToDouble(Datapoint::sum).sum());
        }
    }

    private static Dimension operation(String operation) {
        return Dimension.builder().name("Operation").value(operation).build();
    }

    /** More than one when Floci's own tick has published a part of the requests. */
    private static List<Datapoint> datapoints(CloudWatchClient cloudWatch, Instant start, String metric,
                                              Dimension... dimensions) {
        return cloudWatch.getMetricStatistics(request -> request.namespace("AWS/DynamoDB").metricName(metric)
                .dimensions(dimensions).startTime(start.minusSeconds(120)).endTime(start.plusSeconds(600)).period(60)
                .statistics(Statistic.SUM, Statistic.SAMPLE_COUNT, Statistic.MAXIMUM)).datapoints();
    }
}
