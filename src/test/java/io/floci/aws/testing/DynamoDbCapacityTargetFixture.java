package io.floci.aws.testing;

import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttribute;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalableTargetsRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalableTargetsResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalingPoliciesRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.DescribeScalingPoliciesResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.ObjectNotFoundException;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableDimension;
import software.amazon.awssdk.services.applicationautoscaling.model.ServiceNamespace;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableResponse;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexUpdate;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.ListTablesResponse;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.UpdateGlobalSecondaryIndexAction;
import software.amazon.awssdk.services.dynamodb.model.UpdateTableRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One owned provisioned DynamoDB table, with a {@link #INDEX selected} and a {@link #SIBLING sibling}
 * index, and the scalable targets a test registers on it, in a fresh account. Every exchange is logged
 * under the class's marker with both raw bodies, and the forward test and the cleanup may each send at
 * most 150 requests. The cleanup deregisters each reserved target and deletes the table independently,
 * waits for verified absence, requires the account's targets, policies and tables to be empty, and
 * requires every transmitted request to have kept its response.
 */
public abstract class DynamoDbCapacityTargetFixture {
    protected static final String INDEX = "selected-index";
    protected static final String SIBLING = "untouched-index";
    protected static final Region REGION = Region.US_EAST_1;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ExecutionAttribute<WireCall> WIRE = new ExecutionAttribute<>("floci-ddb-capacity-target-wire");

    private final Logger log = Logger.getLogger(getClass());
    private final String tablePrefix;
    private final String logPrefix;
    private final boolean withScaling;
    private final List<WireCall> calls = new ArrayList<>();
    protected final Set<Target> reservedTargets = new LinkedHashSet<>();
    protected ApplicationAutoScalingClient scaling;
    protected DynamoDbClient dynamo;
    protected String owner;
    protected String table;
    protected String marker;
    protected boolean reservedTable;
    private boolean cleanup;
    private int forwardCalls;
    private int cleanupCalls;

    /**
     * Owns a table named {@code tablePrefix} plus a random suffix, logging under {@code logPrefix}, with
     * an Application Auto Scaling client when {@code withScaling}.
     */
    protected DynamoDbCapacityTargetFixture(String tablePrefix, String logPrefix, boolean withScaling) {
        this.tablePrefix = tablePrefix;
        this.logPrefix = logPrefix;
        this.withScaling = withScaling;
    }

    @BeforeEach
    protected void openOwnedClients() {
        owner = Long.toString(ThreadLocalRandom.current().nextLong(740000000000L, 749999999999L));
        table = tablePrefix + UUID.randomUUID();
        marker = table;
        if (withScaling) {
            scaling = client(ApplicationAutoScalingClient.builder(), "application-autoscaling");
        }
        dynamo = client(DynamoDbClient.builder(), "dynamodb");
        if (withScaling) {
            assertEquals(Map.of(), targets());
        }
        assertEquals(List.of(), tables());
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C client(B builder, String service) {
        return AwsTestClients.create(builder.overrideConfiguration(config -> config
                        .apiCallTimeout(Duration.ofSeconds(10)).apiCallAttemptTimeout(Duration.ofSeconds(8))
                        .retryPolicy(RetryPolicy.none()).addExecutionInterceptor(new WireReceipt(service))),
                owner, REGION, UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(6)));
    }

    /** Marks the owned table as reserved before its create request, so the cleanup looks for it. */
    protected void reserveTable() {
        reservedTable = true;
        log.infov("{0}_TABLE_RESERVED marker={1} account={2} table={3}", logPrefix, marker, owner, table);
    }

    /**
     * Creates the owned table with {@code capacity} on the selected dimension of {@code target} and
     * distinct capacity on every other one, and waits for it and its indexes to become active.
     */
    protected void create(Target target, long capacity) {
        long read = target == Target.TABLE_READ ? capacity : 11;
        long write = target == Target.TABLE_WRITE ? capacity : 13;
        long indexRead = target == Target.INDEX_READ ? capacity : 17;
        long indexWrite = target == Target.INDEX_WRITE ? capacity : 19;
        CreateTableRequest request = CreateTableRequest.builder().tableName(table).billingMode("PROVISIONED")
                .attributeDefinitions(attribute("pk"), attribute("selected"), attribute("sibling"))
                .keySchema(key("pk")).provisionedThroughput(throughput(read, write))
                .globalSecondaryIndexes(index(INDEX, "selected", indexRead, indexWrite),
                        index(SIBLING, "sibling", 23, 29)).build();
        reserveTable();
        assertEquals(200, dynamo.createTable(request).sdkHttpResponse().statusCode());
        assertEquals(capacity, selectedThroughput(activeTable(), target).path(target.field()).asLong());
    }

    /** Sets the selected dimension of {@code target} to {@code capacity} through UpdateTable. */
    protected void changeCapacity(Target target, long capacity) {
        ObjectNode current = selectedThroughput(activeTable(), target);
        long read = target.read() ? capacity : current.path("ReadCapacityUnits").asLong();
        long write = target.read() ? current.path("WriteCapacityUnits").asLong() : capacity;
        UpdateTableRequest.Builder request = UpdateTableRequest.builder().tableName(table);
        if (target.index()) {
            request.globalSecondaryIndexUpdates(GlobalSecondaryIndexUpdate.builder().update(
                    UpdateGlobalSecondaryIndexAction.builder().indexName(INDEX)
                            .provisionedThroughput(throughput(read, write)).build()).build());
        } else {
            request.provisionedThroughput(throughput(read, write));
        }
        assertEquals(200, dynamo.updateTable(request.build()).sdkHttpResponse().statusCode());
        assertEquals(capacity, selectedThroughput(activeTable(), target).path(target.field()).asLong());
    }

    /** The raw JSON body of the last response received. */
    protected ObjectNode lastResponse() {
        return object(calls.getLast().response);
    }

    /** The complete raw table description, once the table and both indexes are active. */
    protected ObjectNode activeTable() {
        for (int poll = 0; poll < 40; poll++) {
            DescribeTableResponse response = dynamo.describeTable(request -> request.tableName(table));
            assertEquals(200, response.sdkHttpResponse().statusCode());
            JsonNode tableNode = lastResponse().get("Table");
            assertNotNull(tableNode);
            assertTrue(tableNode.isObject());
            ObjectNode raw = (ObjectNode) tableNode.deepCopy();
            assertNotNull(response.table());
            assertEquals(table, response.table().tableName());
            if ("ACTIVE".equals(response.table().tableStatusAsString())
                    && response.table().globalSecondaryIndexes().stream()
                    .allMatch(index -> "ACTIVE".equals(index.indexStatusAsString()))) {
                assertEquals(2, response.table().globalSecondaryIndexes().size());
                return raw;
            }
            pause();
        }
        throw new AssertionError("Owned table/indexes did not become active within the fixture poll budget");
    }

    /** Every DynamoDB scalable target of the account, raw, by resource and dimension. */
    protected Map<String, ObjectNode> targets() {
        Map<String, ObjectNode> result = new LinkedHashMap<>();
        Set<String> tokens = new HashSet<>();
        String next = null;
        for (int page = 0; page < 20; page++) {
            DescribeScalableTargetsResponse response = scaling.describeScalableTargets(
                    DescribeScalableTargetsRequest.builder().serviceNamespace(ServiceNamespace.DYNAMODB)
                            .maxResults(50).nextToken(next).build());
            ObjectNode raw = lastResponse();
            assertEquals(200, response.sdkHttpResponse().statusCode());
            assertTrue(raw.path("ScalableTargets").isArray());
            assertEquals(response.scalableTargets().size(), raw.path("ScalableTargets").size());
            for (JsonNode item : raw.path("ScalableTargets")) {
                assertTrue(item.isObject());
                String identity = item.path("ResourceId").asText() + "|" + item.path("ScalableDimension").asText();
                assertNull(result.put(identity, (ObjectNode) item.deepCopy()), "A full collection contains each target once");
            }
            next = response.nextToken();
            if (next == null) {
                return result;
            }
            assertFalse(next.isEmpty());
            assertTrue(tokens.add(next));
            assertFalse(response.scalableTargets().isEmpty());
        }
        throw new AssertionError("Owned target collection exceeded the fixture page budget");
    }

    /** Every DynamoDB scaling policy of the account, raw, by resource, dimension and name. */
    protected Map<String, ObjectNode> policies() {
        Map<String, ObjectNode> result = new LinkedHashMap<>();
        Set<String> tokens = new HashSet<>();
        String next = null;
        for (int page = 0; page < 20; page++) {
            DescribeScalingPoliciesResponse response = scaling.describeScalingPolicies(
                    DescribeScalingPoliciesRequest.builder().serviceNamespace(ServiceNamespace.DYNAMODB)
                            .maxResults(10).nextToken(next).build());
            ObjectNode raw = lastResponse();
            assertEquals(200, response.sdkHttpResponse().statusCode());
            assertTrue(raw.path("ScalingPolicies").isArray());
            assertEquals(response.scalingPolicies().size(), raw.path("ScalingPolicies").size());
            for (JsonNode item : raw.path("ScalingPolicies")) {
                assertTrue(item.isObject());
                String identity = item.path("ResourceId").asText() + "|"
                        + item.path("ScalableDimension").asText() + "|" + item.path("PolicyName").asText();
                assertNull(result.put(identity, (ObjectNode) item.deepCopy()));
            }
            next = response.nextToken();
            if (next == null) {
                return result;
            }
            assertFalse(next.isEmpty());
            assertTrue(tokens.add(next));
            assertFalse(response.scalingPolicies().isEmpty());
        }
        throw new AssertionError("Owned policy collection exceeded the fixture page budget");
    }

    /** The account's table names, which the isolated fixture keeps to at most one. */
    protected List<String> tables() {
        ListTablesResponse response = dynamo.listTables(request -> request.limit(100));
        assertEquals(200, response.sdkHttpResponse().statusCode());
        ObjectNode raw = lastResponse();
        assertTrue(raw.path("TableNames").isArray());
        assertEquals(response.tableNames().size(), raw.path("TableNames").size());
        assertNull(response.lastEvaluatedTableName(), "The isolated fixture owns at most one table");
        return response.tableNames();
    }

    @AfterEach
    protected void deleteOnlyReservedResourcesAndRetainAllWirePairs() {
        cleanup = true;
        List<Throwable> failures = new ArrayList<>();
        for (Target target : reservedTargets) {
            try {
                try {
                    assertEquals(200, scaling.deregisterScalableTarget(request -> request
                            .serviceNamespace(ServiceNamespace.DYNAMODB).resourceId(target.resource(table))
                            .scalableDimension(ScalableDimension.fromValue(target.dimension())))
                            .sdkHttpResponse().statusCode());
                } catch (ObjectNotFoundException expected) {
                    assertEquals(400, expected.statusCode());
                    log.infov("{0}_TARGET_ALREADY_ABSENT marker={1} dimension={2}", logPrefix, marker, target.dimension());
                }
            } catch (Throwable failure) {
                failures.add(failure);
            }
        }
        if (reservedTable) {
            try {
                try {
                    assertEquals(200, dynamo.deleteTable(request -> request.tableName(table)).sdkHttpResponse().statusCode());
                } catch (ResourceNotFoundException expected) {
                    assertEquals(400, expected.statusCode());
                    log.infov("{0}_TABLE_ALREADY_ABSENT marker={1}", logPrefix, marker);
                }
                boolean absent = false;
                for (int poll = 0; poll < 80; poll++) {
                    try {
                        DescribeTableResponse response = dynamo.describeTable(request -> request.tableName(table));
                        assertEquals(200, response.sdkHttpResponse().statusCode());
                        assertEquals("DELETING", response.table().tableStatusAsString());
                        pause();
                    } catch (ResourceNotFoundException expected) {
                        assertEquals(400, expected.statusCode());
                        absent = true;
                        break;
                    }
                }
                assertTrue(absent, "Accepted deletion must reach verified absence within the cleanup budget");
            } catch (Throwable failure) {
                failures.add(failure);
            }
        }
        try {
            if (dynamo != null && (scaling != null || !withScaling)) {
                if (scaling != null) {
                    assertEquals(Map.of(), targets());
                    assertEquals(Map.of(), policies());
                }
                assertEquals(List.of(), tables());
                log.infov("{0}_CLEAN marker={1} targets=[] tables=[]", logPrefix, marker);
            }
            for (WireCall call : calls) {
                assertNotNull(call.request);
                assertNotNull(call.response, "Every transmitted request must retain a response or fail qualification");
                assertTrue(call.status >= 100);
            }
        } catch (Throwable failure) {
            failures.add(failure);
        } finally {
            if (scaling != null) {
                scaling.close();
            }
            if (dynamo != null) {
                dynamo.close();
            }
        }
        assertAll("Every reserved target/table and raw pair remains accounted for",
                failures.stream().map(failure -> () -> {
                    throw failure;
                }));
    }

    /** The provisioned throughput of the table, or of the selected index when {@code target} is an index. */
    protected static ObjectNode selectedThroughput(ObjectNode description, Target target) {
        if (!target.index()) {
            return (ObjectNode) description.get("ProvisionedThroughput");
        }
        for (JsonNode index : description.path("GlobalSecondaryIndexes")) {
            if (INDEX.equals(index.path("IndexName").asText())) {
                return (ObjectNode) index.get("ProvisionedThroughput");
            }
        }
        throw new AssertionError("Selected GSI is absent from the complete description");
    }

    /**
     * {@code description} without the selected resource's change counters and times and its selected
     * warm throughput, which may legitimately change with its capacity.
     */
    protected static ObjectNode stableTable(ObjectNode description, Target target) {
        ObjectNode copy = (ObjectNode) description.deepCopy();
        selectedThroughput(copy, target).remove(List.of(
                "LastIncreaseDateTime", "LastDecreaseDateTime", "NumberOfDecreasesToday"));
        ObjectNode selected = copy;
        if (target.index()) {
            for (JsonNode index : copy.path("GlobalSecondaryIndexes")) {
                if (INDEX.equals(index.path("IndexName").asText())) {
                    selected = (ObjectNode) index;
                    break;
                }
            }
        }
        if (selected.path("WarmThroughput") instanceof ObjectNode warm) {
            warm.remove(target.read() ? "ReadUnitsPerSecond" : "WriteUnitsPerSecond");
        }
        return copy;
    }

    protected static AttributeDefinition attribute(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType("S").build();
    }

    protected static KeySchemaElement key(String name) {
        return KeySchemaElement.builder().attributeName(name).keyType("HASH").build();
    }

    protected static ProvisionedThroughput throughput(long read, long write) {
        return ProvisionedThroughput.builder().readCapacityUnits(read).writeCapacityUnits(write).build();
    }

    protected static GlobalSecondaryIndex index(String name, String attribute, long read, long write) {
        return GlobalSecondaryIndex.builder().indexName(name).keySchema(key(attribute))
                .projection(Projection.builder().projectionType("ALL").build())
                .provisionedThroughput(throughput(read, write)).build();
    }

    private static ObjectNode object(byte[] bytes) {
        try {
            JsonNode result = JSON.readTree(bytes);
            assertTrue(result.isObject());
            return (ObjectNode) result;
        } catch (JacksonException failure) {
            throw new UncheckedIOException(new IOException(failure));
        }
    }

    protected static void pause() {
        try {
            Thread.sleep(250);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for an owned resource", failure);
        }
    }

    /** One provisioned capacity dimension of the owned table or its selected index. */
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

    private static final class WireCall {
        private final int id;
        private byte[] request;
        private byte[] response;
        private int status;

        private WireCall(int id) {
            this.id = id;
        }
    }

    private final class WireReceipt implements ExecutionInterceptor {
        private final String service;

        private WireReceipt(String service) {
            this.service = service;
        }

        @Override
        public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
            assertEquals("localhost", context.httpRequest().getUri().getHost());
            assertEquals("http", context.httpRequest().getUri().getScheme());
            assertTrue((cleanup ? cleanupCalls++ : forwardCalls++) < 150,
                    "Separate forward and cleanup call budgets");
            WireCall call = new WireCall(calls.size() + 1);
            calls.add(call);
            attributes.putAttribute(WIRE, call);
            try (InputStream stream = context.requestBody().orElseThrow().contentStreamProvider().newStream()) {
                call.request = stream.readNBytes(262145);
                log.infov("{0}_REQUEST marker={1} id={2} service={3} account={4} region={5}"
                                + " method={6} uri={7} headers={8} base64={9}",
                        logPrefix, marker, call.id, service, owner, REGION, context.httpRequest().method(),
                        context.httpRequest().getUri(), Map.of(
                                "content-type", context.httpRequest().firstMatchingHeader("content-type").orElse(""),
                                "x-amz-target", context.httpRequest().firstMatchingHeader("x-amz-target").orElse("")),
                        Base64.getEncoder().encodeToString(call.request));
                assertTrue(call.request.length <= 262144);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override
        public Optional<InputStream> modifyHttpResponseContent(Context.ModifyHttpResponse context,
                                                               ExecutionAttributes attributes) {
            WireCall call = attributes.getAttribute(WIRE);
            call.status = context.httpResponse().statusCode();
            if (context.responseBody().isEmpty()) {
                call.response = new byte[0];
                log.infov("{0}_RESPONSE marker={1} id={2} status={3} headers={4} base64=",
                        logPrefix, marker, call.id, call.status, context.httpResponse().headers());
                return Optional.empty();
            }
            try (InputStream stream = context.responseBody().orElseThrow()) {
                call.response = stream.readNBytes(262145);
                log.infov("{0}_RESPONSE marker={1} id={2} status={3} headers={4} base64={5}",
                        logPrefix, marker, call.id, call.status, context.httpResponse().headers(),
                        Base64.getEncoder().encodeToString(call.response));
                assertTrue(call.response.length <= 262144);
                return Optional.of(new ByteArrayInputStream(call.response));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }
}
