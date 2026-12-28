package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.SAMLProviderService;
import io.floci.aws.services.iam.model.SAMLProvider;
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
 * {@code Ref} and {@code Arn} are the provider's ARN.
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

    @Inject
    public IamSamlProviderCfnProvisioner(SAMLProviderService providers, CfnResourceAccess access,
                                         RegionResolver regionResolver) {
        this.providers = providers;
        this.access = access;
        this.regionResolver = regionResolver;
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
        if ("Required".equals(ctx.resolveOptional(props, "AssertionEncryptionMode"))) {
            throw new AwsException("UnsupportedOperation", TYPE + " with AssertionEncryptionMode Required is not"
                    + " supported: encrypted SAML assertions can't be read.", 400);
        }
        String metadata = ctx.resolveOptional(props, "SamlMetadataDocument");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (update) {
            // What the update leaves is not written again: it may have been changed outside the stack since.
            update(r, ctx.leaves(TYPE, props, "SamlMetadataDocument") ? null : metadata, tags, ctx);
        } else {
            String name = ctx.resolveOptional(props, "Name");
            create(r, name == null ? ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false) : name, metadata,
                    tags, ctx);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    private void create(StackResource r, String name, String metadata, Map<String, String> tags,
                        ProvisionContext ctx) {
        Map<String, String> request = CfnIam.form("Name", name, "SAMLMetadataDocument", metadata);
        CfnIam.putCheckedTags("CreateSAMLProvider", request, tags);
        access.requireIam("iam:CreateSAMLProvider", request);
        publish(r, providers.create(AwsRegions.partitionFor(ctx.region()), ctx.accountId(), name, metadata, tags));
    }

    private void update(StackResource r, String metadata, Map<String, String> tags, ProvisionContext ctx) {
        String arn = ctx.priorPhysicalId();
        if (!tags.isEmpty()) {
            CfnIam.putCheckedTags("TagSAMLProvider", CfnIam.form("SAMLProviderArn", arn), tags);
        }
        SAMLProvider held = providers.getForAccount(ctx.accountId(), arn);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Set<String> managed = ctx.leavesTags(r) ? Set.of() : Ec2Tags.touched(owned, tags);
        ObjectNode snapshot = MAPPER.createObjectNode().put("metadata", held.getMetadataDocument());
        CfnRollback.putTagSnapshot(snapshot, managed, held.getTags());
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r, snapshot),
                () -> publish(r, settle(arn, metadata, MovedTags.dropped(managed, tags),
                        ctx.givenTags(r, CfnRollback.valuesOf(tags, managed)))));
    }

    private void restore(StackResource r, JsonNode snapshot) {
        String metadata = CfnRollback.takeTagsAlone(snapshot) ? null : CfnRollback.snapshotText(snapshot, "metadata");
        publish(r, settle(r.getPhysicalId(), metadata,
                CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot)));
        r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
    }

    /** Gives the provider these tags and this metadata, null for the metadata it has. */
    private SAMLProvider settle(String arn, String metadata, Collection<String> managedTags,
                                Map<String, String> tags) {
        String account = regionResolver.getAccountId();
        SAMLProvider held = providers.getForAccount(account, arn);
        CfnRollback.reconcileTags(held.getTags(), managedTags, tags, keys -> untag(account, arn, keys),
                changed -> tag(account, arn, changed));
        if (metadata != null && !metadata.equals(held.getMetadataDocument())) {
            access.requireIam("iam:UpdateSAMLProvider",
                    CfnIam.form("SAMLProviderArn", arn, "SAMLMetadataDocument", metadata));
            return providers.update(account, arn, metadata);
        }
        return held;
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

    private static void publish(StackResource r, SAMLProvider provider) {
        r.setPhysicalId(provider.getArn());
        r.getAttributes().put("Arn", provider.getArn());
        if (provider.getUuid() != null) {
            r.getAttributes().put("SamlProviderUUID", provider.getUuid());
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
