package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

/** Provisions {@code AWS::KMS::Key} and {@code AWS::KMS::Alias}. */
@ApplicationScoped
public class KmsCfnProvisioner implements CfnResourceProvisioner {

    private static final String KEY = "AWS::KMS::Key";
    private static final String ALIAS = "AWS::KMS::Alias";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT_ATTR = CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR;
    private static final String ALIAS_SNAPSHOT_ATTR = CfnRollback.KMS_ALIAS_UPDATE_SNAPSHOT_ATTR;
    /** The tag keys the template that provisioned the key set, resolved then: the next update drops the ones it omits. */
    static final String TAG_KEYS_ATTR = "__FlociKmsTagKeys";
    /**
     * The properties AWS refuses to change on an existing key: the update request fails whatever
     * UpdateReplacePolicy says, so a changed one never replaces the key.
     */
    private static final List<String> IMMUTABLE = List.of("KeySpec", "KeyUsage", "MultiRegion", "Origin");
    private static final String PENDING_IMPORT = "PendingImport";
    private static final String PENDING_DELETION = "PendingDeletion";
    /** The template's PendingWindowInDays: the waiting period of the key once it leaves the stack. */
    private static final String PENDING_WINDOW_ATTR = "__FlociKmsPendingWindow";
    /** KMS's shortest deletion window, used to retire a key a failed create or update left behind. */
    private static final int MIN_DELETION_WINDOW_DAYS = 7;

    private final KmsService kmsService;

    public KmsCfnProvisioner(KmsService kmsService) {
        this.kmsService = kmsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(KEY, ALIAS);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return ALIAS.equals(resourceType)
                ? properties.identifying(id -> kmsService.listAliases(region).stream()
                        .anyMatch(alias -> id.getFirst().equals(alias.getAliasName()))) : Optional.empty();
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case KEY -> provisionKey(r, props, ctx);
            case ALIAS -> provisionAlias(r, props, ctx);
            default -> throw new IllegalStateException(
                    "KmsCfnProvisioner cannot provision " + r.getResourceType());
        }
    }

    private void provisionKey(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names
        // no key, so the key is created as on a first deploy.
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        KmsKey existing = ctx.isUpdate() && !stub ? liveKey(ctx.priorPhysicalId(), ctx.region()) : null;
        if (existing != null) {
            updateInPlace(r, props, ctx, existing);
            return;
        }
        ctx.requireCreate(r, props);
        createKey(r, props, ctx);
        if (ctx.isUpdate() && !stub) {
            // The key the update started from is gone, so this one is the update's to undo. A stub
            // never named a key, and LeafCfnProvisionerTest pins the attributes of that case.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
    }

    /** Creates the key with the properties its create call takes, then applies Enabled and the rotation settings. */
    private void createKey(StackResource r, JsonNode props, ProvisionContext ctx) {
        // Unstripped: createKey reads the reserved override-id tag, then drops it.
        Map<String, String> tags = parseCfnTags(props != null ? props.get("Tags") : null, ctx);
        boolean multiRegion = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "MultiRegion"));
        String origin = ctx.resolveOptional(props, "Origin");
        String description = ctx.resolveOptional(props, "Description");
        String usage = ctx.resolveOptional(props, "KeyUsage");
        String spec = ctx.resolveOptional(props, "KeySpec");
        String policy = keyPolicy(props, ctx);
        Boolean rotation = ctx.resolveOptionalBoolean(props, "EnableKeyRotation");
        // Resolved with the rest, before the key is stored: an invalid value must not leave a key behind.
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        Integer rotationPeriod = rotationPeriod(props, ctx);
        Integer pendingWindow = pendingWindow(props, ctx);
        KmsService.GrantCaller caller = lockoutCaller(props, ctx);
        KmsKey key = kmsService.createKey(description, usage, spec, policy, tags, origin, multiRegion, ctx.region(),
                caller);
        String keyId = key.getKeyId();
        r.setPhysicalId(keyId);
        r.getAttributes().put("Arn", key.getArn());
        r.getAttributes().put("KeyId", keyId);
        recordPendingWindow(r, pendingWindow);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, ReservedTags.stripReservedTags(tags));
        boolean rotates = Boolean.TRUE.equals(rotation);
        // A key imported later (Origin EXTERNAL) starts disabled, which is what Enabled false asks for.
        boolean disables = Boolean.FALSE.equals(enabled) && key.isEnabled();
        // A step that fails after the key is stored schedules it for deletion: a key cannot be removed outright.
        CfnRollback.guarded(r, ctx, true,
                () -> kmsService.scheduleKeyDeletion(keyId, MIN_DELETION_WINDOW_DAYS, ctx.region()),
                () -> { }, () -> {
                    requireSwitches(r, ctx, keyId, rotates, rotationPeriod, disables);
                    if (rotates) {
                        kmsService.enableKeyRotation(keyId, rotationPeriod, ctx.region());
                    }
                    if (disables) {
                        kmsService.disableKey(keyId, ctx.region());
                    }
                });
    }

    /**
     * Requires the requests CreateKey leaves to be made for the new key. Its own policy decides them too, "Required
     * permissions: kms:EnableKeyRotation (key policy)", so they are asked for once the key is there to have it.
     */
    private static void requireSwitches(StackResource r, ProvisionContext ctx, String keyId, boolean rotates,
                                        Integer rotationPeriod, boolean disables) {
        if (rotates) {
            ObjectNode request = JsonNodeFactory.instance.objectNode().put("KeyId", keyId);
            if (rotationPeriod != null) {
                request.put("RotationPeriodInDays", rotationPeriod);
            }
            ctx.requireUpdateCall(r, "kms:EnableKeyRotation", request);
        }
        if (disables) {
            requireDisable(r, ctx, keyId);
        }
    }

    static void requireDisable(StackResource r, ProvisionContext ctx, String keyId) {
        ctx.requireUpdateCall(r, "kms:DisableKey", JsonNodeFactory.instance.objectNode().put("KeyId", keyId));
    }

    /**
     * Who the template's key policy must leave able to PutKeyPolicy ({@code KmsPolicyLockout}): the principal the
     * stack operation runs as, and the account's root. Null when the template sets
     * {@code BypassPolicyLockoutSafetyCheck}, which skips the check as it does on CreateKey and PutKeyPolicy.
     */
    private KmsService.GrantCaller lockoutCaller(JsonNode props, ProvisionContext ctx) {
        if (Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "BypassPolicyLockoutSafetyCheck"))) {
            return null;
        }
        return operationCaller(kmsService, ctx);
    }

    /** The principal the stack operation runs as, with the account's root. */
    static KmsService.GrantCaller operationCaller(KmsService kmsService, ProvisionContext ctx) {
        List<String> principals = new ArrayList<>();
        ctx.executionIdentity().ifPresent(identity -> {
            if (identity.caller() != null) {
                for (String arn : List.of(Objects.toString(identity.caller().callerArn(), ""),
                        Objects.toString(identity.caller().principalArn(), ""))) {
                    if (!arn.isEmpty() && !principals.contains(arn)) {
                        principals.add(arn);
                    }
                }
            }
        });
        return kmsService.callerOf(principals);
    }

    private static Integer pendingWindow(JsonNode props, ProvisionContext ctx) {
        Integer window = ctx.resolveOptionalInt(props, "PendingWindowInDays");
        return window == null ? null : KmsService.pendingWindowInDays(window);
    }

    private static void recordPendingWindow(StackResource r, Integer window) {
        if (window == null) {
            r.getAttributes().remove(PENDING_WINDOW_ATTR);
        } else {
            r.getAttributes().put(PENDING_WINDOW_ATTR, window.toString());
        }
    }

    /** The template's KeyPolicy as JSON, or null when it has none. */
    /** The template's RotationPeriodInDays, or null: one outside KMS's range is refused, rotation on or off. */
    private static Integer rotationPeriod(JsonNode props, ProvisionContext ctx) {
        Integer period = ctx.resolveOptionalInt(props, "RotationPeriodInDays");
        KmsService.requireRotationPeriodInRange(period);
        return period;
    }

    /** The template's KeyPolicy as JSON, or null when it has none, which keeps the key's current policy. */
    private static String keyPolicy(JsonNode props, ProvisionContext ctx) {
        String policy = props == null ? null : ctx.engine().resolveJsonAttributeStrict(props.path("KeyPolicy"));
        return policy == null || policy.isBlank() ? null : policy;
    }

    /** The key an update starts from, or null when it is gone and the update creates one. */
    private KmsKey liveKey(String keyId, String region) {
        try {
            return kmsService.describeKey(keyId, region);
        } catch (AwsException e) {
            if ("NotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /**
     * The update AWS makes: the mutable properties go through the calls KMS offers for them and the
     * key keeps its id. KeySpec, KeyUsage, MultiRegion and Origin cannot change on an existing key,
     * so an update that changes one fails before anything is written.
     */
    private void updateInPlace(StackResource r, JsonNode props, ProvisionContext ctx, KmsKey key) {
        // CloudFormation's handler finds a key scheduled for deletion gone: every update of one, whatever it changes,
        // fails NotFound (measured in us-east-1) before it writes anything, and the stack rolls
        // back with the key's policy and tags as they were.
        if (PENDING_DELETION.equals(key.getKeyState())) {
            throw new AwsException("NotFound", "Resource of type '" + KEY + "' with identifier '" + key.getKeyId()
                    + "' was not found.", 404);
        }
        PropertyChanges changes = ctx.changes(KEY, props);
        for (String name : IMMUTABLE) {
            PropertyChanges.Kind kind = changes.kindOf(name);
            if (kind == null || kind == PropertyChanges.Kind.UNCHANGED || sameAsLive(name, key, props, ctx)) {
                continue;
            }
            throw new AwsException("ValidationError", "Update of " + name + " on " + KEY + " "
                    + r.getLogicalId() + " is not allowed: a KMS key cannot change its " + name
                    + " after it is created.", 400);
        }
        String keyId = key.getKeyId();
        String region = ctx.region();
        // A property the template drops goes back to its create default; one it never declared, or that this update
        // leaves, keeps the value set outside the stack (null: leave as is). Each has an action of its own, which
        // is required for the ones that change only.
        Set<String> dropped = changes.dropped();
        Predicate<String> left = property -> ctx.leaves(KEY, props, property);
        String description = left.test("Description") ? null : ctx.resolveOptional(props, "Description");
        if (description == null && dropped.contains("Description")) {
            description = "";
        }
        Boolean enabled = left.test("Enabled") ? null : ctx.resolveOptionalBoolean(props, "Enabled");
        if (enabled == null && dropped.contains("Enabled")) {
            // A key waiting for its key material keeps its state.
            enabled = PENDING_IMPORT.equals(key.getKeyState()) ? key.isEnabled() : Boolean.TRUE;
        }
        Boolean rotation = ctx.resolveOptionalBoolean(props, "EnableKeyRotation");
        if (rotation == null && dropped.contains("EnableKeyRotation")) {
            rotation = Boolean.FALSE;
        }
        Integer rotationPeriod = rotationPeriod(props, ctx);
        if (rotationPeriod == null && dropped.contains("RotationPeriodInDays")) {
            rotationPeriod = KmsService.DEFAULT_ROTATION_PERIOD_DAYS;
        }
        // One request sets both: another period turns on again the rotation that the template has.
        if (left.test("EnableKeyRotation")
                && (left.test("RotationPeriodInDays") || Boolean.FALSE.equals(rotation))) {
            rotation = null;
            rotationPeriod = null;
        }
        Integer pendingWindow = pendingWindow(props, ctx);
        Map<String, String> requestedTags = parseCfnTags(props != null ? props.get("Tags") : null, ctx);
        String overrideId = ReservedTags.extractOverrideKeyId(requestedTags);
        if (overrideId != null && !overrideId.equals(keyId)) {
            throw new AwsException("ValidationError", "The key ID override cannot be changed.", 400);
        }
        // The retained override is the key's own identity; any other reserved tag only means something at creation.
        Map<String, String> desiredTags = new HashMap<>(requestedTags);
        desiredTags.remove(ReservedTags.OVERRIDE_ID_KEY);
        ReservedTags.rejectReservedTagsOnUpdate(desiredTags);
        // Only the keys the previous template or this one sets are the stack's to change or drop.
        Set<String> priorTagKeys = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Set<String> managedTagKeys = new TreeSet<>(priorTagKeys);
        managedTagKeys.addAll(desiredTags.keySet());
        boolean leavesTags = left.test("Tags");
        // Resolved before the snapshot: a template that cannot be read changes nothing.
        String declaredPolicy = left.test("KeyPolicy") ? null : keyPolicy(props, ctx);
        KmsService.GrantCaller caller = lockoutCaller(props, ctx);
        // AWS's KMS resource provider defaults both models before comparing their policies.
        // Removing a managed policy restores the account default; omission in both models leaves live drift alone.
        String policy = declaredPolicy == null && dropped.contains("KeyPolicy")
                ? kmsService.buildDefaultKeyPolicy() : declaredPolicy;
        ObjectNode snapshot = put(MAPPER.createObjectNode().put("keyId", keyId).put("region", region), key);
        snapshot.put("pendingWindow", r.getAttributes().get(PENDING_WINDOW_ATTR));
        Ec2Tags.snapshotOwned(snapshot, priorTagKeys, desiredTags, key.getTags(), r.getAttributes().get(TAG_KEYS_ATTR));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.setPhysicalId(keyId);
        r.getAttributes().put("Arn", key.getArn());
        r.getAttributes().put("KeyId", keyId);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        String finalDescription = description;
        Boolean finalEnabled = enabled;
        Boolean finalRotation = rotation;
        Integer finalRotationPeriod = rotationPeriod;
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(snapshot), () ->
                converge(key, finalDescription, policy, finalEnabled, finalRotation, finalRotationPeriod,
                        leavesTags ? Map.of() : ctx.givenTags(r, desiredTags),
                        leavesTags ? Set.of() : MovedTags.dropped(priorTagKeys, desiredTags), region, caller));
        recordPendingWindow(r, pendingWindow);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
    }

    /**
     * Drives {@code key} to the given state, calling only what differs: the one path both an update
     * and its rollback take. A null {@code description}, {@code policy}, {@code enabled},
     * {@code rotation} or {@code period} leaves that setting as it is, and a period applies only while rotation is on;
     * only {@code managedTagKeys} absent from {@code tags} are removed, so a tag added outside the stack stays. A
     * {@code caller} makes the policy change refuse a policy that would lock it out; a rollback passes none, as it
     * restores what the key held.
     */
    private void converge(KmsKey key, String description, String policy, Boolean wantEnabled, Boolean wantRotation,
                          Integer wantPeriod, Map<String, String> tags, Collection<String> managedTagKeys,
                          String region, KmsService.GrantCaller caller) {
        String keyId = key.getKeyId();
        // Read before the first call: the service may change the stored key object in place.
        boolean enabledNow = key.isEnabled();
        boolean rotationNow = key.isKeyRotationEnabled();
        int periodNow = rotationPeriodOf(key);
        String descriptionNow = key.getDescription();
        String policyNow = key.getPolicy();
        boolean enabled = wantEnabled == null ? enabledNow : wantEnabled;
        boolean rotation = wantRotation == null ? rotationNow : wantRotation;
        if (description != null && !Objects.equals(description, descriptionNow)) {
            kmsService.updateKeyDescription(keyId, description, region);
        }
        if (policy != null && !policy.equals(policyNow)) {
            kmsService.putKeyPolicy(keyId, policy, region, caller);
        }
        // Rotation changes need an enabled key: enable first, and disable only after rotation is set.
        if (enabled && !enabledNow) {
            kmsService.enableKey(keyId, region);
        }
        boolean periodDiffers = wantPeriod != null && wantPeriod != periodNow;
        if (rotation && (!rotationNow || periodDiffers)) {
            kmsService.enableKeyRotation(keyId, wantPeriod, region);
        } else if (!rotation && rotationNow) {
            kmsService.disableKeyRotation(keyId, region);
        }
        if (!enabled && enabledNow) {
            kmsService.disableKey(keyId, region);
        }
        CfnRollback.reconcileTags(managedTagKeys, tags, dropped -> kmsService.untagResource(keyId, dropped, region),
                added -> kmsService.tagResource(keyId, added, region));
    }

    /** A key without rotation, or from before it kept the period, has none: rotation then starts with the default. */
    private static int rotationPeriodOf(KmsKey key) {
        return key.getRotationPeriodInDays() == null
                ? KmsService.DEFAULT_ROTATION_PERIOD_DAYS : key.getRotationPeriodInDays();
    }

    /**
     * Whether the requested value of an immutable property is the one the key has. An absent value
     * names the property's default (KeySpec SYMMETRIC_DEFAULT, KeyUsage ENCRYPT_DECRYPT, MultiRegion
     * false, Origin AWS_KMS), so adding or dropping a default is not a change.
     */
    private static boolean sameAsLive(String name, KmsKey key, JsonNode props, ProvisionContext ctx) {
        return switch (name) {
            // A key stored before these fields existed holds null, which means the default.
            case "KeySpec" -> orDefault(key.getKeySpec() == null ? null : key.getKeySpec().name(),
                    "SYMMETRIC_DEFAULT").equalsIgnoreCase(
                    orDefault(ctx.resolveOptional(props, "KeySpec"), "SYMMETRIC_DEFAULT"));
            case "KeyUsage" -> orDefault(key.getKeyUsage() == null ? null : key.getKeyUsage().name(),
                    "ENCRYPT_DECRYPT").equalsIgnoreCase(
                    orDefault(ctx.resolveOptional(props, "KeyUsage"), "ENCRYPT_DECRYPT"));
            case "MultiRegion" -> Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "MultiRegion"))
                    == key.isMultiRegion();
            case "Origin" -> orDefault(ctx.resolveOptional(props, "Origin"), "AWS_KMS").equals(orDefault(key.getOrigin(), "AWS_KMS"));
            default -> false;
        };
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private void restore(JsonNode snapshot) {
        String keyId = JsonNodes.asText(snapshot.path("keyId"));
        String region = JsonNodes.asText(snapshot.path("region"));
        if (CfnRollback.takeTagsAlone(snapshot)) {
            CfnRollback.reconcileTags(Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot),
                    dropped -> kmsService.untagResource(keyId, dropped, region),
                    added -> kmsService.tagResource(keyId, added, region));
            return;
        }
        String description = CfnRollback.snapshotText(snapshot, "description");
        converge(kmsService.describeKey(keyId, region), description == null ? "" : description,
                CfnRollback.snapshotText(snapshot, "policy"), JsonNodes.asBoolean(snapshot.path("enabled"), false),
                JsonNodes.asBoolean(snapshot.path("rotation"), false), snapshotPeriod(snapshot),
                CfnRollback.snapshotTags(snapshot),
                Ec2Tags.touchedKeys(snapshot), region, null);
    }

    private static Integer snapshotPeriod(JsonNode snapshot) {
        JsonNode period = snapshot.path("rotationPeriod");
        return period.isNumber() ? period.intValue() : null;
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return KEY.equals(resource.getResourceType()) ? ChangedMembers.now(resource, SNAPSHOT_ATTR, before ->
                before.has("policy") ? put(before, kmsService.describeKey(CfnRollback.snapshotText(before, "keyId"),
                        CfnRollback.snapshotText(before, "region"))) : before) : Map.of();
    }

    private static ObjectNode put(ObjectNode snapshot, KmsKey key) {
        return snapshot.put("description", key.getDescription()).put("policy", key.getPolicy())
                .put("enabled", key.isEnabled()).put("rotation", key.isKeyRotationEnabled())
                .put("rotationPeriod", rotationPeriodOf(key));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ALIAS.equals(resource.getResourceType())) {
            return rollbackAlias(resource);
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        // A key the update created because the prior one was gone is scheduled for deletion instead.
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, "KeyId",
                (createdId, region) -> kmsService.scheduleKeyDeletion(createdId, MIN_DELETION_WINDOW_DAYS, region))) {
            resource.getAttributes().remove("Arn");
            return true;
        }
        // Spent only once the restore succeeded: one that throws leaves it for the next attempt.
        restore(snapshot);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        String pendingWindow = CfnRollback.snapshotText(snapshot, "pendingWindow");
        recordPendingWindow(resource, pendingWindow == null ? null : Integer.valueOf(pendingWindow));
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(ALIAS_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::deleteDisplaced);
    }

    /**
     * The engine restores the previous resource after a failed update and drops the attempt's attributes. An undo
     * that failed keeps its snapshot, which goes to the restored resource so a ContinueUpdateRollback restores the
     * key's settings again instead of finding nothing to undo.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(ALIAS_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    private void deleteDisplaced(String resourceType, String physicalId, String region) {
        if (KEY.equals(resourceType)) {
            scheduleDeletion(physicalId, MIN_DELETION_WINDOW_DAYS, region);
        } else if (ALIAS.equals(resourceType)) {
            deleteAlias(physicalId, region);
        } else {
            delete(resourceType, physicalId, region);
        }
    }

    /** An alias another step already removed is as good as deleted. */
    private void deleteAlias(String aliasName, String region) {
        CfnDeletes.safeDelete("KMS alias", aliasName, () -> kmsService.deleteAlias(aliasName, region),
                "NotFoundException");
    }

    /**
     * Creates the alias, or points it at its new target where an update keeps its name, through the KMS operation
     * CloudFormation calls, whose request is checked as KMS checks it for an alias in a member that takes none: the
     * properties of the resource are that request's members.
     */
    private void provisionAlias(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(ALIAS_SNAPSHOT_ATTR);
        String aliasName = ctx.resolveOptional(props, "AliasName");
        String targetKeyId = ctx.resolveOptional(props, "TargetKeyId");
        ObjectNode snapshot = null;
        if (aliasName != null && targetKeyId != null) {
            boolean retarget = ctx.isUpdate() && aliasName.equals(ctx.priorPhysicalId());
            KmsService.refuseAliases(retarget ? "UpdateAlias" : "CreateAlias",
                    member -> ctx.resolveOptional(props, member));
            if (retarget) {
                // The alias keeps its name, so the stack already owns it: a changed TargetKeyId
                // repoints it in place. CreateAlias refuses a name that exists.
                String previousTarget = kmsService.updateAlias(aliasName, targetKeyId, ctx.region());
                snapshot = MAPPER.createObjectNode().put("region", ctx.region()).put("aliasName", aliasName)
                        .put("previousTargetKeyId", previousTarget);
            } else {
                kmsService.createAlias(aliasName, targetKeyId, ctx.region());
                if (ctx.isUpdate()) {
                    // The alias the stack held under its old name is still there: only this one is the update's.
                    // The engine lists the old one as displaced, and deletes it once the update commits.
                    snapshot = MAPPER.createObjectNode().put("region", ctx.region()).put("createdAlias", aliasName)
                            .put("priorAliasName", ctx.priorPhysicalId());
                }
            }
        }
        r.setPhysicalId(aliasName != null
                ? aliasName
                : KmsResourceType.ALIAS.resource("cfn-" + UUID.randomUUID().toString().substring(0, 8)));
        if (snapshot != null) {
            r.getAttributes().put(ALIAS_SNAPSHOT_ATTR, snapshot.toString());
        }
    }

    /**
     * Puts the alias name back on the key it named before the update, or removes the alias the update created under
     * a new name. The snapshot is spent once that worked: a rollback that throws leaves it for the next attempt, which
     * finds the alias already moved and changes nothing more.
     */
    private boolean rollbackAlias(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, ALIAS_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        String created = CfnRollback.snapshotText(snapshot, "createdAlias");
        if (created != null && created.equals(ReplacementCleanup.rollbackDeletes(resource))) {
            resource.getAttributes().remove(ALIAS_SNAPSHOT_ATTR);
            return ReplacementCleanup.rollback(resource, (type, aliasName, in) -> deleteAlias(aliasName, in));
        }
        if (created != null) {
            deleteAlias(created, region);
            String prior = CfnRollback.snapshotText(snapshot, "priorAliasName");
            if (prior != null) {
                resource.setPhysicalId(prior);
            }
            // The resource names the old alias again, so this only drops the record that old alias was
            // displaced: a record left behind would list the alias the stack holds as owed a delete.
            ReplacementCleanup.rollback(resource, this::delete);
        } else {
            kmsService.updateAlias(CfnRollback.snapshotText(snapshot, "aliasName"),
                    CfnRollback.snapshotText(snapshot, "previousTargetKeyId"), region);
        }
        resource.getAttributes().remove(ALIAS_SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (ALIAS.equals(resourceType)) {
            kmsService.deleteAlias(physicalId, region);
        } else {
            scheduleDeletion(physicalId, KmsService.pendingWindowInDays(null), region);
        }
    }

    /** A key that leaves its stack waits for the template's PendingWindowInDays before KMS deletes it. */
    @Override
    public void delete(StackResource resource, String region) {
        String window = resource.getAttributes().get(PENDING_WINDOW_ATTR);
        if (window == null) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        } else {
            scheduleDeletion(resource.getPhysicalId(), Integer.parseInt(window), region);
        }
    }

    private void scheduleDeletion(String keyId, int windowInDays, String region) {
        // ScheduleKeyDeletion only raises KMSInvalidStateException for a key already pending deletion.
        CfnDeletes.safeDelete("KMS key", keyId,
                () -> kmsService.scheduleKeyDeletion(keyId, windowInDays, region),
                "NotFoundException", "KMSInvalidStateException");
    }

    /**
     * Kept rather than delegating to {@link ProvisionContext#resolveTags}, which is not
     * equivalent: it skips a blank key this keeps and orders entries by insertion rather than hash.
     */
    private Map<String, String> parseCfnTags(JsonNode tagsNode, ProvisionContext ctx) {
        tagsNode = ctx.engine().resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = ctx.engine().resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }
}
