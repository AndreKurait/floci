package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.QueryTimestamps;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** The anomaly detection models of an account. Floci keeps their definitions and trains none. */
@ApplicationScoped
public class CloudWatchAnomalyDetectorsService {

    public static final String SINGLE = "SingleMetricAnomalyDetector";
    public static final String MATH = "MetricMathAnomalyDetector";
    static final String ID = "AnomalyDetectorId";
    private static final String IDS = "AnomalyDetectorIds";
    private static final String TYPES = "AnomalyDetectorTypes";
    private static final String QUERIES = "MetricDataQueries";
    private static final String RANGES = "ExcludedTimeRanges";
    private static final String NAMESPACE = "Namespace";
    private static final String METRIC = "MetricName";
    private static final String DIMENSIONS = "Dimensions";
    private static final String STAT = "Stat";
    /** The members that named a single metric before {@link #SINGLE} did. */
    static final List<String> METRIC_MEMBERS = List.of(NAMESPACE, METRIC, DIMENSIONS, STAT);
    /** The reference: "You can specify as many as 10 time ranges." */
    private static final int MAX_RANGES = 10;
    private static final int MAX_DIMENSIONS = 30;
    private static final int MAX_IDS = 50;
    private static final int MAX_PAGE = 100;

    private static final String NUMBER = "\\d+(\\.\\d{0,10})?([Ee][+-]?\\d+)?";
    private static final String PERCENT = "(\\d{1,2}(\\.\\d{0,10})?|100(\\.0{0,10})?)%";
    /** The statistics the model of the API takes. */
    private static final Pattern STATISTIC = Pattern.compile(
            "(SampleCount|Average|Sum|Minimum|Maximum|IQM|(p|tc|tm|ts|wm)(\\d{1,2}(\\.\\d{0,10})?|100)"
                    + "|[ou]\\d+(\\.\\d*)?)(_E|_L|_H)?"
                    + "|(TM|TC|TS|WM)\\((" + PERCENT + ")?:" + PERCENT + "\\)"
                    + "|(TM|TC|TS|WM)\\(" + PERCENT + ":(" + PERCENT + ")?\\)"
                    + "|(TM|TC|TS|WM|PR)\\(" + NUMBER + ":(" + NUMBER + ")?\\)"
                    + "|(TM|TC|TS|WM|PR)\\((" + NUMBER + ")?:" + NUMBER + "\\)");

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StorageBackend<String, AnomalyDetector> detectors;
    private final CloudWatchMetricsService metrics;
    private final RegionResolver regions;

    @Inject
    public CloudWatchAnomalyDetectorsService(StorageFactory storageFactory, CloudWatchMetricsService metrics,
                                             RegionResolver regions) {
        this(storageFactory.create("cloudwatchmetrics", "cwanomalydetectors.json",
                new TypeReference<Map<String, AnomalyDetector>>() {}), metrics, regions);
    }

    CloudWatchAnomalyDetectorsService(StorageBackend<String, AnomalyDetector> detectors,
                                      CloudWatchMetricsService metrics, RegionResolver regions) {
        this.detectors = detectors;
        this.metrics = metrics;
        this.regions = regions;
    }

    /** Creates the model a {@code PutAnomalyDetector} request defines, or replaces how the one there is trained. */
    public synchronized AnomalyDetector put(JsonNode request, String region) {
        AnomalyDetector defined = defined(request);
        String id = having(defined.subject(), region).map(AnomalyDetector::id)
                .orElseGet(() -> UUID.randomUUID().toString());
        AnomalyDetector detector = new AnomalyDetector(id, defined.subject(), defined.configuration(),
                defined.characteristics());
        detectors.put(key(region, id), detector);
        return detector;
    }

    /** As {@link #put}, but empty when there is a model on the same metric already, which stays as it is. */
    public synchronized Optional<AnomalyDetector> create(JsonNode request, String region) {
        return having(defined(request).subject(), region).isPresent() ? Optional.empty()
                : Optional.of(put(request, region));
    }

    /** Whether {@code detector} is on the metric or the metric math that {@code request} names. */
    public boolean isOn(AnomalyDetector detector, JsonNode request) {
        return detector.subject().equals(subject(request));
    }

    public Optional<AnomalyDetector> find(String id, String region) {
        return detectors.get(key(region, id));
    }

    /** The request that makes {@code detector} as it is. */
    public static ObjectNode definition(AnomalyDetector detector) {
        ObjectNode request = ((ObjectNode) detector.subject()).deepCopy();
        request.set("Configuration", detector.configuration());
        if (detector.characteristics() != null) {
            request.set("MetricCharacteristics", detector.characteristics());
        }
        return request;
    }

    PaginatedResult<AnomalyDetector> describe(JsonNode request, String region) {
        Set<String> ids = texts(request, IDS, MAX_IDS);
        Set<String> types = texts(request, TYPES, 2);
        if (!ids.isEmpty() && Set.of(NAMESPACE, METRIC, DIMENSIONS, TYPES).stream().anyMatch(request::hasNonNull)) {
            throw CloudWatchMetricsException.invalidParameterCombination(IDS + " cannot be used with " + NAMESPACE
                    + ", " + METRIC + ", " + DIMENSIONS + " or " + TYPES + ".");
        }
        types.stream().filter(type -> !Set.of("SINGLE_METRIC", "METRIC_MATH").contains(type)).findFirst()
                .ifPresent(type -> {
                    throw CloudWatchMetricsException.invalidParameterValue("Invalid anomaly detector type: " + type);
                });
        int limit = request.hasNonNull("MaxResults") ? request.get("MaxResults").asInt(0) : MAX_PAGE;
        if (limit < 1 || limit > MAX_PAGE) {
            throw CloudWatchMetricsException.invalidParameterValue("MaxResults must be between 1 and " + MAX_PAGE
                    + ".");
        }
        boolean single = types.isEmpty() || types.contains("SINGLE_METRIC");
        List<AnomalyDetector> found = detectors.scan(key -> key.startsWith(region + "::")).stream()
                .filter(detector -> !ids.isEmpty() ? ids.contains(detector.id())
                        : detector.subject().has(MATH) ? types.contains("METRIC_MATH")
                        : single && matches(request, detector.subject().get(SINGLE)))
                .toList();
        return Pagination.paginate(found, AnomalyDetector::id, limit, JsonNodes.asText(request.path("NextToken"), null),
                "anomaly-detectors:" + regions.getAccountId() + ":" + region,
                ignored -> new AwsException("InvalidNextToken", "Invalid NextToken.", 400));
    }

    /** Deletes the model with the id, or on the metric or the metric math, that {@code request} names. */
    public synchronized void delete(JsonNode request, String region) {
        Optional<AnomalyDetector> detector;
        if (request.hasNonNull(ID)) {
            if (METRIC_MEMBERS.stream().anyMatch(request::hasNonNull) || request.hasNonNull(SINGLE)
                    || request.hasNonNull(MATH)) {
                throw CloudWatchMetricsException.invalidParameterCombination(
                        ID + " cannot be used with the metric of the anomaly detector.");
            }
            detector = find(JsonNodes.asText(request.get(ID)), region);
        } else {
            detector = having(subject(request), region);
        }
        detectors.delete(key(region, detector.orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "The anomaly detector does not exist.", 404)).id()));
    }

    private AnomalyDetector defined(JsonNode request) {
        JsonNode spikes = request.path("MetricCharacteristics").path("PeriodicSpikes");
        return new AnomalyDetector(null, subject(request), configuration(request.path("Configuration")),
                spikes.isBoolean() ? MAPPER.createObjectNode().set("PeriodicSpikes", spikes) : null);
    }

    private Optional<AnomalyDetector> having(JsonNode subject, String region) {
        return detectors.scan(key -> key.startsWith(region + "::")).stream()
                .filter(detector -> detector.subject().equals(subject)).findFirst();
    }

    private ObjectNode subject(JsonNode request) {
        boolean flat = METRIC_MEMBERS.stream().anyMatch(request::hasNonNull);
        boolean single = request.hasNonNull(SINGLE);
        boolean math = request.hasNonNull(MATH);
        if (single && math || flat && (single || math)) {
            throw CloudWatchMetricsException.invalidParameterCombination("Only one of " + SINGLE + ", " + MATH
                    + " and the parameters " + String.join(", ", METRIC_MEMBERS) + " can be used.");
        }
        ObjectNode subject = MAPPER.createObjectNode();
        if (math) {
            subject.putObject(MATH).set(QUERIES, queries(request.get(MATH).path(QUERIES)));
        } else {
            subject.set(SINGLE, metric(single ? request.get(SINGLE) : request));
        }
        return subject;
    }

    private ObjectNode metric(JsonNode given) {
        for (String required : List.of(NAMESPACE, METRIC, STAT)) {
            if (JsonNodes.asText(given.path(required), "").isBlank()) {
                throw CloudWatchMetricsException.missingParameter(required);
            }
        }
        String namespace = JsonNodes.asText(given.get(NAMESPACE));
        String name = JsonNodes.asText(given.get(METRIC));
        String stat = JsonNodes.asText(given.get(STAT));
        if (namespace.length() > 255 || namespace.startsWith(":")) {
            throw invalid(NAMESPACE, namespace);
        }
        if (name.length() > 255) {
            throw invalid(METRIC, name);
        }
        if (stat.length() > 50 || !STATISTIC.matcher(stat).matches()) {
            throw invalid(STAT, stat);
        }
        String account = JsonNodes.asText(given.path("AccountId"), null);
        if (account != null && !account.equals(regions.getAccountId())) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "Anomaly detectors on another account's metrics are not currently supported.");
        }
        ObjectNode metric = MAPPER.createObjectNode().put(NAMESPACE, namespace).put(METRIC, name);
        metric.set(DIMENSIONS, dimensions(given.path(DIMENSIONS)));
        return metric.put(STAT, stat);
    }

    /** The dimensions in the order of their names, as a metric is the same in any. */
    private static ArrayNode dimensions(JsonNode given) {
        if (given.size() > MAX_DIMENSIONS) {
            throw CloudWatchMetricsException.invalidParameterValue("A metric has at most " + MAX_DIMENSIONS
                    + " dimensions.");
        }
        List<ObjectNode> dimensions = new ArrayList<>();
        for (JsonNode dimension : given) {
            String name = JsonNodes.asText(dimension.path("Name"), "");
            String value = JsonNodes.asText(dimension.path("Value"), "");
            if (name.isBlank() || value.isBlank()) {
                throw CloudWatchMetricsException.missingParameter(DIMENSIONS + ".member.N."
                        + (name.isBlank() ? "Name" : "Value"));
            }
            dimensions.add(MAPPER.createObjectNode().put("Name", name).put("Value", value));
        }
        dimensions.sort(Comparator.comparing(dimension -> dimension.get("Name").asString()));
        return MAPPER.createArrayNode().addAll(dimensions);
    }

    private ArrayNode queries(JsonNode given) {
        if (given.isEmpty()) {
            throw CloudWatchMetricsException.missingParameter(MATH + "." + QUERIES);
        }
        List<AlarmMetricDataQuery> queries = new ArrayList<>();
        try {
            given.forEach(query -> queries.add(MAPPER.treeToValue(query, AlarmMetricDataQuery.class)));
        } catch (JacksonException malformed) {
            throw CloudWatchMetricsException.invalidParameterValue("Invalid " + QUERIES + ".");
        }
        metrics.requireOneSeries(queries);
        return MAPPER.valueToTree(queries);
    }

    private static ObjectNode configuration(JsonNode given) {
        ObjectNode configuration = MAPPER.createObjectNode();
        ArrayNode ranges = configuration.putArray(RANGES);
        if (given.path(RANGES).size() > MAX_RANGES) {
            throw CloudWatchMetricsException.invalidParameterValue(RANGES + " can have at most " + MAX_RANGES
                    + " time ranges.");
        }
        for (JsonNode range : given.path(RANGES)) {
            ranges.addObject().put("StartTime", time(range, "StartTime")).put("EndTime", time(range, "EndTime"));
        }
        String timezone = JsonNodes.asText(given.path("MetricTimezone"), null);
        if (timezone != null) {
            if (timezone.length() > 50) {
                throw invalid("MetricTimezone", timezone);
            }
            configuration.put("MetricTimezone", timezone);
        }
        choice(given, "AdaptationSpeed", Set.of("FAST", "NORMAL", "SLOW"), configuration);
        choice(given, "OutlierFilteringStrength", Set.of("MINIMAL", "MODERATE", "STRICT"), configuration);
        return configuration;
    }

    private static void choice(JsonNode given, String name, Set<String> values, ObjectNode configuration) {
        String value = JsonNodes.asText(given.path(name), null);
        if (value != null) {
            if (!values.contains(value)) {
                throw invalid(name, value);
            }
            configuration.put(name, value);
        }
    }

    private static long time(JsonNode range, String name) {
        Instant time = QueryTimestamps.parse("InvalidParameterValue", name, JsonNodes.asText(range.path(name), null));
        if (time == null) {
            throw CloudWatchMetricsException.missingParameter("Configuration." + RANGES + ".member.N." + name);
        }
        return time.getEpochSecond();
    }

    private static boolean matches(JsonNode request, JsonNode metric) {
        return matches(request, metric, NAMESPACE) && matches(request, metric, METRIC)
                && request.path(DIMENSIONS).valueStream().allMatch(wanted -> metric.get(DIMENSIONS).valueStream()
                        .anyMatch(held -> matches(wanted, held, "Name") && matches(wanted, held, "Value")));
    }

    private static boolean matches(JsonNode wanted, JsonNode values, String name) {
        return !wanted.hasNonNull(name) || JsonNodes.asText(wanted.get(name)).equals(values.path(name).asString());
    }

    private static Set<String> texts(JsonNode request, String name, int maximum) {
        if (request.path(name).size() > maximum) {
            throw CloudWatchMetricsException.invalidParameterValue(name + " can have at most " + maximum + " entries.");
        }
        return Set.copyOf(request.path(name).valueStream().map(JsonNodes::asText).distinct().toList());
    }

    private static AwsException invalid(String name, String value) {
        return CloudWatchMetricsException.invalidParameterValue("Invalid " + name + ": " + value);
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }
}
