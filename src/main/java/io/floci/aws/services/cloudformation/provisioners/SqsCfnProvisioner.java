package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sqs.SqsQueueTags;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Queue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * CloudFormation provisioning for SQS: {@code AWS::SQS::Queue} and {@code AWS::SQS::QueuePolicy}.
 * Extracted verbatim from the former CloudFormation monolith (item 15 decomposition).
 */
@ApplicationScoped
public class SqsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(SqsCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String QUEUE_POLICY = "AWS::SQS::QueuePolicy";
    private static final String POLICY_QUEUES_ATTR = "__FlociQueuePolicyQueues";
    /**
     * What a create overwrote, by queue URL: the policy another resource of the stack had written there and the
     * digest of the policy this create wrote over it. The rollback of the create puts the first back.
     */
    private static final String POLICY_TAKEOVER_ATTR = "__FlociQueuePolicyTakeover";
    private static final List<String> MISSING_QUEUE_CODES =
            List.of("AWS.SimpleQueueService.NonExistentQueue", "QueueDoesNotExist");
    /** The schema's mutable properties that map one to one onto a queue attribute of the same name. */
    private static final List<String> SCALAR_ATTRIBUTES = List.of(
            "ContentBasedDeduplication", "DeduplicationScope", "DelaySeconds", "FifoThroughputLimit",
            "KmsDataKeyReusePeriodSeconds", "KmsMasterKeyId", "MaximumMessageSize", "MessageRetentionPeriod",
            "ReceiveMessageWaitTimeSeconds", "SqsManagedSseEnabled", "VisibilityTimeout");
    /** The mutable properties a template gives as a JSON document and SQS stores as a JSON string. */
    private static final List<String> JSON_ATTRIBUTES = List.of("RedriveAllowPolicy", "RedrivePolicy");
    private static final Set<String> FIFO_ONLY_ATTRIBUTES =
            Set.of("ContentBasedDeduplication", "DeduplicationScope", "FifoThroughputLimit");
    /**
     * Properties AWS keeps when an update drops them from the template, rather than resetting: in
     * LocalStack's AWS-recorded parity test
     * {@code test_update_fifo_queue_remove_all_properties_except_queuename} all three are unchanged
     * after an in-place name-only update, while every other property is back at its default.
     */
    private static final Set<String> RETAINED_ON_UPDATE =
            Set.of("SqsManagedSseEnabled", "DeduplicationScope", "FifoThroughputLimit");
    /**
     * Resets that cannot be an empty value: a fresh FIFO queue stores ContentBasedDeduplication as
     * false, and SetQueueAttributes rejects an empty MessageRetentionPeriod, whose default is fixed.
     */
    private static final Map<String, String> EXPLICIT_RESETS =
            Map.of("ContentBasedDeduplication", "false", "MessageRetentionPeriod", "345600");

    private final SqsService sqsService;

    @Inject
    public SqsCfnProvisioner(SqsService sqsService) {
        this.sqsService = sqsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::SQS::Queue", "AWS::SQS::QueuePolicy");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::SQS::Queue" -> provisionQueue(r, props, ctx);
            case "AWS::SQS::QueuePolicy" -> provisionQueuePolicy(r, props, ctx);
            default -> throw new IllegalStateException("SqsCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if ("AWS::SQS::Queue".equals(resourceType)) {
            CfnDeletes.safeDelete("SQS queue", physicalId, () -> sqsService.deleteQueue(physicalId, region),
                    MISSING_QUEUE_CODES.toArray(String[]::new));
        }
        // AWS::SQS::QueuePolicy's physical id does not name its queues; see delete(StackResource, String).
    }

    @Override
    public void delete(StackResource resource, String region) {
        delete(resource, region, List.of());
    }

    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        if ("AWS::SQS::QueuePolicy".equals(resource.getResourceType())) {
            List<Map<String, String>> peerAttributes = CfnWrittenPolicy.attributesOf(peers);
            boolean cleared = true;
            for (String queueUrl : readQueueUrls(resource)) {
                cleared &= clearQueuePolicyUnlessLastApplied(queueUrl, resource, peerAttributes, region);
            }
            if (!cleared) {
                throw CfnExceptions.lastAppliedPolicy();
            }
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    /** The policy's id names none of the queues it is taken off, which the resource keeps. */
    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        if (!QUEUE_POLICY.equals(resource.getResourceType())) {
            return Map.of();
        }
        // Failed updates can have left the policy on queues that the resource no longer lists.
        Set<String> queues = new LinkedHashSet<>(readQueueUrls(resource));
        CfnStablePolicies.keptBy(resource).forEach(kept -> queues.add(kept.target()));
        ArrayNode requests = MAPPER.createArrayNode();
        existing(List.copyOf(queues), region).forEach(queue -> requests.add(clearing(queue)));
        return Map.of("sqs:SetQueueAttributes", requests);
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
        resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.SQS_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void forgetUndo(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.SQS_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        forgetUndo(resource);
        resource.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        resource.getAttributes().remove(CfnRollback.STABLE_POLICIES_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Puts back what each queue held that another resource of the stack has a policy for, none too, when this
     * resource's create overwrote it and is now rolled back. The delete that follows leaves such a queue the policy it
     * has. A queue that holds something other than what the create wrote is left to that delete. A restore that fails
     * stays recorded for the retry, after the others were tried. False: the resource is deleted for the rest.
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
            String queueUrl = entry.getKey();
            try {
                if (CfnStablePolicies.isStillToPutBack(entry.getValue(), queueKey(queueUrl), peers)
                        && restoreOverwrittenPolicy(queueUrl, entry.getValue(), region)) {
                    restored.add(SqsService.extractQueuePath(queueUrl));
                }
            } catch (RuntimeException restoreFailure) {
                LOG.errorv("Could not put back the policy of queue {0} for {1}: {2}",
                        queueUrl, resource.getLogicalId(), restoreFailure.getMessage());
                owed.set(queueUrl, entry.getValue());
                if (firstFailure == null) {
                    firstFailure = restoreFailure;
                } else {
                    firstFailure.addSuppressed(restoreFailure);
                }
            }
        }
        writeQueueUrlsExcept(resource, restored);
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

    /** False: the resource is deleted, for the queues that it alone has a policy for. */
    @Override
    public boolean putBackStableState(StackResource resource, String region, Collection<StackResource> peers) {
        Set<String> done = CfnStablePolicies.putBack(resource, peers,
                kept -> currentQueuePolicy(kept.target(), region),
                kept -> restoreQueuePolicy(kept.target(), kept.policy(), region)).stream()
                .map(kept -> SqsService.extractQueuePath(kept.target())).collect(Collectors.toSet());
        writeQueueUrlsExcept(resource, done);
        if (CfnRollback.updateSnapshot(resource, POLICY_TAKEOVER_ATTR) instanceof ObjectNode takenOver) {
            takenOver.properties().removeIf(entry -> done.contains(SqsService.extractQueuePath(entry.getKey())));
            resource.getAttributes().put(POLICY_TAKEOVER_ATTR, takenOver.toString());
        }
        return false;
    }

    /** Puts {@code taken} back on the queue while it still holds the policy the create wrote, true when it did. */
    private boolean restoreOverwrittenPolicy(String queueUrl, JsonNode taken, String region) {
        String held = currentQueuePolicy(queueUrl, region);
        if (held == null || !CfnWrittenPolicy.digest(held).equals(CfnRollback.snapshotText(taken, "wrote"))) {
            return false;
        }
        restoreQueuePolicy(queueUrl, CfnRollback.snapshotText(taken, "previous"), region);
        return true;
    }

    /** Gives the queue back the {@code policy} it had, or none where that is null, also one a request no longer may give. */
    private void restoreQueuePolicy(String queueUrl, String policy, String region) {
        sqsService.restoreQueueAttributes(queueUrl, Map.of("Policy", policy == null ? "" : policy), region);
    }

    /** The queue's policy, null when it has none or the queue is gone. */
    private String currentQueuePolicy(String queueUrl, String region) {
        try {
            String policy = sqsService.getQueueAttributes(queueUrl, List.of("Policy"), region).get("Policy");
            return policy == null || policy.isEmpty() ? null : policy;
        } catch (AwsException e) {
            if (!MISSING_QUEUE_CODES.contains(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    /** Takes the queues, named by the path of their URL, off the list the resource clears when it is deleted. */
    private void writeQueueUrlsExcept(StackResource resource, Set<String> queuePaths) {
        if (queuePaths.isEmpty()) {
            return;
        }
        List<String> remaining = readQueueUrls(resource).stream()
                .filter(url -> !queuePaths.contains(SqsService.extractQueuePath(url))).toList();
        resource.getAttributes().put(POLICY_QUEUES_ATTR, writeQueueUrls(remaining));
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        String rawPolicySnapshot = resource.getAttributes().get(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR);
        if (rawPolicySnapshot != null) {
            JsonNode policySnapshot;
            try {
                policySnapshot = MAPPER.readTree(rawPolicySnapshot);
            } catch (JacksonException e) {
                LOG.errorv("Could not parse SQS queue policy update snapshot for {0}: {1}",
                        resource.getLogicalId(), e.getMessage());
                resource.getAttributes().remove(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR);
                return false;
            }
            RuntimeException restoreFailure = restoreQueuePolicies(resource, policySnapshot, null);
            if (restoreFailure != null) {
                throw restoreFailure;
            }
            return true;
        }
        String rawSnapshot = resource.getAttributes().remove(CfnRollback.SQS_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot != null) {
            try {
                JsonNode snapshot = MAPPER.readTree(rawSnapshot);
                String queueUrl = JsonNodes.asText(snapshot.get("queueUrl"));
                String region = JsonNodes.asText(snapshot.get("region"));
                Map<String, String> restoreAttrs = new HashMap<>();
                snapshot.path("attributes").properties().iterator().forEachRemaining(e -> restoreAttrs.put(e.getKey(), JsonNodes.asText(e.getValue())));
                if (!restoreAttrs.isEmpty()) {
                    sqsService.restoreQueueAttributes(queueUrl, restoreAttrs, region);
                }
                MovedTags.restore(resource, this::tagCalls);
                return true;
            } catch (JacksonException e) {
                LOG.errorv("Could not parse SQS update snapshot for {0}: {1}", resource.getLogicalId(), e.getMessage());
                return false;
            }
        }
        return false;
    }

    @Override
    public String generatedName(String resourceType, JsonNode properties, String generated) {
        return "true".equalsIgnoreCase(JsonNodes.asText(properties.path("FifoQueue"))) ? generated + ".fifo"
                : generated;
    }

    private void provisionQueue(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = r.getAttributes() != null ? new HashMap<>(r.getAttributes()) : new HashMap<>();
        String fifoFlag = props != null && props.has("FifoQueue")
                ? ctx.engine().resolve(props.get("FifoQueue"))
                : null;
        boolean fifo = "true".equalsIgnoreCase(fifoFlag);
        String queueName = ctx.resolveOptional(props, "QueueName");
        // The physical id is the queue URL, so ctx.stablePhysicalName does not fit: the prior name
        // comes from the QueueName attribute recorded at create time, as SnsCfnProvisioner reads
        // the topic name beside its ARN. Keeping it means an unnamed queue survives an update
        // instead of being orphaned with its messages. The engine's change decides whether the
        // update replaces the queue, as it does for the change set's Replacement: QueueName and
        // FifoQueue are create-only in the registry. A replacing update of an unnamed queue gets a
        // fresh generated name; a named one cannot be replaced under the same name.
        String priorName = r.getAttributes() != null ? r.getAttributes().get("QueueName") : null;
        // SQS cannot change a queue's mode in place and a FIFO queue's name always ends in .fifo, so
        // the prior name tells the live mode; the engine reads an added FifoQueue as no change, which
        // would apply the update in place and leave the mode as it was.
        boolean replaces = ctx.isUpdate() && priorName != null && !priorName.isBlank()
                && (ctx.changes("AWS::SQS::Queue", props).requiresReplacement() || priorName.endsWith(".fifo") != fifo);
        if (replaces && queueName != null && queueName.equals(priorName)) {
            throw CfnExceptions.customNamedReplacement(queueName);
        }
        if (queueName == null || queueName.isBlank()) {
            if (priorName != null && !priorName.isBlank() && !replaces) {
                queueName = priorName;
            } else {
                // Like real CloudFormation, generated names of FIFO queues must end in .fifo
                // (SqsService rejects FifoQueue=true otherwise). Keep within the 80-char limit.
                queueName = fifo
                        ? ctx.generatePhysicalName(r.getLogicalId(), 75, false, name -> name + ".fifo")
                        : ctx.generatePhysicalName(r.getLogicalId(), 80, false);
            }
        }
        Map<String, String> attrs = new HashMap<>();
        if (props != null) {
            if (fifoFlag != null) {
                attrs.put("FifoQueue", fifoFlag);
            }
            // A property that resolves to blank is absent: the engine resolves AWS::NoValue to blank,
            // which is how Fn::If [cond, value, AWS::NoValue] drops a property. Stored as an empty
            // attribute it would replace the queue's default rather than leave it in place.
            for (String attribute : SCALAR_ATTRIBUTES) {
                putUnlessBlank(attrs, attribute, ctx.resolveOptional(props, attribute));
            }
            for (String attribute : JSON_ATTRIBUTES) {
                if (props.has(attribute) && !props.path(attribute).isNull()) {
                    // Usually a JSON object in the template (deadLetterTargetArn is an Fn::GetAtt);
                    // resolveNode resolves intrinsics in place and SqsService expects the JSON string.
                    // CDK commonly emits RedrivePolicy as an already-serialized string via Fn::Join,
                    // which resolveNode collapses to a TextNode: unwrap it instead of calling
                    // toString(), which would JSON-re-encode (quote/escape) the string a second time.
                    putUnlessBlank(attrs, attribute, ctx.engine().resolveJsonAttribute(props.path(attribute)));
                }
            }
        }
        // provision is also the update path. A queue is made only under a name that is free, so the
        // second UpdateStack that changes VisibilityTimeout must go through SetQueueAttributes, the
        // registry schema's update handler, rather than a second create. The prior physical id is
        // the queue URL SetQueueAttributes addresses. A replacing update derives a different name
        // and still creates.
        String queueUrl;
        Queue made;
        boolean created = !ctx.isUpdate() || !queueName.equals(priorName);
        if (!created) {
            attrs.remove("FifoQueue");
            resetDroppedAttributes(attrs, fifo);
            // Each property is the attribute of its name. One the update does not change stays as the queue has it.
            attrs.keySet().removeIf(attribute -> ctx.leaves("AWS::SQS::Queue", props, attribute));
            // First, since a shorter retention period can already have dropped messages when the tags are refused.
            checkMovedTags(r, queueName, props, ctx);
            Map<String, String> before =
                    sqsService.attributesToRestore(ctx.priorPhysicalId(), attrs.keySet(), ctx.region());
            ObjectNode snapshot = MAPPER.createObjectNode();
            snapshot.put("queueUrl", ctx.priorPhysicalId());
            snapshot.put("region", ctx.region());
            ObjectNode attrsNode = snapshot.putObject("attributes");
            for (String attrKey : attrs.keySet()) {
                attrsNode.put(attrKey, before.getOrDefault(attrKey, ""));
            }
            r.getAttributes().put(CfnRollback.SQS_UPDATE_SNAPSHOT_ATTR, snapshot.toString());

            if (!attrs.isEmpty()) {
                setAttributes(ctx.priorPhysicalId(), attrs, ctx);
            }
            queueUrl = ctx.priorPhysicalId();
            made = null;
        } else {
            // CreateQueue hands back a queue of the same attributes, which this resource did not make.
            if (sqsService.hasQueue(queueName, ctx.region())) {
                throw new AwsException("AlreadyExists", "Queue creation failed because the queue already exists", 400);
            }
            made = ctx.takesFormerValues() ? sqsService.recreateQueue(queueName, attrs, ctx.region())
                    : sqsService.createQueue(queueName, attrs, ctx.region());
            queueUrl = made.getQueueUrl();
        }
        // QueueArn is computed on demand in SqsService#getQueueAttributes and is not stored on the
        // Queue object, so build it here from region + accountId + queueName. Without this,
        // Fn::GetAtt [Queue, Arn] references resolve to an empty string.
        String queueArn = AwsArnUtils.Arn.of("sqs", ctx.region(), ctx.accountId(), queueName).toString();
        r.setPhysicalId(queueUrl);
        if (made != null) {
            CfnRollback.guardedCreate(r, ctx, () -> sqsService.hasGone(made, ctx.region()),
                    () -> sqsService.deleteCreated(made, ctx.region()),
                    () -> {
                        Map<String, String> tags = ctx.resolveTags(props, "Tags");
                        if (!tags.isEmpty()) {
                            sqsService.tagQueue(queueUrl, tags, ctx.region());
                        }
                    });
        } else {
            MovedTags.move(r, props, ctx, queueUrl, this::tagCalls);
        }
        r.getAttributes().put("Arn", queueArn);
        r.getAttributes().put("QueueName", queueName);
        r.getAttributes().put("QueueUrl", queueUrl);
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /** Refuses what {@link MovedTags#move} would be refused at the end of the update. */
    private void checkMovedTags(StackResource r, String queueName, JsonNode props, ProvisionContext ctx) {
        if (ctx.leavesTags(r)) {
            return;
        }
        Map<String, String> wanted = ctx.resolveTags(props, "Tags");
        Map<String, String> kept = new HashMap<>(sqsService.listQueueTags(ctx.priorPhysicalId(), ctx.region()));
        kept.keySet().removeAll(MovedTags.dropped(MovedTags.owned(r, ctx), wanted));
        Map<String, String> changed = new HashMap<>(ctx.givenTags(r, wanted));
        // Not sent again, so one the queue got before tags had limits stays.
        changed.entrySet().removeAll(kept.entrySet());
        SqsQueueTags.checkAdded(queueName, kept, changed);
    }

    private void setAttributes(String queueUrl, Map<String, String> attributes, ProvisionContext ctx) {
        if (ctx.takesFormerValues()) {
            sqsService.setFormerQueueAttributes(queueUrl, attributes, ctx.region());
        } else {
            sqsService.setQueueAttributes(queueUrl, attributes, ctx.region());
        }
    }

    private static void putUnlessBlank(Map<String, String> attrs, String attribute, String value) {
        if (value != null && !value.isBlank()) {
            attrs.put(attribute, value);
        }
    }

    /**
     * Puts every mutable property the template does not declare back to its default, which is how
     * CloudFormation applies an update: the desired state is the whole template, so a property dropped
     * from it no longer holds its old value. An empty value removes the stored attribute, leaving the
     * queue as a fresh create would, with {@code SqsService} reporting the default for it; the
     * {@link #EXPLICIT_RESETS} are written out instead. The FIFO-only attributes are left alone on a
     * standard queue, which cannot hold them, and the {@link #RETAINED_ON_UPDATE} ones keep their
     * stored value, as AWS does.
     */
    private static void resetDroppedAttributes(Map<String, String> attrs, boolean fifo) {
        for (String attribute : SCALAR_ATTRIBUTES) {
            if (attrs.containsKey(attribute) || RETAINED_ON_UPDATE.contains(attribute)
                    || (!fifo && FIFO_ONLY_ATTRIBUTES.contains(attribute))) {
                continue;
            }
            attrs.put(attribute, EXPLICIT_RESETS.getOrDefault(attribute, ""));
        }
        for (String attribute : JSON_ATTRIBUTES) {
            attrs.putIfAbsent(attribute, "");
        }
    }

    private MovedTags.Calls tagCalls(String queueUrl, String region) {
        return new MovedTags.Calls(() -> sqsService.listQueueTags(queueUrl, region),
                keys -> sqsService.untagQueue(queueUrl, keys, region),
                tags -> sqsService.tagQueue(queueUrl, tags, region),
                tags -> sqsService.restoreQueueTags(queueUrl, tags, region));
    }

    private void provisionQueuePolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(POLICY_TAKEOVER_ATTR);
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode queueList = types.readProperty(QUEUE_POLICY, props, "Queues");
        types.finish();
        List<String> queues = new ArrayList<>();
        if (queueList != null) {
            for (JsonNode queue : queueList) {
                String queueUrl = JsonNodes.asText(queue);
                if (!queueUrl.isBlank() && !queues.contains(queueUrl)) {
                    queues.add(queueUrl);
                }
            }
        }
        if (queues.isEmpty()) {
            throw new AwsException("ValidationError", "AWS::SQS::QueuePolicy requires at least one queue URL.", 400);
        }
        if (props == null || !props.hasNonNull("PolicyDocument")) {
            throw new AwsException("ValidationError",
                    "AWS::SQS::QueuePolicy requires a PolicyDocument.", 400);
        }
        String policy = ctx.engine().resolveJsonAttributeStrict(props.path("PolicyDocument"));
        // SQS accepts only a JSON object as a queue policy; refuse anything else before any queue is written.
        try {
            JsonNode document = policy == null ? null : MAPPER.readTree(policy);
            if (document == null || !document.isObject()) {
                throw new AwsException("ValidationError", "PolicyDocument must be a JSON object.", 400);
            }
        } catch (JacksonException e) {
            throw new AwsException("ValidationError", "PolicyDocument must be a JSON object.", 400);
        }
        List<String> priorQueues = ctx.isUpdate() ? readQueueUrls(r) : List.of();
        List<Map<String, String>> peers = CfnWrittenPolicy.peersOf(ctx, r);
        boolean create = !ctx.isUpdate();
        if (ctx.isUpdate()) {
            // The queues still listed are asked for with the other properties of the update.
            existing(leaving(priorQueues, queues), ctx.region())
                    .forEach(queue -> ctx.requireCall(r, "sqs:SetQueueAttributes", clearing(queue)));
            Map<String, String> found = snapshotQueuePolicies(r, priorQueues, queues, ctx.region());
            if (!CfnStablePolicies.goesBack(ctx)) {
                found.forEach((queue, held) ->
                        CfnStablePolicies.keep(r, queueKey(queue), queue, held.isEmpty() ? null : held, peers));
            }
        }
        if (create) {
            // A policy has no backing entity, so give it an id before the first write. If a later
            // write fails, the engine's create rollback needs both an id and the ownership marker
            // to call delete(), which clears the queues recorded below.
            r.setPhysicalId("queue-policy-" + UUID.randomUUID().toString().substring(0, 8));
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }
        Set<String> attemptedQueues = new HashSet<>();
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoQueuePolicyWrites(r, attemptedQueues),
                () -> writeQueuePolicies(r, ctx, queues, priorQueues, peers, policy, attemptedQueues));
        if (create) {
            r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
        } else {
            // A policy's id only has to stay put across updates.
            r.setPhysicalId(ctx.priorPhysicalId());
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put(POLICY_QUEUES_ATTR, writeQueueUrls(queues));
        CfnWrittenPolicy.claim(r.getAttributes(), queues.stream().map(SqsCfnProvisioner::queueKey).toList(), policy);
    }

    /**
     * Adds each queue to {@code attemptedQueues} before writing it, so a failure knows how far it
     * got. On create it also records each completed write in {@code __FlociQueuePolicyQueues} so a
     * stack rollback clears every policy the resource already applied, and keeps what a queue had that
     * another resource of the stack has a policy for ({@link #undoTakeover}). The queues that left the
     * list get their policy cleared, unless another resource of the stack has one for them.
     */
    private void writeQueuePolicies(StackResource r, ProvisionContext ctx, List<String> queues,
                                    List<String> priorQueues, Collection<Map<String, String>> peers, String policy,
                                    Set<String> attemptedQueues) {
        boolean recordApplied = !ctx.isUpdate();
        String region = ctx.region();
        List<String> applied = new ArrayList<>();
        ObjectNode takenOver = MAPPER.createObjectNode();
        Map<String, String> writes =
                CfnStablePolicies.toWrite(r, queues, SqsCfnProvisioner::queueKey, policy, peers, ctx);
        writes.forEach((queueUrl, given) -> {
            attemptedQueues.add(queueUrl);
            String key = queueKey(queueUrl);
            ObjectNode found = null;
            if (recordApplied && CfnWrittenPolicy.isClaimed(peers, key)) {
                String held = currentQueuePolicy(queueUrl, region);
                found = CfnStablePolicies.found(r, key, held, peers).put("wrote", CfnWrittenPolicy.digest(given));
                CfnStablePolicies.keep(r, key, queueUrl, held, peers);
            }
            setAttributes(queueUrl, Map.of("Policy", given == null ? "" : given), ctx);
            CfnStablePolicies.wrote(r, key, given);
            if (recordApplied) {
                applied.add(queueUrl);
                r.getAttributes().put(POLICY_QUEUES_ATTR, writeQueueUrls(applied));
            }
            if (found != null) {
                takenOver.set(queueUrl, found);
                r.getAttributes().put(POLICY_TAKEOVER_ATTR, takenOver.toString());
            }
        });
        for (String priorQueue : leaving(priorQueues, queues)) {
            attemptedQueues.add(priorQueue);
            CfnStablePolicies.toLeave(r, queueKey(priorQueue), peers, ctx).ifPresentOrElse(
                    kept -> CfnDeletes.safeDelete("SQS queue policy", priorQueue,
                            () -> restoreQueuePolicy(priorQueue, kept.policy(), region),
                            MISSING_QUEUE_CODES.toArray(String[]::new)),
                    () -> clearQueuePolicyUnlessLastApplied(priorQueue, r, peers, region));
        }
    }

    /**
     * The queues of {@code before} that are not in {@code after}. SQS keys a queue on the path of its URL, so the same
     * queue under another host is still listed.
     */
    private static List<String> leaving(List<String> before, List<String> after) {
        Set<String> kept = after.stream().map(SqsService::extractQueuePath).collect(Collectors.toSet());
        return before.stream().filter(queue -> !kept.contains(SqsService.extractQueuePath(queue))).toList();
    }

    /** Those of {@code queues} that are still there: one that is gone has no policy to take off. */
    private List<String> existing(List<String> queues, String region) {
        return queues.stream().filter(queue -> {
            try {
                sqsService.getQueueAttributes(queue, List.of("Policy"), region);
                return true;
            } catch (AwsException e) {
                if (!MISSING_QUEUE_CODES.contains(e.getErrorCode())) {
                    throw e;
                }
                return false;
            }
        }).toList();
    }

    /** The request that takes a queue's policy off: SQS has none of its own for that. */
    private static ObjectNode clearing(String queueUrl) {
        ObjectNode request = MAPPER.createObjectNode().put("QueueUrl", queueUrl);
        request.putObject("Attributes").put("Policy", "");
        return request;
    }

    /**
     * The in-place undo for {@link CfnRollback#guarded}: puts back the policies of the queues an
     * update reached before it failed partway, and throws the first restore that failed. The queues
     * still owed a restore stay in the snapshot, which {@link #mergeFailedUpdateResourceTracking}
     * carries for a ContinueUpdateRollback. A create has no snapshot and nothing to undo.
     */
    private void undoQueuePolicyWrites(StackResource r, Set<String> attemptedQueues) {
        String rawSnapshot = r.getAttributes().get(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return;
        }
        RuntimeException restoreFailure = restoreQueuePolicies(r, MAPPER.readTree(rawSnapshot), attemptedQueues);
        if (restoreFailure != null) {
            throw restoreFailure;
        }
    }

    /**
     * Records, before an update writes anything, the policy each queue it may touch holds and the
     * saved queue list. A queue that no longer exists has nothing to restore and is left out.
     *
     * @return the policies by queue, empty for a queue without one
     */
    private Map<String, String> snapshotQueuePolicies(StackResource r, List<String> priorQueues, List<String> queues,
                                                      String region) {
        Map<String, String> found = new LinkedHashMap<>();
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("queues", r.getAttributes().get(POLICY_QUEUES_ATTR));
        snapshot.put("claims", r.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        snapshot.put("stable", r.getAttributes().get(CfnRollback.STABLE_POLICIES_ATTR));
        ObjectNode policies = snapshot.putObject("policies");
        Set<String> touched = new LinkedHashSet<>(priorQueues);
        touched.addAll(queues);
        for (String queueUrl : touched) {
            try {
                String policy = sqsService.getQueueAttributes(queueUrl, List.of("Policy"), region).get("Policy");
                policies.put(queueUrl, policy != null ? policy : "");
                found.put(queueUrl, policy != null ? policy : "");
            } catch (AwsException e) {
                if (!MISSING_QUEUE_CODES.contains(e.getErrorCode())) {
                    throw e;
                }
                LOG.debugv("Queue {0} is gone, no policy to snapshot for {1}", queueUrl, r.getLogicalId());
            }
        }
        r.getAttributes().put(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        return found;
    }

    /**
     * Restores the snapshot's policies, every one of them even when one fails, and the saved queue
     * list. {@code onlyQueues} limits it to the queues an interrupted update reached; null restores
     * all. The snapshot is spent when every restore succeeded. Otherwise it is narrowed to the queues
     * still owed a restore, for a retry, and the first failure is returned.
     */
    private RuntimeException restoreQueuePolicies(StackResource resource, JsonNode snapshot, Set<String> onlyQueues) {
        String region = JsonNodes.asText(snapshot.get("region"));
        ObjectNode pending = MAPPER.createObjectNode();
        RuntimeException firstFailure = null;
        for (Map.Entry<String, JsonNode> entry : snapshot.path("policies").properties()) {
            String queueUrl = entry.getKey();
            if (onlyQueues != null && !onlyQueues.contains(queueUrl)) {
                continue;
            }
            String policy = JsonNodes.asText(entry.getValue());
            try {
                if (policy == null || policy.isBlank()) {
                    clearQueuePolicy(queueUrl, region);
                } else {
                    restoreQueuePolicy(queueUrl, policy, region);
                }
            } catch (RuntimeException restoreFailure) {
                LOG.errorv("Could not restore the policy of queue {0} for {1}: {2}",
                        queueUrl, resource.getLogicalId(), restoreFailure.getMessage());
                pending.set(queueUrl, entry.getValue());
                if (firstFailure == null) {
                    firstFailure = restoreFailure;
                }
            }
        }
        if (snapshot.hasNonNull("queues")) {
            resource.getAttributes().put(POLICY_QUEUES_ATTR, JsonNodes.asText(snapshot.get("queues")));
        } else {
            resource.getAttributes().remove(POLICY_QUEUES_ATTR);
        }
        if (snapshot.hasNonNull("claims")) {
            resource.getAttributes().put(CfnWrittenPolicy.CLAIMS_ATTR, JsonNodes.asText(snapshot.get("claims")));
        } else {
            resource.getAttributes().remove(CfnWrittenPolicy.CLAIMS_ATTR);
        }
        CfnStablePolicies.restore(resource, snapshot);
        if (firstFailure == null) {
            resource.getAttributes().remove(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR);
            return null;
        }
        ObjectNode owed = MAPPER.createObjectNode();
        owed.put("region", region);
        owed.set("queues", snapshot.path("queues"));
        owed.set("claims", snapshot.path("claims"));
        owed.set("stable", snapshot.path("stable"));
        owed.set("policies", pending);
        resource.getAttributes().put(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR, owed.toString());
        return firstFailure;
    }

    private void clearQueuePolicy(String queueUrl, String region) {
        CfnDeletes.safeDelete("SQS queue policy", queueUrl,
                () -> sqsService.setQueueAttributes(queueUrl, Map.of("Policy", ""), region),
                MISSING_QUEUE_CODES.toArray(String[]::new));
    }

    /**
     * Clears a queue's policy, unless another resource of the stack ({@code peers}, the attributes of the others) has
     * one for the queue. False where the queue holds the one of {@code resource}, which was applied last then.
     */
    private boolean clearQueuePolicyUnlessLastApplied(String queueUrl, StackResource resource,
                                                      Collection<Map<String, String>> peers, String region) {
        return CfnWrittenPolicy.clearUnlessLastApplied("SQS queue policy", queueUrl, queueKey(queueUrl),
                resource.getAttributes(), peers,
                () -> sqsService.getQueueAttributes(queueUrl, List.of("Policy"), region).get("Policy"),
                () -> sqsService.setQueueAttributes(queueUrl, Map.of("Policy", ""), region),
                MISSING_QUEUE_CODES.toArray(String[]::new));
    }

    /** The key a queue policy resource claims a queue by: SQS keys a queue on the path of its URL. */
    static String queueKey(String queueUrl) {
        return "queue:" + SqsService.extractQueuePath(queueUrl);
    }

    private static String writeQueueUrls(List<String> queues) {
        try {
            return MAPPER.writeValueAsString(queues);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize queue policy URLs", e);
        }
    }

    private static List<String> readQueueUrls(StackResource r) {
        if (r.getAttributes() == null) {
            return List.of();
        }
        String raw = r.getAttributes().get(POLICY_QUEUES_ATTR);
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> urls = new ArrayList<>();
            for (JsonNode entry : node) {
                if (entry.isString() && !JsonNodes.asText(entry).isBlank()) {
                    urls.add(JsonNodes.asText(entry));
                }
            }
            return urls;
        } catch (JacksonException e) {
            LOG.errorv("Could not parse queue policy URLs for {0}: {1}", r.getLogicalId(), e.getMessage());
            return List.of();
        }
    }
}
