package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ServerCertificateReferenceProvider;
import io.floci.aws.services.iam.model.ServerCertificate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::IAM::ServerCertificate}. {@code Ref} is the certificate's name. Its path and tags update in
 * place; new material replaces it, so a certificate the template names keeps its material. The private key goes to IAM
 * alone: no attribute, snapshot or message has it.
 */
@ApplicationScoped
public class IamServerCertificateCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::ServerCertificate";
    private static final String SNAPSHOT_ATTR = "__FlociIamServerCertificateUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociIamServerCertificateTagKeys";
    private static final int NAME_MAX = 128;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CfnIam iam;
    private final Instance<ServerCertificateReferenceProvider> users;

    @Inject
    public IamServerCertificateCfnProvisioner(CfnIam iam, Instance<ServerCertificateReferenceProvider> users) {
        this.iam = iam;
        this.users = users;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> iam.getServerCertificate(id.getFirst()) != null);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        boolean update = ctx.isUpdate() && !stub;
        String digest = SettledValues.digest(withoutMaterial(props), ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        ProvisionContext.NamedChange name = ctx.changes(TYPE, props,
                ctx.resolveOptional(props, "ServerCertificateName"), r.getLogicalId(), NAME_MAX, false,
                UnaryOperator.identity(), stub);
        String declaredPath = ctx.resolveOptional(props, "Path");
        String path = declaredPath == null ? "/" : declaredPath;
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (!tags.isEmpty()) {
            CfnIam.putCheckedTags("TagServerCertificate", CfnIam.form("ServerCertificateName", name.name()), tags);
        }

        if (update && !name.replaces()) {
            settleUpdate(r, ctx.leaves(TYPE, props, "Path") ? null : path, tags, ctx);
        } else {
            r.setPhysicalId(iam.uploadServerCertificate(name.name(), path,
                    ctx.resolveOptional(props, "CertificateBody"), ctx.resolveOptional(props, "PrivateKey"),
                    ctx.resolveOptional(props, "CertificateChain"), tags).getServerCertificateName());
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
        publish(r);
    }

    /** The properties an update in place reads. */
    private static JsonNode withoutMaterial(JsonNode props) {
        ObjectNode settled = MAPPER.createObjectNode();
        for (String name : List.of("Path", "Tags")) {
            if (props != null && props.has(name)) {
                settled.set(name, props.get(name));
            }
        }
        return settled;
    }

    private void settleUpdate(StackResource r, String path, Map<String, String> tags, ProvisionContext ctx) {
        ServerCertificate held = iam.getServerCertificate(ctx.priorPhysicalId());
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Set<String> managed = ctx.leavesTags(r) ? Set.of() : Ec2Tags.touched(owned, tags);
        ObjectNode snapshot = MAPPER.createObjectNode().put("path", held.getPath());
        CfnRollback.putTagSnapshot(snapshot, managed, held.getTags());
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r, snapshot),
                () -> settle(ctx.priorPhysicalId(), path, MovedTags.dropped(managed, tags),
                        ctx.givenTags(r, CfnRollback.valuesOf(tags, managed))));
    }

    private void restore(StackResource r, JsonNode snapshot) {
        String path = CfnRollback.takeTagsAlone(snapshot) ? null : JsonNodes.asText(snapshot.path("path"));
        settle(r.getPhysicalId(), path, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
        publish(r);
    }

    /** Gives the certificate these tags, and the path unless that is null. */
    private void settle(String name, String path, Collection<String> managedTags, Map<String, String> tags) {
        ServerCertificate held = iam.getServerCertificate(name);
        CfnRollback.reconcileTags(held.getTags(), managedTags, tags, keys -> iam.untagServerCertificate(name, keys),
                changed -> iam.tagServerCertificate(name, changed));
        if (path != null && !path.equals(held.getPath())) {
            iam.moveServerCertificate(name, path);
        }
    }

    private void publish(StackResource r) {
        r.getAttributes().put("Arn", iam.getServerCertificate(r.getPhysicalId()).getArn());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("server certificate", physicalId,
                () -> iam.deleteServerCertificate(physicalId, users.stream().toList()), "NoSuchEntity");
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
