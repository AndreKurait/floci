package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.cloudformation.provisioners.ReplacementCleanup.Deleter;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess.KeyUse;
import io.floci.aws.services.eventbridge.EventBridgeResourceType;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.EventBusKeyAuthorizer;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.ConnectionState;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.HttpParameters;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.SqsParameters;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * CloudFormation provisioning for EventBridge: {@code AWS::Events::Rule},
 * {@code AWS::Events::EventBus} and {@code AWS::Events::EventBusPolicy}. Extracted from
 * the former CloudFormation monolith.
 *
 * <p>Two of these types are served by the {@link #delete(StackResource, String)} override rather
 * than the id-only form: an event bus remembers the creation time that proves the stack still owns
 * it, and a rule saved before its physical id carried its custom bus finds that bus in the
 * {@code EventBusName} attribute it stored.
 */
@ApplicationScoped
public class EventsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(EventsCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String PUT_TARGETS = "events:PutTargets";
    private static final String REMOVE_TARGETS = "events:RemoveTargets";
    private static final String DEFAULT_EVENT_BUS = "default";
    private static final String EVENT_BUS_RESOURCE_PREFIX = EventBridgeResourceType.EVENT_BUS.prefix();
    /** Joins a custom bus to the rule name in a rule's physical id; neither name can contain it. */
    private static final char RULE_ID_SEPARATOR = '|';
    /** A digest of the rule and targets last put for a caller allowed to use the bus's key. */
    static final String ALLOWED_RULE_ATTR = "__FlociAllowedRule";
    private static final List<String> RULE_IDENTITY_ATTRIBUTES = List.of(
            "EventBusName", "Arn", "RuleName", ALLOWED_RULE_ATTR);

    /** The shape AWS::Events::Rule's resource schema declares for its targets. */
    private static final String TARGETS = CfnPropertyTypes.propertyShape("AWS::Events::Rule", "Targets");

    private static final String CONNECTION = "AWS::Events::Connection";
    private static final String EVENT_BUS_CREATED_TIME_ATTR = "FlociEventBusCreatedTime";
    private static final String EVENT_BUS_MANAGED_TAG_KEYS_ATTR = "FlociEventBusManagedTagKeys";
    private static final String EVENT_BUS_MANAGED_POLICY_ATTR = "FlociEventBusManagedPolicy";
    private static final Set<String> EVENT_BUS_SUPPORTED_PROPERTIES = Set.of(
            "Name", "EventSourceName", "Description", "Tags", "Policy",
            "KmsKeyIdentifier", "DeadLetterConfig", "LogConfig");
    /** The members of an event bus's {@code DeadLetterConfig} and {@code LogConfig}, each with its allowed values. */
    private static final Map<String, Set<String>> EVENT_BUS_DEAD_LETTER_MEMBERS = Map.of("Arn", Set.of());
    private static final Map<String, Set<String>> EVENT_BUS_LOG_MEMBERS = Map.of(
            "IncludeDetail", Set.of("FULL", "NONE"),
            "Level", Set.of("INFO", "ERROR", "TRACE", "OFF"));
    private static final Pattern EVENT_BUS_TAG_PATTERN =
            Pattern.compile("[\\p{L}\\p{N}\\p{Z}_.:/=+\\-@]*");
    private static final Pattern STATEMENT_ID_PATTERN = Pattern.compile("[a-zA-Z0-9\\-_]+");
    private static final int STATEMENT_ID_MAX_LENGTH = 64;
    /** Between the bus and the statement id in an event bus policy's physical id; neither can hold it. */
    private static final char STATEMENT_ID_SEPARATOR = '|';
    /** Connection properties an update cannot clear: EventBridge keeps an omitted field. */
    private static final Set<String> CONNECTION_REFUSED_DROPS = Set.of("AuthorizationType", "AuthParameters");
    /**
     * Connection properties a template that drops them clears. A dropped {@code Description} is not
     * among them: CloudFormation leaves it as it is, and only an explicit empty string clears it.
     */
    private static final Set<String> CONNECTION_CLEARED_DROPS = Set.of(
            "InvocationConnectivityParameters", "KmsKeyIdentifier");

    private final EventBridgeService eventBridgeService;
    private final EventBusKeyAuthorizer busKeys;
    private final EventBridgeKeyAccess givenKeys;
    private final CfnOperationCaller operationCaller;
    private final CfnResourceAccess access;

    @Inject
    public EventsCfnProvisioner(EventBridgeService eventBridgeService, EventBusKeyAuthorizer busKeys,
                                EventBridgeKeyAccess givenKeys, CfnOperationCaller operationCaller,
                                CfnResourceAccess access) {
        this.eventBridgeService = eventBridgeService;
        this.busKeys = Objects.requireNonNull(busKeys, "busKeys");
        this.givenKeys = Objects.requireNonNull(givenKeys, "givenKeys");
        this.operationCaller = Objects.requireNonNull(operationCaller, "operationCaller");
        this.access = Objects.requireNonNull(access, "access");
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::Events::Rule", "AWS::Events::EventBus", "AWS::Events::EventBusPolicy",
                "AWS::Events::ApiDestination", "AWS::Events::Connection");
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return switch (resourceType) {
            case "AWS::Events::EventBus" -> properties.identifying(id ->
                    eventBridgeService.describeEventBus(id.getFirst(), region) != null);
            case "AWS::Events::ApiDestination" -> properties.identifying(id ->
                    eventBridgeService.describeApiDestination(id.getFirst(), region) != null);
            case CONNECTION -> properties.identifying(id ->
                    eventBridgeService.describeConnection(id.getFirst(), region) != null);
            default -> Optional.empty();
        };
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::Events::Rule" -> provisionRule(r, props, ctx);
            case "AWS::Events::EventBus" -> provisionEventBus(r, props, ctx);
            case "AWS::Events::EventBusPolicy" -> provisionEventBusPolicy(r, props, ctx);
            case "AWS::Events::ApiDestination" -> provisionApiDestination(r, props, ctx);
            case "AWS::Events::Connection" -> provisionConnection(r, props, ctx);
            default -> throw new IllegalStateException(
                    "EventsCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /**
     * An event bus needs its stored creation time, which the physical id cannot carry; deleting
     * it by id alone would skip the ownership check. A rule's physical id names its custom bus, but
     * a rule saved before it did has only the rule name there and its bus in the stored
     * {@code EventBusName}, which deleting by id alone would silently trade for the default bus.
     */
    @Override
    public void delete(StackResource resource, String region) {
        switch (resource.getResourceType()) {
            case "AWS::Events::Rule" -> deleteRule(resource.getPhysicalId(),
                    resource.getAttributes() != null ? resource.getAttributes().get("EventBusName") : null,
                    region);
            case "AWS::Events::EventBus" -> deleteEventBusSafe(resource, region);
            default -> delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case "AWS::Events::Rule" -> deleteRule(physicalId, null, region);
            case "AWS::Events::EventBus" -> deleteEventBusSafe(physicalId, region);
            case "AWS::Events::EventBusPolicy" -> removeEventBusPolicySafe(physicalId, region);
            case "AWS::Events::ApiDestination" -> deleteApiDestinationSafe(physicalId, region);
            case "AWS::Events::Connection" -> deleteConnectionSafe(physicalId, region);
            default -> {
                // no other type reaches this provisioner
            }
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
        resource.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, Deleter.ofResource((displaced, region) -> {
            // An older debt can become the live rule or statement under a different accepted bus alias.
            if (!isLiveBackend(displaced.getResourceType(), displaced.getPhysicalId(), resource.getPhysicalId())) {
                delete(displaced, region);
            }
        }));
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return ReplacementCleanup.complete(resource, Deleter.ofResource(this::delete));
    }

    @Override
    public void forgetUndo(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    private void provisionRule(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight. The one an earlier update left behind goes
        // before this run touches a target, so a rollback never puts back a target the rule stopped
        // carrying two updates ago.
        r.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        ObjectNode priorIdentity = null;
        if (ctx.isUpdate()) {
            priorIdentity = MAPPER.createObjectNode().put("physicalId", ctx.priorPhysicalId());
            for (String attribute : RULE_IDENTITY_ATTRIBUTES) {
                priorIdentity.put(attribute, r.getAttributes().get(attribute));
            }
        }
        // Name is createOnly, so an unnamed rule keeps its name across an UpdateStack: without that it
        // was given a fresh random name on every update, creating a second rule and leaving the first
        // behind with its targets. The prior name comes out of the prior physical id, which for a rule
        // on a custom bus also carries the bus.
        String explicitName = ctx.resolveOptional(props, "Name");
        String ruleName = explicitName != null && !explicitName.isBlank()
                ? explicitName
                : ruleNameOf(ctx.stablePhysicalName(null, r.getLogicalId(), 64, false));

        String busName = ctx.resolveOptional(props, "EventBusName");
        String description = ctx.resolveOptional(props, "Description");
        String roleArn = ctx.resolveOptional(props, "RoleArn");
        String scheduleExpression = ctx.resolveOptional(props, "ScheduleExpression");

        String eventPattern = props == null ? null
                : ctx.engine().resolveJsonAttribute(props.path("EventPattern"));

        String stateStr = ctx.resolveOptional(props, "State");
        RuleState state = "DISABLED".equals(stateStr) ? RuleState.DISABLED : RuleState.ENABLED;

        // Read before the rule exists, as CloudFormation refuses a target of the wrong type before it
        // touches the rule.
        List<Target> targets = declaredTargets(props, ctx);
        ObjectNode desired = MAPPER.createObjectNode()
                .put("name", ruleName).put("bus", busName).put("description", description).put("role", roleArn)
                .put("schedule", scheduleExpression).put("pattern", eventPattern).put("state", state.name());
        desired.set("targets", MAPPER.valueToTree(targets));
        String allowedRule = requireBusKey(r, props, ctx, busName, desired);

        String physicalId = rulePhysicalId(ruleName, busName, ctx.accountId());
        String priorPhysicalId = ctx.priorPhysicalId();
        if (ctx.isUpdate()) {
            String priorBus = busNameOf(priorPhysicalId);
            priorPhysicalId = rulePhysicalId(ruleNameOf(priorPhysicalId),
                    priorBus != null ? priorBus : attributesBefore.get("EventBusName"), ctx.accountId());
        }
        boolean replaced = ctx.isUpdate() && !sameRuleBackend(physicalId, priorPhysicalId);
        boolean exists = eventBridgeService.ruleExists(ruleName, busName, ctx.region());
        boolean kept = exists && ctx.isUpdate() && !replaced;
        // Read before putRule, which changes the stored rule in place.
        Rule before = exists ? eventBridgeService.describeRule(ruleName, busName, ctx.region()) : null;
        JsonNode settingsBefore = MAPPER.valueToTree(before);
        if (!kept) {
            // PutRule writes over a rule of the same name, which this resource did not make or still has to delete.
            if (exists && !ReplacementCleanup.owes(r, owed -> sameRuleBackend(owed, physicalId))) {
                throw CfnExceptions.alreadyExists(r.getResourceType(), physicalId);
            }
            ctx.requireCreate(r, props);
            if (exists) {
                requireClearing(r, before, busName, targets, ctx.resolveTags(props, "Tags").keySet(), ctx);
            }
        }
        // CloudFormation makes no call for what the update leaves: the rule's role is not checked again, and what
        // was changed outside the stack stays.
        boolean leavesTargets = kept && ctx.leaves(r.getResourceType(), props, "Targets");
        if (kept && !leavesTargets) {
            requireTargets(r, before, busName, targets, ctx);
        }
        Rule rule = kept && ctx.leavesAllBut(r.getResourceType(), props, "Targets", "Tags")
                ? eventBridgeService.describeRule(ruleName, busName, ctx.region())
                : eventBridgeService.putRule(ruleName, busName, eventPattern, scheduleExpression,
                        state, description, roleArn, exists ? Map.of() : ctx.resolveTags(props, "Tags"),
                        ctx.region());
        r.setPhysicalId(physicalId);
        r.getAttributes().put("Arn", rule.getArn());
        r.getAttributes().put("RuleName", ruleName);
        if (allowedRule != null) {
            r.getAttributes().put(ALLOWED_RULE_ATTR, allowedRule);
        }
        // The bus as the template gave it, name or ARN. The physical id carries it too; this copy is
        // what a delete reads for a rule saved before the physical id did.
        if (busName != null && !busName.isBlank()) {
            r.getAttributes().put("EventBusName", busName);
        } else {
            r.getAttributes().remove("EventBusName");
        }

        if (ctx.isUpdate()) {
            // A rule taken back stays owed its delete when this update is rolled back.
            ReplacementCleanup.record(r, ctx.withPriorPhysicalId(priorPhysicalId), attributesBefore, replaced,
                    !exists);
        } else {
            // The new rule goes again when one of its targets is refused.
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }
        try {
            if (ctx.isUpdate()) {
                snapshotBeforeUpdate(r, ruleName, busName, kept, ctx, priorIdentity, settingsBefore,
                        before == null ? null : before.getCreatedAt());
            }
            if (!leavesTargets) {
                if (!targets.isEmpty()) {
                    eventBridgeService.putTargets(ruleName, busName, targets, ctx.region());
                }
                removeStaleTargets(ruleName, busName, targets, ctx.region());
            }
            // PutRule leaves the tags of a rule that is there. One taken back has those of the template that made it.
            if (kept) {
                MovedTags.move(r, props, ctx, rule.getArn(), this::tagCalls);
            } else if (exists) {
                MovedTags.moveAll(r, props, ctx, rule.getArn(), this::tagCalls);
            }
            r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
        } catch (RuntimeException updateFailure) {
            if (ctx.mayUndo(r)) {
                restoreTargetsAfterFailedUpdate(r, updateFailure);
            }
            throw updateFailure;
        }
    }

    /**
     * Whoever runs the stack needs the permission on an encrypted bus's key that the caller of PutRule and PutTargets
     * does. A rule put again as it was, where the update changed only its Metadata or a resource it depends on, needs
     * none, as CloudFormation makes no call for it. The digest tells when a value the template names, such as another
     * resource's ARN, has changed with the rule's own template unchanged.
     *
     * @return the digest of {@code desired} to remember, or null with IAM enforcement off
     */
    private String requireBusKey(StackResource r, JsonNode props, ProvisionContext ctx, String busName,
                                 ObjectNode desired) {
        Caller caller = operationCaller.caller(ctx.region());
        if (caller == null) {
            return null;
        }
        String digest = Digests.sha256Hex(desired.toString());
        if (ctx.writes(r.getResourceType(), props) || !digest.equals(r.getAttributes().get(ALLOWED_RULE_ATTR))) {
            busKeys.require(caller, "PutRule", busName, ctx.region());
            if (!desired.path("targets").isEmpty()) {
                busKeys.require(caller, "PutTargets", busName, ctx.region());
            }
        }
        return digest;
    }

    /**
     * The rule's {@code Targets}, each carrying what PutTargets would set. An Fn::If that chooses the
     * whole list works, and AWS::NoValue is left out wherever it stands for a member, a list item or
     * an Fn::If branch, as CloudFormation leaves them out of the PutTargets call, while a literal ""
     * stays. Every member is read against the type the resource schema declares for it.
     */
    private List<Target> declaredTargets(JsonNode props, ProvisionContext ctx) {
        List<Target> targets = new ArrayList<>();
        if (props == null || !props.has("Targets")) {
            return targets;
        }
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode targetNodes = types.read("Targets", props.get("Targets"), TARGETS);
        types.finish();
        if (targetNodes == null || !targetNodes.isArray()) {
            return targets;
        }
        for (JsonNode resolved : targetNodes) {
            String targetId = JsonNodes.asText(resolved.path("Id"), null);
            String targetArn = JsonNodes.asText(resolved.path("Arn"), null);
            String input = JsonNodes.asText(resolved.path("Input"), null);
            String inputPath = JsonNodes.asText(resolved.path("InputPath"), null);
            if (targetId == null || targetArn == null) {
                continue;
            }
            Target target = new Target(targetId, targetArn, input, inputPath);
            target.setInputTransformer(InputTransformer.fromJson(resolved.path("InputTransformer")));
            JsonNode kinesisParamsNode = resolved.path("KinesisParameters");
            if (kinesisParamsNode.isObject()) {
                target.setKinesisParameters(MAPPER.convertValue(kinesisParamsNode, Target.KinesisParameters.class));
            }
            JsonNode httpParamsNode = resolved.path("HttpParameters");
            if (httpParamsNode.isObject()) {
                target.setHttpParameters(MAPPER.convertValue(httpParamsNode, HttpParameters.class));
            }
            JsonNode sqsParamsNode = resolved.path("SqsParameters");
            if (!sqsParamsNode.isMissingNode() && sqsParamsNode.isObject()) {
                String messageGroupId = JsonNodes.asText(sqsParamsNode.path("MessageGroupId"), null);
                if (messageGroupId != null) {
                    SqsParameters sqsParameters = new SqsParameters();
                    sqsParameters.setMessageGroupId(messageGroupId);
                    target.setSqsParameters(sqsParameters);
                }
            }
            JsonNode batchParamsNode = resolved.path("BatchParameters");
            if (!batchParamsNode.isMissingNode() && batchParamsNode.isObject()) {
                JsonNode arrayProperties = batchParamsNode.path("ArrayProperties");
                BatchParameters batchParameters = new BatchParameters();
                batchParameters.setJobDefinition(JsonNodes.asText(batchParamsNode.path("JobDefinition"), null));
                batchParameters.setJobName(JsonNodes.asText(batchParamsNode.path("JobName"), null));
                if (arrayProperties.isObject()) {
                    batchParameters.setArrayProperties(jsonObjectToMap(arrayProperties));
                }
                if (batchParamsNode.has("RetryStrategy")) {
                    batchParameters.setRetryStrategy(batchParamsNode.get("RetryStrategy"));
                }
                target.setBatchParameters(batchParameters);
            }
            target.setRoleArn(JsonNodes.asText(resolved.path("RoleArn"), null));
            JsonNode appSyncParamsNode = resolved.path("AppSyncParameters");
            if (appSyncParamsNode.isObject()) {
                target.setAppSyncParameters(MAPPER.convertValue(appSyncParamsNode, Target.AppSyncParameters.class));
            }
            JsonNode ecsParamsNode = resolved.path("EcsParameters");
            if (ecsParamsNode.isObject()) {
                target.setEcsParameters(MAPPER.convertValue(
                        ecsParametersInApiShape(ecsParamsNode), EcsParameters.class));
            }
            JsonNode retryPolicyNode = resolved.path("RetryPolicy");
            if (retryPolicyNode.isObject()) {
                target.setRetryPolicy(MAPPER.convertValue(retryPolicyNode, Target.RetryPolicy.class));
            }
            JsonNode deadLetterConfigNode = resolved.path("DeadLetterConfig");
            if (deadLetterConfigNode.isObject()) {
                target.setDeadLetterConfig(MAPPER.convertValue(deadLetterConfigNode, Target.DeadLetterConfig.class));
            }
            targets.add(target);
        }
        return targets;
    }

    /**
     * Records the settings the rule had and the targets it carries before this update reconciles them,
     * so they can be put back when the stack update fails: by {@link #restoreTargetsAfterFailedUpdate} when this
     * rule's own reconciliation is what failed, and by {@link #rollbackUpdate} when a later
     * resource is. Only taken on an update, because a create has nothing to restore to.
     *
     * <p>The rule name, its bus and the region travel with the targets because the rollback hook is
     * handed the stack resource alone, and those three are how targets are addressed.
     */
    private void snapshotBeforeUpdate(StackResource r, String ruleName, String busName, boolean kept,
                                      ProvisionContext ctx, ObjectNode priorIdentity, JsonNode settingsBefore,
                                      Instant createdAt) {
        String region = ctx.region();
        ObjectNode snapshot = MAPPER.createObjectNode();
        if (kept) {
            CfnRollback.noteTagsAlone(snapshot, r, ctx);
        }
        snapshot.put("ruleName", ruleName);
        snapshot.put("busName", busName);
        snapshot.put("region", region);
        snapshot.set("identity", priorIdentity);
        snapshot.set("settings", settingsBefore);
        snapshot.put("createdAt", createdAt == null ? null : createdAt.toString());
        snapshot.set("targets", MAPPER.valueToTree(
                eventBridgeService.listTargetsByRule(ruleName, busName, region)));
        r.getAttributes().put(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * Puts the rule's targets back from the snapshot this update took, while the failure that
     * interrupted the reconciliation is on its way out of the provisioner. The snapshot is spent
     * here, so the rollback hook finds nothing left to act on for a rule already restored.
     *
     * <p>A restore that fails itself leaves the rule delivering to a set of targets nobody
     * recorded. Its reason goes on the resource under
     * {@link CfnRollback#UPDATE_ROLLBACK_FAILURE_ATTR}, which is what makes the stack report
     * UPDATE_ROLLBACK_FAILED naming this resource instead of a clean rollback, and it is attached
     * to the update failure as suppressed so neither is lost. The restore repeats the calls the
     * update just made, so it can come back carrying the very exception that interrupted the
     * update; suppressing a throwable under itself is rejected by the JDK, and that one is already
     * the failure being reported.
     */
    private void restoreTargetsAfterFailedUpdate(StackResource r, RuntimeException updateFailure) {
        String rawSnapshot = r.getAttributes().get(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        try {
            if (rawSnapshot != null) {
                restoreSnapshottedTargets(r, MAPPER.readTree(rawSnapshot));
            } else {
                ReplacementCleanup.rollback(r, this::delete);
            }
        } catch (RuntimeException  restoreFailure) {
            if (restoreFailure != updateFailure) {
                updateFailure.addSuppressed(restoreFailure);
            }
            String reason = restoreFailure.getMessage() != null
                    ? restoreFailure.getMessage()
                    : restoreFailure.getClass().getSimpleName();
            LOG.errorv("Could not restore the targets of rule {0} after a failed update: {1}",
                    r.getPhysicalId(), reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    private boolean ruleExists(String name, String bus, String region) {
        try {
            return eventBridgeService.describeRule(name, bus, region) != null;
        } catch (AwsException failure) {
            if (!"ResourceNotFoundException".equals(failure.getErrorCode())) {
                throw failure;
            }
            return false;
        }
    }

    /**
     * An event bus update that failed after its tag snapshot may already have changed tags, so the
     * engine keeps that attempt for {@link #rollbackUpdate} instead of putting the previous resource
     * back over it. A failure before the snapshot changed nothing and is left to the engine.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return ("AWS::Events::EventBus".equals(resource.getResourceType())
                && resource.getAttributes().containsKey(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR))
                || ("AWS::Events::Rule".equals(resource.getResourceType())
                && (resource.getAttributes().containsKey(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR)
                    || ReplacementCleanup.hasRollbackState(resource)));
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        if (!"AWS::Events::Rule".equals(attempted.getResourceType())) {
            return;
        }
        ReplacementCleanup.mergeDisplaced(previous, attempted);
        String snapshot = attempted.getAttributes().get(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        previous.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        if (snapshot != null && attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
            previous.getAttributes().put(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR, snapshot);
        }
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return switch (resource.getResourceType()) {
            case "AWS::Events::Rule" ->
                    ChangedMembers.now(resource, CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR, this::ruleNow);
            case "AWS::Events::EventBus" ->
                    ChangedMembers.now(resource, CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR, this::eventBusNow);
            default -> Map.of();
        };
    }

    private JsonNode ruleNow(ObjectNode before) {
        String ruleName = snapshotText(before, "ruleName");
        String busName = snapshotText(before, "busName");
        String region = snapshotText(before, "region");
        before.set("settings", MAPPER.valueToTree(eventBridgeService.describeRule(ruleName, busName, region)));
        return before.set("targets", MAPPER.valueToTree(
                eventBridgeService.listTargetsByRule(ruleName, busName, region)));
    }

    private JsonNode eventBusNow(ObjectNode before) {
        EventBus bus = eventBridgeService.describeEventBus(snapshotText(before, "name"), snapshotText(before, "region"));
        return before.put("kmsKeyIdentifier", bus.getKmsKeyIdentifier())
                .put("deadLetterConfig", bus.getDeadLetterConfig()).put("logConfig", bus.getLogConfig());
    }

    /**
     * Puts the rule's settings and targets back to what the snapshot holds and spends it. Exact rather than
     * additive: a target the failed update added is removed, and every snapshotted target is put
     * again, so one the update modified goes back to the configuration it was found with. A replacement
     * has nothing to go back to and is only deleted ({@link #putsBack}).
     *
     * <p>This is the hook for an update a <em>later</em> resource failed: this rule's own
     * reconciliation committed, so its snapshot is still unspent. When the rule's own
     * reconciliation is what failed, {@link #restoreTargetsAfterFailedUpdate} has already restored
     * it inside {@code provision} and spent the snapshot there, and a rule this run never touched
     * carries no snapshot at all, which is the false this returns so the stack keeps reporting that
     * rollback is not implemented rather than silently clearing its targets.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!"AWS::Events::Rule".equals(resource.getResourceType())
                && ReplacementCleanup.rollback(resource, Deleter.ofResource(this::delete))) {
            return true;
        }
        if ("AWS::Events::ApiDestination".equals(resource.getResourceType())) {
            return rollbackApiDestinationUpdate(resource);
        }
        if ("AWS::Events::EventBus".equals(resource.getResourceType())) {
            return rollbackEventBusUpdate(resource);
        }
        if ("AWS::Events::Connection".equals(resource.getResourceType())) {
            return rollbackConnectionUpdate(resource);
        }
        String rawSnapshot = resource.getAttributes().get(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            // A bus policy updated in place has no record and is replayed.
            return "AWS::Events::Rule".equals(resource.getResourceType())
                    && ReplacementCleanup.rollback(resource, this::delete);
        }
        try {
            restoreSnapshottedTargets(resource, MAPPER.readTree(rawSnapshot));
        } catch (JacksonException unreadableSnapshot) {
            throw new IllegalStateException("Could not read the rule target snapshot for "
                    + resource.getLogicalId(), unreadableSnapshot);
        }
        return true;
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> eventBridgeService.storedTags(arn),
                keys -> eventBridgeService.untagResource(arn, keys, region),
                tags -> eventBridgeService.tagResource(arn, tags, region));
    }

    private void restoreSnapshottedTargets(StackResource resource, JsonNode snapshot) {
        String ruleName = snapshotText(snapshot, "ruleName");
        String busName = snapshotText(snapshot, "busName");
        String region = JsonNodes.asText(snapshot.get("region"));
        if (putsBack(resource, snapshot, ruleName, busName, region)) {
            restoreRule(resource, snapshot, ruleName, busName, region);
        }
        ReplacementCleanup.rollback(resource, this::delete);
        JsonNode identity = snapshot.path("identity");
        if (identity.isObject()) {
            resource.setPhysicalId(snapshotText(identity, "physicalId"));
            for (String attribute : RULE_IDENTITY_ATTRIBUTES) {
                String value = snapshotText(identity, attribute);
                if (value == null) {
                    resource.getAttributes().remove(attribute);
                } else {
                    resource.getAttributes().put(attribute, value);
                }
            }
        }
        resource.getAttributes().remove(CfnRollback.RULE_TARGETS_SNAPSHOT_ATTR);
    }

    /**
     * Whether an undo gives the rule of the snapshot back what the snapshot holds: the rule the resource had before
     * the update, or one the update took back, as long as that one is still there. A replacement the update made had
     * nothing before. When its delete failed and the rollback is continued later, somebody may have deleted it by hand
     * and even made another rule of its name, whose targets are not the stack's to remove.
     */
    private boolean putsBack(StackResource resource, JsonNode snapshot, String ruleName, String busName,
                             String region) {
        JsonNode identity = snapshot.path("identity");
        String prior = identity.isObject() ? snapshotText(identity, "physicalId") : resource.getPhysicalId();
        if (prior != null && ruleNameOf(prior).equals(ruleName)) {
            String storedBus = identity.isObject() ? snapshotText(identity, "EventBusName")
                    : resource.getAttributes().get("EventBusName");
            String priorBus = busNameOf(prior) != null ? busNameOf(prior) : storedBus;
            if (EventBridgeService.resolvedBusName(priorBus).equals(EventBridgeService.resolvedBusName(busName))) {
                return true;
            }
        }
        String createdAt = snapshotText(snapshot, "createdAt");
        return createdAt != null && eventBridgeService.ruleExists(ruleName, busName, region)
                && createdAt.equals(Objects.toString(
                        eventBridgeService.describeRule(ruleName, busName, region).getCreatedAt(), null));
    }

    private void restoreRule(StackResource resource, JsonNode snapshot, String ruleName, String busName,
                             String region) {
        if (!CfnRollback.takeTagsAlone(snapshot)) {
            restoreSettings(snapshot, ruleName, busName, region);
        }
        MovedTags.restore(resource, this::tagCalls);
    }

    private void restoreSettings(JsonNode snapshot, String ruleName, String busName, String region) {
        List<Target> restored = MAPPER.convertValue(
                snapshot.path("targets"), new TypeReference<List<Target>>() { });
        Set<String> restoredIds = restored.stream().map(Target::getId).collect(Collectors.toSet());
        List<String> added = eventBridgeService.listTargetsByRule(ruleName, busName, region).stream()
                .map(Target::getId)
                .filter(id -> !restoredIds.contains(id))
                .toList();
        if (!added.isEmpty()) {
            eventBridgeService.removeTargets(ruleName, busName, added, region);
        }
        if (snapshot.hasNonNull("settings")) {
            eventBridgeService.restoreRule(ruleName, busName,
                    MAPPER.convertValue(snapshot.get("settings"), Rule.class), region);
        }
        if (!restored.isEmpty()) {
            eventBridgeService.restoreAcceptedTargets(ruleName, busName, restored, region);
        }
    }

    /** A snapshotted string, or null when the rule carried none. */
    private static String snapshotText(JsonNode snapshot, String property) {
        JsonNode value = snapshot.get(property);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    /**
     * Drives the rule's targets to the template's desired state. PutTargets only upserts by id,
     * so a target dropped from the template stayed on the rule forever, still delivering events.
     * A template that declares no Targets at all means no targets, so the sweep runs either way.
     */
    private void removeStaleTargets(String ruleName, String busName, List<Target> desired, String region) {
        List<String> stale = staleTargets(ruleName, busName, desired, region);
        if (!stale.isEmpty()) {
            eventBridgeService.removeTargets(ruleName, busName, stale, region);
        }
    }

    private List<String> staleTargets(String ruleName, String busName, List<Target> desired, String region) {
        Set<String> desiredIds = desired.stream().map(Target::getId).collect(Collectors.toSet());
        return eventBridgeService.listTargetsByRule(ruleName, busName, region).stream()
                .map(Target::getId)
                .filter(id -> !desiredIds.contains(id))
                .toList();
    }

    /** Requires the requests that give {@code rule} the targets it does not have so, and take its others. */
    private void requireTargets(StackResource r, Rule rule, String busName, List<Target> desired,
                                ProvisionContext ctx) {
        String name = rule.getName();
        List<Target> existing = eventBridgeService.listTargetsByRule(name, busName, ctx.region());
        Map<String, Target> held = existing.stream().collect(Collectors.toMap(Target::getId, target -> target));
        desired.forEach(target -> eventBridgeService.applyKeptValues(target, rule, existing));
        List<Target> given = desired.stream().filter(target -> !MAPPER.valueToTree(target)
                .equals(MAPPER.valueToTree(held.get(target.getId())))).toList();
        if (!given.isEmpty()) {
            ctx.requireUpdateCall(r, PUT_TARGETS, putting(name, busName, given));
            List<String> added = given.stream().map(Target::getId).filter(id -> !held.containsKey(id)).toList();
            if (!added.isEmpty()) {
                ctx.undoneBy(r, REMOVE_TARGETS, removing(name, busName, added));
            }
            List<Target> changed = given.stream().map(target -> held.get(target.getId())).filter(Objects::nonNull)
                    .toList();
            if (!changed.isEmpty()) {
                ctx.undoneBy(r, PUT_TARGETS, putting(name, busName, changed));
            }
        }
        List<String> stale = staleTargets(name, busName, desired, ctx.region());
        if (!stale.isEmpty()) {
            ctx.requireUpdateCall(r, REMOVE_TARGETS, removing(name, busName, stale));
            ctx.undoneBy(r, PUT_TARGETS, putting(name, busName, stale.stream().map(held::get).toList()));
        }
    }

    private static ObjectNode putting(String rule, String busName, List<Target> targets) {
        ObjectNode request = ofRule(rule, busName);
        ArrayNode named = request.putArray("Targets");
        targets.forEach(target -> named.addObject().put("Id", target.getId()).put("Arn", target.getArn()));
        return request;
    }

    private static ObjectNode removing(String rule, String busName, List<String> targets) {
        ObjectNode request = ofRule(rule, busName);
        request.set("Ids", MAPPER.valueToTree(targets));
        return request;
    }

    private static ObjectNode ofRule(String rule, String busName) {
        ObjectNode request = MAPPER.createObjectNode().put("Rule", rule);
        return busName == null || busName.isBlank() ? request : request.put("EventBusName", busName);
    }

    /**
     * Requires what taking the targets and tags of the template that made it off a rule needs that is taken back: the
     * requests of a create give a rule those it is to have and remove none.
     */
    private void requireClearing(StackResource r, Rule rule, String busName, List<Target> desired, Set<String> tagKeys,
                                 ProvisionContext ctx) {
        List<String> targets = staleTargets(rule.getName(), busName, desired, ctx.region());
        if (!targets.isEmpty()) {
            ctx.requireUpdateCall(r, REMOVE_TARGETS, removing(rule.getName(), busName, targets));
        }
        List<String> tags = eventBridgeService.storedTags(rule.getArn()).keySet().stream()
                .filter(key -> !key.startsWith("aws:") && !tagKeys.contains(key)).toList();
        if (!tags.isEmpty()) {
            ObjectNode request = MAPPER.createObjectNode().put("ResourceARN", rule.getArn());
            request.set("TagKeys", MAPPER.valueToTree(tags));
            ctx.requireUpdateCall(r, "events:UntagResource", request);
        }
    }

    /**
     * Provisions an {@code AWS::Events::EventBus} (a custom EventBridge event bus). Without this the
     * resource would fall through to the generic stub, which assigns a physical id but never registers
     * the bus with the EventBridge service, so any {@code AWS::Events::Rule} targeting the bus fails with
     * "Event bus ... does not exist.". Per the AWS spec, {@code Ref} returns the bus <em>name</em>
     * (not the ARN), so the physical id is the name; {@code Fn::GetAtt "Arn"} exposes the ARN.
     */
    private void provisionEventBus(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale
        r.getAttributes().remove(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(r);
        validateEventBusProperties(props);
        String busName = ctx.resolveOptional(props, "Name");
        String eventSourceName = ctx.resolveOptional(props, "EventSourceName");
        boolean sameBus = ctx.isUpdate() && ctx.reusesPriorEntity(busName);
        if (eventSourceName != null || !sameBus) {
            validateEventBusName(busName, eventSourceName);
        }
        NamedChange change = ctx.changes(r.getResourceType(), props, busName, r.getLogicalId(), 256, false,
                UnaryOperator.identity());
        if (change.replaces()) {
            ReplacementCleanup.replace(r, ctx,
                    replacement -> settleEventBus(replacement, busName, eventSourceName, false, props, ctx));
        } else {
            settleEventBus(r, busName, sameBus ? partnerSourceOf(busName) : eventSourceName, sameBus, props, ctx);
        }
    }

    /** A partner event bus has the name of its event source, which is a path; a custom bus has no source. */
    private static String partnerSourceOf(String busName) {
        return busName.indexOf('/') >= 0 ? busName : null;
    }

    /** Creates the bus, or gives the one the stack has ({@code sameBus}) what the template says. */
    private void settleEventBus(StackResource r, String busName, String eventSourceName, boolean sameBus,
                                JsonNode props, ProvisionContext ctx) {
        String description = ctx.resolveOptional(props, "Description");
        if (description != null && description.length() > 512) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Description must not exceed 512 characters.", 400);
        }
        Map<String, String> tags = parseEventBusTags(props != null ? props.get("Tags") : null, ctx);
        JsonNode policy = resolveEventBusPolicy(props, ctx);
        if (eventSourceName != null && !policy.isNull()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Policy is not supported on a partner event bus.", 400);
        }
        String kmsKeyIdentifier = ctx.resolveOptional(props, "KmsKeyIdentifier");
        String deadLetterConfig = eventBusConfiguration(props, "DeadLetterConfig", EVENT_BUS_DEAD_LETTER_MEMBERS, ctx);
        String logConfig = eventBusConfiguration(props, "LogConfig", EVENT_BUS_LOG_MEMBERS, ctx);

        if (ctx.isUpdate() && (!sameBus || !eventBusExists(busName, ctx.region()))) {
            ctx.requireCreate(r, props);
        }
        EventBus bus;
        boolean createdBus = false;
        try {
            bus = eventBridgeService.createEventBus(busName, eventSourceName, description, kmsKeyIdentifier,
                    keyUse("CreateEventBus", ctx, givenKeys::ofEventBus), deadLetterConfig, logConfig, tags,
                    ctx.region());
            createdBus = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        } catch (AwsException e) {
            if (!sameBus || !"ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                throw e;
            }
            bus = eventBridgeService.describeEventBus(busName, ctx.region());
            // A missing created-time means ownership was never tracked, not that it changed: stacks
            // provisioned before this attribute existed are restored without it. Refusing there would
            // wedge every later UpdateStack, including no-op ones. Only a recorded time that actually
            // disagrees means the bus was recreated out of band and belongs to its new owner.
            String existingCreatedTime = r.getAttributes().get(EVENT_BUS_CREATED_TIME_ATTR);
            String actualCreatedTime = eventBusCreatedTime(bus);
            if (existingCreatedTime != null && !existingCreatedTime.equals(actualCreatedTime)) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                throw e;
            }
            // What the update leaves is not written again: it may have been changed outside the stack since.
            updateEventBusInPlace(r, bus, tags, ctx,
                    ctx.leaves(r.getResourceType(), props, "Description") ? null : description,
                    ctx.leaves(r.getResourceType(), props, "KmsKeyIdentifier") ? null : kmsKeyIdentifier,
                    ctx.leaves(r.getResourceType(), props, "DeadLetterConfig") ? null : deadLetterConfig,
                    ctx.leaves(r.getResourceType(), props, "LogConfig") ? null : logConfig,
                    ctx.leaves(r.getResourceType(), props, "Policy") ? null : policy);
        }

        // Record identity before applying the policy: rollbackCreatedResources skips any resource
        // whose physicalId is still null, so a putPermission failure after the bus exists would
        // otherwise orphan it with no way for rollback to find it.
        r.setPhysicalId(busName);              // Ref → EventBus name (AWS-faithful)
        r.getAttributes().put("Arn", bus.getArn());
        r.getAttributes().put("Name", busName);
        r.getAttributes().put(EVENT_BUS_CREATED_TIME_ATTR, eventBusCreatedTime(bus));
        recordEventBusManagedTagKeys(r, tags.keySet());
        // A statement that a skipped rollback left stays on record where the update leaves the policy, so that the one
        // that drops the policy takes it off the bus.
        if (createdBus || r.getAttributes().get(EVENT_BUS_MANAGED_POLICY_ATTR) == null
                || !ctx.leaves(r.getResourceType(), props, "Policy")) {
            recordEventBusManagedPolicy(r, policy);
        }

        if (createdBus && !policy.isNull()) {
            CfnRollback.guarded(r, ctx, true, () -> eventBridgeService.deleteEventBus(busName, ctx.region()), () -> { },
                    () -> eventBridgeService.putPermission(busName, null, null, null, null, policy.toString(),
                            ctx.region()));
        }
    }

    private boolean eventBusExists(String busName, String region) {
        try {
            return eventBridgeService.describeEventBus(busName, region) != null;
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    private void validateEventBusProperties(JsonNode props) {
        if (props == null || props.isNull()) {
            return;
        }
        if (!props.isObject()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Properties must be an object.", 400);
        }
        List<String> unsupported = new ArrayList<>();
        props.propertyNames().iterator().forEachRemaining(name -> {
            if (!EVENT_BUS_SUPPORTED_PROPERTIES.contains(name)) {
                unsupported.add(name);
            }
        });
        if (!unsupported.isEmpty()) {
            Collections.sort(unsupported);
            throw new AwsException("ValidationError",
                    "Unsupported AWS::Events::EventBus properties: "
                            + String.join(", ", unsupported), 400);
        }
    }

    private void validateEventBusName(String busName, String eventSourceName) {
        if (busName == null || busName.isBlank()) {
            throw new AwsException("ValidationError",
                    "Name is required for AWS::Events::EventBus.", 400);
        }
        if (eventSourceName != null) {
            if (eventSourceName.length() > 256
                    || !EventBridgeService.PARTNER_EVENT_SOURCE_NAME.matcher(eventSourceName).matches()) {
                throw new AwsException("ValidationError",
                        "Invalid AWS::Events::EventBus EventSourceName: " + eventSourceName, 400);
            }
            if (!eventSourceName.equals(busName)) {
                throw new AwsException("ValidationError",
                        "AWS::Events::EventBus Name must match EventSourceName: " + eventSourceName, 400);
            }
            return;
        }
        if (busName.length() > 256
                || !busName.matches("[.\\-_A-Za-z0-9]+")
                || "default".equals(busName)) {
            throw new AwsException("ValidationError",
                    "Invalid custom event bus Name: " + busName, 400);
        }
    }

    private Map<String, String> parseEventBusTags(JsonNode tagsNode, ProvisionContext ctx) {
        if (tagsNode == null || tagsNode.isNull()) {
            return Map.of();
        }
        JsonNode resolvedTags = ctx.engine().resolveNode(tagsNode);
        if (!resolvedTags.isArray()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Tags must be an array.", 400);
        }
        if (SystemTags.counted(resolvedTags) > 50) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus supports at most 50 tags.", 400);
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode entry : resolvedTags) {
            if (!entry.isObject()) {
                throw new AwsException("ValidationError",
                        "Each AWS::Events::EventBus tag must be an object.", 400);
            }
            String key = JsonNodes.asText(entry.path("Key"), null);
            String value = JsonNodes.asText(entry.path("Value"), null);
            if (key == null || key.isEmpty() || key.length() > 128) {
                throw new AwsException("ValidationError",
                        "Event bus tag Key must contain 1 to 128 characters.", 400);
            }
            if (key.regionMatches(true, 0, "aws:", 0, 4) && !SystemTags.given(key)) {
                throw new AwsException("ValidationError",
                        "Event bus tag Key must not use the reserved aws: prefix.", 400);
            }
            if (!EVENT_BUS_TAG_PATTERN.matcher(key).matches()) {
                throw new AwsException("ValidationError",
                        "Event bus tag Key contains unsupported characters.", 400);
            }
            if (value == null || value.length() > 256) {
                throw new AwsException("ValidationError",
                        "Event bus tag Value must contain at most 256 characters.", 400);
            }
            if (!EVENT_BUS_TAG_PATTERN.matcher(value).matches()) {
                throw new AwsException("ValidationError",
                        "Event bus tag Value contains unsupported characters.", 400);
            }
            if (tags.putIfAbsent(key, value) != null) {
                throw new AwsException("ValidationError",
                        "Duplicate event bus tag Key: " + key, 400);
            }
        }
        return tags;
    }

    /**
     * The policy the stack gave the bus. A bus from before Floci recorded it has none recorded: its own then counts as
     * the stack's when the template gives a policy, and stays when it gives none.
     */
    private JsonNode managedEventBusPolicy(StackResource resource, EventBus bus, JsonNode requested) {
        String managed = resource.getAttributes().get(EVENT_BUS_MANAGED_POLICY_ATTR);
        if (managed != null) {
            return parseEventBusPolicy(managed, "stored CloudFormation metadata");
        }
        return requested.isNull() ? requested : parseEventBusPolicy(bus.getPolicy(), "the existing event bus");
    }

    /** Gives the bus {@code policy}; without one takes the stack's off and leaves what an EventBusPolicy put there. */
    private void writeEventBusPolicy(EventBus bus, JsonNode managed, JsonNode policy, String region) {
        JsonNode written = policy.isNull() ? withoutStatementsOf(managed, bus) : policy;
        if (written.isNull()) {
            eventBridgeService.removePermission(bus.getName(), null, true, region);
        } else {
            eventBridgeService.putPermission(bus.getName(), null, null, null, null, written.toString(), region);
        }
    }

    /** The bus's policy as it is shown, without the statements of {@code managed}. */
    private JsonNode withoutStatementsOf(JsonNode managed, EventBus bus) {
        List<JsonNode> own = policyStatements(managed);
        List<JsonNode> stored = policyStatements(parseEventBusPolicy(bus.getPolicy(), "the existing event bus"));
        JsonNode shown = parseEventBusPolicy(eventBridgeService.policyOf(bus), "the existing event bus");
        List<JsonNode> others = new ArrayList<>(policyStatements(shown));
        for (int i = stored.size() - 1; i >= 0; i--) {
            JsonNode statement = stored.get(i);
            if (own.stream().anyMatch(written -> PolicyPrincipalIds.isStatement(written, statement))) {
                others.remove(i);
            }
        }
        if (others.isEmpty()) {
            return JsonNodeFactory.instance.nullNode();
        }
        ObjectNode rest = (ObjectNode) shown.deepCopy();
        rest.putArray("Statement").addAll(others);
        return rest;
    }

    private static List<JsonNode> policyStatements(JsonNode policy) {
        JsonNode statement = policy.path("Statement");
        return statement.isArray() ? statement.valueStream().toList()
                : statement.isObject() ? List.of(statement) : List.of();
    }

    private JsonNode resolveEventBusPolicy(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("Policy") || props.get("Policy").isNull()) {
            return JsonNodeFactory.instance.nullNode();
        }
        JsonNode policy = ctx.engine().resolveNode(props.get("Policy"));
        if (policy == null || policy.isNull() || policy.isMissingNode()) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (policy.isString()) {
            try {
                policy = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(policy.stringValue(null));
            } catch (JacksonException failure) {
                throw new AwsException("ValidationError",
                        "AWS::Events::EventBus Policy must contain valid JSON.", 400);
            }
        }
        if (policy == null || !policy.isObject()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus Policy must resolve to a JSON object.", 400);
        }
        return policy;
    }

    private JsonNode parseEventBusPolicy(String policy, String source) {
        if (policy == null) {
            return JsonNodeFactory.instance.nullNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(policy);
            // Older stacks stored string policies with an extra layer of JSON quoting.
            if (parsed != null && parsed.isString()) {
                parsed = MAPPER.readTree(parsed.stringValue(null));
            }
            return parsed != null ? parsed : JsonNodeFactory.instance.nullNode();
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Invalid EventBus policy in " + source + ": " + e.getMessage(), 500);
        }
    }

    private void recordEventBusManagedPolicy(StackResource resource, JsonNode policy) {
        try {
            resource.getAttributes().put(EVENT_BUS_MANAGED_POLICY_ATTR,
                    MAPPER.writeValueAsString(policy));
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Failed to store EventBus managed-policy metadata: " + e.getMessage(), 500);
        }
    }

    /**
     * Drives the bus the stack already owns to the template's: the tags, as AWS's update handler
     * does (a key the stack set and the template dropped is untagged, and a tag added outside the
     * stack stays; a bus provisioned before its keys were tracked has none to drop), and the
     * description, KMS key, dead-letter configuration and log configuration the template gives. One the
     * template leaves out stays as it is, but a policy it no longer gives is taken off. What this touches
     * is recorded first, so {@link #rollbackUpdate} can put it back.
     *
     * @param policy null when the update leaves the bus's policy, a JSON null when the template gives none
     */
    private void updateEventBusInPlace(StackResource r, EventBus bus, Map<String, String> tags, ProvisionContext ctx,
                                       String description, String kmsKeyIdentifier, String deadLetterConfig,
                                       String logConfig, JsonNode policy) {
        boolean leavesTags = ctx.leavesTags(r);
        String region = ctx.region();
        JsonNode managedPolicy = policy == null ? null : managedEventBusPolicy(r, bus, policy);
        boolean writesPolicy = policy != null && !policy.equals(managedPolicy);
        Set<String> managedKeys = eventBusManagedTagKeys(r);
        Set<String> touchedKeys = new HashSet<>(managedKeys);
        touchedKeys.addAll(tags.keySet());
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("arn", bus.getArn());
        snapshot.put("name", bus.getName());
        snapshot.put("managedTagKeys", r.getAttributes().get(EVENT_BUS_MANAGED_TAG_KEYS_ATTR));
        snapshot.put("kmsKeyIdentifier", bus.getKmsKeyIdentifier());
        snapshot.put("deadLetterConfig", bus.getDeadLetterConfig());
        snapshot.put("logConfig", bus.getLogConfig());
        if (description != null) {
            snapshot.put("description", bus.getDescription());
        }
        if (writesPolicy) {
            snapshot.put("policy", eventBridgeService.policyOf(bus));
            snapshot.put("managedPolicy", r.getAttributes().get(EVENT_BUS_MANAGED_POLICY_ATTR));
        }
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        CfnRollback.putTagSnapshot(snapshot, leavesTags ? Set.of() : touchedKeys, bus.getTags());
        r.getAttributes().put(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        if (!leavesTags) {
            reconcileEventBusTags(bus.getArn(), MovedTags.dropped(managedKeys, tags), ctx.givenTags(r, tags),
                    region);
        }
        if (writesPolicy) {
            writeEventBusPolicy(bus, managedPolicy, policy, region);
        }
        if (description != null || kmsKeyIdentifier != null || deadLetterConfig != null || logConfig != null) {
            eventBridgeService.updateEventBus(bus.getName(), description, kmsKeyIdentifier,
                    keyUse("UpdateEventBus", ctx, givenKeys::ofEventBus), deadLetterConfig, logConfig, region);
        }
    }

    /** Whoever the stack acts as is asked for the key {@code operation} gives, but where a rollback puts one back. */
    private KeyUse keyUse(String operation, ProvisionContext ctx, BiFunction<Caller, String, KeyUse> of) {
        return ctx.restoresPrevious() ? KeyUse.UNASKED : of.apply(operationCaller.caller(ctx.region()), operation);
    }

    /**
     * An event bus's {@code DeadLetterConfig} or {@code LogConfig} as the JSON CreateEventBus takes it,
     * or null when the template gives none. A member the registry schema does not declare, a value that
     * is not a string and one outside the enum the schema lists fail the resource, as CloudFormation
     * would before calling EventBridge.
     */
    private String eventBusConfiguration(JsonNode props, String property, Map<String, Set<String>> members,
                                         ProvisionContext ctx) {
        JsonNode config = props == null || !props.has(property)
                ? null : ctx.engine().resolveNodeOmittingNoValue(props.get(property));
        if (config == null || config.isNull() || config.isMissingNode()) {
            return null;
        }
        if (!config.isObject()) {
            throw new AwsException("ValidationError",
                    "AWS::Events::EventBus " + property + " must be an object.", 400);
        }
        ObjectNode resolved = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> member : config.properties()) {
            Set<String> allowed = members.get(member.getKey());
            JsonNode value = member.getValue();
            if (allowed == null) {
                throw new AwsException("ValidationError",
                        "Unsupported AWS::Events::EventBus " + property + " member: " + member.getKey(), 400);
            }
            if (!value.isString()) {
                throw new AwsException("ValidationError", "AWS::Events::EventBus " + property + "."
                        + member.getKey() + " must be a string.", 400);
            }
            if (!allowed.isEmpty() && !allowed.contains(value.stringValue(null))) {
                throw new AwsException("ValidationError", "AWS::Events::EventBus " + property + "."
                        + member.getKey() + " must be one of " + new TreeSet<>(allowed) + ".", 400);
            }
            resolved.put(member.getKey(), value.stringValue(null));
        }
        return resolved.isEmpty() ? null : resolved.toString();
    }

    /**
     * Puts the policy, managed tags, tracked keys and settings the bus had before the failed update back,
     * and spends the snapshot. A bus this update did not reach carries no snapshot, which is the false
     * that keeps the stack reporting that rollback is not implemented.
     */
    private boolean rollbackEventBusUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        if (snapshot.has("policy")) {
            eventBridgeService.restoreEventBusPolicy(JsonNodes.asText(snapshot.path("name")),
                    snapshotText(snapshot, "policy"), JsonNodes.asText(snapshot.path("region")));
            restoreAttribute(resource, EVENT_BUS_MANAGED_POLICY_ATTR, snapshotText(snapshot, "managedPolicy"));
        }
        if (snapshot.has("description")) {
            eventBridgeService.restoreEventBusDescription(JsonNodes.asText(snapshot.path("name")),
                    snapshotText(snapshot, "description"), JsonNodes.asText(snapshot.path("region")));
        }
        reconcileEventBusTags(JsonNodes.asText(snapshot.path("arn")), CfnRollback.snapshotTagKeys(snapshot),
                CfnRollback.snapshotTags(snapshot), JsonNodes.asText(snapshot.path("region")));
        if (snapshot.has("name") && !CfnRollback.takeTagsAlone(snapshot)) {
            eventBridgeService.restoreEventBusConfiguration(JsonNodes.asText(snapshot.path("name")),
                    snapshotText(snapshot, "kmsKeyIdentifier"), snapshotText(snapshot, "deadLetterConfig"),
                    snapshotText(snapshot, "logConfig"), JsonNodes.asText(snapshot.path("region")));
        }
        restoreAttribute(resource, EVENT_BUS_MANAGED_TAG_KEYS_ATTR, snapshotText(snapshot, "managedTagKeys"));
        resource.getAttributes().remove(CfnRollback.EVENT_BUS_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private static void restoreAttribute(StackResource resource, String name, String value) {
        if (value == null) {
            resource.getAttributes().remove(name);
        } else {
            resource.getAttributes().put(name, value);
        }
    }

    /**
     * Applies {@code desired} and removes the {@code managedKeys} it does not hold, so a tag added
     * outside the stack stays.
     */
    private void reconcileEventBusTags(String arn, Collection<String> managedKeys, Map<String, String> desired,
                                       String region) {
        CfnRollback.reconcileTags(managedKeys, desired,
                dropped -> eventBridgeService.untagResource(arn, dropped, region),
                tags -> eventBridgeService.tagResource(arn, tags, region));
    }

    private Set<String> eventBusManagedTagKeys(StackResource resource) {
        String value = resource.getAttributes().get(EVENT_BUS_MANAGED_TAG_KEYS_ATTR);
        if (value == null || value.isBlank()) {
            return Set.of();
        }
        try {
            JsonNode keys = MAPPER.readTree(value);
            if (!keys.isArray()) {
                throw new IllegalArgumentException("managed tag keys are not an array");
            }
            Set<String> result = new HashSet<>();
            keys.forEach(key -> result.add(JsonNodes.asText(key)));
            return result;
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Invalid stored EventBus managed-tag metadata: " + e.getMessage(), 500);
        }
    }

    private void recordEventBusManagedTagKeys(StackResource resource, Set<String> keys) {
        try {
            resource.getAttributes().put(
                    EVENT_BUS_MANAGED_TAG_KEYS_ATTR,
                    MAPPER.writeValueAsString(new TreeSet<>(keys)));
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Failed to store EventBus managed-tag metadata: " + e.getMessage(), 500);
        }
    }

    private String eventBusCreatedTime(EventBus bus) {
        return bus.getCreatedTime() != null ? bus.getCreatedTime().toString() : "";
    }

    /**
     * The physical id CloudFormation gives a rule, which is also what its {@code Ref} returns: the
     * rule name for a rule on the default event bus, and {@code <event bus name>|<rule name>} for a
     * rule on a custom bus. An event bus given by ARN counts by its name when it is in the stack's own
     * account, so the default bus given by ARN still yields the bare rule name; a bus in another
     * account keeps its ARN, {@code <event bus ARN>|<rule name>}. This is the format of AWS's resource
     * provider for the type. EventBridge's own operations take the rule name and the bus separately,
     * so a caller splits the value at the {@code |}.
     */
    private static String rulePhysicalId(String ruleName, String busNameOrArn, String stackAccountId) {
        if (busNameOrArn == null || busNameOrArn.isBlank() || DEFAULT_EVENT_BUS.equals(busNameOrArn)) {
            return ruleName;
        }
        String busResource = AwsArnUtils.resourceIfArnFor(busNameOrArn, "events").orElse(null);
        if (busResource != null && busResource.startsWith(EVENT_BUS_RESOURCE_PREFIX)
                && AwsArnUtils.parse(busNameOrArn).accountId().equals(stackAccountId)) {
            String busName = busResource.substring(EVENT_BUS_RESOURCE_PREFIX.length());
            return DEFAULT_EVENT_BUS.equals(busName) ? ruleName : busName + RULE_ID_SEPARATOR + ruleName;
        }
        return busNameOrArn + RULE_ID_SEPARATOR + ruleName;
    }

    private static boolean sameRuleBackend(String first, String second) {
        return first != null && second != null && ruleNameOf(first).equals(ruleNameOf(second))
                && EventBridgeService.resolvedBusName(busNameOf(first))
                        .equals(EventBridgeService.resolvedBusName(busNameOf(second)));
    }

    /**
     * Whether {@code displaced}, owed a delete, is what the resource now stands on, so that deleting it would
     * take the live rule or statement away: the same backend under another accepted spelling of its bus.
     */
    private static boolean isLiveBackend(String resourceType, String displaced, String live) {
        return switch (resourceType) {
            case "AWS::Events::Rule" -> sameRuleBackend(displaced, live);
            case "AWS::Events::EventBusPolicy" -> sameStatement(displaced, live);
            default -> false;
        };
    }

    /** Whether two physical ids of an event bus policy name one statement on one bus, however the bus is spelled. */
    private static boolean sameStatement(String first, String second) {
        return first != null && second != null && statementIdOf(first).equals(statementIdOf(second))
                && EventBridgeService.resolvedBusName(statementBusOf(first))
                        .equals(EventBridgeService.resolvedBusName(statementBusOf(second)));
    }

    /** The bus, by name or ARN, an event bus policy's physical id carries: the default bus for an id without one. */
    private static String statementBusOf(String physicalId) {
        int separator = physicalId.lastIndexOf(STATEMENT_ID_SEPARATOR);
        return separator >= 0 ? physicalId.substring(0, separator) : DEFAULT_EVENT_BUS;
    }

    /** The statement id an event bus policy's physical id carries. */
    private static String statementIdOf(String physicalId) {
        int separator = physicalId.lastIndexOf(STATEMENT_ID_SEPARATOR);
        return separator >= 0 ? physicalId.substring(separator + 1) : physicalId;
    }

    /** The rule name a rule's physical id carries: all of it, or what follows its custom bus. */
    static String ruleNameOf(String physicalId) {
        int separator = physicalId.indexOf(RULE_ID_SEPARATOR);
        return separator < 0 ? physicalId : physicalId.substring(separator + 1);
    }

    /** The custom bus, by name or ARN, a rule's physical id carries, or null for the default bus. */
    static String busNameOf(String physicalId) {
        int separator = physicalId.indexOf(RULE_ID_SEPARATOR);
        return separator < 0 ? null : physicalId.substring(0, separator);
    }

    /**
     * Deletes the rule a physical id names, on the bus the id carries. A rule saved before the id
     * carried its custom bus has only the rule name there; {@code storedBus}, the bus it stored at
     * creation, then says where it lives.
     */
    private void deleteRule(String physicalId, String storedBus, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        String busName = busNameOf(physicalId);
        deleteEventBridgeRuleSafe(ruleNameOf(physicalId), busName != null ? busName : storedBus, region);
    }

    private void deleteEventBridgeRuleSafe(String ruleName, String busName, String region) {
        try {
            if (!eventBridgeService.ruleExists(ruleName, busName, region)) {
                LOG.debugv("EventBridge rule already gone, treating as deleted: {0}", ruleName);
                return;
            }
            // Remove all targets before deleting the rule (busName scopes the lookup to the rule's bus).
            List<Target> targets = eventBridgeService.listTargetsByRule(ruleName, busName, region);
            if (!targets.isEmpty()) {
                List<String> targetIds = targets.stream().map(Target::getId).toList();
                eventBridgeService.removeTargets(ruleName, busName, targetIds, region);
            }
            eventBridgeService.deleteRule(ruleName, busName, region);
        } catch (AwsException e) {
            // An already-deleted rule is the one failure that genuinely means "done". Anything else
            // is a real error worth surfacing rather than hiding behind a debug line.
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("EventBridge rule already gone, treating as deleted: {0}", ruleName);
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "Could not delete EventBridge rule " + ruleName + ": " + e.getMessage(), 500);
        }
    }

    private void deleteEventBusSafe(String busName, String region) {
        try {
            eventBridgeService.deleteEventBus(busName, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Event bus already gone, treating as deleted: {0}", busName);
        }
    }

    private void deleteEventBusSafe(StackResource resource, String region) {
        String busName = resource.getPhysicalId();
        EventBus bus;
        try {
            bus = eventBridgeService.describeEventBus(busName, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                LOG.debugv("Event bus already gone, treating as deleted: {0}", busName);
                return;
            }
            throw e;
        }

        // A missing attribute means ownership was never tracked, not that it changed: stacks
        // provisioned before this attribute existed are restored from cloudformation-stacks.json
        // without it. Refusing there would leave every such stack permanently in DELETE_FAILED, so
        // fall back to the pre-tracking behaviour of deleting what the stack recorded it created.
        String expectedCreatedTime = resource.getAttributes().get(EVENT_BUS_CREATED_TIME_ATTR);
        if (expectedCreatedTime != null && !expectedCreatedTime.equals(eventBusCreatedTime(bus))) {
            throw new AwsException("ValidationError",
                    "EventBus ownership changed; refusing to delete: " + busName, 400);
        }
        deleteEventBusSafe(busName, region);
    }


    private void provisionEventBusPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String busName = ctx.resolveOrDefault(props, "EventBusName", "default");
        String statementId = ctx.resolveOptional(props, "StatementId");
        if (statementId == null || statementId.isBlank()) {
            throw new AwsException("ValidationException", "EventBusPolicy StatementId is required.", 400);
        }
        validateStatementId(statementId);
        requireStatementAccess("PutPermission", busName, statementId, ctx.region());
        String physicalId = busName + STATEMENT_ID_SEPARATOR + statementId;
        String prior = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                ? ctx.priorPhysicalId() : null;
        if (prior != null && sameStatement(prior, physicalId)) {
            // The same statement on the same bus, spelt another way: the put overwrites it, so nothing is replaced.
            physicalId = prior;
        } else if (prior != null) {
            // A changed StatementId or EventBusName replaces the resource, as on AWS: the new statement is put
            // first, and the old one stays on the bus until the update commits, which takes it off, or the
            // update rolls back, which takes the new one off instead. Asked now, before the put, so a caller who
            // may not take the old one off cannot leave it on the bus for good.
            requireStatementAccess("RemovePermission", statementBusOf(prior), statementIdOf(prior), ctx.region());
        }
        // PutPermission writes over a statement of the same ID. One this resource did not put says who else may use
        // the bus, so it stays as it is.
        if (!physicalId.equals(prior) && eventBridgeService.hasStatement(busName, statementId, ctx.region())) {
            throw CfnExceptions.alreadyExists(r.getResourceType(), physicalId);
        }

        if (props != null && props.has("Statement") && props.get("Statement").isObject()) {
            // Statement form: merge the full statement into the bus policy, keyed by Sid,
            // so multiple EventBusPolicy resources on the same bus coexist.
            try {
                eventBridgeService.putPolicyStatement(busName, statementId,
                        (ObjectNode) ctx.engine().resolveNode(props.get("Statement")), ctx.region());
            } catch (AwsException e) {
                throw e;
            } catch (Exception e) {
                throw new AwsException("ValidationException",
                        "Invalid EventBusPolicy Statement: " + e.getMessage(), 400);
            }
            r.setPhysicalId(physicalId);
            return;
        }

        // Individual form: Action + Principal (+ optional Condition {Type, Key, Value}).
        String action = ctx.resolveOptional(props, "Action");
        String principal = ctx.resolveOptional(props, "Principal");
        String conditionJson = null;
        JsonNode declared = ctx.engine().omitNoValue(props == null ? null : props.get("Condition"));
        if (declared != null && !declared.isMissingNode()) {
            JsonNode c = ctx.engine().resolveNode(declared);
            String type = JsonNodes.asText(c.path("Type"), "");
            String key = JsonNodes.asText(c.path("Key"), "");
            String value = JsonNodes.asText(c.path("Value"), "");
            if (type.isBlank() || key.isBlank() || value.isBlank()) {
                // Without the condition the statement would let in everyone its principal names.
                throw new AwsException("ValidationException",
                        "EventBusPolicy Condition requires Type, Key and Value.", 400);
            }
            ObjectNode condition = MAPPER.createObjectNode();
            condition.set(type, MAPPER.createObjectNode().put(key, value));
            conditionJson = condition.toString();
        }
        if (ctx.restoresPrevious()) {
            eventBridgeService.restorePermission(busName, action, principal, statementId, conditionJson, ctx.region());
        } else {
            eventBridgeService.putPermission(busName, action, principal, statementId, conditionJson, null,
                    ctx.region());
        }

        r.setPhysicalId(physicalId);
    }

    /**
     * Holds a policy statement id to what the registry schema for {@code AWS::Events::EventBusPolicy}
     * models: {@code [a-zA-Z0-9-_]+}, 1 to 64 characters. Rejecting here is parity first, since AWS
     * refuses the same values, and it also keeps the physical id unambiguous: the id this
     * provisioner assigns is {@code <bus name>|<statement id>}, and neither the modeled bus-name
     * pattern nor this one admits the separator, so {@link #removeEventBusPolicySafe} can always
     * split it back into the pair it was built from.
     */
    private void validateStatementId(String statementId) {
        if (statementId.length() > STATEMENT_ID_MAX_LENGTH
                || !STATEMENT_ID_PATTERN.matcher(statementId).matches()) {
            throw new AwsException("ValidationException",
                    "Invalid EventBusPolicy StatementId: " + statementId, 400);
        }
    }

    /**
     * Requires that the stack's service role, or the caller of the operation, may put a statement on the bus or take
     * one off it, before the bus or its policy is read or changed.
     *
     * @param operation {@code PutPermission} or {@code RemovePermission}
     * @throws AwsException {@code AccessDenied} when it may not
     */
    private void requireStatementAccess(String operation, String busName, String statementId, String region) {
        access.require("events:" + operation,
                MAPPER.createObjectNode().put("EventBusName", busName).put("StatementId", statementId), region);
    }

    private void removeEventBusPolicySafe(String physicalId, String region) {
        String busName = statementBusOf(physicalId);
        String statementId = statementIdOf(physicalId);
        requireStatementAccess("RemovePermission", busName, statementId, region);
        // Only an already-gone bus or statement means "done"; RemovePermission raises
        // ResourceNotFoundException for both. Anything else is a real failure and must reach the
        // stack as DELETE_FAILED rather than being logged away, which is what the previous
        // catch-all did: the statement stayed on the bus and the stack still reported deleted.
        CfnDeletes.safeDelete("Event bus policy statement", physicalId,
                () -> eventBridgeService.removePermission(busName, statementId, false, region),
                "ResourceNotFoundException");
    }

    private void provisionApiDestination(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale
        r.getAttributes().remove(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes(r.getResourceType(), props, ctx.resolveOptional(props, "Name"),
                r.getLogicalId(), 64, false, UnaryOperator.identity(), stub);
        if (change.replaces()) {
            ReplacementCleanup.replace(r, ctx,
                    replacement -> settleApiDestination(replacement, change.name(), props, ctx));
        } else {
            settleApiDestination(r, change.name(), props, ctx);
        }
    }

    private void settleApiDestination(StackResource r, String name, JsonNode props, ProvisionContext ctx) {
        String connectionArn = ctx.resolveOptional(props, "ConnectionArn");
        String invocationEndpoint = ctx.resolveOptional(props, "InvocationEndpoint");
        String httpMethod = ctx.resolveOptional(props, "HttpMethod");
        String description = ctx.resolveOptional(props, "Description");
        Integer rateLimit = ctx.resolveOptionalInt(props, "InvocationRateLimitPerSecond");

        ApiDestination destination;
        if (ctx.reusesPriorEntity(name)) {
            snapshotApiDestinationBeforeUpdate(r, eventBridgeService.describeApiDestination(name, ctx.region()),
                    ctx.region());
            destination = eventBridgeService.updateApiDestination(
                    name, description, connectionArn, invocationEndpoint, httpMethod, rateLimit, ctx.region());
        } else {
            ctx.requireCreate(r, props);
            destination = eventBridgeService.createApiDestination(
                    name, description, connectionArn, invocationEndpoint, httpMethod, rateLimit, ctx.region());
        }

        r.setPhysicalId(name);
        String arn = destination.getArn();
        r.getAttributes().put("Arn", arn);
        String arnForPolicy = arn;
        int lastSlash = arn.lastIndexOf('/'); // partition-literal[arn-slice]: cuts a destination ARN's path, which names no partition
        int secondLastSlash = arn.lastIndexOf('/', lastSlash - 1);
        if (secondLastSlash >= 0 && lastSlash > secondLastSlash) {
            arnForPolicy = arn.substring(0, lastSlash);
        }
        r.getAttributes().put("ArnForPolicy", arnForPolicy);
        r.getAttributes().put("Name", name);
    }

    private void snapshotApiDestinationBeforeUpdate(StackResource r, ApiDestination current, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("name", current.getName());
        snapshot.put("description", current.getDescription());
        snapshot.put("connectionArn", current.getConnectionArn());
        snapshot.put("invocationEndpoint", current.getInvocationEndpoint());
        snapshot.put("httpMethod", current.getHttpMethod());
        if (current.getInvocationRateLimitPerSecond() != null) {
            snapshot.put("invocationRateLimitPerSecond", current.getInvocationRateLimitPerSecond());
        }
        r.getAttributes().put(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    // The snapshot is spent only once the restore succeeded: a restore that throws leaves it for the next attempt
    private boolean rollbackApiDestinationUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return false;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the API destination update snapshot for "
                    + resource.getLogicalId(), e);
        }
        eventBridgeService.restoreApiDestination(JsonNodes.asText(snapshot.path("name")),
                snapshotText(snapshot, "description"),
                snapshotText(snapshot, "connectionArn"),
                snapshotText(snapshot, "invocationEndpoint"),
                snapshotText(snapshot, "httpMethod"),
                snapshot.hasNonNull("invocationRateLimitPerSecond")
                        ? JsonNodes.asInt(snapshot.get("invocationRateLimitPerSecond"), 0) : null,
                JsonNodes.asText(snapshot.path("region")));
        resource.getAttributes().remove(CfnRollback.API_DESTINATION_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void deleteApiDestinationSafe(String name, String region) {
        CfnDeletes.safeDelete("EventBridge API destination", name,
                () -> eventBridgeService.deleteApiDestination(name, region),
                "ResourceNotFoundException");
    }

    /**
     * {@code AWS::Events::Connection}: {@code Ref} is the connection name, {@code Fn::GetAtt} gives
     * {@code Arn} and {@code SecretArn}. An update changes the supplied properties in place, and a
     * template that drops {@code InvocationConnectivityParameters} or {@code KmsKeyIdentifier}
     * clears it. A dropped {@code Description} stays as it is and an empty one clears it. These
     * follow what a real AWS account does, checked against a stack. EventBridge's UpdateConnection leaves an omitted
     * {@code AuthorizationType} or {@code AuthParameters} as it is, so dropping one is refused rather
     * than left silently stale; a different name is a replacement. The properties are
     * read as the resource handler reads them, so an {@code ApiKeyAuthParameters} without its
     * {@code ApiKeyValue} fails the resource. A connection an older Floci stubbed names nothing that
     * exists, so an update creates it.
     */
    private void provisionConnection(StackResource r, JsonNode template, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale, and
        // a check below that refuses this update would otherwise leave it for the rollback to restore
        r.getAttributes().remove(CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        JsonNode props = new CfnPropertyTypes.HandlerReader(ctx.engine()).read(CONNECTION, template);
        NamedChange change = ctx.changes(CONNECTION, template, ctx.resolveOptional(props, "Name"),
                r.getLogicalId(), 64, false, UnaryOperator.identity(), stub);
        if (change.replaces()) {
            ReplacementCleanup.replace(r, ctx,
                    replacement -> settleConnection(replacement, change.name(), Set.of(), props, false, ctx));
            return;
        }
        Set<String> cleared = new HashSet<>();
        if (ctx.isUpdate()) {
            for (String dropped : ctx.changes(CONNECTION, template).dropped()) {
                if (CONNECTION_REFUSED_DROPS.contains(dropped)) {
                    throw new AwsException("ValidationError", "Removing " + dropped
                            + " from a Connection is not supported: EventBridge keeps the value it has.", 400);
                }
                if (CONNECTION_CLEARED_DROPS.contains(dropped)) {
                    cleared.add(dropped);
                }
            }
        }
        settleConnection(r, change.name(), cleared, props, ctx.leaves(CONNECTION, template, "KmsKeyIdentifier"), ctx);
    }

    /** @param leavesKey whether the update leaves the KMS key, which is then neither written nor asked for */
    private void settleConnection(StackResource r, String name, Set<String> cleared, JsonNode props,
                                  boolean leavesKey, ProvisionContext ctx) {
        String description = ctx.resolveOptional(props, "Description");
        String authorizationType = ctx.resolveOptional(props, "AuthorizationType");
        String authParameters = resolvedObjectAsJson(props, "AuthParameters", ctx);
        String connectivityParameters = resolvedObjectAsJson(props, "InvocationConnectivityParameters", ctx);
        String kmsKeyIdentifier = ctx.resolveOptional(props, "KmsKeyIdentifier");

        Connection connection;
        if (ctx.isUpdate() && ctx.reusesPriorEntity(name)) {
            snapshotConnectionBeforeUpdate(r, eventBridgeService.describeConnection(name, ctx.region()),
                    ctx.region());
            connection = eventBridgeService.updateConnection(name, description, authorizationType,
                    authParameters, connectivityParameters,
                    leavesKey ? null : kmsKeyIdentifier,
                    keyUse("UpdateConnection", ctx, givenKeys::ofConnection), cleared, ctx.region());
        } else {
            ctx.requireCreate(r, props);
            connection = eventBridgeService.createConnection(name, description, authorizationType,
                    authParameters, connectivityParameters, kmsKeyIdentifier,
                    keyUse("CreateConnection", ctx, givenKeys::ofConnection), ctx.region());
        }

        r.setPhysicalId(name);
        String arn = connection.getConnectionArn();
        r.getAttributes().put("Arn", arn);
        // The ARN EventBridge allows in a policy is the one without the trailing id: connection/<name>
        r.getAttributes().put("ArnForPolicy", arn.substring(0, arn.lastIndexOf('/'))); // partition-literal[arn-slice]: cuts a destination ARN's path, which names no partition
        r.getAttributes().put("SecretArn", connection.getSecretArn());
        r.getAttributes().put("Name", name);
    }

    /**
     * A nested object property with its intrinsics resolved, as the JSON text EventBridge stores;
     * null when the property is absent or empty, which the service reads as "not supplied".
     */
    private static String resolvedObjectAsJson(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(name));
        return resolved != null && resolved.isObject() && !resolved.isEmpty() ? resolved.toString() : null;
    }

    private void snapshotConnectionBeforeUpdate(StackResource r, Connection current, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("name", current.getName());
        snapshot.put("description", current.getDescription());
        snapshot.put("authorizationType", current.getAuthorizationType());
        snapshot.put("authParameters", current.getAuthParameters());
        snapshot.put("invocationConnectivityParameters", current.getInvocationConnectivityParameters());
        snapshot.put("kmsKeyIdentifier", current.getKmsKeyIdentifier());
        snapshot.put("connectionState",
                current.getConnectionState() == null ? null : current.getConnectionState().name());
        snapshot.put("stateReason", current.getStateReason());
        snapshot.put("lastModifiedTime",
                current.getLastModifiedTime() == null ? null : current.getLastModifiedTime().toString());
        snapshot.put("lastAuthorizedTime",
                current.getLastAuthorizedTime() == null ? null : current.getLastAuthorizedTime().toString());
        r.getAttributes().put(CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    // The snapshot is spent only once the restore succeeded: a restore that throws leaves it for the next attempt
    private boolean rollbackConnectionUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        Connection previous = new Connection();
        previous.setName(JsonNodes.asText(snapshot.path("name")));
        previous.setDescription(snapshotText(snapshot, "description"));
        previous.setAuthorizationType(snapshotText(snapshot, "authorizationType"));
        previous.setAuthParameters(snapshotText(snapshot, "authParameters"));
        previous.setInvocationConnectivityParameters(snapshotText(snapshot, "invocationConnectivityParameters"));
        previous.setKmsKeyIdentifier(snapshotText(snapshot, "kmsKeyIdentifier"));
        String state = snapshotText(snapshot, "connectionState");
        previous.setConnectionState(state == null ? null : ConnectionState.valueOf(state));
        previous.setStateReason(snapshotText(snapshot, "stateReason"));
        String modified = snapshotText(snapshot, "lastModifiedTime");
        previous.setLastModifiedTime(modified == null ? null : Instant.parse(modified));
        String authorized = snapshotText(snapshot, "lastAuthorizedTime");
        previous.setLastAuthorizedTime(authorized == null ? null : Instant.parse(authorized));
        eventBridgeService.restoreConnection(previous, JsonNodes.asText(snapshot.path("region")));
        resource.getAttributes().remove(CfnRollback.CONNECTION_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void deleteConnectionSafe(String name, String region) {
        CfnDeletes.safeDelete("EventBridge connection", name,
                () -> eventBridgeService.deleteConnection(name, region),
                "ResourceNotFoundException");
    }

    /**
     * A template's {@code EcsParameters} in the shape PutTargets takes. The resource schema
     * capitalizes members the EventBridge API spells in camel case ({@code AwsVpcConfiguration},
     * the placement and capacity provider items) and names two lists differently
     * ({@code PlacementStrategies}, {@code TagList}); the rest is the same.
     */
    private static ObjectNode ecsParametersInApiShape(JsonNode template) {
        ObjectNode api = (ObjectNode) template.deepCopy();
        rename(api, "PlacementStrategies", "PlacementStrategy");
        rename(api, "TagList", "Tags");
        if (api.get("NetworkConfiguration") instanceof ObjectNode network) {
            rename(network, "AwsVpcConfiguration", "awsvpcConfiguration");
        }
        renameInItems(api.get("PlacementStrategy"), Map.of("Type", "type", "Field", "field"));
        renameInItems(api.get("PlacementConstraints"), Map.of("Type", "type", "Expression", "expression"));
        renameInItems(api.get("CapacityProviderStrategy"),
                Map.of("CapacityProvider", "capacityProvider", "Weight", "weight", "Base", "base"));
        return api;
    }

    private static void renameInItems(JsonNode items, Map<String, String> names) {
        if (items == null || !items.isArray()) {
            return;
        }
        for (JsonNode item : items) {
            if (item instanceof ObjectNode object) {
                names.forEach((from, to) -> rename(object, from, to));
            }
        }
    }

    private static void rename(ObjectNode node, String from, String to) {
        JsonNode value = node.remove(from);
        if (value != null) {
            node.set(to, value);
        }
    }

    /** Copied from the monolith: the shared original serves six other callers and stays there. */
    private Map<String, Object> jsonObjectToMap(JsonNode node) {
        Map<String, Object> out = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), jsonNodeToValue(e.getValue())));
        return out;
    }

    private Object jsonNodeToValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            return jsonObjectToMap(node);
        }
        if (node.isArray()) {
            List<Object> values = new ArrayList<>();
            node.forEach(v -> values.add(jsonNodeToValue(v)));
            return values;
        }
        if (node.isBoolean()) {
            return JsonNodes.asBoolean(node, false);
        }
        if (node.isIntegralNumber()) {
            return JsonNodes.asLong(node, 0L);
        }
        if (node.isFloatingPointNumber()) {
            return JsonNodes.asDouble(node, 0.0);
        }
        return JsonNodes.asText(node);
    }
}
