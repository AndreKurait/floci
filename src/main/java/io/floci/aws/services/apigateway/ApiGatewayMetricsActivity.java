package io.floci.aws.services.apigateway;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * What the requests of REST and HTTP API stages and the events of WebSocket API stages did since the last
 * AWS/ApiGateway metrics tick, as the samples of each metric per stage and dimension set. A request on the thread that
 * serves it is observed from its start to its response by {@link #begin}, {@link #stage} or {@link #httpStage},
 * {@link #method}, {@link #cache}, {@link #integrationStarted}, {@link #integrationFinished} and {@link #finish}. A
 * REST stage's metrics are {@code 4XXError}, {@code 5XXError}, {@code Count}, {@code Latency},
 * {@code IntegrationLatency} and the cache counts; an HTTP stage's are {@code 4xx}, {@code 5xx}, {@code Count},
 * {@code Latency}, {@code IntegrationLatency} and {@code DataProcessed}. A WebSocket stage's events happen on no one
 * thread, so each is recorded as it happens by {@link #webSocketEvent} and {@link #webSocketIntegrationFinished}: its
 * metrics are {@code ConnectCount}, {@code MessageCount}, {@code ClientError}, {@code IntegrationError},
 * {@code ExecutionError} and {@code IntegrationLatency}.
 */
@ApplicationScoped
public class ApiGatewayMetricsActivity {

    static final String COUNT = "Count";
    static final String LATENCY = "Latency";
    static final String INTEGRATION_LATENCY = "IntegrationLatency";
    static final String CLIENT_ERRORS = "4XXError";
    static final String SERVER_ERRORS = "5XXError";
    static final String HTTP_CLIENT_ERRORS = "4xx";
    static final String HTTP_SERVER_ERRORS = "5xx";
    static final String DATA_PROCESSED = "DataProcessed";
    static final String CACHE_HITS = "CacheHitCount";
    static final String CACHE_MISSES = "CacheMissCount";

    private static final double NANOS_PER_MILLI = 1_000_000.0;

    /** The samples of one metric within one tick. */
    record Samples(long count, double sum, double minimum, double maximum) {

        static final Samples NONE = new Samples(0, 0, 0, 0);

        Samples add(double value) {
            if (count == 0) {
                return new Samples(1, value, value, value);
            }
            return new Samples(count + 1, sum + value, Math.min(minimum, value), Math.max(maximum, value));
        }
    }

    /**
     * A REST, HTTP or WebSocket API's stage, which the metrics it vends are attached to; an HTTP or WebSocket API's has
     * no name to carry, the dimension is its id.
     */
    record Stage(String accountId, String region, String apiId, String apiName, String stageName, boolean http,
                 boolean webSocket) {

        Stage(String accountId, String region, String apiId, String apiName, String stageName) {
            this(accountId, region, apiId, apiName, stageName, false, false);
        }

        Stage(String accountId, String region, String apiId, String apiName, String stageName, boolean http) {
            this(accountId, region, apiId, apiName, stageName, http, false);
        }

        /** Whether the stage's API is told apart by its id, as every API of API Gateway version 2 is. */
        boolean identifiedById() {
            return http || webSocket;
        }
    }

    /** The WebSocket API stage an event belongs to. */
    public record WebSocketStage(String accountId, String region, String apiId, String stageName) {
    }

    /** What a WebSocket API stage counts, one for each time it happens. */
    public enum WebSocketMetric {
        /** A message sent to the integration of the {@code $connect} route. */
        CONNECT_COUNT("ConnectCount"),
        /** A message sent to the API from a client, or from the API to one. */
        MESSAGE_COUNT("MessageCount"),
        /** A request answered with a 4XX before its integration was called. */
        CLIENT_ERROR("ClientError"),
        /** A request whose integration answered with a 4XX or a 5XX, or reported a function error. */
        INTEGRATION_ERROR("IntegrationError"),
        /** A failure to call the integration at all. */
        EXECUTION_ERROR("ExecutionError");

        private final String metricName;

        WebSocketMetric(String metricName) {
            this.metricName = metricName;
        }
    }

    /** The dimensions of a series: the API alone, the API and stage, or also the method and resource. */
    enum Scope { API, STAGE, METHOD }

    /** One dimension set of a stage; {@code httpMethod} and {@code resource} are set for {@link Scope#METHOD}. */
    record Series(Scope scope, String httpMethod, String resource) {
    }

    /** What one stage gathered since the previous drain, the samples of each metric by name per dimension set. */
    record Drained(Stage stage, Map<Series, Map<String, Samples>> series) {
    }

    /**
     * One finished request: the stage, the method detail when detailed metrics are on, and what it measured; the
     * bytes it moved are counted for an HTTP stage only.
     */
    record Request(Stage stage, String httpMethod, String resource, int status, double latencyMillis,
                   double integrationMillis, Boolean cacheHit, long dataBytes) {

        Request(Stage stage, String httpMethod, String resource, int status, double latencyMillis,
                double integrationMillis, Boolean cacheHit) {
            this(stage, httpMethod, resource, status, latencyMillis, integrationMillis, cacheHit, 0);
        }
    }

    private static final class Observation {
        private final long startedAt;
        private Stage stage;
        private String httpMethod;
        private String resource;
        private long integrationStartedAt = -1;
        private double integrationMillis = -1;
        private Boolean cacheHit;

        private Observation(long startedAt) {
            this.startedAt = startedAt;
        }
    }

    private final LongSupplier nanoClock;
    private final ThreadLocal<Observation> current = new ThreadLocal<>();
    private final Map<Stage, Map<Series, Map<String, Samples>>> pending = new HashMap<>();

    public ApiGatewayMetricsActivity() {
        this(System::nanoTime);
    }

    ApiGatewayMetricsActivity(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /** Starts observing the request the calling thread serves. */
    void begin() {
        current.set(new Observation(nanoClock.getAsLong()));
    }

    /** The stage the request is for, once it is known; a request that never reaches a stage counts nowhere. */
    void stage(String accountId, String region, String apiId, String apiName, String stageName) {
        Observation observation = current.get();
        if (observation != null) {
            observation.stage = new Stage(accountId, region, apiId, apiName, stageName);
        }
    }

    /** The HTTP API stage the request is for, once it is known; a request that never reaches a stage counts nowhere. */
    void httpStage(String accountId, String region, String apiId, String stageName) {
        Observation observation = current.get();
        if (observation != null) {
            observation.stage = new Stage(accountId, region, apiId, null, stageName, true);
        }
    }

    /** The method and resource the request matched, when the stage publishes detailed metrics for them. */
    void method(String httpMethod, String resource) {
        Observation observation = current.get();
        if (observation != null) {
            observation.httpMethod = httpMethod;
            observation.resource = resource;
        }
    }

    /** Whether the stage's response cache answered the request, for a method that has caching on. */
    void cache(boolean hit) {
        Observation observation = current.get();
        if (observation != null) {
            observation.cacheHit = hit;
        }
    }

    void integrationStarted() {
        Observation observation = current.get();
        if (observation != null) {
            observation.integrationStartedAt = nanoClock.getAsLong();
        }
    }

    void integrationFinished() {
        Observation observation = current.get();
        if (observation != null && observation.integrationStartedAt >= 0) {
            observation.integrationMillis = (nanoClock.getAsLong() - observation.integrationStartedAt)
                    / NANOS_PER_MILLI;
        }
    }

    /** Ends the observation of the request the calling thread served, which answered with {@code status}. */
    void finish(int status) {
        finish(status, () -> 0);
    }

    /**
     * As {@link #finish(int)}, for a request and response that together moved the bytes {@code dataBytes} counts;
     * it is asked only for a request of an HTTP stage, the one that publishes them.
     */
    void finish(int status, LongSupplier dataBytes) {
        Observation observation = current.get();
        current.remove();
        if (observation == null || observation.stage == null) {
            return;
        }
        record(new Request(observation.stage, observation.httpMethod, observation.resource, status,
                (nanoClock.getAsLong() - observation.startedAt) / NANOS_PER_MILLI, observation.integrationMillis,
                observation.cacheHit, observation.stage.http() ? dataBytes.getAsLong() : 0));
    }

    synchronized void record(Request request) {
        Map<Series, Map<String, Samples>> series = pending.computeIfAbsent(request.stage(), key -> new HashMap<>());
        add(series, new Series(Scope.API, null, null), request);
        add(series, new Series(Scope.STAGE, null, null), request);
        if (request.httpMethod() != null && request.resource() != null) {
            add(series, new Series(Scope.METHOD, request.httpMethod(), request.resource()), request);
        }
    }

    /** Counts one occurrence of {@code metric} for a WebSocket API stage, under its API and under its stage. */
    public void webSocketEvent(WebSocketStage stage, WebSocketMetric metric) {
        recordWebSocket(stage, metric.metricName, 1);
    }

    /** The moment an integration is called, for {@link #webSocketIntegrationFinished}. */
    public long webSocketIntegrationStarted() {
        return nanoClock.getAsLong();
    }

    /** Records how long the integration called at {@code startedAt} took to answer, as its {@code IntegrationLatency}. */
    public void webSocketIntegrationFinished(WebSocketStage stage, long startedAt) {
        recordWebSocket(stage, INTEGRATION_LATENCY, (nanoClock.getAsLong() - startedAt) / NANOS_PER_MILLI);
    }

    private synchronized void recordWebSocket(WebSocketStage webSocketStage, String metric, double value) {
        Stage stage = new Stage(webSocketStage.accountId(), webSocketStage.region(), webSocketStage.apiId(), null,
                webSocketStage.stageName(), false, true);
        Map<Series, Map<String, Samples>> series = pending.computeIfAbsent(stage, key -> new HashMap<>());
        for (Scope scope : List.of(Scope.API, Scope.STAGE)) {
            add(series.computeIfAbsent(new Series(scope, null, null), ignored -> new LinkedHashMap<>()), metric,
                    value);
        }
    }

    private static void add(Map<Series, Map<String, Samples>> series, Series key, Request request) {
        Map<String, Samples> samples = series.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
        boolean http = request.stage().http();
        add(samples, COUNT, 1);
        add(samples, http ? HTTP_CLIENT_ERRORS : CLIENT_ERRORS, request.status() / 100 == 4 ? 1 : 0);
        add(samples, http ? HTTP_SERVER_ERRORS : SERVER_ERRORS, request.status() / 100 == 5 ? 1 : 0);
        add(samples, LATENCY, request.latencyMillis());
        if (request.integrationMillis() >= 0) {
            add(samples, INTEGRATION_LATENCY, request.integrationMillis());
        }
        if (http) {
            add(samples, DATA_PROCESSED, request.dataBytes());
        }
        if (request.cacheHit() != null) {
            add(samples, request.cacheHit() ? CACHE_HITS : CACHE_MISSES, 1);
        }
    }

    private static void add(Map<String, Samples> samples, String metric, double value) {
        samples.merge(metric, Samples.NONE.add(value), (held, ignored) -> held.add(value));
    }

    /** Hands over the stages that gathered samples since the previous call and starts the next tick empty. */
    synchronized List<Drained> drain() {
        List<Drained> drained = new ArrayList<>();
        for (Map.Entry<Stage, Map<Series, Map<String, Samples>>> entry : pending.entrySet()) {
            drained.add(new Drained(entry.getKey(), entry.getValue()));
        }
        pending.clear();
        return drained;
    }
}
