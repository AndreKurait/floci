package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.dynamodb.backend.DynamoDbBackendLifecycle;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The AWS/DynamoDB metrics of requests, sent to CloudWatch once a minute as the DynamoDB developer guide lists them:
 * how long the successful ones took and how many items they returned, and DynamoDB's own errors, by table and operation;
 * the failed conditions by table; and every other refused request for the whole account and Region. What nobody caused
 * is not published. Every five minutes each account and Region with a table gets its quotas. The metrics of capacity are
 * {@link DynamoDbCapacityMetrics}'s.
 */
@ApplicationScoped
public class DynamoDbRequestMetrics {

    private static final Logger LOG = Logger.getLogger(DynamoDbRequestMetrics.class);
    private static final String NAMESPACE = "AWS/DynamoDB";
    private static final String COUNT = "Count";
    private static final double NANOS_PER_MILLI = 1_000_000;
    /** What the guide lists for the dimension {@code Operation}, without GetRecords of DynamoDB Streams. */
    private static final Set<String> OPERATIONS = Set.of("PutItem", "DeleteItem", "UpdateItem", "GetItem",
            "BatchGetItem", "Scan", "Query", "BatchWriteItem", "TransactWriteItems", "TransactGetItems",
            "ExecuteTransaction", "BatchExecuteStatement", "ExecuteStatement");

    /** One metric with its dimensions, in an account's Region. */
    private record Series(Scope scope, String metric, String unit, List<Dimension> dimensions) {
    }

    private final DynamoDbService tables;
    private final boolean enabled;
    private final boolean nativeBackend;
    private final MinuteMetricsPublisher<Map.Entry<Series, MetricSamples>> publisher;
    private Map<Series, MetricSamples> pending = new HashMap<>();

    @Inject
    public DynamoDbRequestMetrics(DynamoDbService tables, CloudWatchMetricsService metrics,
                                  DynamoDbBackendLifecycle engine, EmulatorConfig config) {
        this.tables = tables;
        this.enabled = config.services().dynamodb().enabled() && config.services().cloudwatchmetrics().enabled();
        this.nativeBackend = enabled && engine instanceof NativeDynamoDbBackend;
        this.publisher = new MinuteMetricsPublisher<>(metrics, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<Map.Entry<Series, MetricSamples>> collectTargets(Instant now) {
                if (nativeBackend && endedMinute(now) % 300 == 0) {
                    addQuotas();
                }
                return drain();
            }

            @Override
            protected List<MetricDatum> collectDatums(Map.Entry<Series, MetricSamples> target, long timestampSeconds) {
                Series series = target.getKey();
                return List.of(target.getValue().datum(series.metric(), series.unit(), series.dimensions(),
                        timestampSeconds));
            }

            @Override
            protected String accountId(Map.Entry<Series, MetricSamples> target) {
                return target.getKey().scope().accountId();
            }

            @Override
            protected String region(Map.Entry<Series, MetricSamples> target) {
                return target.getKey().scope().region();
            }

            @Override
            protected String targetName(Map.Entry<Series, MetricSamples> target) {
                return target.getKey().metric() + target.getKey().dimensions();
            }

            @Override
            protected VendedResource resource(Map.Entry<Series, MetricSamples> target) {
                return null;
            }
        };
    }

    void onStart(@Observes StartupEvent ignored) {
        publisher.start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publisher.stop();
    }

    void publish(Instant now) {
        publisher.publish(now);
    }

    /** {@code operations} with each request counted by what became of it. */
    DynamoDbOperations observing(DynamoDbOperations operations) {
        return call -> {
            if (!enabled || !OPERATIONS.contains(call.action())) {
                return operations.execute(call);
            }
            long startedAt = System.nanoTime();
            Reply reply;
            try {
                reply = operations.execute(call);
            } catch (AwsException refused) {
                count(call, () -> failed(call, refused.getHttpStatus(), refused.getErrorCode()));
                throw refused;
            } catch (RuntimeException failure) {
                count(call, () -> failed(call, failure instanceof JacksonException ? 400 : 500, ""));
                throw failure;
            }
            double millis = (System.nanoTime() - startedAt) / NANOS_PER_MILLI;
            count(call, () -> {
                if (reply.status() < 300) {
                    succeeded(call, reply.body(), millis);
                } else {
                    failed(call, reply.status(), JsonNodes.asText(reply.body().path("__type")));
                }
            });
            return reply;
        };
    }

    /** A request that cannot be counted is answered all the same. */
    private static void count(Call call, Runnable counting) {
        try {
            counting.run();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Cannot count a {0} request in the metrics", call.action());
        }
    }

    private void succeeded(Call call, JsonNode reply, double millis) {
        List<Dimension> operation = operation(call);
        List<Dimension> tables = tables(call);
        // "When a BatchGetItem, BatchWriteItem, or BatchExecuteStatement request specifies more than one table,
        // DynamoDB omits the TableName dimension". A transaction counts for each of its tables.
        if (tables.size() > 1 && call.action().startsWith("Batch")) {
            add(call.scope(), "SuccessfulRequestLatency", "Milliseconds", millis, operation);
            return;
        }
        for (Dimension table : tables) {
            List<Dimension> tableAndOperation = new ArrayList<>(List.of(table));
            tableAndOperation.addAll(operation);
            add(call.scope(), "SuccessfulRequestLatency", "Milliseconds", millis, tableAndOperation);
            if (Set.of("Query", "Scan").contains(call.action())) {
                add(call.scope(), "ReturnedItemCount", COUNT, reply.path("Count").doubleValue(), tableAndOperation);
            } else if ("ExecuteStatement".equals(call.action()) && reads(call)) {
                add(call.scope(), "ReturnedItemCount", COUNT, reply.path("Items").size(), tableAndOperation);
            }
        }
    }

    private void failed(Call call, int status, String error) {
        if (status >= 500) {
            for (Dimension table : tables(call)) {
                add(call.scope(), "SystemErrors", COUNT, 1, List.of(table, operation(call).getFirst()));
            }
        } else if (error.endsWith("ConditionalCheckFailedException")) {
            tables(call).forEach(table ->
                    add(call.scope(), "ConditionalCheckFailedRequests", COUNT, 1, List.of(table)));
        } else if (error.endsWith("ProvisionedThroughputExceededException") || error.endsWith("ThrottlingException")) {
            // A batch fails only when all of its items are throttled, which is when AWS counts it.
            for (Dimension table : tables(call)) {
                add(call.scope(), "ThrottledRequests", COUNT, 1, List.of(table, operation(call).getFirst()));
            }
        } else {
            add(call.scope(), "UserErrors", COUNT, 1, List.of());
        }
    }

    private static List<Dimension> tables(Call call) {
        return DynamoDbTableKeyAuthorizer.tablesOf(call.body()).stream().map(DynamoDbTableNames::resolve).distinct()
                .map(name -> new Dimension("TableName", name)).toList();
    }

    /** {@code Operation}, and the {@code OperationType} that a batch and a transaction of PartiQL have beside it. */
    private static List<Dimension> operation(Call call) {
        Dimension operation = new Dimension("Operation", call.action());
        return Set.of("BatchExecuteStatement", "ExecuteTransaction").contains(call.action())
                ? List.of(operation, new Dimension("OperationType", reads(call) ? "Read" : "Write"))
                : List.of(operation);
    }

    /** Whether PartiQL statements read. DynamoDB takes no batch and no transaction that does both. */
    private static boolean reads(Call call) {
        JsonNode body = call.body();
        JsonNode first = body.has("Statement") ? body
                : body.path(body.has("Statements") ? "Statements" : "TransactStatements").path(0);
        return JsonNodes.asText(first.path("Statement")).stripLeading().regionMatches(true, 0, "SELECT", 0, 6);
    }

    private void addQuotas() {
        tables.capacitySnapshots().stream().map(table -> new Scope(table.accountId(), table.region())).distinct()
                .forEach(scope -> {
                    for (String use : List.of("Reads", "Writes")) {
                        add(scope, "AccountMax" + use, COUNT, DynamoDbCapacityQuotas.ACCOUNT_MAX_CAPACITY_UNITS,
                                List.of());
                        add(scope, "AccountMaxTableLevel" + use, COUNT, DynamoDbCapacityQuotas.TABLE_MAX_CAPACITY_UNITS,
                                List.of());
                    }
                });
    }

    private synchronized void add(Scope scope, String metric, String unit, double value, List<Dimension> dimensions) {
        pending.computeIfAbsent(new Series(scope, metric, unit, dimensions), ignored -> new MetricSamples()).add(value);
    }

    private synchronized List<Map.Entry<Series, MetricSamples>> drain() {
        Map<Series, MetricSamples> drained = pending;
        pending = new HashMap<>();
        return List.copyOf(drained.entrySet());
    }
}
