package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Provisions {@code AWS::RDS::ClusterSnapshot}, a manual snapshot of a DB cluster. Its ARN identifies it. */
@ApplicationScoped
public class RdsDbClusterSnapshotCfnProvisioner extends RdsSnapshotCfnLifecycle {

    private static final String TYPE = "AWS::RDS::ClusterSnapshot";

    private final RdsService rds;

    @Inject
    public RdsDbClusterSnapshotCfnProvisioner(RdsService rds) {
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
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(TYPE, Set.of("AllocatedStorage", "Port"));
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(TYPE, Set.of("AvailabilityZones"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r);
        String identifier = required(ctx, props, "DBClusterSnapshotIdentifier");
        String cluster = required(ctx, props, "DBClusterIdentifier");
        CfnExceptions.refuseReadOnly(props, CfnUpdateRules.of(TYPE).readOnly());
        provisionSnapshot(r, identifier, cluster, ctx.resolveTags(props, "Tags"), ctx.changes(TYPE, props), ctx);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    void take(StackResource r, String identifier, String cluster, Map<String, String> tags, String region) {
        record(r, create(identifier, "DBClusterSnapshotAlreadyExistsFault",
                () -> rds.createDbClusterSnapshot(identifier, cluster, tags, region)));
    }

    @Override
    void publish(StackResource r, String identifier, String region) {
        record(r, rds.describeDbClusterSnapshots(identifier, null, null, region).iterator().next());
    }

    /** Publishes what the snapshot holds. An attribute it lacks is not published. */
    private static void record(StackResource r, DbClusterSnapshot snapshot) {
        r.setPhysicalId(snapshot.getDbClusterSnapshotArn());
        r.getAttributes().put("DBClusterSnapshotArn", snapshot.getDbClusterSnapshotArn());
        r.getAttributes().put("AvailabilityZones", MAPPER.writeValueAsString(snapshot.getAvailabilityZones()));
        r.getAttributes().put("Engine", snapshot.getEngineIdentifier());
        r.getAttributes().put("EngineVersion", snapshot.getEngineVersion());
        r.getAttributes().put("EngineMode", Objects.toString(snapshot.getEngineMode(), "provisioned"));
        r.getAttributes().put("LicenseModel", snapshot.getLicenseModel());
        r.getAttributes().put("AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
        r.getAttributes().put("Status", snapshot.getStatus());
        r.getAttributes().put("Port", String.valueOf(snapshot.getPort()));
        r.getAttributes().put("VpcId", snapshot.getVpcId());
        r.getAttributes().put("MasterUsername", snapshot.getMasterUsername());
        r.getAttributes().put("SnapshotType", snapshot.getSnapshotType());
        r.getAttributes().put("ClusterCreateTime", Objects.toString(snapshot.getClusterCreateTime(), null));
        r.getAttributes().put("SnapshotCreateTime", Objects.toString(snapshot.getSnapshotCreateTime(), null));
        r.getAttributes().put("StorageEncrypted", String.valueOf(snapshot.isStorageEncrypted()));
        r.getAttributes().put("KmsKeyId", snapshot.getKmsKeyId());
        r.getAttributes().put("IAMDatabaseAuthenticationEnabled",
                String.valueOf(snapshot.isIamDatabaseAuthenticationEnabled()));
        r.getAttributes().put("DbClusterResourceId", snapshot.getDbClusterResourceId());
        r.getAttributes().values().removeIf(Objects::isNull);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("DB cluster snapshot", physicalId,
                () -> rds.deleteDbClusterSnapshot(name(physicalId), region), "DBClusterSnapshotNotFoundFault");
    }
}
