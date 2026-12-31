package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.LogGroupKeyAuthorizer;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Provisions {@code AWS::Logs::LogGroup}.
 *
 * <p>{@code ResourcePolicyDocument} is the log group's own resource policy, the one {@code PutResourcePolicy} stores
 * for a {@code resourceArn}: it is put on create and update, left alone when it is already what the template says,
 * and removed when an update drops the property. A group that cannot take its policy is removed again on create.
 *
 * <p>{@code FieldIndexPolicies} is the group's own field index policy, the one {@code PutIndexPolicy} stores. It
 * holds one policy object. It is put on create, and by an update only when the template changed it and the group does
 * not already hold exactly it; an update that drops it, or leaves it an empty list, deletes the policy. A group that
 * cannot take its policy is removed again on create.
 *
 * <p>{@code DataProtectionPolicy} says what is masked in the group's events, so it is put before anything else, on
 * create and by an update that changed it. One the template drops stays on the group.
 *
 * <p>An in-place update records what it is about to change before it changes anything: the group's retention and tags,
 * and, when the update writes or drops them, its KMS key, deletion protection, bearer token authentication and
 * policies. A failed stack update puts them back, the data protection policy, the resource policy and the key first
 * because they decide what is read of the group's events, who may act on it and what it stores. A policy, key or
 * protection the update never touches is left as the group holds it. A group the update created again because the one
 * it started from was gone is deleted by the rollback.
 */
@ApplicationScoped
public class LogsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(LogsCfnProvisioner.class);

    private static final int LOG_GROUP_NAME_MAX_LENGTH = 512;
    private static final String DEFAULT_LOG_GROUP_CLASS = "STANDARD";
    private static final String SNAPSHOT_ATTR = CfnRollback.LOG_GROUP_UPDATE_SNAPSHOT_ATTR;
    private static final String RESOURCE_POLICY = "resourcePolicy";
    private static final String KMS_KEY = "kmsKeyId";
    private static final String DELETION_PROTECTION = "deletionProtection";
    private static final String BEARER_TOKENS = "BearerTokenAuthenticationEnabled";
    private static final String RETENTION = "retentionInDays";
    private static final String FIELD_INDEX_POLICIES = "FieldIndexPolicies";
    private static final String FIELD_INDEX_POLICY = "fieldIndexPolicy";
    private static final String DATA_PROTECTION_POLICY = "DataProtectionPolicy";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsService logsService;
    private final LogGroupKeyAuthorizer keys;

    public LogsCfnProvisioner(CloudWatchLogsService logsService, LogGroupKeyAuthorizer keys) {
        this.logsService = logsService;
        this.keys = keys;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::Logs::LogGroup");
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> logsService.logGroupExists(id.getFirst(), region));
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
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * An update that failed after it recorded the group's settings may already have changed them, so the
     * engine keeps that attempt for {@link #rollbackUpdate} instead of putting the previous resource back over it.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR);
    }

    /**
     * Undoes a replacement, deletes a group the update created again, or puts back what an in-place update recorded:
     * the data protection policy first and then the resource policy, since they decide what is read of the group's
     * events and who may act on it, then whether it takes bearer tokens, the KMS key, the deletion protection, the
     * retention and the tags. An update that recorded nothing changed nothing in place. A group the update created
     * again that is already gone is taken as deleted; any other refusal fails the rollback and keeps the record for a
     * retry.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null, this::deleteCreatedByUpdate)) {
            return true;
        }
        String name = CfnRollback.snapshotText(snapshot, "logGroupName");
        String region = CfnRollback.snapshotText(snapshot, "region");
        if (snapshot.has(DATA_PROTECTION_POLICY)) {
            String held = CfnRollback.snapshotText(snapshot, DATA_PROTECTION_POLICY);
            if (held == null) {
                logsService.deleteDataProtectionPolicy(name, region);
            } else {
                reconcileDataProtectionPolicy(name, held, region);
            }
        }
        if (snapshot.has(RESOURCE_POLICY)) {
            String held = CfnRollback.snapshotText(snapshot, RESOURCE_POLICY);
            reconcileResourcePolicy(name, held, held == null, region);
        }
        if (snapshot.has(BEARER_TOKENS)) {
            logsService.putBearerTokenAuthentication(name,
                    JsonNodes.asBoolean(snapshot.path(BEARER_TOKENS), false), region);
        }
        if (snapshot.has(KMS_KEY)) {
            restoreKey(name, CfnRollback.snapshotText(snapshot, KMS_KEY), region);
        }
        if (snapshot.has(DELETION_PROTECTION)) {
            logsService.putLogGroupDeletionProtection(name,
                    JsonNodes.asBoolean(snapshot.path(DELETION_PROTECTION), false), region);
        }
        if (snapshot.has(FIELD_INDEX_POLICY)) {
            String held = CfnRollback.snapshotText(snapshot, FIELD_INDEX_POLICY);
            reconcileFieldIndexPolicy(name, held, held == null, region);
        }
        if (snapshot.has(RETENTION)) {
            JsonNode retention = snapshot.get(RETENTION);
            reconcileRetention(name, retention.isNumber() ? retention.intValue() : null, region);
        }
        MovedTags.restore(resource, this::tagCalls);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        String explicitName = ctx.resolveOptional(props, "LogGroupName");
        boolean hasExplicitName = explicitName != null && !explicitName.isBlank();
        String priorPhysicalId = ctx.priorPhysicalId();

        // LogGroupName is create-only, so the engine's change decides whether this update replaces
        // the group. A named group cannot be replaced under the same name.
        boolean replaces = ctx.isUpdate() && priorPhysicalId != null
                && ctx.changes("AWS::Logs::LogGroup", props).requiresReplacement();
        if (replaces && hasExplicitName && explicitName.equals(priorPhysicalId)) {
            throw CfnExceptions.customNamedReplacement(explicitName);
        }

        String name;
        if (hasExplicitName) {
            name = explicitName;
        } else if (priorPhysicalId != null && !replaces) {
            // No explicit name and no replacement: keep the prior name across updates instead of
            // generating a fresh random one each time, so the log group is reconciled in place.
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), LOG_GROUP_NAME_MAX_LENGTH, false);
        }

        Integer retentionInDays = null;
        String retention = ctx.resolveOptional(props, "RetentionInDays");
        if (retention != null && !retention.isBlank()) {
            try {
                retentionInDays = Integer.valueOf(retention.trim());
            } catch (NumberFormatException ignored) {
                // leave unset
            }
        }
        Map<String, String> tags = new HashMap<>();
        JsonNode tagsNode = props != null ? ctx.engine().resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = ctx.engine().resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.put(key, ctx.engine().resolve(tag.path("Value")));
                }
            }
        }

        // Reconcile in place when the name is unchanged and the group is still there; otherwise this is
        // either a first create or a replacement, both of which need a fresh createLogGroup call. A
        // replacement leaves the old group alone: ReplacementCleanup deletes it once the stack update
        // commits, or the new one when the update rolls back.
        // An omitted or AWS::NoValue class is null, the STANDARD default; a blank written in the template is no class.
        String logGroupClass = ctx.resolveOptionalWritten(props, "LogGroupClass");
        CloudWatchLogsService.validateLogGroupClass(logGroupClass);
        String kmsKeyId = ctx.resolveOptional(props, "KmsKeyId");
        boolean hasKey = kmsKeyId != null && !kmsKeyId.isBlank();
        Boolean deletionProtection = ctx.resolveOptionalBoolean(props, "DeletionProtectionEnabled");
        Boolean bearerTokens = ctx.resolveOptionalBoolean(props, BEARER_TOKENS);
        String resourcePolicy = resourcePolicy(props, ctx);
        JsonNode declaredIndex = declaredFieldIndexPolicies(props, ctx);
        String fieldIndexPolicy = fieldIndexPolicy(declaredIndex);
        String dataProtectionPolicy = dataProtectionPolicy(props, ctx);
        boolean createdByUpdate = false;
        if (priorPhysicalId != null && priorPhysicalId.equals(name)
                && logsService.logGroupExists(name, ctx.region())) {
            PropertyChanges changes = ctx.changes("AWS::Logs::LogGroup", props);
            LogGroup held = heldGroup(name, ctx.region());
            requireUnchangedClass(held, name, logGroupClass);
            boolean keyDropped = !hasKey && changes.dropped().contains("KmsKeyId");
            boolean protectionDropped = deletionProtection == null
                    && changes.dropped().contains("DeletionProtectionEnabled");
            boolean bearerTokensDropped = bearerTokens == null && changes.dropped().contains(BEARER_TOKENS);
            boolean policyDropped = resourcePolicy == null && changes.dropped().contains("ResourcePolicyDocument");
            // Each setting has actions of its own, so one the update leaves is not written.
            Predicate<String> left = property -> ctx.leaves("AWS::Logs::LogGroup", props, property);
            boolean setsKey = hasKey && !left.test("KmsKeyId");
            boolean protects = deletionProtection != null && !left.test("DeletionProtectionEnabled");
            boolean setsBearerTokens = bearerTokens != null && !left.test(BEARER_TOKENS);
            String writtenPolicy = left.test("ResourcePolicyDocument") ? null : resourcePolicy;
            boolean retains = !left.test("RetentionInDays");
            boolean retainsShorter = retains && isShorter(retentionInDays, held);
            // Only a template that changed the policy acts on it: one that left it alone keeps what the group holds.
            boolean indexes = !left.test(FIELD_INDEX_POLICIES);
            boolean indexDropped = indexes && fieldIndexPolicy == null
                    && (declaredIndex != null || changes.dropped().contains(FIELD_INDEX_POLICIES));
            // The update handler of AWS's schema has no request that deletes the policy: one the template drops stays.
            boolean protectsData = dataProtectionPolicy != null && !left.test(DATA_PROTECTION_POLICY);
            // Refused before the first change, so an update that is refused records nothing to put back.
            if (retains && retentionInDays != null) {
                CloudWatchLogsService.validateRetentionInDays(retentionInDays);
            }
            String heldKey = setsKey || keyDropped ? logsService.logGroupKey(name, ctx.region()) : null;
            String key = setsKey
                    ? keys.requireDeclared(kmsKeyId, heldKey, logsService.buildArn(name, ctx.region())) : null;
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot(name, held, heldKey,
                    new Writes(retains, setsKey || keyDropped, protects || protectionDropped,
                            setsBearerTokens || bearerTokensDropped, writtenPolicy != null || policyDropped,
                            indexes && fieldIndexPolicy != null || indexDropped, protectsData),
                    ctx.region()).toString());
            if (protectsData) {
                reconcileDataProtectionPolicy(name, dataProtectionPolicy, ctx.region());
            }
            if (setsKey) {
                // The resource reference gives an update of KmsKeyId no interruption; what was stored under
                // an earlier key stays encrypted with that.
                if (!key.equals(heldKey)) {
                    logsService.associateKmsKey(name, key, ctx.region());
                }
            } else if (keyDropped) {
                logsService.disassociateKmsKey(name, ctx.region());
            }
            if (retains && !retainsShorter) {
                reconcileRetention(name, retentionInDays, ctx.region());
            }
            MovedTags.moveAll(r, tags, ctx, name, this::tagCalls);
            // A removed DeletionProtectionEnabled is the schema default, false.
            if (protects) {
                logsService.putLogGroupDeletionProtection(name, deletionProtection, ctx.region());
            } else if (protectionDropped) {
                logsService.putLogGroupDeletionProtection(name, false, ctx.region());
            }
            reconcileResourcePolicy(name, writtenPolicy, policyDropped, ctx.region());
            // After the policy, which decides who may send events with one; a removed property is the default, false.
            if (setsBearerTokens || bearerTokensDropped) {
                logsService.putBearerTokenAuthentication(name, setsBearerTokens && bearerTokens, ctx.region());
            }
            if (indexes) {
                reconcileFieldIndexPolicy(name, fieldIndexPolicy, indexDropped, ctx.region());
            }
            if (retainsShorter) {
                // Last, since a rollback does not bring back an event that the shorter retention has dropped.
                reconcileRetention(name, retentionInDays, ctx.region());
            }
        } else {
            ctx.requireCreate(r, props);
            boolean takesBearerTokens = Boolean.TRUE.equals(bearerTokens);
            if (takesBearerTokens) {
                // CreateLogGroup has no such setting, so it takes a request of its own.
                ctx.requireCall(r, "logs:PutBearerTokenAuthentication", MAPPER.createObjectNode()
                        .put("logGroupIdentifier", name).put("bearerTokenAuthenticationEnabled", true));
            }
            LogGroup made = logsService.createLogGroup(name, retentionInDays, tags,
                    Boolean.TRUE.equals(deletionProtection),
                    hasKey ? keys.requireDeclared(kmsKeyId, null, logsService.buildArn(name, ctx.region())) : null,
                    logGroupClass, ctx.region());
            try {
                if (dataProtectionPolicy != null) {
                    reconcileDataProtectionPolicy(name, dataProtectionPolicy, ctx.region());
                }
                reconcileResourcePolicy(name, resourcePolicy, false, ctx.region());
                if (takesBearerTokens) {
                    logsService.putBearerTokenAuthentication(name, true, ctx.region());
                }
                reconcileFieldIndexPolicy(name, fieldIndexPolicy, false, ctx.region());
                CfnRollback.requireThere(r.getResourceType(), name, () -> logsService.hasGone(made, ctx.region()));
            } catch (RuntimeException e) {
                CfnRollback.removeCreated(r, ctx, name, e, () -> logsService.hasGone(made, ctx.region()),
                        () -> logsService.deleteCreated(made, ctx.region()));
                throw e;
            }
            createdByUpdate = ctx.isUpdate() && priorPhysicalId != null && priorPhysicalId.equals(name);
        }

        // Ref returns the log group name; GetAtt Arn is arn:aws:logs:<region>:<account>:log-group:<name>:*
        r.setPhysicalId(name);
        if (createdByUpdate) {
            // The group the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
        // Written by earlier versions to tell a rename from a no-op; the engine decides that now.
        r.getAttributes().remove("FlociLogGroupNameMode");
        r.getAttributes().put("Arn", AwsArnUtils.Arn
                .of("logs", ctx.region(), ctx.accountId(), CloudWatchLogsResourceType.LOG_GROUP.prefix() + name + ":*").toString());
    }

    /** The template's {@code ResourcePolicyDocument} as JSON, or null when it has none. */
    private static String resourcePolicy(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("ResourcePolicyDocument")) {
            return null;
        }
        // The raw property goes to the strict resolver: it counts only what it resolves itself, so a Ref or GetAtt
        // that cannot be read is refused here and never stored as text that voids the statement using it.
        JsonNode document = ctx.engine().resolveNodeStrict(props.get("ResourcePolicyDocument"));
        if (document == null || document.isNull() || document.isMissingNode()) {
            return null;
        }
        CfnPropertyTypes.requireType("ResourcePolicyDocument", document, JsonNodeType.OBJECT);
        return document.toString();
    }

    /**
     * The template's {@code DataProtectionPolicy} as JSON, or null when it has none. One the service would not take is
     * refused here, before anything is made or changed.
     */
    private static String dataProtectionPolicy(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(DATA_PROTECTION_POLICY)) {
            return null;
        }
        JsonNode document = ctx.engine().resolveNodeStrict(props.get(DATA_PROTECTION_POLICY));
        if (document == null || document.isNull() || document.isMissingNode()) {
            return null;
        }
        CfnPropertyTypes.requireType(DATA_PROTECTION_POLICY, document, JsonNodeType.OBJECT);
        CloudWatchLogsService.requireDataProtectionPolicyDocument(document.toString());
        return document.toString();
    }

    /** The template's {@code FieldIndexPolicies}, resolved, or null when it declares none at all. */
    private static JsonNode declaredFieldIndexPolicies(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(FIELD_INDEX_POLICIES)) {
            return null;
        }
        JsonNode policies = ctx.engine().resolveNodeStrict(props.get(FIELD_INDEX_POLICIES));
        if (policies == null || policies.isNull() || policies.isMissingNode()) {
            return null;
        }
        CfnPropertyTypes.requireType(FIELD_INDEX_POLICIES, policies, JsonNodeType.ARRAY);
        return policies;
    }

    /**
     * The one policy document the list holds, or null when it is empty. The property takes one policy object, which is
     * refused here, before anything is made or changed, when it is not a document the service would take or when
     * the list holds more.
     */
    private static String fieldIndexPolicy(JsonNode policies) {
        if (policies == null || policies.isEmpty()) {
            return null;
        }
        if (policies.size() > 1) {
            throw new AwsException("ValidationError", "AWS::Logs::LogGroup FieldIndexPolicies takes one field index "
                    + "policy object, not " + policies.size(), 400);
        }
        CfnPropertyTypes.requireType(FIELD_INDEX_POLICIES, policies.get(0), JsonNodeType.OBJECT);
        String document = policies.get(0).toString();
        CloudWatchLogsService.requireIndexPolicyDocument(document);
        return document;
    }

    /**
     * Drives the log group's own field index policy to {@code document}: puts it unless the group already holds
     * exactly it, and deletes the policy when {@code dropped} says the update took the property away.
     */
    private void reconcileFieldIndexPolicy(String name, String document, boolean dropped, String region) {
        if (document == null && !dropped) {
            return;
        }
        String held = heldFieldIndexPolicy(name, region);
        if (document != null) {
            if (!sameDocument(held, document)) {
                logsService.putIndexPolicy(name, document, region);
            }
        } else if (held != null) {
            logsService.deleteIndexPolicy(name, region);
        }
    }

    /** Puts {@code document} on the group unless it already holds exactly that policy. */
    private void reconcileDataProtectionPolicy(String name, String document, String region) {
        if (!sameDocument(heldDataProtectionPolicy(name, region), document)) {
            logsService.putDataProtectionPolicy(name, document, region);
        }
    }

    /** The data protection policy document the group holds, or null when it has none. */
    private String heldDataProtectionPolicy(String name, String region) {
        CloudWatchLogsService.DataProtectionPolicy held = logsService.getDataProtectionPolicy(name, region);
        return held == null ? null : held.policyDocument();
    }

    /** The field index policy document the group holds, or null when it has none. */
    private String heldFieldIndexPolicy(String name, String region) {
        List<CloudWatchLogsService.IndexPolicy> held = logsService.describeIndexPolicies(name, region);
        return held.isEmpty() ? null : held.getFirst().policyDocument();
    }

    /** Whether two policy documents say the same, whatever their spacing and member order. */
    private static boolean sameDocument(String held, String desired) {
        if (held == null) {
            return false;
        }
        try {
            return MAPPER.readTree(held).equals(MAPPER.readTree(desired));
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not compare policy documents of a log group");
            return held.equals(desired);
        }
    }

    /**
     * Drives the log group's own resource policy to the template: puts {@code document} unless the group already holds
     * exactly it, and removes the policy when {@code dropped} says the update took the property away.
     */
    private void reconcileResourcePolicy(String name, String document, boolean dropped, String region) {
        if (document == null && !dropped) {
            return;
        }
        String arn = logsService.buildArn(name, region);
        ResourcePolicy held = heldPolicy(name, region);
        if (document != null) {
            if (held == null || !document.equals(held.getPolicyDocument())) {
                logsService.putResourcePolicy(null, document, arn, held == null ? null : held.getRevisionId(), region);
            }
        } else if (held != null) {
            logsService.deleteResourcePolicyByArn(arn, held.getRevisionId(), region);
        }
    }

    /** The resource policy the group holds, or null when it has none. */
    private ResourcePolicy heldPolicy(String name, String region) {
        List<ResourcePolicy> current = logsService.describeResourcePolicies(true, logsService.buildArn(name, region),
                region);
        return current.isEmpty() ? null : current.getFirst();
    }

    /** The group named {@code name}, or null when the service does not list it. */
    private LogGroup heldGroup(String name, String region) {
        return logsService.describeLogGroups(name, region).stream()
                .filter(group -> name.equals(group.getLogGroupName()))
                .findFirst()
                .orElse(null);
    }

    /** The settings of a group that an update writes or drops, which the snapshot records only for those. */
    private record Writes(boolean retention, boolean key, boolean protection, boolean bearerTokens, boolean policy,
                          boolean fieldIndex, boolean dataProtection) { }

    /**
     * What an in-place update is about to change beside the tags: only when it writes or drops them, the retention,
     * the KMS key, the deletion protection, the bearer token authentication and the policies the group holds (JSON null
     * for none), so a setting the update never touches is not put back.
     */
    private ObjectNode snapshot(String name, LogGroup held, String heldKey, Writes writes, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("logGroupName", name);
        if (writes.retention()) {
            if (held == null || held.getRetentionInDays() == null) {
                snapshot.putNull(RETENTION);
            } else {
                snapshot.put(RETENTION, held.getRetentionInDays());
            }
        }
        if (writes.key()) {
            putText(snapshot, KMS_KEY, heldKey);
        }
        if (writes.protection()) {
            snapshot.put(DELETION_PROTECTION, held != null && held.isDeletionProtectionEnabled());
        }
        if (writes.bearerTokens()) {
            snapshot.put(BEARER_TOKENS, held != null && held.isBearerTokenAuthenticationEnabled());
        }
        if (writes.policy()) {
            ResourcePolicy policy = heldPolicy(name, region);
            putText(snapshot, RESOURCE_POLICY, policy == null ? null : policy.getPolicyDocument());
        }
        if (writes.fieldIndex()) {
            putText(snapshot, FIELD_INDEX_POLICY, heldFieldIndexPolicy(name, region));
        }
        if (writes.dataProtection()) {
            putText(snapshot, DATA_PROTECTION_POLICY, heldDataProtectionPolicy(name, region));
        }
        return snapshot;
    }

    /**
     * A log group's class is set when it is created: the resource reference says updates to {@code LogGroupClass}
     * are not supported, so an update that asks the same group for another class fails before anything changes.
     * An omitted class is {@code STANDARD}, the default {@code CreateLogGroup} gives.
     */
    private static void requireUnchangedClass(LogGroup held, String name, String logGroupClass) {
        String requested = logGroupClass != null ? logGroupClass : DEFAULT_LOG_GROUP_CLASS;
        String current = held == null || held.getLogGroupClass() == null
                ? DEFAULT_LOG_GROUP_CLASS : held.getLogGroupClass();
        if (!requested.equals(current)) {
            throw new AwsException("ValidationError", "AWS::Logs::LogGroup cannot change the LogGroupClass of log group "
                    + name + " from " + current + " to " + requested, 400);
        }
    }

    private static void putText(ObjectNode snapshot, String field, String value) {
        if (value == null) {
            snapshot.putNull(field);
        } else {
            snapshot.put(field, value);
        }
    }

    /** Gives the group the key it held before the update, or none: a key it already holds is left. */
    private void restoreKey(String name, String heldKey, String region) {
        if (Objects.equals(logsService.logGroupKey(name, region), heldKey)) {
            return;
        }
        if (heldKey == null) {
            logsService.disassociateKmsKey(name, region);
        } else {
            logsService.associateKmsKey(name, heldKey, region);
        }
    }

    /**
     * Deletes a group the update created because the one it started from was gone. Its deletion protection is
     * switched off first, as when a create is refused after the group exists, and a group already gone is taken as
     * deleted: only ResourceNotFoundException is tolerated.
     */
    private void deleteCreatedByUpdate(String name, String region) {
        CfnDeletes.safeDelete("log group", name, () -> {
            logsService.putLogGroupDeletionProtection(name, false, region);
            logsService.deleteLogGroup(name, region);
        }, "ResourceNotFoundException");
    }

    /** Whether {@code retentionInDays}, null for ever, is shorter than what the group keeps its events for. */
    private static boolean isShorter(Integer retentionInDays, LogGroup held) {
        Integer current = held == null ? null : held.getRetentionInDays();
        return retentionInDays != null && (current == null || retentionInDays < current);
    }

    private void reconcileRetention(String name, Integer retentionInDays, String region) {
        if (retentionInDays != null) {
            logsService.putRetentionPolicy(name, retentionInDays, region);
        } else {
            logsService.deleteRetentionPolicy(name, region);
        }
    }

    private MovedTags.Calls tagCalls(String name, String region) {
        return new MovedTags.Calls(() -> logsService.listTagsLogGroup(name, region),
                dropped -> logsService.untagLogGroup(name, dropped, region),
                given -> logsService.tagLogGroup(name, given, region));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("log group", physicalId,
                () -> logsService.deleteLogGroup(physicalId, region), "ResourceNotFoundException");
    }
}
