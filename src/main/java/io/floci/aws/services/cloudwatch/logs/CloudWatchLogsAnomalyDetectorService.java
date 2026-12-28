package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.cloudwatch.logs.model.LogAnomalyDetector;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** The log anomaly detectors of an account. Floci keeps what they are set to, trains no model and finds nothing. */
@ApplicationScoped
public class CloudWatchLogsAnomalyDetectorService {

    private static final String SERVICE = "logs";
    private static final String DETECTOR = CloudWatchLogsResourceType.ANOMALY_DETECTOR.prefix();
    private static final String ARN = "anomalyDetectorArn";
    private static final String GROUPS = "logGroupArnList";
    private static final String FREQUENCY = "evaluationFrequency";
    private static final String PATTERN = "filterPattern";
    private static final String VISIBILITY = "anomalyVisibilityTime";
    /** The guide: "If you don't adjust the visibility time [...], 21 days is used as the default." */
    private static final int DEFAULT_VISIBILITY = 21;
    private static final int MAX_PAGE = 50;
    private static final int MAX_TAGS = 50;

    private final StorageBackend<String, LogAnomalyDetector> detectors;
    private final CloudWatchLogsService logs;
    private final LogGroupKeyAuthorizer keys;
    private final RegionResolver regions;
    private final Clock clock;
    private final SignedMarkers markers = new SignedMarkers();

    @Inject
    public CloudWatchLogsAnomalyDetectorService(StorageFactory storageFactory, CloudWatchLogsService logs,
                                                LogGroupKeyAuthorizer keys, RegionResolver regions) {
        this(storageFactory.create("cloudwatchlogs", "cwlogs-anomaly-detectors.json",
                new TypeReference<Map<String, LogAnomalyDetector>>() {}), logs, keys, regions, Clock.systemUTC());
    }

    CloudWatchLogsAnomalyDetectorService(StorageBackend<String, LogAnomalyDetector> detectors,
                                         CloudWatchLogsService logs, LogGroupKeyAuthorizer keys,
                                         RegionResolver regions, Clock clock) {
        this.detectors = detectors;
        this.logs = logs;
        this.keys = keys;
        this.regions = regions;
        this.clock = clock;
    }

    /** Whether {@code arn} names a log anomaly detector, in any account or Region. */
    public static boolean isAnomalyDetectorArn(String arn) {
        return AwsArnUtils.isArnFor(arn, SERVICE) && AwsArnUtils.parse(arn).resource().startsWith(DETECTOR);
    }

    /**
     * Creates the detector a {@code CreateLogAnomalyDetector} request of {@code caller} defines.
     *
     * @throws AwsException {@code AccessDeniedException} where the caller or CloudWatch Logs may not use its key
     */
    public LogAnomalyDetector create(JsonNode request, Caller caller, String region) {
        CloudWatchLogsRequestShapes.check("CreateLogAnomalyDetector", request);
        List<String> groups = logGroups(request.path(GROUPS).valueStream().map(JsonNodes::asText).toList(), region);
        String id = UUID.randomUUID().toString();
        String arn = arn(id, region);
        String key = text(request, "kmsKeyId");
        if (key != null) {
            key = keys.requireAssignable(caller, key, arn);
        }
        long now = clock.millis();
        LogAnomalyDetector detector = new LogAnomalyDetector(arn, text(request, "detectorName"), groups,
                text(request, FREQUENCY), text(request, PATTERN), key,
                JsonNodes.asLong(request.path(VISIBILITY), DEFAULT_VISIBILITY), true, now, now,
                tags(request.path("tags")));
        detectors.put(key(region, id), detector);
        return detector;
    }

    /** Changes what an {@code UpdateLogAnomalyDetector} request gives. */
    public LogAnomalyDetector update(JsonNode request, String region) {
        CloudWatchLogsRequestShapes.check("UpdateLogAnomalyDetector", request);
        return change(text(request, ARN), region, current -> new LogAnomalyDetector(current.anomalyDetectorArn(),
                current.detectorName(), current.logGroupArnList(),
                orElse(text(request, FREQUENCY), current.evaluationFrequency()),
                orElse(text(request, PATTERN), current.filterPattern()), current.kmsKeyId(),
                JsonNodes.asLong(request.path(VISIBILITY), current.anomalyVisibilityTime()),
                request.path("enabled").asBoolean(), current.creationTimeStamp(), clock.millis(), current.tags()));
    }

    /** Gives the detector another name and log group, each null to stay: AWS CloudFormation changes both in place. */
    public LogAnomalyDetector watch(String arn, String name, List<String> logGroupArns, String region) {
        List<String> groups = logGroupArns == null ? null : logGroups(logGroupArns, region);
        return change(arn, region, current -> new LogAnomalyDetector(current.anomalyDetectorArn(),
                orElse(name, current.detectorName()), groups == null ? current.logGroupArnList() : groups,
                current.evaluationFrequency(), current.filterPattern(), current.kmsKeyId(),
                current.anomalyVisibilityTime(), current.enabled(), current.creationTimeStamp(), clock.millis(),
                current.tags()));
    }

    /** Puts back what {@code before} says of its detector, but for the tags. */
    public void restore(LogAnomalyDetector before, String region) {
        change(before.anomalyDetectorArn(), region, current -> before.withTags(current.tags()));
    }

    public LogAnomalyDetector get(String arn, String region) {
        return find(arn, region).orElseThrow(CloudWatchLogsAnomalyDetectorService::notFound);
    }

    public synchronized void delete(String arn, String region) {
        get(arn, region);
        detectors.delete(key(region, id(arn)));
    }

    PaginatedResult<LogAnomalyDetector> list(JsonNode request, String region) {
        CloudWatchLogsRequestShapes.check("ListLogAnomalyDetectors", request);
        String group = text(request, "filterLogGroupArn");
        List<LogAnomalyDetector> matching = detectors.scan(key -> key.startsWith(key(region, ""))).stream()
                .filter(detector -> group == null || detector.logGroupArnList().contains(group)).toList();
        return Pagination.paginateExpiring(matching, LogAnomalyDetector::anomalyDetectorArn,
                JsonNodes.asInt(request.path("limit"), MAX_PAGE), text(request, "nextToken"),
                "anomaly-detectors:" + regions.getAccountId() + ":" + region + ":" + group, clock, Duration.ofHours(24),
                markers, token -> invalid("Invalid nextToken."));
    }

    /** Checks a {@code ListAnomalies} request, which has nothing to list. */
    void checkListAnomalies(JsonNode request, String region) {
        CloudWatchLogsRequestShapes.check("ListAnomalies", request);
        String arn = text(request, ARN);
        if (arn != null) {
            get(arn, region);
        }
        if (request.hasNonNull("nextToken")) {
            throw invalid("Invalid nextToken.");
        }
    }

    /**
     * The tags of the detector {@code arn} names, read in the account and Region of the ARN whichever account asks;
     * none for one Floci does not hold.
     */
    Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return !regions.partitionForRegion(parsed.region()).equals(parsed.partition()) ? Map.of()
                : AccountAwareStorageBackend.readInAccount(detectors, parsed.accountId(),
                        key(parsed.region(), id(arn))).map(LogAnomalyDetector::tags).orElse(Map.of());
    }

    void tag(String arn, Map<String, String> tags, String region) {
        change(arn, region, current -> {
            Map<String, String> merged = TagCommits.with(current.tags(), tags);
            if (SystemTags.counted(merged) > MAX_TAGS) {
                throw new AwsException("TooManyTagsException",
                        "A resource can have no more than " + MAX_TAGS + " tags.", 400);
            }
            return current.withTags(merged);
        });
    }

    void untag(String arn, List<String> tagKeys, String region) {
        change(arn, region, current -> current.withTags(TagCommits.without(current.tags(), tagKeys)));
    }

    private synchronized LogAnomalyDetector change(String arn, String region,
                                                   UnaryOperator<LogAnomalyDetector> change) {
        LogAnomalyDetector changed = change.apply(get(arn, region));
        detectors.put(key(region, id(arn)), changed);
        return changed;
    }

    private Optional<LogAnomalyDetector> find(String arn, String region) {
        return isAnomalyDetectorArn(arn) && arn.equals(arn(id(arn), region)) ? detectors.get(key(region, id(arn)))
                : Optional.empty();
    }

    /** "You can specify only one log group ARN." */
    private List<String> logGroups(List<String> arns, String region) {
        if (arns.size() != 1) {
            throw invalid("logGroupArnList must have the ARN of one log group.");
        }
        String arn = arns.getFirst();
        if (!AwsArnUtils.looksLikeArn(arn)) {
            throw invalid("logGroupArnList must have the ARN of a log group.");
        }
        LogTransformerTarget group = logs.resolveTransformerTarget(arn, region);
        logs.requireStandardLogGroup(group.name(), region, "Log anomaly detectors");
        return List.of(group.arn());
    }

    private String arn(String id, String region) {
        return regions.buildArn(SERVICE, region, DETECTOR + id);
    }

    private static String id(String arn) {
        return AwsArnUtils.parse(arn).resource().substring(DETECTOR.length());
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }

    private static String text(JsonNode request, String member) {
        return JsonNodes.asText(request.path(member), null);
    }

    private static Map<String, String> tags(JsonNode given) {
        Map<String, String> tags = new HashMap<>();
        given.properties().forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        return tags;
    }

    private static String orElse(String given, String current) {
        return given == null ? current : given;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    private static AwsException notFound() {
        return new AwsException("ResourceNotFoundException", "The specified anomaly detector does not exist.", 400);
    }
}
