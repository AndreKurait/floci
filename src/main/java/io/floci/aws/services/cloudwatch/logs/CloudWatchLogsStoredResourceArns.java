package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What IAM asks CloudWatch Logs of the resources a request names: the caller's delivery of the id it was created
 * with, the delivery destinations the deliveries from a delivery source send to, the log groups a query reads, and the
 * tags of a log group, a destination, a delivery source, a delivery destination, a delivery or an anomaly detector.
 */
@ApplicationScoped
public class CloudWatchLogsStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "logs";
    private static final String LOG_GROUP = CloudWatchLogsResourceType.LOG_GROUP.prefix();
    private static final String ALL_STREAMS = ":*";
    /** A log group's ARN that ends in {@code :*} or {@code :}, or a stream's whose group is given so. */
    private static final Pattern SUFFIXED_GROUP = Pattern.compile("(.*:" + LOG_GROUP + "[^:]+):\\*?(:"
            + CloudWatchLogsResourceType.LOG_STREAM.prefix() + ".*)?");

    private final CloudWatchLogsService logs;
    private final CloudWatchLogsCrossAccountService destinations;
    private final CloudWatchLogsDeliveryService deliveries;
    private final CloudWatchLogsAnomalyDetectorService detectors;

    @Inject
    public CloudWatchLogsStoredResourceArns(CloudWatchLogsService logs, CloudWatchLogsCrossAccountService destinations,
                                            CloudWatchLogsDeliveryService deliveries,
                                            CloudWatchLogsAnomalyDetectorService detectors) {
        this.logs = logs;
        this.destinations = destinations;
        this.deliveries = deliveries;
        this.detectors = detectors;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** The ARN of the caller's delivery of the id {@code names} gives, as the service stored it; empty for none. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (!CloudWatchLogsResourceType.DELIVERY.stem().equals(type) || names.size() != 1) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(deliveries.getDelivery(names.getFirst(), region).getArn());
        } catch (AwsException notFound) {
            return Optional.empty();
        }
    }

    /** The log group's ARN without the {@code :*} or {@code :} its handlers drop from one a request gives. */
    @Override
    public Optional<String> spelled(String arn) {
        Matcher suffixed = SUFFIXED_GROUP.matcher(arn);
        return !AwsArnUtils.isArnFor(arn, NAMESPACE) || !suffixed.matches() ? Optional.empty()
                : Optional.of(suffixed.group(1) + Objects.requireNonNullElse(suffixed.group(2), ""));
    }

    /**
     * The delivery destinations the caller's deliveries from the delivery source a {@code name} names send to, or the
     * log groups the caller's query a {@code queryId} names reads.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        return switch (member) {
            case "name" -> deliveries.destinationArnsFrom(value, region);
            case "queryId" -> logs.queriedLogGroupArns(value, region);
            default -> List.of();
        };
    }

    /**
     * The tags of the log group, destination, delivery source, delivery destination, delivery or anomaly detector
     * whose ARN is {@code arn}, in the account the ARN names, whichever account the request is made in, so a Deny on
     * the resource's tags holds for a request of another account too. A log stream's ARN names none, Floci holding no tags
     * on a stream. A log group is read in place by the name its ARN gives, a trailing {@code :*} dropped as its tag
     * handlers drop it, in the ARN's Region. A resource Floci does not hold has none. A tag without a value reads as
     * an empty one.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String region = parsed.region();
        if (account.isBlank() || region.isBlank()) {
            return Map.of();
        }
        String resource = parsed.resource();
        if (resource.startsWith(LOG_GROUP)) {
            String name = resource.substring(LOG_GROUP.length());
            name = name.endsWith(ALL_STREAMS) ? name.substring(0, name.length() - ALL_STREAMS.length()) : name;
            return name.isEmpty() || name.indexOf(':') >= 0 ? Map.of()
                    : StoredResourceArns.withEmptyValues(logs.groupTagsInAccount(account, region, name));
        }
        if (CloudWatchLogsCrossAccountService.isCrossAccountDestinationArn(arn)) {
            return StoredResourceArns.withEmptyValues(destinations.storedDestinationTags(arn));
        }
        if (CloudWatchLogsAnomalyDetectorService.isAnomalyDetectorArn(arn)) {
            return StoredResourceArns.withEmptyValues(detectors.storedTags(arn));
        }
        return StoredResourceArns.withEmptyValues(deliveries.storedTags(arn));
    }
}
