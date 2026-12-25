package io.floci.aws.services.cloudtrail;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.services.cloudtrail.model.AdvancedEventSelector;
import io.floci.aws.services.cloudtrail.model.AggregationConfiguration;
import io.floci.aws.services.cloudtrail.model.EventSelector;
import io.floci.aws.services.cloudtrail.model.InsightSelector;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record CloudTrailEntry(
        Trail trail,
        List<EventSelector> selectors,
        List<AdvancedEventSelector> advancedSelectors,
        boolean logging,
        Long startLoggingTime,
        Long stopLoggingTime,
        Map<String, String> tags,
        Long latestDeliveryTime,
        String latestDeliveryError,
        List<InsightSelector> insightSelectors,
        List<AggregationConfiguration> aggregationConfigurations) {

    public CloudTrailEntry(Trail trail, List<EventSelector> selectors,
                           List<AdvancedEventSelector> advancedSelectors, boolean logging,
                           Long startLoggingTime, Long stopLoggingTime,
                           Map<String, String> tags) {
        this(trail, selectors, advancedSelectors, logging, startLoggingTime, stopLoggingTime,
                tags, null, null, null, null);
    }

    // Not Map.copyOf: AWS allows a tag with a null value (AddTags omitting "Value"),
    // and Map.copyOf/Map.of reject null values.
    public CloudTrailEntry {
        tags = tags == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
    }

    public CloudTrailEntry withTrail(Trail updated) {
        return new CloudTrailEntry(updated, selectors, advancedSelectors, logging,
                startLoggingTime, stopLoggingTime, tags,
                latestDeliveryTime, latestDeliveryError, insightSelectors, aggregationConfigurations);
    }

    /** Sets basic selectors, clearing any advanced selectors — a trail holds one kind or the other. */
    public CloudTrailEntry withSelectors(List<EventSelector> updated, boolean hasCustomSelectors) {
        Trail updatedTrail = withSelectorFlags(hasCustomSelectors, trail.hasInsightSelectors());
        return new CloudTrailEntry(updatedTrail, updated, List.of(), logging,
                startLoggingTime, stopLoggingTime, tags,
                latestDeliveryTime, latestDeliveryError, insightSelectors, aggregationConfigurations);
    }

    /** Sets advanced selectors, clearing any basic selectors — a trail holds one kind or the other. */
    public CloudTrailEntry withAdvancedSelectors(List<AdvancedEventSelector> updated, boolean hasCustomSelectors) {
        Trail updatedTrail = withSelectorFlags(hasCustomSelectors, trail.hasInsightSelectors());
        return new CloudTrailEntry(updatedTrail, List.of(), updated, logging,
                startLoggingTime, stopLoggingTime, tags,
                latestDeliveryTime, latestDeliveryError, insightSelectors, aggregationConfigurations);
    }

    /** @param updated null for a trail without Insights */
    public CloudTrailEntry withInsightSelectors(List<InsightSelector> updated) {
        return new CloudTrailEntry(withSelectorFlags(trail.hasCustomEventSelectors(), updated != null), selectors,
                advancedSelectors, logging, startLoggingTime, stopLoggingTime, tags,
                latestDeliveryTime, latestDeliveryError, updated, aggregationConfigurations);
    }

    /** @param updated null for a trail that aggregates nothing */
    public CloudTrailEntry withAggregationConfigurations(List<AggregationConfiguration> updated) {
        return new CloudTrailEntry(trail, selectors, advancedSelectors, logging,
                startLoggingTime, stopLoggingTime, tags,
                latestDeliveryTime, latestDeliveryError, insightSelectors, updated);
    }

    public CloudTrailEntry withTags(Map<String, String> updated) {
        return new CloudTrailEntry(trail, selectors, advancedSelectors, logging,
                startLoggingTime, stopLoggingTime, updated,
                latestDeliveryTime, latestDeliveryError, insightSelectors, aggregationConfigurations);
    }

    public CloudTrailEntry startLogging(long time) {
        return new CloudTrailEntry(trail, selectors, advancedSelectors, true, time,
                stopLoggingTime, tags,
                latestDeliveryTime, latestDeliveryError, insightSelectors, aggregationConfigurations);
    }

    public CloudTrailEntry stopLogging(long time) {
        return new CloudTrailEntry(trail, selectors, advancedSelectors, false, startLoggingTime,
                time, tags,
                latestDeliveryTime, latestDeliveryError, insightSelectors, aggregationConfigurations);
    }

    public CloudTrailEntry withDeliveryFailure(String error) {
        return new CloudTrailEntry(trail, selectors, advancedSelectors, logging,
                startLoggingTime, stopLoggingTime, tags, latestDeliveryTime, error,
                insightSelectors, aggregationConfigurations);
    }

    public CloudTrailEntry withDeliverySuccess(long time) {
        return new CloudTrailEntry(trail, selectors, advancedSelectors, logging,
                startLoggingTime, stopLoggingTime, tags, time, null,
                insightSelectors, aggregationConfigurations);
    }

    /** This trail with the settings, the selectors and the tags of {@code other}, which logs and delivers as it does. */
    CloudTrailEntry withSettingsOf(CloudTrailEntry other) {
        return new CloudTrailEntry(other.trail, other.selectors, other.advancedSelectors, logging,
                startLoggingTime, stopLoggingTime, other.tags, latestDeliveryTime, latestDeliveryError,
                other.insightSelectors, other.aggregationConfigurations);
    }

    private Trail withSelectorFlags(boolean hasCustomSelectors, boolean hasInsightSelectors) {
        return new Trail(
                trail.name(), trail.trailArn(), trail.s3BucketName(), trail.s3KeyPrefix(),
                trail.snsTopicArn(), trail.includeGlobalServiceEvents(), trail.isMultiRegionTrail(),
                trail.homeRegion(), trail.logFileValidationEnabled(), hasCustomSelectors,
                hasInsightSelectors, trail.isOrganizationTrail(), trail.kmsKeyId(),
                trail.cloudWatchLogsLogGroupArn(), trail.cloudWatchLogsRoleArn());
    }

    /** Returns a mutable copy suitable for merging in new tags. */
    public Map<String, String> mutableTags() {
        return new LinkedHashMap<>(tags);
    }
}
