package io.floci.aws.services.lambda.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class EventSourceMapping {

    private String uuid;
    private String functionArn;
    private String functionName;
    private String accountId;
    private String eventSourceArn;
    private String queueUrl;
    private String region;
    private boolean enabled = true;
    private int batchSize = 10;
    private Integer maximumBatchingWindowInSeconds;
    private String state = "Enabled";
    private long lastModified;
    private String startingPosition;
    private Long startingPositionTimestamp;
    private List<String> functionResponseTypes = new ArrayList<>();
    private Map<String, String> shardSequenceNumbers = new HashMap<>();
    private ScalingConfig scalingConfig;
    private MetricsConfig metricsConfig;
    private ProvisionedPollerConfig provisionedPollerConfig;
    private String systemLogLevel;
    private KafkaEventSourceConfig kafkaConfig;
    private Map<String, String> documentDbConfig;
    private List<String> queues;
    private String kmsKeyArn;
    private Boolean bisectBatchOnFunctionError;
    private Integer maximumRetryAttempts;
    private Integer maximumRecordAgeInSeconds;
    private Integer parallelizationFactor;
    private Integer tumblingWindowInSeconds;
    private Map<String, ShardWindow> shardWindows = new ConcurrentHashMap<>();
    private DestinationConfig destinationConfig;
    private FilterCriteria filterCriteria;
    private Map<String, Object> selfManagedEventSource;
    private List<String> topics = new ArrayList<>();
    private List<Map<String, Object>> sourceAccessConfigurations = new ArrayList<>();
    private volatile Map<String, String> tags = new HashMap<>();

    public EventSourceMapping() {
    }

    public String getUuid() { return uuid; }
    public void setUuid(String uuid) { this.uuid = uuid; }

    public String getFunctionArn() { return functionArn; }
    public void setFunctionArn(String functionArn) { this.functionArn = functionArn; }

    public String getFunctionName() { return functionName; }
    public void setFunctionName(String functionName) { this.functionName = functionName; }

    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }

    public String getEventSourceArn() { return eventSourceArn; }
    public void setEventSourceArn(String eventSourceArn) { this.eventSourceArn = eventSourceArn; }

    public String getQueueUrl() { return queueUrl; }
    public void setQueueUrl(String queueUrl) { this.queueUrl = queueUrl; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public int getBatchSize() { return batchSize; }
    public void setBatchSize(int batchSize) { this.batchSize = batchSize; }

    /** Seconds to accumulate an underfilled batch before invoking; {@code null} or 0 means invoke as soon as messages arrive. */
    public Integer getMaximumBatchingWindowInSeconds() { return maximumBatchingWindowInSeconds; }
    public void setMaximumBatchingWindowInSeconds(Integer maximumBatchingWindowInSeconds) {
        this.maximumBatchingWindowInSeconds = maximumBatchingWindowInSeconds;
    }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public long getLastModified() { return lastModified; }
    public void setLastModified(long lastModified) { this.lastModified = lastModified; }

    public String getStartingPosition() { return startingPosition; }
    public void setStartingPosition(String startingPosition) { this.startingPosition = startingPosition; }

    /** Epoch milliseconds; only ever set alongside an {@code AT_TIMESTAMP} starting position. */
    public Long getStartingPositionTimestamp() { return startingPositionTimestamp; }
    public void setStartingPositionTimestamp(Long startingPositionTimestamp) {
        this.startingPositionTimestamp = startingPositionTimestamp;
    }

    public List<String> getFunctionResponseTypes() { return functionResponseTypes; }
    public void setFunctionResponseTypes(List<String> functionResponseTypes) {
        this.functionResponseTypes = functionResponseTypes != null ? functionResponseTypes : new ArrayList<>();
    }

    public boolean isReportBatchItemFailures() {
        return functionResponseTypes != null && functionResponseTypes.contains("ReportBatchItemFailures");
    }

    public Map<String, String> getShardSequenceNumbers() { return shardSequenceNumbers; }
    public void setShardSequenceNumbers(Map<String, String> shardSequenceNumbers) {
        this.shardSequenceNumbers = shardSequenceNumbers != null ? shardSequenceNumbers : new HashMap<>();
    }

    public ScalingConfig getScalingConfig() { return scalingConfig; }
    public void setScalingConfig(ScalingConfig scalingConfig) { this.scalingConfig = scalingConfig; }

    /** The metrics the mapping is asked to produce, or {@code null} when none are. */
    public MetricsConfig getMetricsConfig() { return metricsConfig; }
    public void setMetricsConfig(MetricsConfig metricsConfig) { this.metricsConfig = metricsConfig; }

    /** Provisioned mode, or {@code null} when the mapping is not in it. */
    public ProvisionedPollerConfig getProvisionedPollerConfig() { return provisionedPollerConfig; }
    public void setProvisionedPollerConfig(ProvisionedPollerConfig provisionedPollerConfig) {
        this.provisionedPollerConfig = provisionedPollerConfig;
    }

    /** The {@code LoggingConfig.SystemLogLevel} of a Kafka mapping. Floci stores and returns it. */
    public String getSystemLogLevel() { return systemLogLevel; }
    public void setSystemLogLevel(String systemLogLevel) { this.systemLogLevel = systemLogLevel; }

    /** The settings of a Kafka source, or {@code null} when none were given. */
    public KafkaEventSourceConfig getKafkaConfig() { return kafkaConfig; }
    public void setKafkaConfig(KafkaEventSourceConfig kafkaConfig) { this.kafkaConfig = kafkaConfig; }

    /** The {@code DocumentDBEventSourceConfig} of a DocumentDB source, or {@code null} when none was given. */
    public Map<String, String> getDocumentDbConfig() { return documentDbConfig; }
    public void setDocumentDbConfig(Map<String, String> documentDbConfig) { this.documentDbConfig = documentDbConfig; }

    /** The queue of an Amazon MQ source, or {@code null} when none was given. */
    public List<String> getQueues() { return queues; }
    public void setQueues(List<String> queues) { this.queues = queues; }

    /** The customer managed key of the filter criteria, or {@code null} for none. */
    public String getKmsKeyArn() { return kmsKeyArn; }
    public void setKmsKeyArn(String kmsKeyArn) { this.kmsKeyArn = kmsKeyArn; }

    /** Convenience accessor: returns {@code null} when no cap is configured. */
    public Integer getMaximumConcurrency() {
        return scalingConfig != null ? scalingConfig.getMaximumConcurrency() : null;
    }

    public Boolean getBisectBatchOnFunctionError() {
        return bisectBatchOnFunctionError;
    }

    public void setBisectBatchOnFunctionError(Boolean bisectBatchOnFunctionError) {
        this.bisectBatchOnFunctionError = bisectBatchOnFunctionError;
    }

    public Integer getMaximumRetryAttempts() {
        return maximumRetryAttempts;
    }

    public void setMaximumRetryAttempts(Integer maximumRetryAttempts) {
        this.maximumRetryAttempts = maximumRetryAttempts;
    }

    public Integer getMaximumRecordAgeInSeconds() {
        return maximumRecordAgeInSeconds;
    }

    public void setMaximumRecordAgeInSeconds(Integer maximumRecordAgeInSeconds) {
        this.maximumRecordAgeInSeconds = maximumRecordAgeInSeconds;
    }

    /** Batches processed concurrently per shard (Kinesis and DynamoDB Streams); {@code null} means the AWS default of 1. */
    public Integer getParallelizationFactor() {
        return parallelizationFactor;
    }

    public void setParallelizationFactor(Integer parallelizationFactor) {
        this.parallelizationFactor = parallelizationFactor;
    }

    /** Seconds of a tumbling window (Kinesis and DynamoDB Streams); {@code null} or 0 means there is none. */
    public Integer getTumblingWindowInSeconds() {
        return tumblingWindowInSeconds;
    }

    public void setTumblingWindowInSeconds(Integer tumblingWindowInSeconds) {
        this.tumblingWindowInSeconds = tumblingWindowInSeconds;
    }

    /** The tumbling window each shard is in, by shard ID; saved together with {@link #getShardSequenceNumbers()}. */
    public Map<String, ShardWindow> getShardWindows() {
        return shardWindows;
    }

    public void setShardWindows(Map<String, ShardWindow> shardWindows) {
        this.shardWindows = shardWindows != null ? new ConcurrentHashMap<>(shardWindows) : new ConcurrentHashMap<>();
    }

    public DestinationConfig getDestinationConfig() {
        return destinationConfig;
    }

    public void setDestinationConfig(DestinationConfig destinationConfig) {
        this.destinationConfig = destinationConfig;
    }

    public FilterCriteria getFilterCriteria() {
        return filterCriteria;
    }

    public void setFilterCriteria(FilterCriteria filterCriteria) {
        this.filterCriteria = filterCriteria;
    }

    public Map<String, Object> getSelfManagedEventSource() {
        return selfManagedEventSource;
    }

    public void setSelfManagedEventSource(Map<String, Object> selfManagedEventSource) {
        this.selfManagedEventSource = selfManagedEventSource;
    }

    public List<String> getTopics() {
        return topics;
    }

    public void setTopics(List<String> topics) {
        this.topics = topics != null ? topics : new ArrayList<>();
    }

    public List<Map<String, Object>> getSourceAccessConfigurations() {
        return sourceAccessConfigurations;
    }

    public void setSourceAccessConfigurations(List<Map<String, Object>> sourceAccessConfigurations) {
        this.sourceAccessConfigurations = sourceAccessConfigurations != null ? sourceAccessConfigurations : new ArrayList<>();
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new HashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DestinationConfig {
        private OnFailure onFailure;

        public DestinationConfig() {
        }

        public OnFailure getOnFailure() {
            return onFailure;
        }

        public void setOnFailure(OnFailure onFailure) {
            this.onFailure = onFailure;
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OnFailure {
        private String destination;

        public OnFailure() {
        }

        public String getDestination() {
            return destination;
        }

        public void setDestination(String destination) {
            this.destination = destination;
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FilterCriteria {
        private List<Filter> filters = new ArrayList<>();

        public FilterCriteria() {
        }

        public List<Filter> getFilters() {
            return filters;
        }

        public void setFilters(List<Filter> filters) {
            this.filters = filters != null ? filters : new ArrayList<>();
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Filter {
        private String pattern;

        public Filter() {
        }

        public String getPattern() {
            return pattern;
        }

        public void setPattern(String pattern) {
            this.pattern = pattern;
        }
    }

    /**
     * A tumbling window the function has aggregated records of: its bounds in epoch milliseconds, the state the
     * function returned last as JSON text, and whether that state grew too large for the window to go on.
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ShardWindow {
        private long startMillis;
        private long endMillis;
        private String state;
        private boolean terminatedEarly;

        public ShardWindow() {
        }

        public ShardWindow(long startMillis, long endMillis, String state, boolean terminatedEarly) {
            this.startMillis = startMillis;
            this.endMillis = endMillis;
            this.state = state;
            this.terminatedEarly = terminatedEarly;
        }

        public long getStartMillis() {
            return startMillis;
        }

        public void setStartMillis(long startMillis) {
            this.startMillis = startMillis;
        }

        public long getEndMillis() {
            return endMillis;
        }

        public void setEndMillis(long endMillis) {
            this.endMillis = endMillis;
        }

        public String getState() {
            return state;
        }

        public void setState(String state) {
            this.state = state;
        }

        public boolean isTerminatedEarly() {
            return terminatedEarly;
        }

        public void setTerminatedEarly(boolean terminatedEarly) {
            this.terminatedEarly = terminatedEarly;
        }
    }
}
