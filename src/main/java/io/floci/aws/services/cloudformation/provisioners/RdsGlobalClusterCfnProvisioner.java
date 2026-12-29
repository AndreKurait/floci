package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.GlobalCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::RDS::GlobalCluster} through the RDS service. {@code Ref} is the identifier, which RDS stores
 * in lower case. Deletion protection, the engine version and the tags update in place, a change to the lifecycle
 * support is refused as CloudFormation refuses it, and any other change makes a new global cluster. An engine upgrade
 * is not undone by a rollback, which is what CloudFormation does too: an engine version only goes up.
 */
@ApplicationScoped
public class RdsGlobalClusterCfnProvisioner extends RdsCfnLifecycle implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::RDS::GlobalCluster";
    private static final int IDENTIFIER_MAX_LENGTH = 63;
    private static final String DELETION_PROTECTION = "deletionProtection";

    private final RdsService rds;

    @Inject
    public RdsGlobalClusterCfnProvisioner(RdsService rds) {
        this.rds = rds;
    }

    @Override
    RdsService rds() {
        return rds;
    }

    @Override
    String type() {
        return TYPE;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String engineVersion = text(props, "EngineVersion", ctx.engine());
        String lifecycleSupport = text(props, "EngineLifecycleSupport", ctx.engine());
        Boolean storageEncrypted = ctx.resolveOptionalBoolean(props, "StorageEncrypted");
        Boolean deletionProtection = ctx.resolveOptionalBoolean(props, "DeletionProtection");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean stub = isStub(r, ctx);
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "GlobalClusterIdentifier"),
                r.getLogicalId(), IDENTIFIER_MAX_LENGTH, true, id -> id.toLowerCase(Locale.ROOT), stub);
        String id = change.name();
        if (ctx.isUpdate() && !change.replaces()) {
            JsonNode prior = ctx.priorProperties();
            if (!Objects.equals(lifecycleSupport, text(prior, "EngineLifecycleSupport", ctx.replacementEngine()))) {
                throw new AwsException("InvalidRequest", "EngineLifecycleSupport cannot be modified.", 400);
            }
            String upgrade = Objects.equals(engineVersion, text(prior, "EngineVersion", ctx.priorEngine()))
                    ? null : engineVersion;
            boolean protectionLeft = deletionProtection == null
                    && text(prior, "DeletionProtection", ctx.priorEngine()) == null;
            GlobalCluster before = rds.describeGlobalCluster(id);
            updateInPlace(r, ctx, id, before.getGlobalClusterArn(), new HashMap<>(before.getTags()), tags,
                    protectionLeft ? Set.of(DELETION_PROTECTION) : Set.of(),
                    () -> rds.modifyGlobalCluster(id, null, deletionProtection, upgrade, true));
        } else {
            create(r, ctx, stub, () -> rds.createGlobalCluster(id,
                    StoredNames.rds(rds, "SourceDBClusterIdentifier",
                            text(props, "SourceDBClusterIdentifier", ctx.engine()), ctx.engine()),
                    text(props, "Engine", ctx.engine()), engineVersion, null, storageEncrypted, deletionProtection,
                    lifecycleSupport, tags, ctx.region()));
            r.setPhysicalId(id);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private static String text(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        String value = props == null || !props.hasNonNull(name) ? null : engine.resolve(props.get(name));
        return value == null || value.isBlank() ? null : value;
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        snapshot.put(DELETION_PROTECTION, rds.describeGlobalCluster(name).isDeletionProtection());
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        JsonNode protection = snapshot.get(DELETION_PROTECTION);
        return rds.modifyGlobalCluster(name, null, protection == null ? null : protection.booleanValue(), null, null)
                .getGlobalClusterArn();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /**
     * Deletes the global cluster, first detaching the last cluster it holds, as CloudFormation does for the source
     * cluster; that one stays as a cluster of its own. More members, or deletion protection, make the delete fail.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("global cluster", physicalId, () -> {
            GlobalCluster global = rds.describeGlobalCluster(physicalId);
            if (!global.isDeletionProtection() && global.getMembers().size() == 1) {
                rds.removeFromGlobalCluster(physicalId, global.getMembers().getFirst().getDbClusterArn(), region);
            }
            rds.deleteGlobalCluster(physicalId);
        }, "GlobalClusterNotFoundFault");
    }
}
