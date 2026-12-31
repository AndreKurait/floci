package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisStream;
import io.floci.aws.services.kinesis.model.OnDemandSettings;
import io.floci.aws.services.kinesis.model.RecordDistributionStrategy;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import static io.floci.aws.core.common.Strings.blankToNull;

/** Provisions {@code AWS::Kinesis::Stream}. */
@ApplicationScoped
public class KinesisCfnProvisioner extends UntaggedCfnLifecycle {

    private static final Logger LOG = Logger.getLogger(KinesisCfnProvisioner.class);
    /** On a stream the update made because the stack's own was gone, which no rollback brings back. */
    private static final String MADE_FOR_GONE = "__FlociKinesisStreamMadeForGone";

    private static final int STREAM_NAME_MAX_LENGTH = 128;
    private static final int DEFAULT_SHARD_COUNT = 1;
    private static final int DEFAULT_RETENTION_HOURS = 24;
    private static final int DEFAULT_MAX_RECORD_SIZE_KIB = 1024;
    private static final String ALL_METRICS = "ALL";
    private static final String DEFAULT_STREAM_MODE = "PROVISIONED";
    private static final String NO_ENCRYPTION = "NONE";
    private static final String KMS_ENCRYPTION = "KMS";
    private static final String TARGET_WARM_THROUGHPUT = "WarmThroughputObject.TargetMiBps";
    private static final String CURRENT_WARM_THROUGHPUT = "WarmThroughputObject.CurrentMiBps";
    private static final String RESOURCE_TYPE = "AWS::Kinesis::Stream";
    private static final String KEEP_LONGER = "kinesis:IncreaseStreamRetentionPeriod";
    private static final String KEEP_SHORTER = "kinesis:DecreaseStreamRetentionPeriod";
    private static final String WARM_THROUGHPUT = "kinesis:UpdateStreamWarmThroughput";

    private final KinesisService kinesisService;

    public KinesisCfnProvisioner(KinesisService kinesisService) {
        this.kinesisService = kinesisService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(RESOURCE_TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> kinesisService.describeStream(id.getFirst(), region) != null);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        r.getAttributes().remove(MADE_FOR_GONE);
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        String explicitName = ctx.resolveOptional(props, "Name");
        String priorPhysicalId = ctx.priorPhysicalId();
        String name;
        if (explicitName != null && !explicitName.isBlank()) {
            name = explicitName;
        } else if (priorPhysicalId != null) {
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), STREAM_NAME_MAX_LENGTH, false);
        }

        String streamMode = null;
        if (props != null && props.has("StreamModeDetails")) {
            streamMode = ctx.engine().resolve(props.get("StreamModeDetails").path("StreamMode"));
            if (streamMode != null && streamMode.isBlank()) {
                streamMode = null;
            }
        }
        // ShardCount is required for PROVISIONED streams; default to 1 when unset (ON_DEMAND ignores it).
        int shardCount = DEFAULT_SHARD_COUNT;
        String shards = ctx.resolveOptional(props, "ShardCount");
        if (shards != null && !shards.isBlank()) {
            try {
                shardCount = Integer.parseInt(shards.trim());
            } catch (NumberFormatException ignored) {
                // keep default
            }
        }
        Integer retention = null;
        String retentionProp = ctx.resolveOptional(props, "RetentionPeriodHours");
        if (retentionProp != null && !retentionProp.isBlank()) {
            try {
                retention = Integer.parseInt(retentionProp.trim());
            } catch (NumberFormatException ignored) {
                // leave default
            }
        }
        Integer maxRecordSize = ctx.resolveOptionalInt(props, "MaxRecordSizeInKiB");
        RecordDistributionStrategy strategy =
                recordDistributionStrategy(ctx.resolveOptional(props, "RecordDistributionStrategy"));
        Integer warmThroughput = ctx.resolveOptionalInt(props, "WarmThroughputMiBps");
        OnDemandSettings onDemand = new OnDemandSettings(strategy, warmThroughput);
        List<String> metrics = shardLevelMetrics(ctx.engine(), props);
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = props != null ? ctx.engine().resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = ctx.engine().resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.put(key, ctx.engine().resolve(tag.path("Value")));
                }
            }
        }

        String encryptionType = null;
        String encryptionKeyId = null;
        JsonNode encryptionNode = props != null ? ctx.engine().resolveNode(props.get("StreamEncryption")) : null;
        if (encryptionNode != null && encryptionNode.isObject()) {
            encryptionType = blankToNull(ctx.engine().resolve(encryptionNode.path("EncryptionType")));
            encryptionKeyId = blankToNull(ctx.engine().resolve(encryptionNode.path("KeyId")));
            validateStreamEncryption(encryptionType, encryptionKeyId);
        }

        // provision() re-runs on every UpdateStack, so a same-named stream already on file must be
        // reconciled instead of re-created (createStream throws ResourceInUseException).
        KinesisStream prior = existingStream(priorPhysicalId, ctx.region());
        KinesisStream stream = ctx.reusesPriorEntity(name) ? prior : null;
        if (stream != null) {
            Settings desired = new Settings(streamMode, blankToNull(shards) == null ? null : shardCount, retention,
                    maxRecordSize, onDemand, metrics, tags, encryptionType, encryptionKeyId);
            requireUpdate(r, name, prior, desired, props, ctx);
            Runnable update = () -> update(r, name, prior, desired, props, ctx);
            if (ctx.changesTagsAlone(r)) {
                // Its undo puts back the tags, and leaves the settings as they are by then.
                update.run();
            } else {
                change(r, ctx, update);
            }
            stream = kinesisService.describeStream(name, ctx.region());
        } else {
            ctx.requireCreate(r, props);
            stream = kinesisService.createStream(name, shardCount, streamMode, maxRecordSize, tags, retention,
                    encryptionType, encryptionKeyId, onDemand, ctx.region());
            if (!metrics.isEmpty()) {
                r.setPhysicalId(name);
                KinesisStream made = stream;
                CfnRollback.guardedCreate(r, ctx, () -> kinesisService.hasGone(made, ctx.region()),
                        () -> kinesisService.deleteCreated(made, ctx.region()),
                        () -> kinesisService.enableEnhancedMonitoring(name, metrics, ctx.region()));
            }
        }

        // Ref returns the stream name; Fn::GetAtt Arn returns the stream ARN.
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", stream.getStreamArn());
        // WarmThroughputObject is present only for a stream that has warm throughput.
        if (stream.getWarmThroughputMiBps() == null) {
            r.getAttributes().remove(TARGET_WARM_THROUGHPUT);
            r.getAttributes().remove(CURRENT_WARM_THROUGHPUT);
        } else {
            r.getAttributes().put(TARGET_WARM_THROUGHPUT, String.valueOf(stream.getWarmThroughputMiBps()));
            r.getAttributes().put(CURRENT_WARM_THROUGHPUT, String.valueOf(stream.getWarmThroughputMiBps()));
        }
        ReplacementCleanup.record(r, ctx, attributesBefore, prior != null && !ctx.reusesPriorEntity(name));
        if (ctx.isUpdate() && prior == null && !stub) {
            r.getAttributes().put(MADE_FOR_GONE, "true");
        }
    }

    /** What the template says of a stream apart from its name, null for what it leaves out. */
    private record Settings(String streamMode, Integer shardCount, Integer retention, Integer maxRecordSize,
                            OnDemandSettings onDemand, List<String> metrics, Map<String, String> tags,
                            String encryptionType, String encryptionKeyId) {
    }

    /**
     * What an update can be refused for before it writes anything, and so before it takes the place of an earlier one
     * that is still to be undone.
     */
    private void requireUpdate(StackResource r, String name, KinesisStream stream, Settings desired, JsonNode props,
                               ProvisionContext ctx) {
        Predicate<String> left = property -> ctx.leaves(RESOURCE_TYPE, props, property);
        String desiredMode = mode(stream, desired, left);
        KinesisService.validateStreamMode(desiredMode);
        desired.onDemand().requireValidFor(desiredMode);
        if (!left.test("Tags")) {
            Map<String, String> others = new LinkedHashMap<>(kinesisService.listTagsForStream(name, ctx.region()));
            others.keySet().removeAll(MovedTags.owned(r, ctx));
            KinesisService.validateTagCapacity(others, desired.tags());
        }
        Integer warmThroughput = desired.onDemand().warmThroughputMiBps();
        // A change of the mode may give the stream its warm throughput with it.
        if (warmThroughput != null && !left.test("WarmThroughputMiBps") && desiredMode.equals(stream.getStreamMode())
                && !warmThroughput.equals(stream.getWarmThroughputMiBps())) {
            ctx.requireMove(r, WARM_THROUGHPUT, WARM_THROUGHPUT, streamNamed(name));
        }
        int retention = retention(stream, desired, left, ctx);
        if (retention > stream.getRetentionPeriodHours()) {
            ctx.requireMove(r, KEEP_LONGER, KEEP_SHORTER, streamNamed(name));
        } else if (retention < stream.getRetentionPeriodHours()) {
            ctx.requireMove(r, KEEP_SHORTER, KEEP_LONGER, streamNamed(name));
        }
    }

    private static String mode(KinesisStream stream, Settings desired, Predicate<String> left) {
        return left.test("StreamModeDetails") ? stream.getStreamMode()
                : desired.streamMode() != null ? desired.streamMode() : DEFAULT_STREAM_MODE;
    }

    private static int retention(KinesisStream stream, Settings desired, Predicate<String> left,
                                 ProvisionContext ctx) {
        if (left.test("RetentionPeriodHours")) {
            return stream.getRetentionPeriodHours();
        }
        return desired.retention() != null ? desired.retention()
                : ctx.previouslyDeclared("RetentionPeriodHours") ? DEFAULT_RETENTION_HOURS
                : stream.getRetentionPeriodHours();
    }

    private void update(StackResource r, String name, KinesisStream stream, Settings desired, JsonNode props,
                        ProvisionContext ctx) {
        // Each setting has an action of its own, so one the update does not change stays as it is on the stream.
        Predicate<String> left = property -> ctx.leaves(RESOURCE_TYPE, props, property);
        int retention = retention(stream, desired, left, ctx);
        if (retention < stream.getRetentionPeriodHours()) {
            // Last, since the undo does not bring back a record that the shorter period has dropped.
            kinesisService.decreaseStreamRetentionPeriod(name, retention,
                    () -> updateSettings(r, name, stream, desired, left, ctx), ctx.region());
            return;
        }
        if (retention > stream.getRetentionPeriodHours()) {
            kinesisService.increaseStreamRetentionPeriod(name, retention, ctx.region());
        }
        updateSettings(r, name, stream, desired, left, ctx);
    }

    /** What an update changes beside the retention period. */
    private void updateSettings(StackResource r, String name, KinesisStream stream, Settings desired,
                                Predicate<String> left, ProvisionContext ctx) {
        String desiredMode = mode(stream, desired, left);
        // Before what has the stream UPDATING, in which state it takes no tags.
        MovedTags.move(r, desired.tags(), ctx, name, this::tagCalls);
        String encryptionType = desired.encryptionType();
        String encryptionKeyId = desired.encryptionKeyId();
        // Removing StreamEncryption from the template turns encryption off, as on AWS.
        boolean encrypts = !left.test("StreamEncryption");
        if (encryptionType == null) {
            if (encrypts && !NO_ENCRYPTION.equals(stream.getEncryptionType())) {
                kinesisService.stopStreamEncryption(name, ctx.region());
            }
        } else if (encrypts && (!encryptionType.equals(stream.getEncryptionType())
                || !Objects.equals(encryptionKeyId, stream.getKeyId()))) {
            kinesisService.startStreamEncryption(name, encryptionType, encryptionKeyId, ctx.region());
        }
        Integer maxRecordSize = desired.maxRecordSize();
        if (maxRecordSize == null && ctx.previouslyDeclared("MaxRecordSizeInKiB")) {
            maxRecordSize = DEFAULT_MAX_RECORD_SIZE_KIB;
        }
        // UpdateMaxRecordSize takes a provisioned stream only, so it runs on the side of a mode change that is.
        boolean resize = maxRecordSize != null && maxRecordSize != stream.getMaxRecordSizeInKiB()
                && !left.test("MaxRecordSizeInKiB");
        if (resize && DEFAULT_STREAM_MODE.equals(stream.getStreamMode())) {
            kinesisService.updateMaxRecordSize(name, maxRecordSize, ctx.region());
            resize = false;
        }
        if (!desiredMode.equals(stream.getStreamMode())) {
            kinesisService.updateStreamMode(name, desiredMode, ctx.region());
        }
        if (resize) {
            kinesisService.updateMaxRecordSize(name, maxRecordSize, ctx.region());
        }
        reconcileOnDemandSettings(name, stream, desiredMode, desired.onDemand(), left, ctx);
        if (!left.test("DesiredShardLevelMetrics")) {
            reconcileShardLevelMetrics(name, stream, desired.metrics(), ctx);
        }
        // UpdateShardCount's own limits hold: at most twice and at least half the shards the stream has.
        Integer shardCount = desired.shardCount();
        if (shardCount != null && !left.test("ShardCount") && DEFAULT_STREAM_MODE.equals(desiredMode)
                && shardCount != stream.getShards().stream().filter(shard -> !shard.isClosed()).count()) {
            kinesisService.updateShardCount(name, shardCount, "UNIFORM_SCALING", ctx.region());
        }
    }

    private static JsonNode streamNamed(String name) {
        return MAPPER.createObjectNode().put("StreamName", name);
    }

    private MovedTags.Calls tagCalls(String name, String region) {
        return new MovedTags.Calls(() -> kinesisService.listTagsForStream(name, region),
                keys -> kinesisService.removeTagsFromStream(name, keys, region),
                tags -> kinesisService.addTagsToStream(name, tags, region));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return kinesisService.describeStreamSettings(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        kinesisService.restoreStreamSettings(MAPPER.convertValue(held, KinesisService.StreamSettings.class), region);
    }

    /** The settings have the tags, so that only the record of those the stack gave is left to put back. */
    @Override
    void undo(StackResource r) {
        super.undo(r);
        MovedTags.restore(r, this::tagCalls);
    }

    /** An update of the tags alone records nothing of the stream. One that writes more undoes itself where it fails. */
    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return MovedTags.recorded(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return !resource.getAttributes().containsKey(MADE_FOR_GONE) && undoUpdate(resource);
    }

    private static List<String> shardLevelMetrics(CloudFormationTemplateEngine engine, JsonNode props) {
        JsonNode resolved = props == null ? null : engine.resolveNode(props.get("DesiredShardLevelMetrics"));
        List<String> metrics = new ArrayList<>();
        if (resolved != null) {
            resolved.forEach(metric -> metrics.add(JsonNodes.asText(metric)));
        }
        return metrics;
    }

    /** Turns off the metrics the previous template declared and this one drops; one enabled outside the stack stays. */
    private void reconcileShardLevelMetrics(String name, KinesisStream stream, List<String> desired,
                                            ProvisionContext ctx) {
        List<String> dropped = new ArrayList<>(shardLevelMetrics(ctx.priorEngine(), ctx.priorProperties()));
        dropped.removeAll(desired);
        if (!dropped.isEmpty() && !desired.contains(ALL_METRICS)) {
            kinesisService.disableEnhancedMonitoring(name, dropped, ctx.region());
        }
        if (!desired.isEmpty() && (dropped.contains(ALL_METRICS)
                || !stream.getEnhancedMonitoringMetrics().containsAll(desired))) {
            kinesisService.enableEnhancedMonitoring(name, desired, ctx.region());
        }
    }

    /**
     * Runs after the stream's mode is the template's. A strategy the template drops goes back to USER_PARTITION_KEY, as
     * its page says; AWS says nothing of a warm throughput it drops, so that one stays.
     */
    private void reconcileOnDemandSettings(String name, KinesisStream stream, String mode, OnDemandSettings desired,
                                           Predicate<String> left, ProvisionContext ctx) {
        if (DEFAULT_STREAM_MODE.equals(mode)) {
            return;
        }
        RecordDistributionStrategy strategy = desired.strategy();
        if (strategy == null && ctx.previouslyDeclared("RecordDistributionStrategy")) {
            strategy = RecordDistributionStrategy.USER_PARTITION_KEY;
        }
        if (strategy != null && strategy != stream.getRecordDistributionStrategy()
                && !left.test("RecordDistributionStrategy")) {
            kinesisService.updateStreamRecordDistributionStrategy(name, strategy, ctx.region());
        }
        Integer warmThroughput = desired.warmThroughputMiBps();
        if (warmThroughput != null && !warmThroughput.equals(stream.getWarmThroughputMiBps())
                && !left.test("WarmThroughputMiBps")) {
            kinesisService.updateStreamWarmThroughput(name, warmThroughput, ctx.region());
        }
    }

    private static RecordDistributionStrategy recordDistributionStrategy(String value) {
        try {
            return RecordDistributionStrategy.of(blankToNull(value));
        } catch (AwsException notAStrategy) {
            LOG.debugv(notAStrategy, "Refusing the record distribution strategy {0}", value);
            throw CfnPropertyTypes.modelValidation(
                    "#/RecordDistributionStrategy: failed validation constraint for keyword [enum])");
        }
    }

    /** aws-kinesis-stream.json: both members are required and KMS is the only EncryptionType. */
    private static void validateStreamEncryption(String encryptionType, String keyId) {
        if (encryptionType == null) {
            throw CfnPropertyTypes.modelValidation("#/StreamEncryption: required key [EncryptionType] not found)");
        }
        if (keyId == null) {
            throw CfnPropertyTypes.modelValidation("#/StreamEncryption: required key [KeyId] not found)");
        }
        if (!KMS_ENCRYPTION.equals(encryptionType)) {
            throw CfnPropertyTypes.modelValidation(
                    "#/StreamEncryption/EncryptionType: failed validation constraint for keyword [enum])");
        }
    }

    /** The stream already on file under the prior name, or null when it does not exist. */
    private KinesisStream existingStream(String name, String region) {
        if (name == null) {
            return null;
        }
        try {
            return kinesisService.describeStream(name, region);
        } catch (AwsException notFound) {
            if (!"ResourceNotFoundException".equals(notFound.getErrorCode())) {
                throw notFound;
            }
            // Expected when the resource was deleted out of band since the prior update.
            LOG.debugv(notFound, "No existing {0} found on file, falling back to create", name);
            return null;
        }
    }

    /** Nothing: the create removes the stream it made itself, and another one may have its name by then. */
    @Override
    public void undoFailedCreate(StackResource r, ProvisionContext ctx, RuntimeException failure) {
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        kinesisService.deleteStream(physicalId, region);
    }
}
