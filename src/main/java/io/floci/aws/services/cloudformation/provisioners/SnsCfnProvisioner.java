package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationDriftSnapshot;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.Kind;
import io.floci.aws.services.sns.SnsMessageArchive;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Provisions {@code AWS::SNS::Topic}, {@code AWS::SNS::Subscription} and {@code AWS::SNS::TopicPolicy}. */
@ApplicationScoped
public class SnsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(SnsCfnProvisioner.class);
    private static final String DISPLAY_UNDO = "__FlociSnsDisplayUndo:";
    private static final String TOPIC = "AWS::SNS::Topic";
    private static final String SUBSCRIPTION = "AWS::SNS::Subscription";
    private static final String TOPIC_POLICY = "AWS::SNS::TopicPolicy";
    private static final int TOPIC_NAME_MAX_LENGTH = 256;
    private static final int DISPLAY_NAME_MAX_LENGTH = 100;
    private static final String FIFO_TOPIC = "FifoTopic";
    private static final String FIFO_SUFFIX = ".fifo";
    private static final String SUBSCRIBE = "sns:Subscribe";
    private static final String UNSUBSCRIBE = "sns:Unsubscribe";
    /** The properties that SetTopicAttributes writes. */
    private static final String[] SET_BY_ATTRIBUTE = {"ArchivePolicy", "ContentBasedDeduplication",
            "DeliveryStatusLogging", "DisplayName", "FifoThroughputScope", "KmsMasterKeyId", "MaximumMessageSize",
            "SignatureVersion", "TracingConfig"};
    private static final String INLINE_SUBSCRIPTION_PREFIX = CfnWrittenPolicy.INLINE_SUBSCRIPTION_MARK;
    private static final String PRIOR_INLINE_ATTR = CfnRollback.SNS_PRIOR_INLINE_SUBSCRIPTIONS_ATTR;

    /** The ARNs of the topics a topic policy was written to, one on each line. */
    private static final String POLICY_TOPICS_ATTR = "__FlociTopicPolicyTopics";

    /**
     * What a create overwrote, by topic ARN: the policy another resource of the stack had written there and the
     * digest of the policy this create wrote over it. The rollback of the create puts the first back.
     */
    private static final String POLICY_TAKEOVER_ATTR = "__FlociTopicPolicyTakeover";

    private static final String TOPIC_SNAPSHOT_ATTR = CfnRollback.SNS_ADOPTED_TOPIC_UPDATE_SNAPSHOT_ATTR;
    private static final String POLICY_SNAPSHOT_ATTR = CfnRollback.SNS_TOPIC_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The tag keys the last deployment wrote: the next update removes the ones its template omits. */
    static final String TAG_KEYS_ATTR = "__FlociSnsTopicTagKeys";
    private static final String TAG_SNAPSHOT = "topicTags";

    /** A topic attribute that goes back to unset, as a fresh topic has it, when the template drops its property. */
    private static final List<String> CLEARED_WHEN_DROPPED = List.of("KmsMasterKeyId", "TracingConfig",
            "SignatureVersion", "ArchivePolicy");

    /**
     * The {@code DeliveryStatusLogging} protocols and the prefix SetTopicAttributes gives each one's
     * feedback attributes ({@code SQSSuccessFeedbackRoleArn} and the like).
     */
    static final Map<String, String> FEEDBACK_PREFIXES = Map.of("http/s", "HTTP", "sqs", "SQS",
            "lambda", "Lambda", "firehose", "Firehose", "application", "Application");
    private static final List<String> FEEDBACK_SUFFIXES = List.of("SuccessFeedbackRoleArn",
            "SuccessFeedbackSampleRate", "FailureFeedbackRoleArn");
    private static final Set<String> FEEDBACK_ATTRIBUTES = FEEDBACK_PREFIXES.values().stream()
            .flatMap(prefix -> FEEDBACK_SUFFIXES.stream().map(suffix -> prefix + suffix))
            .collect(Collectors.toUnmodifiableSet());

    /** The attributes an in-place update snapshots, so a rolled-back update puts them back. */
    private static final Set<String> SNAPSHOT_ATTRIBUTES = Stream.concat(
            CLEARED_WHEN_DROPPED.stream(), FEEDBACK_ATTRIBUTES.stream()).collect(Collectors.toUnmodifiableSet());

    private final SnsService snsService;
    private final CfnResourceAccess access;

    public SnsCfnProvisioner(SnsService snsService, CfnResourceAccess access) {
        this.snsService = snsService;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TOPIC, SUBSCRIPTION, TOPIC_POLICY);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        String name = TOPIC.equals(resourceType) ? properties.text("TopicName") : null;
        return name == null ? Optional.empty() : snsService.findTopicArn(name, region);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return !TOPIC.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case TOPIC -> provisionTopic(r, props, ctx);
            case SUBSCRIPTION -> provisionSubscription(r, props, ctx);
            case TOPIC_POLICY -> provisionTopicPolicy(r, props, ctx);
            default -> throw new IllegalStateException(
                    "SnsCfnProvisioner cannot provision " + r.getResourceType());
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return completeUpdate(resource, List.of());
    }

    /** The subscription a resource left stays while a peer names it. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        resource.getAttributes().remove(POLICY_SNAPSHOT_ATTR);
        resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        return ReplacementCleanup.complete(resource, (type, physicalId, region) ->
                deleteUnlessNamedByPeer(type, physicalId, region, peers));
    }

    @Override
    public void forgetUndo(StackResource resource) {
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(DISPLAY_UNDO));
        resource.getAttributes().remove(PRIOR_INLINE_ATTR);
        resource.getAttributes().remove(TOPIC_SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        forgetUndo(resource);
        resource.getAttributes().remove(POLICY_SNAPSHOT_ATTR);
        resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        resource.getAttributes().remove(CfnRollback.STABLE_POLICIES_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public CfnDriftProjection readDrift(CloudFormationDriftSnapshot.Resource resource, JsonNode properties,
                                       String account, String region) {
        if (!TOPIC.equals(resource.type()) || !literalTopicProperties(properties)) {
            throw new AwsException("ValidationError",
                    "Drift currently supports only literal TopicName and DisplayName on AWS::SNS::Topic", 400);
        }
        SnsService.DriftTopic topic = snsService.readTopicForDrift(resource.physicalId(), region, account);
        Map<String, String> expected = new HashMap<>();
        Map<String, String> actual = new HashMap<>();
        properties.properties().forEach(entry -> {
            expected.put(entry.getKey(), entry.getValue().textValue());
            if (!topic.absent()) {
                String value = "TopicName".equals(entry.getKey()) ? topic.name()
                        : topic.attributes().get("DisplayName");
                if (value == null) {
                    throw new AwsException("ValidationError", "Stored SNS declared attribute is missing", 400);
                }
                actual.put(entry.getKey(), value);
            }
        });
        return new CfnDriftProjection(resource, expected, actual, topic.absent(),
                new CfnDriftProjection.Permission("sns:GetTopicAttributes", topic.arn(), account,
                        topic.attributes().get("Policy"), topic.tags()));
    }

    private static boolean literalTopicProperties(JsonNode properties) {
        return properties != null && properties.isObject()
                && properties.properties().stream().allMatch(entry ->
                        Set.of("TopicName", "DisplayName").contains(entry.getKey()) && entry.getValue().isTextual()
                                && !entry.getValue().textValue().contains("{{resolve:"));
    }

    private static boolean topicNameChanged(JsonNode properties, ProvisionContext ctx) {
        Kind kind = ctx.changes(TOPIC, properties).kindOf("TopicName");
        return kind != null && kind != Kind.UNCHANGED;
    }

    /** {@code properties} without the tags, which the topic also has from its stack and from CloudFormation. */
    private static JsonNode withoutTags(JsonNode properties) {
        return properties == null || !properties.isObject() ? properties
                : ((ObjectNode) properties).deepCopy().without("Tags");
    }

    /** Whether this literal, same-topic update recorded the DisplayName undo that rolls it back. */
    private boolean rememberDisplayName(StackResource resource, JsonNode properties, ProvisionContext ctx,
                                        SnsService.TopicCreation creation) {
        if (creation.created()
                || !literalTopicProperties(withoutTags(properties))
                || !literalTopicProperties(withoutTags(ctx.priorProperties()))
                || topicNameChanged(properties, ctx)) {
            return false;
        }
        SnsService.DriftTopic topic = snsService.readTopicForDrift(
                creation.topic().getTopicArn(), ctx.region(), ctx.accountId());
        String displayName = topic.attributes().get("DisplayName");
        if (topic.absent() || displayName == null) {
            throw new AwsException("ValidationError", "SNS topic disappeared before DisplayName update", 400);
        }
        // Only this literal, same-topic update has an undo. Other SNS updates retain their prior limitations.
        resource.getAttributes().put(DISPLAY_UNDO + "Arn", topic.arn());
        resource.getAttributes().put(DISPLAY_UNDO + "Region", ctx.region());
        resource.getAttributes().put(DISPLAY_UNDO + "Account", ctx.accountId());
        resource.getAttributes().put(DISPLAY_UNDO + "CreatedAt", topic.createdAt().toString());
        resource.getAttributes().put(DISPLAY_UNDO + "Value", displayName);
        return true;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (TOPIC_POLICY.equals(resource.getResourceType())) {
            return rollbackTopicPolicy(resource);
        }
        String updated = resource.getAttributes().get(DISPLAY_UNDO + "Arn");
        if (updated != null && updated.equals(resource.getPhysicalId()) && updatedTopic(resource).isEmpty()) {
            return false;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, TOPIC_SNAPSHOT_ATTR);
        boolean restored = false;
        if (snapshot != null) {
            Map<String, String> prior = new HashMap<>();
            snapshot.path("attributes").properties().iterator().forEachRemaining(e ->
                    prior.put(e.getKey(), CfnRollback.snapshotText(snapshot.path("attributes"), e.getKey())));
            List<String> added = new ArrayList<>();
            snapshot.path("subscriptions").forEach(arn -> added.add(JsonNodes.asText(arn)));
            restoreInlineClaims(resource, snapshot);
            // A snapshot an earlier build wrote holds the topic's tags before the update under "tags", all of them
            // the topic's own; one without that field leaves the tags alone.
            Map<String, String> legacyTags = null;
            if (!snapshot.has(TAG_SNAPSHOT) && snapshot.has("tags")) {
                legacyTags = new HashMap<>();
                for (Map.Entry<String, JsonNode> tag : snapshot.path("tags").properties()) {
                    legacyTags.put(tag.getKey(), CfnRollback.snapshotText(snapshot.path("tags"), tag.getKey()));
                }
            }
            restored = restoreTopic(resource, CfnRollback.snapshotText(snapshot, "topicArn"),
                    CfnRollback.snapshotText(snapshot, "region"), prior, added, snapshot.get(TAG_SNAPSHOT),
                    legacyTags);
        }
        boolean revertedReplacement = ReplacementCleanup.rollback(resource, this::delete);
        if (restored || revertedReplacement) {
            resource.getAttributes().remove(TOPIC_SNAPSHOT_ATTR);
        }
        if (!revertedReplacement) {
            return restored && !snapshot.path("removedSubscription").asBoolean(false) || restoreDisplayName(resource);
        }
        String prior = resource.getAttributes().remove(PRIOR_INLINE_ATTR);
        if (prior != null) {
            resource.getAttributes().keySet().removeIf(key -> key.startsWith(INLINE_SUBSCRIPTION_PREFIX));
            for (String arn : prior.split(",")) {
                if (!arn.isEmpty()) {
                    resource.getAttributes().put(INLINE_SUBSCRIPTION_PREFIX + arn, "true");
                }
            }
        }
        return true;
    }

    /**
     * Puts back what an update did to the topic's own record of its inline subscriptions: the ones it took over from
     * a subscription resource are that resource's again, the ones it let go of are the topic's again, and the topic
     * claims what it claimed before. A snapshot from before claims were kept has no claims to put back, and the topic
     * claims what its marks name then, as it names them to the other resources of the stack.
     */
    private static void restoreInlineClaims(StackResource resource, JsonNode snapshot) {
        snapshot.path("takenOver").forEach(arn ->
                resource.getAttributes().remove(INLINE_SUBSCRIPTION_PREFIX + JsonNodes.asText(arn)));
        snapshot.path("released").forEach(arn ->
                resource.getAttributes().put(INLINE_SUBSCRIPTION_PREFIX + JsonNodes.asText(arn), "true"));
        if (snapshot.hasNonNull("claims")) {
            resource.getAttributes().put(CfnWrittenPolicy.CLAIMS_ATTR, JsonNodes.asText(snapshot.get("claims")));
        } else {
            CfnWrittenPolicy.claim(resource.getAttributes(), resource.getAttributes().keySet().stream()
                    .filter(key -> key.startsWith(INLINE_SUBSCRIPTION_PREFIX))
                    .map(key -> key.substring(INLINE_SUBSCRIPTION_PREFIX.length())).toList(), null);
        }
    }

    private boolean restoreDisplayName(StackResource resource) {
        Optional<String> topicArn = updatedTopic(resource);
        if (topicArn.isEmpty()) {
            return false;
        }
        Map<String, String> saved = resource.getAttributes();
        snsService.setTopicAttributes(topicArn.get(), "DisplayName", saved.get(DISPLAY_UNDO + "Value"),
                saved.get(DISPLAY_UNDO + "Region"));
        clearUpdate(resource);
        return true;
    }

    /** The topic a DisplayName undo was recorded for, unless it is gone or another one has its name since. */
    private Optional<String> updatedTopic(StackResource resource) {
        Map<String, String> saved = resource.getAttributes();
        String arn = saved.get(DISPLAY_UNDO + "Arn");
        if (arn == null || !Objects.equals(resource.getPhysicalId(), arn)) {
            return Optional.empty();
        }
        SnsService.DriftTopic current = snsService.readTopicForDrift(
                arn, saved.get(DISPLAY_UNDO + "Region"), saved.get(DISPLAY_UNDO + "Account"));
        return current.absent() || !Objects.equals(saved.get(DISPLAY_UNDO + "CreatedAt"), current.createdAt().toString())
                ? Optional.empty() : Optional.of(arn);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(DISPLAY_UNDO + "Arn");
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return resource.getAttributes().containsKey(TOPIC_SNAPSHOT_ATTR);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        attempted.getAttributes().forEach((key, value) -> {
            if (key.startsWith(DISPLAY_UNDO)) {
                previous.getAttributes().put(key, value);
            }
        });
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, POLICY_SNAPSHOT_ATTR);
    }

    @Override
    public String generatedName(String resourceType, JsonNode properties, String generated) {
        return "true".equalsIgnoreCase(JsonNodes.asText(properties.path(FIFO_TOPIC))) ? generated + FIFO_SUFFIX
                : generated;
    }

    private static AwsException nameTaken() {
        return new AwsException("AlreadyExists", "Topic creation failed because the topic already exists", 400);
    }

    /**
     * Whether the update leaves every other create-only property. Earlier versions made a FIFO topic from its name
     * alone, and the template of such a topic can say so later: that changes nothing about the topic.
     */
    private static boolean changesOnlyFifoTopic(JsonNode props, ProvisionContext ctx) {
        List<String> changed = ctx.changes(TOPIC, props).byName().values().stream()
                .filter(change -> change.createOnly() && change.kind() != PropertyChanges.Kind.UNCHANGED)
                .map(PropertyChanges.PropertyChange::name).toList();
        return changed.equals(List.of(FIFO_TOPIC));
    }

    private void provisionTopic(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String topicName = ctx.resolveOptional(props, "TopicName");
        String contentBasedDedupFlag = ctx.resolveOptional(props, "ContentBasedDeduplication");
        String throughputScope = ctx.resolveOptional(props, "FifoThroughputScope");
        String maximumMessageSize = ctx.resolveOptional(props, "MaximumMessageSize");
        String displayName = ctx.resolveOptional(props, "DisplayName");
        boolean declaredFifo = "true".equalsIgnoreCase(ctx.resolveOptional(props, FIFO_TOPIC));
        // A topic named .fifo is FIFO whatever the flag says: earlier versions created one without it.
        boolean fifo = declaredFifo || (topicName != null && topicName.endsWith(FIFO_SUFFIX));
        String priorName = r.getAttributes().get("TopicName");
        // The engine's change decides whether the update replaces the topic: TopicName and
        // FifoTopic are create-only in the registry. A topic's mode is carried by its name, so the
        // prior name's .fifo suffix tells the live mode. A named topic cannot be replaced under the
        // same name.
        boolean replaces = ctx.isUpdate() && priorName != null && !priorName.isBlank()
                && (priorName.endsWith(FIFO_SUFFIX) != fifo || ctx.changes(TOPIC, props).requiresReplacement()
                        && !(declaredFifo && changesOnlyFifoTopic(props, ctx)));
        if (replaces && topicName != null && topicName.equals(priorName)) {
            throw nameTaken();
        }
        if (topicName == null || topicName.isBlank()) {
            // ctx.stablePhysicalName does not fit here: the physical id is the topic ARN, so the
            // prior name comes from the attribute recorded at create time. Reusing it keeps an
            // unnamed topic (and its subscriptions) across updates instead of orphaning it. A
            // replacing update gets a fresh generated name instead.
            if (priorName != null && !priorName.isBlank() && !replaces) {
                topicName = priorName;
            } else if (fifo) {
                // Like real CloudFormation, a generated FIFO name ends in .fifo.
                topicName = ctx.generatePhysicalName(r.getLogicalId(),
                        TOPIC_NAME_MAX_LENGTH - FIFO_SUFFIX.length(), false, name -> name + FIFO_SUFFIX);
            } else {
                topicName = ctx.generatePhysicalName(r.getLogicalId(), TOPIC_NAME_MAX_LENGTH, false);
            }
        }

        Map<String, String> attributes = new HashMap<>();
        // CreateTopic refuses a name that does not match the declared type. An update that keeps its
        // topic keeps the type too, so a stack that names a .fifo topic without the flag still updates.
        boolean keepsTopic = ctx.isUpdate() && topicName.equals(priorName);
        if (keepsTopic ? fifo : declaredFifo) {
            attributes.put(FIFO_TOPIC, "true");
        }
        if (displayName != null) {
            attributes.put("DisplayName", displayName);
        }
        if (contentBasedDedupFlag != null && !contentBasedDedupFlag.isBlank()) {
            attributes.put("ContentBasedDeduplication", contentBasedDedupFlag);
        }
        if (throughputScope != null && !throughputScope.isBlank()) {
            attributes.put("FifoThroughputScope", throughputScope);
        }
        if (maximumMessageSize != null && !maximumMessageSize.isBlank()) {
            attributes.put("MaximumMessageSize", maximumMessageSize);
        }
        String kmsMasterKeyId = ctx.resolveOptionalWritten(props, "KmsMasterKeyId");
        if (kmsMasterKeyId != null) {
            attributes.put("KmsMasterKeyId", kmsMasterKeyId);
        }
        String tracingConfig = ctx.resolveOptionalWritten(props, "TracingConfig");
        if (tracingConfig != null) {
            attributes.put("TracingConfig", tracingConfig);
        }
        String signatureVersion = ctx.resolveOptionalWritten(props, "SignatureVersion");
        if (signatureVersion != null) {
            attributes.put("SignatureVersion", signatureVersion);
        }
        // A JSON document: resolveJsonAttribute serializes it once, as SetTopicAttributes takes it. A
        // property that resolves to blank is absent, which is how Fn::If drops it with AWS::NoValue.
        String archivePolicy = props != null && props.has("ArchivePolicy") && !props.path("ArchivePolicy").isNull()
                ? ctx.engine().resolveJsonAttribute(props.path("ArchivePolicy")) : null;
        if (archivePolicy != null && !archivePolicy.isBlank()) {
            attributes.put("ArchivePolicy", archivePolicy);
        }
        attributes.putAll(deliveryStatusAttributes(props, ctx));
        if (displayName != null) {
            if (displayName.length() > DISPLAY_NAME_MAX_LENGTH) {
                throw new AwsException("ValidationError",
                        "DisplayName must be at most " + DISPLAY_NAME_MAX_LENGTH + " characters.", 400);
            }
            attributes.put("DisplayName", displayName);
        }

        JsonNode subscriptions = props == null ? null
                : ctx.engine().resolveNodeOmittingNoValue(props.path("Subscription"));
        if (subscriptions != null && !subscriptions.isMissingNode() && !subscriptions.isNull()
                && !subscriptions.isArray()) {
            throw new AwsException("ValidationError", "Subscription must be a list.", 400);
        }
        List<SubscriptionTarget> desiredSubscriptions = new ArrayList<>();
        if (subscriptions != null && subscriptions.isArray()) {
            for (JsonNode subscription : subscriptions) {
                desiredSubscriptions.add(new SubscriptionTarget(ctx.resolveOptional(subscription, "Protocol"),
                        ctx.resolveOptional(subscription, "Endpoint")));
            }
        }

        if (ctx.isUpdate() && !snsService.topicExists(ctx.priorPhysicalId(), ctx.region())) {
            ctx.requireCreate(r, props);
        }

        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        SnsService.TopicCreation creation = snsService.createTopicWithStatus(
                topicName, attributes, tags, ctx.region());
        Topic topic = creation.topic();
        boolean created = creation.created();
        // CreateTopic answers with the topic that has the name. One this resource does not have stays as it is.
        if (!created && !ctx.reusesPriorEntity(topic.getTopicArn())) {
            throw nameTaken();
        }
        // The attributes, the subscriptions and the tags each have an action of their own, so those the update leaves
        // are not written.
        boolean leavesAttributes = !created && ctx.leaves(TOPIC, props, SET_BY_ATTRIBUTE);
        boolean leavesSubscriptions = !created && ctx.leaves(TOPIC, props, "Subscription");
        if (ctx.isUpdate() && !created && !leavesSubscriptions) {
            requireSubscriptions(r, topic.getTopicArn(), desiredSubscriptions, ctx);
        }
        // The recorded keys are those of the topic the update started from, not of one it adopts.
        Set<String> ownedTagKeys = ctx.isUpdate() && topic.getTopicArn().equals(ctx.priorPhysicalId())
                ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        boolean changesTags = ctx.isUpdate() && !created && !ctx.leavesTags(r)
                && Ec2Tags.changesOwned(ownedTagKeys, tags, topic.getTags());
        ObjectNode tagSnapshot = changesTags ? MAPPER.createObjectNode() : null;
        if (changesTags) {
            Ec2Tags.snapshotOwned(tagSnapshot, ownedTagKeys, tags, topic.getTags(),
                    r.getAttributes().get(TAG_KEYS_ATTR));
        }
        // createTopic leaves an existing topic untouched, so an update writes the mutable
        // attributes itself. A property the template dropped is reset, not left standing.
        Map<String, String> desired = new HashMap<>();
        boolean displayNameUndo = false;
        if (ctx.isUpdate() && !leavesAttributes) {
            displayNameUndo = rememberDisplayName(r, props, ctx, creation);
            desired.putAll(attributes);
            desired.remove(FIFO_TOPIC);
            // CloudFormation sets the archive policy only when the template changed it, so a policy
            // changed outside the stack stays while the update does something else.
            if (ctx.leaves(TOPIC, props, "ArchivePolicy")) {
                desired.remove("ArchivePolicy");
            }
            if (fifo) {
                desired.putIfAbsent("ContentBasedDeduplication", "false");
                // Written only over a scope the topic has, so that a topic without one stays as it was.
                if (topic.getAttributes().containsKey("FifoThroughputScope")) {
                    desired.putIfAbsent("FifoThroughputScope", "Topic");
                }
            }
            // A dropped MaximumMessageSize goes back to the AWS default, but only where one was
            // set: writing the default onto a topic that never carried the attribute would make
            // GetTopicAttributes report something real SNS omits.
            if (!desired.containsKey("MaximumMessageSize")
                    && topic.getAttributes().containsKey("MaximumMessageSize")) {
                desired.put("MaximumMessageSize",
                        String.valueOf(SnsService.DEFAULT_MAX_MESSAGE_SIZE));
            }
            // A DisplayName the template dropped goes back to the empty default GetTopicAttributes
            // reports; one the template never declared may be managed outside the stack.
            Set<String> dropped = ctx.changes(TOPIC, props).dropped();
            for (String name : CLEARED_WHEN_DROPPED) {
                if (dropped.contains(name) && !replaces) {
                    desired.put(name, null);
                }
            }
            // A protocol's entry can leave DeliveryStatusLogging while the property stays, so once the
            // stack has declared it, every feedback attribute the template no longer writes is unset.
            if (ctx.previouslyDeclared("DeliveryStatusLogging") && !replaces) {
                FEEDBACK_ATTRIBUTES.stream().filter(name -> !attributes.containsKey(name))
                        .forEach(name -> desired.put(name, null));
            }
            if (dropped.contains("DisplayName")) {
                desired.put("DisplayName", "");
            }
        }
        // Keep the live values, including an absent one, for every in-place update: an attribute, a tag or an inline
        // subscription the update changed is put back by the rollback. Only the update the DisplayName undo covers
        // alone goes without, unless it also reaches a key, the tags or an adopted topic.
        boolean snapshotTopic = ctx.isUpdate() && !created
                && (!displayNameUndo
                        || !ctx.priorPhysicalId().equals(topic.getTopicArn())
                        || desired.containsKey("KmsMasterKeyId")
                        || desired.keySet().stream().anyMatch(SNAPSHOT_ATTRIBUTES::contains)
                        || changesTags);
        Map<String, String> priorAttributes = new HashMap<>();
        if (snapshotTopic) {
            desired.keySet().forEach(name -> priorAttributes.put(name, topic.getAttributes().get(name)));
        }
        // The last change: a rollback does not bring back the archived messages, and a tag or a subscription can be
        // refused. The policy itself was checked above, with the rest of what CreateTopic takes.
        Map<String, String> last = new HashMap<>();
        if (desired.containsKey("ArchivePolicy") && SnsMessageArchive.keepsLess(
                topic.getAttributes().get("ArchivePolicy"), desired.get("ArchivePolicy"))) {
            last.put("ArchivePolicy", desired.remove("ArchivePolicy"));
        }
        // The topic is written from here on, so what is still to be undone of an update before is not any more.
        r.getAttributes().remove(PRIOR_INLINE_ATTR);
        r.getAttributes().remove(TOPIC_SNAPSHOT_ATTR);
        if (!displayNameUndo) {
            r.getAttributes().keySet().removeIf(key -> key.startsWith(DISPLAY_UNDO));
        }
        // Ref returns the topic ARN, which is why the physical id is the ARN and not the name.
        r.setPhysicalId(topic.getTopicArn());
        // TopicArn is the attribute aws-sns-topic.json declares read-only. Arn is kept alongside it
        // because templates written against earlier Floci releases already reference it.
        r.getAttributes().put("TopicArn", topic.getTopicArn());
        r.getAttributes().put("Arn", topic.getTopicArn());
        r.getAttributes().put("TopicName", topicName);

        List<Subscription> existing = snsService.listSubscriptionsByTopic(topic.getTopicArn(), ctx.region());
        Set<String> added = new HashSet<>();
        InlineSubscriptions inline = new InlineSubscriptions(added, new HashSet<>(), new HashSet<>(),
                new LinkedHashSet<>());
        List<Map<String, String>> peers = CfnWrittenPolicy.peersOf(ctx, r);
        CfnRollback.guarded(r, ctx, created,
                () -> snsService.deleteTopic(topic.getTopicArn(), ctx.region()),
                () -> {
                    if (snapshotTopic) {
                        restoreTopic(r, topic.getTopicArn(), ctx.region(), priorAttributes, added, tagSnapshot, null);
                    } else {
                        added.forEach(arn -> snsService.discardSubscription(arn, ctx.region()));
                    }
                },
                () -> {
                    applyTopicAttributes(topic.getTopicArn(), ctx.region(), desired);
                    if (changesTags) {
                        reconcileTags(topic.getTopicArn(), ctx.region(), MovedTags.dropped(ownedTagKeys, tags),
                                ctx.givenTags(r, tags));
                    }
                    if (!leavesSubscriptions) {
                        reconcileInlineSubscriptions(r, topic.getTopicArn(), ctx.region(),
                                desiredSubscriptions, existing, peers, inline, ctx.takesFormerValues());
                    }
                    applyTopicAttributes(topic.getTopicArn(), ctx.region(), last);
                });
        if (!leavesSubscriptions) {
            // The topic names these now, so a resource of the stack that named one before does not take it with it.
            CfnWrittenPolicy.claim(r.getAttributes(), inline.named(), null);
        }

        // A create that found the topic already there leaves its tags as they are, so it owns none.
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, created || ctx.isUpdate() ? tags : Map.of());
        boolean replaced = ctx.isUpdate() && !ctx.priorPhysicalId().equals(r.getPhysicalId());
        if (replaced) {
            r.getAttributes().put(PRIOR_INLINE_ATTR, attributesBefore.keySet().stream()
                    .filter(key -> key.startsWith(INLINE_SUBSCRIPTION_PREFIX))
                    .map(key -> key.substring(INLINE_SUBSCRIPTION_PREFIX.length()))
                    .collect(Collectors.joining(",")));
        } else {
            r.getAttributes().remove(PRIOR_INLINE_ATTR);
        }
        List<Subscription> removed = replaced ? List.of() : existing.stream().filter(sub -> {
            String name = INLINE_SUBSCRIPTION_PREFIX + sub.getSubscriptionArn();
            return !inline.released().contains(sub.getSubscriptionArn())
                    && attributesBefore.containsKey(name) && !r.getAttributes().containsKey(name);
        }).toList();
        if (!created) {
            added.forEach(arn -> ctx.undoneBy(r, UNSUBSCRIBE,
                    MAPPER.createObjectNode().put("SubscriptionArn", arn)));
            removed.forEach(sub -> ctx.undoneBy(r, SUBSCRIBE,
                    subscribing(topic.getTopicArn(), sub.getProtocol(), sub.getEndpoint())));
        }
        if (snapshotTopic) {
            ObjectNode snapshot = MAPPER.createObjectNode();
            // Restoring attributes cannot recreate an inline subscription the update deleted.
            if (!removed.isEmpty()) {
                snapshot.put("removedSubscription", true);
            }
            // What the update did to the topic's claim on the subscriptions it names, and to the ones a
            // subscription resource of the stack named, goes back with the rest.
            if (attributesBefore.containsKey(CfnWrittenPolicy.CLAIMS_ATTR)) {
                snapshot.put("claims", attributesBefore.get(CfnWrittenPolicy.CLAIMS_ATTR));
            }
            inline.takenOver().forEach(arn -> snapshot.withArray("takenOver").add(arn));
            inline.released().forEach(arn -> snapshot.withArray("released").add(arn));
            snapshot.put("topicArn", topic.getTopicArn());
            snapshot.put("region", ctx.region());
            ObjectNode attrs = snapshot.putObject("attributes");
            priorAttributes.forEach((name, value) -> {
                if (value == null) {
                    attrs.putNull(name);
                } else {
                    attrs.put(name, value);
                }
            });
            added.forEach(arn -> snapshot.withArray("subscriptions").add(arn));
            if (changesTags) {
                snapshot.set(TAG_SNAPSHOT, tagSnapshot);
            }
            r.getAttributes().put(TOPIC_SNAPSHOT_ATTR, snapshot.toString());
        } else {
            r.getAttributes().remove(TOPIC_SNAPSHOT_ATTR);
        }
        ReplacementCleanup.record(r, ctx, attributesBefore, replaced);
    }

    private boolean restoreTopic(StackResource resource, String topicArn, String region,
                                 Map<String, String> prior, Collection<String> addedSubscriptions,
                                 JsonNode tagSnapshot, Map<String, String> legacyTags) {
        for (String arn : addedSubscriptions) {
            CfnDeletes.safeDelete("subscription", arn, () -> snsService.discardSubscription(arn, region), "NotFound");
            resource.getAttributes().remove(INLINE_SUBSCRIPTION_PREFIX + arn);
        }
        if (!snsService.topicExists(topicArn, region)) {
            return false;
        }
        applyTopicAttributes(topicArn, region, prior);
        if (tagSnapshot != null) {
            reconcileTags(topicArn, region, Ec2Tags.touchedKeys(tagSnapshot), CfnRollback.snapshotTags(tagSnapshot));
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, tagSnapshot);
        } else if (legacyTags != null) {
            List<String> stale = ProvisionContext.staleTagKeys(snsService.listTagsForResource(topicArn, region),
                    legacyTags);
            if (!stale.isEmpty()) {
                snsService.untagResource(topicArn, stale, region);
            }
            if (!legacyTags.isEmpty()) {
                snsService.tagResource(topicArn, legacyTags, region);
            }
        }
        return true;
    }

    private void reconcileTags(String topicArn, String region, Collection<String> managedKeys,
                               Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired,
                dropped -> snsService.untagResource(topicArn, dropped, region),
                tags -> snsService.tagResource(topicArn, tags, region));
    }

    /**
     * The topic attributes a template's {@code DeliveryStatusLogging} writes: for each entry, the
     * protocol's success and failure feedback role ARNs and its success sample rate, under the names
     * SetTopicAttributes documents ({@code SQSSuccessFeedbackRoleArn} for protocol {@code sqs}). An
     * entry naming a protocol AWS does not offer is refused, as it would otherwise write nothing.
     */
    private Map<String, String> deliveryStatusAttributes(JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributes = new HashMap<>();
        JsonNode logging = props == null ? null
                : ctx.engine().resolveNodeOmittingNoValue(props.path("DeliveryStatusLogging"));
        if (logging == null || logging.isMissingNode() || logging.isNull()) {
            return attributes;
        }
        if (!logging.isArray()) {
            throw new AwsException("ValidationError", "DeliveryStatusLogging must be a list.", 400);
        }
        for (JsonNode entry : logging) {
            String protocol = ctx.resolveOptional(entry, "Protocol");
            String prefix = protocol == null ? null : FEEDBACK_PREFIXES.get(protocol);
            if (prefix == null) {
                throw new AwsException("ValidationError",
                        "DeliveryStatusLogging Protocol must be one of http/s, sqs, lambda, firehose or application.",
                        400);
            }
            for (String suffix : FEEDBACK_SUFFIXES) {
                String value = ctx.resolveOptionalWritten(entry, suffix);
                if (value != null) {
                    attributes.put(prefix + suffix, value);
                }
            }
        }
        return attributes;
    }

    private void applyTopicAttributes(String topicArn, String region, Map<String, String> attributes) {
        attributes.forEach((name, value) -> {
            if (value == null) {
                snsService.removeTopicAttribute(topicArn, name, region);
            } else {
                snsService.setTopicAttributes(topicArn, name, value, region);
            }
        });
    }

    /**
     * Requires what each subscription an update adds to a topic or takes from it needs, before anything is written. One
     * that a skipped rollback left is taken, too, which the templates do not tell.
     */
    private void requireSubscriptions(StackResource r, String topicArn, List<SubscriptionTarget> desired,
                                      ProvisionContext ctx) {
        List<Subscription> existing = snsService.listSubscriptionsByTopic(topicArn, ctx.region());
        for (SubscriptionTarget target : desired) {
            if (existing.stream().noneMatch(target::matches)) {
                ctx.requireUpdateCall(r, SUBSCRIBE, subscribing(topicArn, target.protocol(), target.endpoint()));
            }
        }
        List<Map<String, String>> peers = CfnWrittenPolicy.peersOf(ctx, r);
        for (Subscription held : existing) {
            String arn = held.getSubscriptionArn();
            if (r.getAttributes().containsKey(INLINE_SUBSCRIPTION_PREFIX + arn) && !namedByPeer(peers, arn)
                    && desired.stream().noneMatch(target -> target.matches(held))) {
                ctx.requireUpdateCall(r, UNSUBSCRIBE, MAPPER.createObjectNode().put("SubscriptionArn", arn));
            }
        }
    }

    private static ObjectNode subscribing(String topicArn, String protocol, String endpoint) {
        return MAPPER.createObjectNode().put("TopicArn", topicArn).put("Protocol", protocol).put("Endpoint", endpoint);
    }

    /**
     * Drives the topic's subscriptions to its {@code Subscription} list. A subscription the list names that a
     * {@code AWS::SNS::Subscription} resource of the stack made is the topic's from now on, so the delete of that
     * resource, which an update that moves the subscription into the list runs after this one, does not remove it.
     * An entry that leaves the list takes its subscription with it, unless a resource of the stack still names it.
     */
    private void reconcileInlineSubscriptions(StackResource r, String topicArn, String region,
                                              List<SubscriptionTarget> desired, List<Subscription> existing,
                                              List<Map<String, String>> peers, InlineSubscriptions inline,
                                              boolean goesBack) {
        for (SubscriptionTarget target : desired) {
            SnsService.SubscriptionCreation creation = subscribe(
                    topicArn, target.protocol(), target.endpoint(), region, Map.of(), goesBack);
            String arn = creation.subscription().getSubscriptionArn();
            String key = INLINE_SUBSCRIPTION_PREFIX + arn;
            inline.named().add(arn);
            if (creation.created()) {
                inline.added().add(arn);
                r.getAttributes().put(key, "true");
            } else if (!r.getAttributes().containsKey(key) && namedByPeer(peers, arn)) {
                inline.takenOver().add(arn);
                r.getAttributes().put(key, "true");
            }
        }
        for (Subscription sub : existing) {
            String key = INLINE_SUBSCRIPTION_PREFIX + sub.getSubscriptionArn();
            if (r.getAttributes().containsKey(key)
                    && desired.stream().noneMatch(target -> target.matches(sub))) {
                if (!namedByPeer(peers, sub.getSubscriptionArn())) {
                    snsService.discardSubscription(sub.getSubscriptionArn(), region);
                } else {
                    LOG.debugv("Subscription {0} is left as it is: another resource of the stack names it",
                            sub.getSubscriptionArn());
                    inline.released().add(sub.getSubscriptionArn());
                }
                r.getAttributes().remove(key);
            }
        }
        r.getAttributes().keySet().removeIf(key -> key.startsWith(INLINE_SUBSCRIPTION_PREFIX)
                && existing.stream().noneMatch(sub -> key.equals(INLINE_SUBSCRIPTION_PREFIX
                + sub.getSubscriptionArn())) && !inline.added().contains(
                        key.substring(INLINE_SUBSCRIPTION_PREFIX.length())));
    }

    /** Subscribes an endpoint; one the stack goes back to is made again as it was. */
    private SnsService.SubscriptionCreation subscribe(String topicArn, String protocol, String endpoint, String region,
                                                      Map<String, String> attributes, boolean goesBack) {
        return goesBack ? snsService.restoreSubscription(topicArn, protocol, endpoint, region, attributes)
                : snsService.subscribeWithStatus(topicArn, protocol, endpoint, region, attributes);
    }

    /**
     * Whether another resource of the stack names the subscription: one that claims it, or a subscription resource
     * stored before claims were kept, whose {@code Arn} it is.
     */
    private static boolean namedByPeer(List<Map<String, String>> peers, String subscriptionArn) {
        return CfnWrittenPolicy.isClaimed(peers, subscriptionArn)
                || peers.stream().anyMatch(peer -> subscriptionArn.equals(peer.get("Arn")));
    }

    /**
     * What an update did to a topic's inline subscriptions, for its rollback and its claims: the ones it created, the
     * ones a subscription resource of the stack had made that it took over, the ones it let go of because a resource
     * of the stack still names them, and every one the list names.
     */
    private record InlineSubscriptions(Set<String> added, Set<String> takenOver, Set<String> released,
                                       Set<String> named) {
    }

    private record SubscriptionTarget(String protocol, String endpoint) {
        private SubscriptionTarget {
            // SNS keeps the protocol in lower case.
            protocol = protocol == null ? null : protocol.toLowerCase(Locale.ROOT);
        }

        private boolean matches(Subscription subscription) {
            return Objects.equals(protocol, subscription.getProtocol())
                    && Objects.equals(endpoint, subscription.getEndpoint());
        }
    }

    private void provisionSubscription(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String topicArn = ctx.engine().resolve(props.path("TopicArn"));
        String protocol = ctx.engine().resolve(props.path("Protocol"));
        String endpoint = ctx.engine().resolve(props.path("Endpoint"));
        // The Region the topic resides in, which is where the subscription lives.
        String declaredRegion = ctx.resolveOptional(props, "Region");
        String region = declaredRegion == null || declaredRegion.isBlank() ? ctx.region() : declaredRegion;

        Map<String, String> attributes = new HashMap<>();
        // FilterPolicy and RedrivePolicy are JSON documents, so they go through
        // resolveJsonAttribute, which serializes the resolved node once. Passing them through the
        // scalar resolve() instead would hand SNS a re-encoded string and break filtering.
        if (props.has("FilterPolicy") && !props.path("FilterPolicy").isNull()) {
            attributes.put("FilterPolicy", ctx.engine().resolveJsonAttribute(props.path("FilterPolicy")));
        }
        if (props.has("FilterPolicyScope")) {
            attributes.put("FilterPolicyScope", ctx.engine().resolve(props.path("FilterPolicyScope")));
        }
        if (props.has("RawMessageDelivery")) {
            attributes.put("RawMessageDelivery", ctx.engine().resolve(props.path("RawMessageDelivery")));
        }
        if (props.hasNonNull("SubscriptionRoleArn")) {
            attributes.put("SubscriptionRoleArn", ctx.engine().resolve(props.path("SubscriptionRoleArn")));
        }
        if (props.has("RedrivePolicy") && !props.path("RedrivePolicy").isNull()) {
            attributes.put("RedrivePolicy", ctx.engine().resolveJsonAttribute(props.path("RedrivePolicy")));
        }
        if (props.has("DeliveryPolicy") && !props.path("DeliveryPolicy").isNull()) {
            attributes.put("DeliveryPolicy", ctx.engine().resolveJsonAttribute(props.path("DeliveryPolicy")));
        }
        if (props.has("ReplayPolicy") && !props.path("ReplayPolicy").isNull()) {
            attributes.put("ReplayPolicy", ctx.engine().resolveJsonAttribute(props.path("ReplayPolicy")));
        }

        String subscriptionArn;
        // TopicArn, Protocol and Endpoint are create-only in the registry, so the engine's change decides
        // whether this update replaces the subscription; the displaced one is removed once it commits.
        boolean inPlace = ctx.isUpdate() && !ctx.changes(SUBSCRIPTION, props).requiresReplacement();
        boolean created = true;
        if (inPlace) {
            subscriptionArn = ctx.priorPhysicalId();
            Map<String, String> writes = new LinkedHashMap<>();
            // Validate the firehose role before changing other attributes, including a removed role.
            if (attributes.containsKey("SubscriptionRoleArn") || ctx.previouslyDeclared("SubscriptionRoleArn")) {
                writes.put("SubscriptionRoleArn", attributes.getOrDefault("SubscriptionRoleArn", ""));
            }
            Map<String, String> desired = new HashMap<>(attributes);
            desired.remove("SubscriptionRoleArn");
            // Setting it starts a replay, so only a changed one is written.
            if (ctx.leaves(SUBSCRIPTION, props, "ReplayPolicy")) {
                desired.remove("ReplayPolicy");
            } else if (!desired.containsKey("ReplayPolicy") && ctx.previouslyDeclared("ReplayPolicy")) {
                desired.put("ReplayPolicy", "");
            }
            for (String policy : List.of("FilterPolicy", "RedrivePolicy", "DeliveryPolicy")) {
                if (!desired.containsKey(policy) && ctx.previouslyDeclared(policy)) {
                    desired.put(policy, "");
                }
            }
            if (!desired.containsKey("RawMessageDelivery") && ctx.previouslyDeclared("RawMessageDelivery")) {
                desired.put("RawMessageDelivery", "false");
            }
            if (!desired.containsKey("FilterPolicyScope") && ctx.previouslyDeclared("FilterPolicyScope")) {
                desired.put("FilterPolicyScope", "MessageAttributes");
            }
            writes.putAll(desired);
            requireSubscriptionWrites(subscriptionArn, writes, region);
            // A subscription removed outside the stack is not updated or adopted: NotFound before any write.
            Map<String, String> held = snsService.getSubscriptionAttributes(subscriptionArn, region);
            if (Objects.equals(held.get("ReplayPolicy"), writes.get("ReplayPolicy"))) {
                writes.remove("ReplayPolicy");
            }
            writes.forEach((name, value) -> {
                if (ctx.takesFormerValues()) {
                    snsService.restoreSubscriptionAttribute(subscriptionArn, name, value, region);
                } else {
                    snsService.setSubscriptionAttribute(subscriptionArn, name, value, region);
                }
            });
        } else {
            requireSubscribe(topicArn, protocol, endpoint, attributes, region);
            SnsService.SubscriptionCreation creation =
                    subscribe(topicArn, protocol, endpoint, region, attributes, ctx.takesFormerValues());
            subscriptionArn = creation.subscription().getSubscriptionArn();
            created = creation.created();
        }
        r.setPhysicalId(subscriptionArn);
        r.getAttributes().put("Arn", subscriptionArn);
        CfnWrittenPolicy.claim(r.getAttributes(), List.of(subscriptionArn), null);
        // A subscription the update only adopted, because another one already had these values, is not
        // deleted by a rollback.
        ReplacementCleanup.record(r, ctx, attributesBefore, ctx.isUpdate() && !inPlace, created);
    }

    /**
     * Requires the right to subscribe to a topic with these values. The topic is its account's, whatever account the
     * stack is in, so the topic's own policy decides there as it does for a direct request.
     */
    private void requireSubscribe(String topicArn, String protocol, String endpoint, Map<String, String> attributes,
                                  String region) {
        ObjectNode body = MAPPER.createObjectNode();
        putIfPresent(body, "TopicArn", topicArn);
        putIfPresent(body, "Protocol", protocol);
        putIfPresent(body, "Endpoint", endpoint);
        if (!attributes.isEmpty()) {
            ObjectNode members = body.putObject("Attributes");
            attributes.forEach(members::put);
        }
        access.require(SUBSCRIBE, body, region);
    }

    /** Requires the right to set each attribute a subscription is about to be given. */
    private void requireSubscriptionWrites(String subscriptionArn, Map<String, String> writes, String region) {
        writes.forEach((name, value) -> access.require("sns:SetSubscriptionAttributes",
                MAPPER.createObjectNode().put("SubscriptionArn", subscriptionArn).put("AttributeName", name)
                        .put("AttributeValue", value), region));
    }

    /** Requires the right to remove a subscription, whether the stack is deleted or its change is undone. */
    private void requireUnsubscribe(String subscriptionArn, String region) {
        access.require(UNSUBSCRIBE, MAPPER.createObjectNode().put("SubscriptionArn", subscriptionArn), region);
    }

    private static void putIfPresent(ObjectNode body, String member, String value) {
        if (value != null) {
            body.put(member, value);
        }
    }

    /**
     * A topic policy is not an entity of its own. It writes the Policy attribute of every topic the
     * template lists, so re-applying on UpdateStack is what an update means, and the physical id
     * only has to stay put across updates, as with {@code AWS::SQS::QueuePolicy}. {@code Ref} and
     * {@code Fn::GetAtt Id} both return that id. A topic that leaves the list, or the policy's topics
     * when it is deleted, get back the policy a new topic has, unless another policy resource of the
     * stack has one for the topic: a stack update that moves a topic to a new policy resource writes
     * it before the old resource is deleted, and the delete must not take the new policy off
     * ({@link CfnWrittenPolicy}).
     */
    private void provisionTopicPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(POLICY_SNAPSHOT_ATTR);
        r.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        List<String> topics = ctx.resolveStringList(props, "Topics");
        if (topics.isEmpty()) {
            throw new AwsException("ValidationError",
                    "AWS::SNS::TopicPolicy requires at least one topic ARN in Topics.", 400);
        }
        if (props == null || !props.hasNonNull("PolicyDocument")) {
            throw new AwsException("ValidationError", "AWS::SNS::TopicPolicy requires a PolicyDocument.", 400);
        }
        // The document is JSON with intrinsics inside (topic ARNs in Resource, typically), so it
        // goes through resolveJsonAttribute like FilterPolicy above rather than the scalar resolve.
        String policy = ctx.engine().resolveJsonAttribute(props.path("PolicyDocument"));
        List<String> priorTopics = policyTopics(r, ctx);
        requireTopicPolicyWrites(topics, priorTopics, policy, ctx.region());
        List<Map<String, String>> peers = CfnWrittenPolicy.peersOf(ctx, r);
        boolean create = !ctx.isUpdate();
        if (ctx.isUpdate()) {
            Map<String, String> found = snapshotTopicPolicies(r, priorTopics, topics, ctx.region());
            if (!CfnStablePolicies.goesBack(ctx)) {
                found.forEach((topic, held) -> CfnStablePolicies.keep(r, topicKey(topic), topic, held, peers));
            }
        }
        if (create) {
            // A policy has no backing entity, so give it an id before the first write. If a later write fails, the
            // rollback of the create needs both an id and the ownership marker to put back the policies the writes
            // before it overwrote, and to reset the topics they wrote, which are recorded below.
            r.setPhysicalId("topic-policy-" + UUID.randomUUID().toString().substring(0, 8));
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }
        Set<String> attempted = new HashSet<>();
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoTopicPolicyWrites(r, attempted),
                () -> writeTopicPolicies(r, ctx, topics, priorTopics, peers, policy, attempted));
        r.getAttributes().put(POLICY_TOPICS_ATTR, String.join("\n", topics));
        CfnWrittenPolicy.claim(r.getAttributes(), topics.stream().map(SnsCfnProvisioner::topicKey).toList(), policy);
        String id = create ? r.getPhysicalId() : ctx.priorPhysicalId();
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
    }

    /** The topics the last deployment wrote the policy to, for a resource from before that was recorded the previous template's. */
    private static List<String> policyTopics(StackResource r, ProvisionContext ctx) {
        String recorded = r.getAttributes().get(POLICY_TOPICS_ATTR);
        if (recorded != null) {
            return recorded.lines().toList();
        }
        return ctx.isUpdate() && ctx.priorProperties() != null && ctx.priorProperties().hasNonNull("Topics")
                ? ctx.priorEngine().resolveStringList(ctx.priorProperties().get("Topics")) : List.of();
    }

    /** The key a topic policy resource claims a topic by. */
    static String topicKey(String topicArn) {
        return "topic:" + topicArn;
    }

    /**
     * Requires, before the update reads or writes anything, the right to set the policy of every topic it reaches:
     * the listed ones to {@code policy} and the ones that left the list to the default, unless the topic that left is
     * gone. The stack's role, or the caller without one, needs it, and so does the topic's own policy in the account
     * its ARN names: a topic is that account's, whatever account the stack is in.
     */
    private void requireTopicPolicyWrites(List<String> topics, List<String> priorTopics, String policy,
                                          String region) {
        for (String topicArn : topics) {
            requireTopicPolicy(topicArn, policy, region);
        }
        for (String topicArn : priorTopics) {
            if (!topics.contains(topicArn)) {
                requireTopicPolicyWhileItExists(topicArn, "", region);
            }
        }
    }

    /** Requires the right to set a topic's policy to {@code document}, an empty one giving the default back. */
    private void requireTopicPolicy(String topicArn, String document, String region) {
        access.require("sns:SetTopicAttributes", MAPPER.createObjectNode().put("TopicArn", topicArn)
                .put("AttributeName", "Policy").put("AttributeValue", document), region);
    }

    /**
     * As {@link #requireTopicPolicy} for a topic that exists. One that is gone, deleted by its owner, has no policy of
     * its own to ask and nothing to write: removing what the stack wrote there counts as done.
     */
    private void requireTopicPolicyWhileItExists(String topicArn, String document, String region) {
        if (snsService.topicExists(topicArn, region)) {
            requireTopicPolicy(topicArn, document, region);
        }
    }

    /**
     * Gives a topic the default policy back, unless another resource of the stack ({@code peers}, the attributes of
     * the others) has one for the topic. False where the topic holds the one of {@code resource}, which was applied
     * last then.
     */
    private boolean resetTopicPolicyUnlessLastApplied(String topicArn, StackResource resource,
                                                      Collection<Map<String, String>> peers, String region) {
        return CfnWrittenPolicy.clearUnlessLastApplied("topic policy", topicArn, topicKey(topicArn),
                resource.getAttributes(), peers,
                () -> snsService.getTopicAttributes(topicArn, region).get("Policy"),
                () -> snsService.setTopicAttributes(topicArn, "Policy", "", region), "NotFound");
    }

    /**
     * Sets a topic's policy back, an empty one giving back the default, when the caller may; a topic that is gone
     * has nothing to write.
     */
    private void writeTopicPolicy(String topicArn, String policy, String region) {
        requireTopicPolicyWhileItExists(topicArn, policy, region);
        CfnDeletes.safeDelete("topic policy", topicArn,
                () -> snsService.setTopicAttributes(topicArn, "Policy", policy, region), "NotFound");
    }

    /**
     * Writes the policy to every listed topic, then gives the topics that left the list the default
     * back, unless another resource of the stack has a policy for them. Each topic joins {@code attempted}
     * before its write, so a failure knows how far it got. On create it also records each completed write in
     * {@code __FlociTopicPolicyTopics}, so the rollback resets every topic the resource already wrote, and keeps
     * what a topic had that another resource of the stack has a policy for ({@link #undoTakeover}).
     */
    private void writeTopicPolicies(StackResource r, ProvisionContext ctx, List<String> topics,
                                    List<String> priorTopics, Collection<Map<String, String>> peers, String policy,
                                    Set<String> attempted) {
        boolean create = !ctx.isUpdate();
        String region = ctx.region();
        List<String> applied = new ArrayList<>();
        ObjectNode takenOver = MAPPER.createObjectNode();
        Map<String, String> writes =
                CfnStablePolicies.toWrite(r, topics, SnsCfnProvisioner::topicKey, policy, peers, ctx);
        writes.forEach((topicArn, given) -> {
            attempted.add(topicArn);
            String key = topicKey(topicArn);
            ObjectNode found = null;
            if (create && CfnWrittenPolicy.isClaimed(peers, key)) {
                String held = currentTopicPolicy(topicArn, region);
                found = CfnStablePolicies.found(r, key, held, peers).put("wrote", CfnWrittenPolicy.digest(given));
                CfnStablePolicies.keep(r, key, topicArn, held, peers);
            }
            snsService.setTopicAttributes(topicArn, "Policy", given == null ? "" : given, region);
            CfnStablePolicies.wrote(r, key, given);
            if (create) {
                applied.add(topicArn);
                r.getAttributes().put(POLICY_TOPICS_ATTR, String.join("\n", applied));
            }
            if (found != null) {
                takenOver.set(topicArn, found);
                r.getAttributes().put(POLICY_TAKEOVER_ATTR, takenOver.toString());
            }
        });
        for (String topicArn : priorTopics) {
            if (!topics.contains(topicArn)) {
                attempted.add(topicArn);
                CfnStablePolicies.toLeave(r, topicKey(topicArn), peers, ctx).ifPresentOrElse(
                        kept -> writeTopicPolicy(topicArn, Objects.requireNonNullElse(kept.policy(), ""), region),
                        () -> resetTopicPolicyUnlessLastApplied(topicArn, r, peers, region));
            }
        }
    }

    /**
     * Records, before an update writes anything, the policy each topic it may touch holds and the
     * saved topic list. A topic that no longer exists has nothing to restore and is left out.
     *
     * @return the policies by topic
     */
    private Map<String, String> snapshotTopicPolicies(StackResource r, List<String> priorTopics, List<String> topics,
                                                      String region) {
        Map<String, String> found = new LinkedHashMap<>();
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("topics", r.getAttributes().get(POLICY_TOPICS_ATTR));
        snapshot.put("claims", r.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        snapshot.put("stable", r.getAttributes().get(CfnRollback.STABLE_POLICIES_ATTR));
        ObjectNode policies = snapshot.putObject("policies");
        Set<String> touched = new LinkedHashSet<>(priorTopics);
        touched.addAll(topics);
        for (String topicArn : touched) {
            try {
                String policy = snsService.getTopicAttributes(topicArn, region).get("Policy");
                policies.put(topicArn, policy);
                found.put(topicArn, policy);
            } catch (AwsException e) {
                if (!"NotFound".equals(e.getErrorCode())) {
                    throw e;
                }
                LOG.debugv("Topic {0} is gone, no policy to snapshot for {1}", topicArn, r.getLogicalId());
            }
        }
        r.getAttributes().put(POLICY_SNAPSHOT_ATTR, snapshot.toString());
        return found;
    }

    /**
     * The in-place undo for {@link CfnRollback#guarded}: puts back the policies of the topics an update
     * reached before it failed partway, and throws the first restore that failed. The topics still owed a
     * restore stay in the snapshot, which {@link #mergeFailedUpdateResourceTracking} carries for a
     * ContinueUpdateRollback. A create has no snapshot and nothing to undo.
     */
    private void undoTopicPolicyWrites(StackResource r, Set<String> attempted) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, POLICY_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        RuntimeException restoreFailure = restoreTopicPolicies(r, snapshot, attempted);
        if (restoreFailure != null) {
            throw restoreFailure;
        }
    }

    /**
     * Puts back what a topic policy's update changed once the stack update failed after it: the policy of
     * every topic the update could have written, and the list of topics the policy is recorded against. A
     * resource that holds no snapshot cannot say what the update changed, so it is not rolled back.
     */
    private boolean rollbackTopicPolicy(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, POLICY_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        RuntimeException restoreFailure = restoreTopicPolicies(resource, snapshot, null);
        if (restoreFailure != null) {
            throw restoreFailure;
        }
        return true;
    }

    /**
     * Restores the snapshot's policies, every one of them even when one fails, and the saved topic list.
     * {@code onlyTopics} limits it to the topics an interrupted update reached; null restores all. The
     * snapshot is spent when every restore succeeded. Otherwise it is narrowed to the topics still owed
     * a restore, for a retry, and the first failure is returned.
     */
    private RuntimeException restoreTopicPolicies(StackResource resource, JsonNode snapshot,
                                                  Set<String> onlyTopics) {
        String region = JsonNodes.asText(snapshot.get("region"));
        ObjectNode pending = MAPPER.createObjectNode();
        RuntimeException firstFailure = null;
        for (Map.Entry<String, JsonNode> entry : snapshot.path("policies").properties()) {
            String topicArn = entry.getKey();
            if (onlyTopics != null && !onlyTopics.contains(topicArn)) {
                continue;
            }
            try {
                writeTopicPolicy(topicArn, JsonNodes.asText(entry.getValue()), region);
            } catch (RuntimeException restoreFailure) {
                LOG.errorv("Could not restore the policy of topic {0} for {1}: {2}",
                        topicArn, resource.getLogicalId(), restoreFailure.getMessage());
                pending.set(topicArn, entry.getValue());
                if (firstFailure == null) {
                    firstFailure = restoreFailure;
                }
            }
        }
        if (snapshot.hasNonNull("topics")) {
            resource.getAttributes().put(POLICY_TOPICS_ATTR, JsonNodes.asText(snapshot.get("topics")));
        } else {
            resource.getAttributes().remove(POLICY_TOPICS_ATTR);
        }
        if (snapshot.hasNonNull("claims")) {
            resource.getAttributes().put(CfnWrittenPolicy.CLAIMS_ATTR, JsonNodes.asText(snapshot.get("claims")));
        } else {
            resource.getAttributes().remove(CfnWrittenPolicy.CLAIMS_ATTR);
        }
        CfnStablePolicies.restore(resource, snapshot);
        if (firstFailure == null) {
            resource.getAttributes().remove(POLICY_SNAPSHOT_ATTR);
            return null;
        }
        ObjectNode owed = MAPPER.createObjectNode();
        owed.put("region", region);
        owed.set("topics", snapshot.path("topics"));
        owed.set("claims", snapshot.path("claims"));
        owed.set("stable", snapshot.path("stable"));
        owed.set("policies", pending);
        resource.getAttributes().put(POLICY_SNAPSHOT_ATTR, owed.toString());
        return firstFailure;
    }

    /**
     * Puts back what each topic held that another resource of the stack has a policy for, when this resource's create
     * overwrote it and is now rolled back. The delete that follows leaves such a topic the policy it has. A topic that
     * holds something other than what the create wrote is left to that delete. A restore that fails stays recorded for
     * the retry, after the others were tried. False: the resource is deleted for the rest.
     */
    @Override
    public boolean undoTakeover(StackResource resource, String region, Collection<StackResource> peers) {
        JsonNode takenOver = CfnRollback.updateSnapshot(resource, POLICY_TAKEOVER_ATTR);
        if (takenOver == null) {
            return false;
        }
        ObjectNode owed = MAPPER.createObjectNode();
        Set<String> restored = new HashSet<>();
        RuntimeException firstFailure = null;
        for (Map.Entry<String, JsonNode> entry : takenOver.properties()) {
            String topicArn = entry.getKey();
            try {
                if (CfnStablePolicies.isStillToPutBack(entry.getValue(), topicKey(topicArn), peers)
                        && restoreOverwrittenPolicy(topicArn, entry.getValue(), region)) {
                    restored.add(topicArn);
                }
            } catch (RuntimeException restoreFailure) {
                LOG.errorv("Could not put back the policy of topic {0} for {1}: {2}",
                        topicArn, resource.getLogicalId(), restoreFailure.getMessage());
                owed.set(topicArn, entry.getValue());
                if (firstFailure == null) {
                    firstFailure = restoreFailure;
                } else {
                    firstFailure.addSuppressed(restoreFailure);
                }
            }
        }
        writeTopicsExcept(resource, restored);
        if (firstFailure == null) {
            resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
            return false;
        }
        resource.getAttributes().put(POLICY_TAKEOVER_ATTR, owed.toString());
        throw firstFailure;
    }

    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        return undoTakeover(resource, region, List.of());
    }

    @Override
    public String takeoverRecord() {
        return POLICY_TAKEOVER_ATTR;
    }

    /** False: the resource is deleted, for the topics that it alone has a policy for. */
    @Override
    public boolean putBackStableState(StackResource resource, String region, Collection<StackResource> peers) {
        Set<String> done = CfnStablePolicies.putBack(resource, peers,
                kept -> currentTopicPolicy(kept.target(), region),
                kept -> writeTopicPolicy(kept.target(), kept.policy() == null ? "" : kept.policy(), region)).stream()
                .map(CfnStablePolicies.Kept::target).collect(Collectors.toSet());
        writeTopicsExcept(resource, done);
        if (CfnRollback.updateSnapshot(resource, POLICY_TAKEOVER_ATTR) instanceof ObjectNode takenOver) {
            takenOver.remove(done);
            resource.getAttributes().put(POLICY_TAKEOVER_ATTR, takenOver.toString());
        }
        return false;
    }

    /** Puts {@code taken} back on the topic while it still holds the policy the create wrote, true when it did. */
    private boolean restoreOverwrittenPolicy(String topicArn, JsonNode taken, String region) {
        String held = currentTopicPolicy(topicArn, region);
        if (held == null || !CfnWrittenPolicy.digest(held).equals(CfnRollback.snapshotText(taken, "wrote"))) {
            return false;
        }
        writeTopicPolicy(topicArn, Objects.requireNonNullElse(CfnRollback.snapshotText(taken, "previous"), ""), region);
        return true;
    }

    /** The topic's policy, null when it has none or the topic is gone. */
    private String currentTopicPolicy(String topicArn, String region) {
        try {
            String policy = snsService.getTopicAttributes(topicArn, region).get("Policy");
            return policy == null || policy.isEmpty() ? null : policy;
        } catch (AwsException e) {
            if (!"NotFound".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    /** Takes the topics off the list the resource resets when it is deleted. */
    private static void writeTopicsExcept(StackResource resource, Set<String> topicArns) {
        String topics = resource.getAttributes().get(POLICY_TOPICS_ATTR);
        if (topics != null && !topicArns.isEmpty()) {
            resource.getAttributes().put(POLICY_TOPICS_ATTR,
                    String.join("\n", topics.lines().filter(topic -> !topicArns.contains(topic)).toList()));
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        delete(resource, region, List.of());
    }

    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        String topics = resource.getAttributes().get(POLICY_TOPICS_ATTR);
        if (TOPIC_POLICY.equals(resource.getResourceType()) && topics != null) {
            List<String> topicArns = topics.lines().toList();
            topicArns.forEach(topicArn -> requireTopicPolicyWhileItExists(topicArn, "", region));
            List<Map<String, String>> peerAttributes = CfnWrittenPolicy.attributesOf(peers);
            boolean reset = true;
            for (String topicArn : topicArns) {
                reset &= resetTopicPolicyUnlessLastApplied(topicArn, resource, peerAttributes, region);
            }
            if (!reset) {
                throw CfnExceptions.lastAppliedPolicy();
            }
            return;
        }
        deleteUnlessNamedByPeer(resource.getResourceType(), resource.getPhysicalId(), region, peers);
    }

    /**
     * Two subscriptions of a stack with the same topic, protocol and endpoint are one, as Subscribe answers the second
     * with the ARN of the first. CloudFormation keeps it when its resource gets another logical ID (measured in
     * github.com/go-to-k/cdkd/issues/7371), so it stays while a peer names it. Nothing is removed then, and nothing
     * is asked.
     */
    private void deleteUnlessNamedByPeer(String resourceType, String physicalId, String region,
                                         Collection<StackResource> peers) {
        if (SUBSCRIPTION.equals(resourceType)
                && CfnWrittenPolicy.isClaimed(CfnWrittenPolicy.attributesOf(peers), physicalId)) {
            LOG.debugv("Subscription {0} is left as it is: another resource of the stack names it", physicalId);
            return;
        }
        delete(resourceType, physicalId, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case TOPIC -> CfnDeletes.safeDelete("topic", physicalId,
                    () -> snsService.deleteTopic(physicalId, region), "NotFound");
            case SUBSCRIPTION -> {
                String subscriptionRegion = AwsArnUtils.regionOrDefault(physicalId, region);
                // A subscription that is gone, with the topic its owner deleted, has nothing to remove and no policy
                // to ask: it counts as deleted, as it did before the right to remove one was asked. The record
                // counts wherever it is: in the topic's account, or in the caller's own under that ARN, which
                // Unsubscribe removes as well.
                if (AwsArnUtils.isArn(physicalId) && (snsService.subscriptionOwner(physicalId).isPresent()
                        || snsService.subscriptionHeldByCaller(physicalId, subscriptionRegion))) {
                    requireUnsubscribe(physicalId, subscriptionRegion);
                }
                CfnDeletes.safeDelete("subscription", physicalId,
                        () -> snsService.discardSubscription(physicalId, subscriptionRegion), "NotFound");
            }
            // No entity to remove, and the id does not name the topics.
            case TOPIC_POLICY -> { }
            default -> throw new IllegalStateException(
                    "SnsCfnProvisioner cannot delete " + resourceType);
        }
    }
}
