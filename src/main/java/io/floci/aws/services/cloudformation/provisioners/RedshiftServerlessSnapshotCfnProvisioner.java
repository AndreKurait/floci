package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.model.RedshiftServerlessSnapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::RedshiftServerless::Snapshot}, whose physical ID is its name. Only its retention period changes
 * where it is; another tag makes another snapshot.
 */
@ApplicationScoped
public class RedshiftServerlessSnapshotCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::RedshiftServerless::Snapshot";
    private static final int INDEFINITELY = -1;

    private final RedshiftServerlessService serverless;

    @Inject
    public RedshiftServerlessSnapshotCfnProvisioner(RedshiftServerlessService serverless) {
        this.serverless = serverless;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(TYPE, Set.of("Snapshot.RetentionPeriod"));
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
        Integer days = number(values, "RetentionPeriod");
        if (creates) {
            String name = text(values, "SnapshotName");
            create(TYPE, name, "ConflictException", () -> serverless.createSnapshot(name,
                    text(values, "NamespaceName"), days, ctx.resolveTags(props, "Tags"), ctx.region()));
            r.setPhysicalId(name);
        } else {
            change(r, null, Map.of(), ctx,
                    () -> serverless.updateSnapshot(r.getPhysicalId(), days, ctx.region()));
        }
        publish(r, serverless.getSnapshot(r.getPhysicalId(), ctx.region()));
        settle(r, Map.of(), digest);
    }

    private static void publish(StackResource r, RedshiftServerlessSnapshot made) {
        r.getAttributes().put("OwnerAccount", made.getOwnerAccount());
        r.getAttributes().put("Snapshot.SnapshotName", made.getSnapshotName());
        r.getAttributes().put("Snapshot.SnapshotArn", made.getSnapshotArn());
        r.getAttributes().put("Snapshot.NamespaceName", made.getNamespaceName());
        r.getAttributes().put("Snapshot.NamespaceArn", made.getNamespaceArn());
        r.getAttributes().put("Snapshot.SnapshotCreateTime", made.getSnapshotCreateTime().toString());
        r.getAttributes().put("Snapshot.Status", made.getStatus());
        r.getAttributes().put("Snapshot.AdminUsername", made.getAdminUsername());
        r.getAttributes().put("Snapshot.KmsKeyId", made.getKmsKeyId());
        r.getAttributes().put("Snapshot.OwnerAccount", made.getOwnerAccount());
        r.getAttributes().put("Snapshot.RetentionPeriod", String.valueOf(days(made)));
    }

    private static int days(RedshiftServerlessSnapshot snapshot) {
        return snapshot.getRetentionPeriod() == null ? INDEFINITELY : snapshot.getRetentionPeriod();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return MAPPER.createObjectNode().put("days", days(serverless.getSnapshot(physicalId, region)));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        serverless.updateSnapshot(physicalId, held.path("days").asInt(), region);
    }

    /** The template's tags are fixed when the snapshot is made, so there is nothing to compare them with. */
    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException();
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> serverless.deleteSnapshot(physicalId, region),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
