package io.floci.aws.testing;

import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A table with a {@link #INDEX selected} and a {@link #SIBLING sibling} index in an account of its own, whose
 * provisioned capacities a test changes. Tables and targets are compared as the JSON the SDK received.
 */
public abstract class DynamoDbCapacityTargetFixture {
    protected static final String TABLE = "capacity";
    protected static final String INDEX = "selected-index";
    protected static final String SIBLING = "untouched-index";

    @RegisterExtension
    protected final TestAccount account = new TestAccount();
    private final SdkWireCapture wire = new SdkWireCapture();
    protected final ApplicationAutoScalingClient scaling = client(ApplicationAutoScalingClient.builder());
    protected final DynamoDbClient dynamo = client(DynamoDbClient.builder());

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(B builder) {
        return account.client(builder.overrideConfiguration(config -> config.addExecutionInterceptor(wire)));
    }

    /** Creates the table with {@code capacity} for {@code target} and another capacity for each other dimension. */
    protected void create(Target target, long capacity) {
        create(dynamo, target, capacity);
        assertEquals(capacity, capacity(activeTable(), target));
    }

    /** As above in the account and the Region of {@code client}. */
    protected static void create(DynamoDbClient client, Target target, long capacity) {
        client.createTable(table("PROVISIONED",
                throughput(target == Target.TABLE_READ ? capacity : 11, target == Target.TABLE_WRITE ? capacity : 13),
                throughput(target == Target.INDEX_READ ? capacity : 17, target == Target.INDEX_WRITE ? capacity : 19),
                throughput(23, 29)));
    }

    /** The table without provisioned capacity. */
    protected void createOnDemand() {
        dynamo.createTable(table("PAY_PER_REQUEST", null, null, null));
    }

    private static CreateTableRequest table(String billing, ProvisionedThroughput table, ProvisionedThroughput selected,
                                            ProvisionedThroughput sibling) {
        return CreateTableRequest.builder().tableName(TABLE).billingMode(billing).keySchema(key("pk"))
                .attributeDefinitions(List.of("pk", "selected", "sibling").stream().map(name ->
                        AttributeDefinition.builder().attributeName(name).attributeType("S").build()).toList())
                .provisionedThroughput(table)
                .globalSecondaryIndexes(index(INDEX, "selected", selected), index(SIBLING, "sibling", sibling)).build();
    }

    private static GlobalSecondaryIndex index(String name, String attribute, ProvisionedThroughput throughput) {
        return GlobalSecondaryIndex.builder().indexName(name).keySchema(key(attribute))
                .projection(projection -> projection.projectionType("ALL")).provisionedThroughput(throughput).build();
    }

    private static KeySchemaElement key(String name) {
        return KeySchemaElement.builder().attributeName(name).keyType("HASH").build();
    }

    private static ProvisionedThroughput throughput(long read, long write) {
        return ProvisionedThroughput.builder().readCapacityUnits(read).writeCapacityUnits(write).build();
    }

    /** Sets the capacity of {@code target} with UpdateTable. */
    protected void changeCapacity(Target target, long capacity) {
        ObjectNode current = selectedThroughput(activeTable(), target);
        ProvisionedThroughput changed = target.read() ? throughput(capacity, current.path("WriteCapacityUnits").asLong())
                : throughput(current.path("ReadCapacityUnits").asLong(), capacity);
        dynamo.updateTable(request -> {
            request.tableName(TABLE);
            if (target.index()) {
                request.globalSecondaryIndexUpdates(change -> change.update(index -> index.indexName(INDEX)
                        .provisionedThroughput(changed)));
            } else {
                request.provisionedThroughput(changed);
            }
        });
        assertEquals(capacity, capacity(activeTable(), target));
    }

    /** The description of the table once it and its indexes are active. */
    protected ObjectNode activeTable() {
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            TableDescription found = dynamo.describeTable(request -> request.tableName(TABLE)).table();
            return "ACTIVE".equals(found.tableStatusAsString()) && found.globalSecondaryIndexes().stream()
                    .allMatch(index -> "ACTIVE".equals(index.indexStatusAsString()));
        });
        ObjectNode table = (ObjectNode) wire.lastResponse("DescribeTable").path("Table");
        assertEquals(2, table.path("GlobalSecondaryIndexes").size());
        return table;
    }

    /** The account's scalable targets. */
    protected List<ObjectNode> targets() {
        scaling.describeScalableTargets(request -> request.serviceNamespace("dynamodb"));
        return wire.lastResponse("DescribeScalableTargets").path("ScalableTargets").valueStream()
                .map(ObjectNode.class::cast).toList();
    }

    /** The table, or its selected index when {@code target} is one of the index. */
    protected static ObjectNode selected(ObjectNode description, Target target) {
        return target.index() ? (ObjectNode) description.path("GlobalSecondaryIndexes").valueStream()
                .filter(index -> INDEX.equals(index.path("IndexName").asString())).findFirst().orElseThrow() : description;
    }

    protected static ObjectNode selectedThroughput(ObjectNode description, Target target) {
        return (ObjectNode) selected(description, target).get("ProvisionedThroughput");
    }

    protected static long capacity(ObjectNode description, Target target) {
        return selectedThroughput(description, target).path(target.field()).asLong();
    }

    /**
     * {@code description} without what may change with the capacity of {@code target}: its change counters and times
     * and its warm throughput.
     */
    protected static ObjectNode stableTable(ObjectNode description, Target target) {
        ObjectNode copy = description.deepCopy();
        selectedThroughput(copy, target).remove(List.of(
                "LastIncreaseDateTime", "LastDecreaseDateTime", "NumberOfDecreasesToday"));
        JsonNode warm = selected(copy, target).path("WarmThroughput");
        if (warm instanceof ObjectNode throughput) {
            throughput.remove(target.read() ? "ReadUnitsPerSecond" : "WriteUnitsPerSecond");
        }
        return copy;
    }

    /** One provisioned capacity of the table or of its selected index. */
    public enum Target {
        TABLE_READ, TABLE_WRITE, INDEX_READ, INDEX_WRITE;

        public boolean index() {
            return this == INDEX_READ || this == INDEX_WRITE;
        }

        public boolean read() {
            return this == TABLE_READ || this == INDEX_READ;
        }

        public String field() {
            return read() ? "ReadCapacityUnits" : "WriteCapacityUnits";
        }

        public String dimension() {
            return "dynamodb:" + (index() ? "index:" : "table:") + field();
        }

        public String resource(String table) {
            return "table/" + table + (index() ? "/index/" + INDEX : "");
        }
    }
}
