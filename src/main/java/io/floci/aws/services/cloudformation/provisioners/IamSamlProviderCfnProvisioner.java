package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.SAMLProviderService;
import io.floci.aws.services.iam.SAMLProviderService.EncryptionChange;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.SAMLProvider;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::IAM::SAMLProvider}, whose metadata says whose assertions a role that trusts it takes: each
 * request needs the permission it needs when it is made directly, and finds only a provider of the caller's account.
 * {@code Ref} and {@code Arn} are the provider's ARN. A property an update's template leaves out stays as it is. A
 * change of {@code AddPrivateKey} or {@code RemovePrivateKey} replaces the provider, as its schema has it.
 */
@ApplicationScoped
public class IamSamlProviderCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::SAMLProvider";
    private static final String SNAPSHOT_ATTR = "__FlociIamSamlProviderUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociIamSamlProviderTagKeys";
    private static final int NAME_MAX = 128;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SAMLProviderService providers;
    private final CfnResourceAccess access;
    private final RegionResolver regionResolver;
    private final SsoAdminService identityCenter;

    @Inject
    public IamSamlProviderCfnProvisioner(SAMLProviderService providers, CfnResourceAccess access,
                                         RegionResolver regionResolver, SsoAdminService identityCenter) {
        this.providers = providers;
        this.access = access;
        this.regionResolver = regionResolver;
        this.identityCenter = identityCenter;
    }

    /** What a stack decides of a provider besides its name and tags; null is what is left as it is. */
    private record Settings(String metadata, ContextProvider context, String instanceArn, String encryptionMode) {

        static Settings of(SAMLProvider provider) {
            return new Settings(provider.getMetadataDocument(), provider.getContextProvider(),
                    provider.getIdentityCenterInstanceArn(), provider.requiresEncryption() ? "Required" : "Allowed");
        }

        /** These settings, with those of {@code held} for what the template does not give. */
        Settings over(Settings held) {
            return new Settings(metadata == null ? held.metadata : metadata, context == null ? held.context : context,
                    instanceArn == null ? held.instanceArn : instanceArn,
                    encryptionMode == null ? held.encryptionMode : encryptionMode);
        }
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (update) {
            // What the update leaves is not written again: it may have been changed outside the stack since.
            update(r, settings(ctx.written(TYPE, props), ctx), tags, ctx);
        } else {
            String name = ctx.resolveOptional(props, "Name");
            create(r, name == null ? ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false) : name,
                    settings(props, ctx), ctx.resolveOptional(props, "AddPrivateKey"), tags, ctx);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    private static Settings settings(JsonNode props, ProvisionContext ctx) {
        return new Settings(ctx.resolveOptional(props, "SamlMetadataDocument"),
                IamOidcProviderCfnProvisioner.isGiven(props, "ContextProvider", ctx)
                        ? IamOidcProviderCfnProvisioner.context(
                                ctx.engine().resolvePropertyShape(props.get("ContextProvider")), ctx) : null,
                ctx.resolveOptionalLimit(props, "IdentityCenterInstanceArn", TYPE),
                ctx.resolveOptional(props, "AssertionEncryptionMode"));
    }

    private void create(StackResource r, String name, Settings settings, String privateKey, Map<String, String> tags,
                        ProvisionContext ctx) {
        // Without the private key: no condition reads it.
        Map<String, String> request = CfnIam.form("Name", name, "SAMLMetadataDocument", settings.metadata(),
                "IdentityCenterInstanceArn", settings.instanceArn(),
                "AssertionEncryptionMode", settings.encryptionMode());
        CfnIam.putContextProvider(request, settings.context());
        CfnIam.putCheckedTags("CreateSAMLProvider", request, tags);
        access.requireIam("iam:CreateSAMLProvider", request);
        publish(r, providers.create(AwsRegions.partitionFor(ctx.region()), ctx.accountId(), name, settings.metadata(),
                tags, settings.context(), settings.instanceArn(),
                new EncryptionChange(settings.encryptionMode(), privateKey, null)), ctx.accountId());
    }

    private void update(StackResource r, Settings written, Map<String, String> tags, ProvisionContext ctx) {
        String arn = ctx.priorPhysicalId();
        if (!tags.isEmpty()) {
            CfnIam.putCheckedTags("TagSAMLProvider", CfnIam.form("SAMLProviderArn", arn), tags);
        }
        SAMLProvider held = providers.getForAccount(ctx.accountId(), arn);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Set<String> managed = ctx.leavesTags(r) ? Set.of() : Ec2Tags.touched(owned, tags);
        ObjectNode snapshot = put(MAPPER.createObjectNode(), Settings.of(held));
        CfnRollback.putTagSnapshot(snapshot, managed, held.getTags());
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r, snapshot),
                () -> settle(r, arn, written.over(Settings.of(held)), MovedTags.dropped(managed, tags),
                        ctx.givenTags(r, CfnRollback.valuesOf(tags, managed))));
    }

    private static ObjectNode put(ObjectNode snapshot, Settings held) {
        snapshot.put("metadata", held.metadata()).put("instanceArn", held.instanceArn())
                .put("encryptionMode", held.encryptionMode());
        return snapshot.set("context", MAPPER.valueToTree(held.context()));
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> put(before, Settings.of(
                providers.getForAccount(regionResolver.getAccountId(), resource.getPhysicalId()))));
    }

    private void restore(StackResource r, JsonNode snapshot) {
        Settings now = Settings.of(providers.getForAccount(regionResolver.getAccountId(), r.getPhysicalId()));
        JsonNode context = snapshot.path("context");
        // A snapshot of an earlier version has the metadata alone, which was all that such an update changed.
        Settings held = CfnRollback.takeTagsAlone(snapshot) ? now
                : new Settings(CfnRollback.snapshotText(snapshot, "metadata"),
                        context.isMissingNode() ? now.context()
                                : context.isObject() ? MAPPER.treeToValue(context, ContextProvider.class) : null,
                        snapshot.has("instanceArn") ? CfnRollback.snapshotText(snapshot, "instanceArn")
                                : now.instanceArn(),
                        snapshot.has("encryptionMode") ? CfnRollback.snapshotText(snapshot, "encryptionMode")
                                : now.encryptionMode());
        settle(r, r.getPhysicalId(), held, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
    }

    /** Gives the provider these tags and settings, without metadata where it has none of a document. */
    private void settle(StackResource r, String arn, Settings desired, Collection<String> managedTags,
                        Map<String, String> tags) {
        String account = regionResolver.getAccountId();
        SAMLProvider held = providers.getForAccount(account, arn);
        CfnRollback.reconcileTags(held.getTags(), managedTags, tags, keys -> untag(account, arn, keys),
                changed -> tag(account, arn, changed));
        if (desired.metadata() != null && !desired.metadata().equals(held.getMetadataDocument())) {
            access.requireIam("iam:UpdateSAMLProvider",
                    CfnIam.form("SAMLProviderArn", arn, "SAMLMetadataDocument", desired.metadata()));
            providers.update(account, arn, desired.metadata());
        }
        if (!desired.encryptionMode().equals(Settings.of(held).encryptionMode())) {
            access.requireIam("iam:UpdateSAMLProvider", CfnIam.form("SAMLProviderArn", arn,
                    "AssertionEncryptionMode", desired.encryptionMode()));
            providers.update(account, arn, null, null, null, false, false,
                    new EncryptionChange(desired.encryptionMode(), null, null));
        }
        // An Identity Center instance needs the context provider, so it goes first and comes last.
        if (desired.instanceArn() == null && held.getIdentityCenterInstanceArn() != null) {
            associate(account, arn, null);
        }
        if (!MAPPER.valueToTree(desired.context()).equals(MAPPER.valueToTree(held.getContextProvider()))) {
            propagate(account, arn, desired.context());
        }
        if (desired.instanceArn() != null && !desired.instanceArn().equals(held.getIdentityCenterInstanceArn())) {
            associate(account, arn, desired.instanceArn());
        }
        publish(r, providers.getForAccount(account, arn), account);
    }

    /** Sets the context provider, or with {@code null} takes it off the provider. */
    private void propagate(String account, String arn, ContextProvider context) {
        Map<String, String> request = CfnIam.form("SAMLProviderArn", arn,
                "RemoveContextProvider", context == null ? "true" : null);
        CfnIam.putContextProvider(request, context);
        access.requireIam("iam:UpdateSAMLProvider", request);
        providers.update(account, arn, null, context, null, context == null, false, EncryptionChange.NONE);
    }

    /** Associates the IAM Identity Center instance, or with {@code null} ends the association there is. */
    private void associate(String account, String arn, String instanceArn) {
        access.requireIam("iam:UpdateSAMLProvider", CfnIam.form("SAMLProviderArn", arn,
                "IdentityCenterInstanceArn", instanceArn,
                "RemoveIdentityCenterInstance", instanceArn == null ? "true" : null));
        providers.update(account, arn, null, null, instanceArn, false, instanceArn == null, EncryptionChange.NONE);
    }

    private void tag(String account, String arn, Map<String, String> tags) {
        Map<String, String> request = CfnIam.form("SAMLProviderArn", arn);
        CfnIam.putTags(request, tags);
        access.requireIam("iam:TagSAMLProvider", request);
        providers.tag(account, arn, tags);
    }

    private void untag(String account, String arn, List<String> keys) {
        Map<String, String> request = CfnIam.form("SAMLProviderArn", arn);
        CfnIam.putTagKeys(request, keys);
        access.requireIam("iam:UntagSAMLProvider", request);
        providers.untag(account, arn, keys);
    }

    private void publish(StackResource r, SAMLProvider provider, String account) {
        r.setPhysicalId(provider.getArn());
        r.getAttributes().put("Arn", provider.getArn());
        if (provider.getUuid() != null) {
            r.getAttributes().put("SamlProviderUUID", provider.getUuid());
        }
        r.getAttributes().remove("IdentityStoreArn");
        // Asking makes an account's default Identity Center instance.
        if (provider.getIdentityCenterInstanceArn() != null) {
            identityCenter.resolveIdentityStoreArn(account, provider.getIdentityCenterInstanceArn())
                    .ifPresent(store -> r.getAttributes().put("IdentityStoreArn", store));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String account = regionResolver.getAccountId();
        CfnDeletes.safeDelete("SAML provider", physicalId, () -> {
            providers.getForAccount(account, physicalId);
            access.requireIam("iam:DeleteSAMLProvider", CfnIam.form("SAMLProviderArn", physicalId));
            providers.delete(account, physicalId);
        }, "NoSuchEntity");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot != null) {
            restore(resource, snapshot);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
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
}
