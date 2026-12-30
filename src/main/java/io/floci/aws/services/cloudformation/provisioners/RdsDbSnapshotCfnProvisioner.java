package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbSnapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Provisions {@code AWS::RDS::DBSnapshot}, a manual snapshot of a DB instance. Its ARN identifies it. */
@ApplicationScoped
public class RdsDbSnapshotCfnProvisioner extends RdsSnapshotCfnLifecycle {

    private static final String TYPE = "AWS::RDS::DBSnapshot";

    private final RdsService rds;

    @Inject
    public RdsDbSnapshotCfnProvisioner(RdsService rds) {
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
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r);
        String identifier = required(ctx, props, "DBSnapshotIdentifier");
        String instance = required(ctx, props, "DBInstanceIdentifier");
        CfnExceptions.refuseReadOnly(props, CfnUpdateRules.of(TYPE).readOnly());
        provisionSnapshot(r, identifier, instance, ctx.resolveTags(props, "Tags"), ctx.changes(TYPE, props), ctx);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    void take(StackResource r, String identifier, String instance, Map<String, String> tags, String region) {
        record(r, create(identifier, "DBSnapshotAlreadyExists",
                () -> rds.createDbSnapshot(identifier, instance, tags, region)));
    }

    @Override
    void publish(StackResource r, String identifier, String region) {
        record(r, rds.describeDbSnapshots(identifier, null, region).iterator().next());
    }

    /** Publishes what the snapshot holds. An attribute it lacks is not published. */
    private static void record(StackResource r, DbSnapshot snapshot) {
        r.setPhysicalId(snapshot.getDbSnapshotArn());
        r.getAttributes().put("DBSnapshotArn", snapshot.getDbSnapshotArn());
        r.getAttributes().put("Engine", snapshot.getEngine().name().toLowerCase(Locale.ROOT));
        r.getAttributes().put("EngineVersion", snapshot.getEngineVersion());
        r.getAttributes().put("AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
        r.getAttributes().put("StorageType", snapshot.getStorageType());
        r.getAttributes().put("Status", snapshot.getStatus());
        r.getAttributes().put("Port", String.valueOf(snapshot.getPort()));
        r.getAttributes().put("AvailabilityZone", snapshot.getAvailabilityZone());
        r.getAttributes().put("VpcId", snapshot.getVpcId());
        r.getAttributes().put("MasterUsername", snapshot.getMasterUsername());
        r.getAttributes().put("SnapshotType", snapshot.getSnapshotType());
        r.getAttributes().put("OptionGroupName", snapshot.getOptionGroupName());
        r.getAttributes().put("InstanceCreateTime", Objects.toString(snapshot.getInstanceCreateTime(), null));
        r.getAttributes().put("SnapshotCreateTime", Objects.toString(snapshot.getSnapshotCreateTime(), null));
        r.getAttributes().put("OriginalSnapshotCreateTime", Objects.toString(snapshot.getSnapshotCreateTime(), null));
        r.getAttributes().put("Encrypted", String.valueOf(snapshot.isStorageEncrypted()));
        r.getAttributes().put("KmsKeyId", snapshot.getKmsKeyId());
        r.getAttributes().put("IAMDatabaseAuthenticationEnabled",
                String.valueOf(snapshot.isIamDatabaseAuthenticationEnabled()));
        r.getAttributes().put("DbiResourceId", snapshot.getDbiResourceId());
        r.getAttributes().values().removeIf(Objects::isNull);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("DB snapshot", physicalId, () -> rds.deleteDbSnapshot(name(physicalId), region),
                "DBSnapshotNotFound");
    }
}
