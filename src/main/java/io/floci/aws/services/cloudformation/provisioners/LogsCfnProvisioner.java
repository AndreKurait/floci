package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.LogGroupKeyAuthorizer;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::Logs::LogGroup}.
 *
 * <p>{@code ResourcePolicyDocument} is the log group's own resource policy, the one {@code PutResourcePolicy} stores
 * for a {@code resourceArn}: it is put on create and update, left alone when it is already what the template says,
 * and removed when an update drops the property. A group that cannot take its policy is removed again on create.
 */
@ApplicationScoped
public class LogsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(LogsCfnProvisioner.class);

    private static final int LOG_GROUP_NAME_MAX_LENGTH = 512;
    private static final String DEFAULT_LOG_GROUP_CLASS = "STANDARD";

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
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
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
        String resourcePolicy = resourcePolicy(props, ctx);
        if (priorPhysicalId != null && priorPhysicalId.equals(name)
                && logsService.logGroupExists(name, ctx.region())) {
            PropertyChanges changes = ctx.changes("AWS::Logs::LogGroup", props);
            requireUnchangedClass(name, logGroupClass, ctx.region());
            if (hasKey) {
                reconcileKey(name, kmsKeyId, ctx.region());
            } else if (changes.dropped().contains("KmsKeyId")) {
                logsService.disassociateKmsKey(name, ctx.region());
            }
            reconcileLogGroup(name, retentionInDays, tags, ctx.region());
            // A removed DeletionProtectionEnabled is the schema default, false.
            if (deletionProtection != null) {
                logsService.putLogGroupDeletionProtection(name, deletionProtection, ctx.region());
            } else if (changes.dropped().contains("DeletionProtectionEnabled")) {
                logsService.putLogGroupDeletionProtection(name, false, ctx.region());
            }
            reconcileResourcePolicy(name, resourcePolicy, resourcePolicy == null
                    && changes.dropped().contains("ResourcePolicyDocument"),
                    ctx.region());
        } else {
            logsService.createLogGroup(name, retentionInDays, tags, Boolean.TRUE.equals(deletionProtection),
                    hasKey ? keys.requireDeclared(kmsKeyId, null, logsService.buildArn(name, ctx.region())) : null,
                    logGroupClass, ctx.region());
            try {
                reconcileResourcePolicy(name, resourcePolicy, false, ctx.region());
            } catch (RuntimeException e) {
                removeQuietly(name, ctx.region());
                throw e;
            }
        }

        // Ref returns the log group name; GetAtt Arn is arn:aws:logs:<region>:<account>:log-group:<name>:*
        r.setPhysicalId(name);
        // Written by earlier versions to tell a rename from a no-op; the engine decides that now.
        r.getAttributes().remove("FlociLogGroupNameMode");
        r.getAttributes().put("Arn", AwsArnUtils.Arn
                .of("logs", ctx.region(), ctx.accountId(), CloudWatchLogsResourceType.LOG_GROUP.prefix() + name + ":*").toString());
    }

    /**
     * A log group's class is set when it is created: the resource reference says updates to {@code LogGroupClass}
     * are not supported, so an update that asks the same group for another class fails before anything changes.
     * An omitted class is {@code STANDARD}, the default {@code CreateLogGroup} gives.
     */
    private void requireUnchangedClass(String name, String logGroupClass, String region) {
        String requested = logGroupClass != null ? logGroupClass : DEFAULT_LOG_GROUP_CLASS;
        String current = logsService.describeLogGroups(name, region).stream()
                .filter(group -> name.equals(group.getLogGroupName()))
                .map(LogGroup::getLogGroupClass)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(DEFAULT_LOG_GROUP_CLASS);
        if (!requested.equals(current)) {
            throw new AwsException("ValidationError", "AWS::Logs::LogGroup cannot change the LogGroupClass of log group "
                    + name + " from " + current + " to " + requested, 400);
        }
    }

    /**
     * Associates the key {@code kmsKeyId} names with the log group, unless it has it: the resource reference gives an
     * update of {@code KmsKeyId} no interruption. What was stored under an earlier key stays encrypted with that.
     */
    private void reconcileKey(String name, String kmsKeyId, String region) {
        String current = logsService.logGroupKey(name, region);
        String key = keys.requireDeclared(kmsKeyId, current, logsService.buildArn(name, region));
        if (!key.equals(current)) {
            logsService.associateKmsKey(name, key, region);
        }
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
     * Drives the log group's own resource policy to the template: puts {@code document} unless the group already holds
     * exactly it, and removes the policy when {@code dropped} says the update took the property away.
     */
    private void reconcileResourcePolicy(String name, String document, boolean dropped, String region) {
        if (document == null && !dropped) {
            return;
        }
        String arn = logsService.buildArn(name, region);
        List<ResourcePolicy> current = logsService.describeResourcePolicies(true, arn, region);
        ResourcePolicy held = current.isEmpty() ? null : current.getFirst();
        if (document != null) {
            if (held == null || !document.equals(held.getPolicyDocument())) {
                logsService.putResourcePolicy(null, document, arn, held == null ? null : held.getRevisionId(), region);
            }
        } else if (held != null) {
            logsService.deleteResourcePolicyByArn(arn, held.getRevisionId(), region);
        }
    }

    /** Best effort: the failure being reported is the policy's, not this clean-up's. */
    private void removeQuietly(String name, String region) {
        try {
            logsService.putLogGroupDeletionProtection(name, false, region);
            logsService.deleteLogGroup(name, region);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not remove log group {0} after its resource policy was refused", name);
        }
    }

    private void reconcileLogGroup(String name, Integer retentionInDays, Map<String, String> tags,
                                   String region) {
        if (retentionInDays != null) {
            logsService.putRetentionPolicy(name, retentionInDays, region);
        } else {
            logsService.deleteRetentionPolicy(name, region);
        }
        Map<String, String> existingTags = logsService.listTagsLogGroup(name, region);
        List<String> tagsToRemove = existingTags.keySet().stream()
                .filter(key -> !tags.containsKey(key))
                .toList();
        if (!tagsToRemove.isEmpty()) {
            logsService.untagLogGroup(name, tagsToRemove, region);
        }
        if (!tags.isEmpty()) {
            logsService.tagLogGroup(name, tags, region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("log group", physicalId,
                () -> logsService.deleteLogGroup(physicalId, region), "ResourceNotFoundException");
    }
}
