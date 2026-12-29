package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.backup.model.BackupVaultNotifications;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Provisions {@code AWS::Backup::LogicallyAirGappedBackupVault}. {@code Ref} and the physical ID are the vault's ARN.
 * An access policy or notifications that the template drops are deleted.
 */
@ApplicationScoped
public class BackupAirGappedVaultCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Backup::LogicallyAirGappedBackupVault";
    private static final String NOT_FOUND = "ResourceNotFoundException";

    private final BackupService backup;
    private final CfnOperationCaller operationCaller;

    @Inject
    public BackupAirGappedVaultCfnProvisioner(BackupService backup, CfnOperationCaller operationCaller) {
        this.backup = backup;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        String region = ctx.region();
        String name = text(values, "BackupVaultName");
        Map<String, String> tags = new LinkedHashMap<>();
        values.path("BackupVaultTags").properties()
                .forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        // Each of the two has actions of its own, so an update writes only the one it changes.
        JsonNode written = creates ? values : ctx.written(TYPE, props, values);
        JsonNode policy = written.path("AccessPolicy");
        JsonNode notifications = written.path("Notifications");
        if (creates) {
            create(TYPE, name, "AlreadyExistsException", () -> r.setPhysicalId(
                    backup.createLogicallyAirGappedBackupVault(name, text(values, "EncryptionKeyArn"), null, tags,
                            number(values, "MinRetentionDays").longValue(),
                            number(values, "MaxRetentionDays").longValue(), region,
                            operationCaller.caller(region)).getBackupVaultArn()));
            settings(name, policy, notifications, region);
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (!values.has("AccessPolicy") && ctx.previouslyDeclared("AccessPolicy")) {
                    backup.deleteBackupVaultAccessPolicy(name, region);
                }
                if (!values.has("Notifications") && ctx.previouslyDeclared("Notifications")) {
                    backup.deleteBackupVaultNotifications(name, region);
                }
                settings(name, policy, notifications, region);
            });
        }
        BackupVault vault = backup.describeBackupVault(name, region);
        r.getAttributes().put("BackupVaultName", vault.getBackupVaultName());
        r.getAttributes().put("BackupVaultArn", vault.getBackupVaultArn());
        r.getAttributes().put("VaultState", vault.getVaultState());
        r.getAttributes().put("VaultType", vault.getVaultType());
        settle(r, tags, digest);
    }

    private void settings(String name, JsonNode policy, JsonNode notifications, String region) {
        if (notifications.isObject()) {
            backup.putBackupVaultNotifications(name, region, text(notifications, "SNSTopicArn"),
                    texts(notifications, "BackupVaultEvents"));
        }
        if (!policy.isMissingNode()) {
            backup.putBackupVaultAccessPolicy(name, region,
                    policy.isString() ? policy.stringValue() : policy.toString());
        }
    }

    private static String name(String arn) {
        return AwsArnUtils.afterLastColon(arn);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        String name = name(physicalId);
        ObjectNode held = MAPPER.createObjectNode().put("policy",
                heldOrNull(() -> backup.getBackupVaultAccessPolicy(name, region)));
        BackupVaultNotifications notifications = heldOrNull(() -> backup.getBackupVaultNotifications(name, region));
        if (notifications != null) {
            held.set("events", MAPPER.valueToTree(notifications.getBackupVaultEvents()));
            held.put("topic", notifications.getSnsTopicArn());
        }
        return held;
    }

    private static <T> T heldOrNull(Supplier<T> read) {
        try {
            return read.get();
        } catch (AwsException e) {
            if (NOT_FOUND.equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        String name = name(physicalId);
        backup.putBackupVaultAccessPolicy(name, region, text(held, "policy"));
        if (held.has("topic")) {
            backup.putBackupVaultNotifications(name, region, text(held, "topic"), texts(held, "events"));
        } else {
            backup.deleteBackupVaultNotifications(name, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        Map<String, String> tags = backup.describeBackupVault(name(arn), region).getTags();
        return tags == null ? Map.of() : new LinkedHashMap<>(tags);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        backup.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        backup.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> backup.deleteBackupVault(name(physicalId), region),
                NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
