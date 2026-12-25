package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.backup.model.BackupVaultNotifications;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * CloudFormation provisioning for {@code AWS::Backup::BackupVault}, backed by {@link BackupService}.
 * {@code Ref} and {@code Fn::GetAtt BackupVaultName} are the vault name and
 * {@code Fn::GetAtt BackupVaultArn} its ARN, matching AWS.
 *
 * <p>The name is the physical id and createOnly, so an unnamed vault keeps its generated name across
 * updates instead of getting a second vault, and a rename is refused as a replacement. EncryptionKeyArn
 * is createOnly too. BackupVaultTags update in place.
 *
 * <p>AccessPolicy, Notifications and LockConfiguration go to the vault's own sub-resource calls on
 * create and update. A property the template leaves out is not touched. An update that removes the
 * AccessPolicy the previous template declared deletes the policy the vault holds, because that policy
 * decides who may act on the vault and the stack no longer asks for it; a policy the stack never
 * declared survives. A removed Notifications or LockConfiguration leaves what the vault holds in
 * place, since neither grants access. The settings are applied after the vault exists and before it is
 * recorded, so one that is refused removes the vault it was creating instead of leaving it behind.
 * The policy goes last, so a refused notification or lock leaves the policy the vault already holds
 * in force. A lock the vault already carries with the same retention bounds and mode is left alone,
 * since a second put would only move a compliance lock's date and, once that date has passed, the
 * service refuses it and every later update of the stack would fail.
 *
 * <p>An in-place update records the tags, and the policy and notification target it is about to write,
 * before it changes anything, so a failed stack update puts them back, the policy first. A vault the
 * update had to create again, because it was deleted outside the stack, is deleted again by that
 * rollback. A lock is not undone: a compliance lock cannot be removed once its grace period has passed.
 */
@ApplicationScoped
public class BackupVaultCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(BackupVaultCfnProvisioner.class);

    private static final String TYPE = "AWS::Backup::BackupVault";
    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final String ACCESS_POLICY = "AccessPolicy";
    private static final String NOTIFICATIONS = "Notifications";
    private static final String SNAPSHOT = CfnRollback.BACKUP_VAULT_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The Backup API's limit on a vault name. */
    private static final int VAULT_NAME_MAX = 50;

    private final BackupService backupService;

    @Inject
    public BackupVaultCfnProvisioner(BackupService backupService) {
        this.backupService = backupService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        String name = ctx.stablePhysicalName(ctx.resolveOptional(props, "BackupVaultName"),
                r.getLogicalId(), VAULT_NAME_MAX, false);
        String encryptionKeyArn = blankToNull(ctx.resolveOptional(props, "EncryptionKeyArn"));
        Map<String, String> tags = vaultTags(props, ctx);
        Settings settings = Settings.read(props, ctx);

        if (ctx.isUpdate()) {
            if (!ctx.reusesPriorEntity(name)) {
                throw replacementNotSupported("BackupVaultName");
            }
            BackupVault existing = findVault(name, ctx.region());
            if (existing != null) {
                // What the update does not change stays as the vault has it.
                settings = settings.without(property -> ctx.leaves(TYPE, props, property));
                if (ctx.leaves(TYPE, props, "BackupVaultTags")) {
                    tags = existing.getTags() == null ? Map.of() : Map.copyOf(existing.getTags());
                }
                rejectIfChanged("EncryptionKeyArn", existing.getEncryptionKeyArn(), encryptionKeyArn);
                if (!carriesLock(existing, settings)) {
                    requireLock(r, name, settings, ctx);
                }
                boolean policyRemoved = ctx.changes(TYPE, props).dropped().contains(ACCESS_POLICY);
                ObjectNode held = snapshot(existing, settings, tags, policyRemoved, ctx.region());
                r.getAttributes().put(SNAPSHOT, held.toString());
                if (held.has(NOTIFICATIONS)) {
                    ctx.undoneBy(r, held.get(NOTIFICATIONS).isNull() ? "backup:DeleteBackupVaultNotifications"
                            : "backup:PutBackupVaultNotifications", MAPPER.createObjectNode().put("BackupVaultName", name));
                }
                reconcileTags(existing, tags);
                applySettings(existing, settings, ctx.region(), true, policyRemoved);
                record(r, existing);
                return;
            }
        }
        ctx.requireCreate(r, props);
        requireLock(r, name, settings, ctx);
        BackupVault created = backupService.createBackupVault(name, encryptionKeyArn,
                UUID.randomUUID().toString(), tags, ctx.region());
        try {
            applySettings(created, settings, ctx.region(), false, false);
        } catch (RuntimeException e) {
            removeQuietly(created, ctx.region());
            throw e;
        }
        record(r, created);
        if (ctx.isUpdate()) {
            // The vault the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT);
        }
    }

    /** Requires what locking the vault as {@code settings} have it needs, before anything is written. */
    private static void requireLock(StackResource r, String name, Settings settings, ProvisionContext ctx) {
        if (!settings.locked()) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("BackupVaultName", name);
        if (settings.minRetentionDays() != null) {
            request.put("MinRetentionDays", settings.minRetentionDays());
        }
        if (settings.maxRetentionDays() != null) {
            request.put("MaxRetentionDays", settings.maxRetentionDays());
        }
        if (settings.changeableForDays() != null) {
            request.put("ChangeableForDays", settings.changeableForDays());
        }
        ctx.requireUpdateCall(r, "backup:PutBackupVaultLockConfiguration", request);
    }

    /**
     * Sends the template's notification target, lock and access policy to the vault, each only when
     * the template declares it, and deletes the access policy when {@code policyRemoved} says the
     * update took the property away. The policy is last, so a refused setting before it leaves the
     * policy the vault holds untouched.
     */
    private void applySettings(BackupVault vault, Settings settings, String region, boolean existing,
                               boolean policyRemoved) {
        String name = vault.getBackupVaultName();
        if (settings.notified()) {
            backupService.putBackupVaultNotifications(name, region, settings.snsTopicArn(), settings.events());
        }
        if (settings.locked() && !(existing && carriesLock(vault, settings))) {
            backupService.putBackupVaultLockConfiguration(name, region, settings.minRetentionDays(),
                    settings.maxRetentionDays(), settings.changeableForDays());
        }
        if (settings.accessPolicy() != null) {
            backupService.putBackupVaultAccessPolicy(name, region, settings.accessPolicy());
        } else if (policyRemoved) {
            backupService.deleteBackupVaultAccessPolicy(name, region);
        }
    }

    /**
     * What an in-place update is about to change: every tag key it manages with the value the vault holds,
     * and, only when the update writes them, the access policy and the notification target the vault holds
     * (JSON null for none), so a setting the update never touches is not put back.
     */
    private ObjectNode snapshot(BackupVault vault, Settings settings, Map<String, String> desired,
                                boolean policyRemoved, String region) {
        String name = vault.getBackupVaultName();
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("vaultName", name)
                .put("vaultArn", vault.getBackupVaultArn());
        Map<String, String> current = vault.getTags() == null ? Map.of() : new LinkedHashMap<>(vault.getTags());
        Set<String> managed = new HashSet<>(current.keySet());
        managed.addAll(desired.keySet());
        CfnRollback.putTagSnapshot(snapshot, managed, current);
        if (settings.accessPolicy() != null || policyRemoved) {
            String policy = heldPolicy(name, region);
            if (policy == null) {
                snapshot.putNull(ACCESS_POLICY);
            } else {
                snapshot.put(ACCESS_POLICY, policy);
            }
        }
        if (settings.notified()) {
            BackupVaultNotifications held = heldNotifications(name, region);
            if (held == null) {
                snapshot.putNull(NOTIFICATIONS);
            } else {
                ObjectNode target = snapshot.putObject(NOTIFICATIONS).put("SNSTopicArn", held.getSnsTopicArn());
                ArrayNode events = target.putArray("BackupVaultEvents");
                held.getBackupVaultEvents().forEach(events::add);
            }
        }
        return snapshot;
    }

    /** The access policy the vault holds, or null when it has none. */
    private String heldPolicy(String name, String region) {
        try {
            return backupService.getBackupVaultAccessPolicy(name, region);
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    /** The notification target the vault holds, or null when it has none. */
    private BackupVaultNotifications heldNotifications(String name, String region) {
        try {
            return backupService.getBackupVaultNotifications(name, region);
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    /** Whether the vault is already locked with these bounds and in the mode the template asks for. */
    private static boolean carriesLock(BackupVault vault, Settings settings) {
        return vault.isLocked()
                && Objects.equals(settings.minRetentionDays(), vault.getMinRetentionDays())
                && Objects.equals(settings.maxRetentionDays(), vault.getMaxRetentionDays())
                && (settings.changeableForDays() == null) == (vault.getLockDate() == null);
    }

    /**
     * What the template declares for the vault's access policy, notifications and lock. All of it is
     * read and type-checked before the vault is touched, so a malformed property is refused before a
     * vault is created or any setting is applied.
     */
    private record Settings(String accessPolicy, boolean notified, String snsTopicArn, List<String> events,
                            boolean locked, Long minRetentionDays, Long maxRetentionDays,
                            Long changeableForDays) {

        static Settings read(JsonNode props, ProvisionContext ctx) {
            String policy = declaredAccessPolicy(props, ctx);
            JsonNode notifications = settingNode(props, NOTIFICATIONS, ctx);
            JsonNode lock = settingNode(props, "LockConfiguration", ctx);
            List<String> events = notifications != null && notifications.has("BackupVaultEvents")
                    ? ctx.resolveStringList(notifications, "BackupVaultEvents") : null;
            String snsTopicArn = notifications == null ? null : ctx.resolveOptional(notifications, "SNSTopicArn");
            return new Settings(policy, notifications != null, snsTopicArn, events, lock != null,
                    lock == null ? null : days(lock, "MinRetentionDays", ctx),
                    lock == null ? null : days(lock, "MaxRetentionDays", ctx),
                    lock == null ? null : days(lock, "ChangeableForDays", ctx));
        }

        /** These settings without those of the properties {@code left}, as if the template had none. */
        Settings without(Predicate<String> left) {
            boolean noNotifications = left.test(NOTIFICATIONS);
            boolean noLock = left.test("LockConfiguration");
            return new Settings(left.test(ACCESS_POLICY) ? null : accessPolicy, notified && !noNotifications,
                    noNotifications ? null : snsTopicArn, noNotifications ? null : events, locked && !noLock,
                    noLock ? null : minRetentionDays, noLock ? null : maxRetentionDays,
                    noLock ? null : changeableForDays);
        }
    }

    /**
     * The template's AccessPolicy as JSON, or null when it has none. One that resolves to blank is
     * passed on as it is, so the vault's own check refuses it instead of the old policy staying
     * unchanged without a word.
     */
    private static String declaredAccessPolicy(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(ACCESS_POLICY)) {
            return null;
        }
        return ctx.engine().resolveJsonAttributeStrict(props.get(ACCESS_POLICY));
    }

    /** A declared object-valued property, resolved, or null when the template leaves it out. */
    private static JsonNode settingNode(JsonNode props, String property, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(property)) {
            return null;
        }
        JsonNode node = ctx.engine().resolveNode(props.get(property));
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        CfnPropertyTypes.requireType(property, node, JsonNodeType.OBJECT);
        return node;
    }

    private static Long days(JsonNode lock, String property, ProvisionContext ctx) {
        Integer value = ctx.resolveOptionalInt(lock, property);
        return value == null ? null : value.longValue();
    }

    /** Best effort: the failure being reported is the setting's, not this clean-up's. */
    private void removeQuietly(BackupVault vault, String region) {
        try {
            backupService.deleteBackupVault(vault.getBackupVaultName(), region);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not remove backup vault {0} after a refused setting", vault.getBackupVaultName());
        }
    }

    /**
     * Drives the vault's tags to the template's set. TagResource only adds, so a key the template
     * dropped has to be untagged explicitly.
     */
    private void reconcileTags(BackupVault vault, Map<String, String> desired) {
        Map<String, String> current = vault.getTags() == null ? Map.of() : vault.getTags();
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            backupService.untagResource(vault.getBackupVaultArn(), stale);
        }
        boolean changed = desired.entrySet().stream()
                .anyMatch(e -> !Objects.equals(current.get(e.getKey()), e.getValue()));
        if (changed) {
            backupService.tagResource(vault.getBackupVaultArn(), desired);
        }
    }

    private BackupVault findVault(String name, String region) {
        try {
            return backupService.describeBackupVault(name, region);
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Backup vault {0} from the previous provision is gone, creating it again", name);
            return null;
        }
    }

    /**
     * {@code BackupVaultTags} is a plain JSON object of key/value pairs, not the {@code [{Key, Value}]}
     * list most types use, so {@code ProvisionContext.resolveTags} does not apply. Values still go
     * through the engine so a {@code Ref} or {@code Fn::Sub} inside the map resolves.
     */
    private static Map<String, String> vaultTags(JsonNode props, ProvisionContext ctx) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (props == null || !props.hasNonNull("BackupVaultTags")) {
            return tags;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("BackupVaultTags"));
        if (resolved == null || !resolved.isObject()) {
            return tags;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = resolved.properties().iterator(); it.hasNext();) {
            Map.Entry<String, JsonNode> entry = it.next();
            String value = ctx.engine().resolve(entry.getValue());
            tags.put(entry.getKey(), value == null ? "" : value);
        }
        return tags;
    }

    private static void record(StackResource r, BackupVault vault) {
        r.setPhysicalId(vault.getBackupVaultName());
        r.getAttributes().put("BackupVaultName", vault.getBackupVaultName());
        r.getAttributes().put("BackupVaultArn", vault.getBackupVaultArn());
    }

    private static void rejectIfChanged(String property, String existing, String requested) {
        if (!Objects.equals(blankToNull(existing), blankToNull(requested))) {
            throw replacementNotSupported(property);
        }
    }

    private static AwsException replacementNotSupported(String property) {
        return new AwsException("ValidationError",
                "Updating " + property + " requires resource replacement, which is not supported.", 400);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * An update that failed after its snapshot may already have changed the vault, so the engine keeps
     * that attempt for {@link #rollbackUpdate} instead of putting the previous resource back over it.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT);
    }

    /**
     * Puts back what the update's snapshot holds: the policy first, since it decides who may act on the
     * vault, then the notification target and the tags. An update that recorded nothing changed nothing
     * in place. A vault the update created again is deleted instead, and one that is already gone is
     * taken as deleted; any other refusal, such as recovery points in it, fails the rollback. The
     * vault's lock is left as the update set it.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return true;
        }
        // A vault the update created because the prior one was gone is deleted again; one that is gone
        // by now has nothing left to delete, so the rollback goes on to name the prior vault again.
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT, "BackupVaultName",
                (createdName, createdRegion) -> delete(TYPE, createdName, createdRegion))) {
            return true;
        }
        String name = CfnRollback.snapshotText(snapshot, "vaultName");
        String arn = CfnRollback.snapshotText(snapshot, "vaultArn");
        String region = CfnRollback.snapshotText(snapshot, "region");
        if (snapshot.has(ACCESS_POLICY)) {
            String policy = CfnRollback.snapshotText(snapshot, ACCESS_POLICY);
            if (policy == null) {
                backupService.deleteBackupVaultAccessPolicy(name, region);
            } else {
                backupService.putBackupVaultAccessPolicy(name, region, policy);
            }
        }
        if (snapshot.has(NOTIFICATIONS)) {
            JsonNode held = snapshot.get(NOTIFICATIONS);
            if (held.isObject()) {
                List<String> events = new ArrayList<>();
                held.path("BackupVaultEvents").forEach(event -> events.add(JsonNodes.asText(event)));
                backupService.putBackupVaultNotifications(name, region, CfnRollback.snapshotText(held, "SNSTopicArn"),
                        events);
            } else {
                backupService.deleteBackupVaultNotifications(name, region);
            }
        }
        CfnRollback.reconcileTags(CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot),
                keys -> backupService.untagResource(arn, keys), tags -> backupService.tagResource(arn, tags));
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Without this the vault outlives its stack. A vault that still holds recovery points refuses to
     * go, as on AWS, and that failure is left to surface on the stack delete.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        CfnDeletes.safeDelete("backup vault", physicalId,
                () -> backupService.deleteBackupVault(physicalId, region), NOT_FOUND);
    }
}
