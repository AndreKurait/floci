package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbSnapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** RDS's manual snapshots of a DB instance and of a DB cluster, of which only the tags change without a new one. */
@ApplicationScoped
public class RdsSnapshotCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String INSTANCE = "AWS::RDS::DBSnapshot";
    private static final String CLUSTER = "AWS::RDS::ClusterSnapshot";
    private static final Set<String> NUMBERS = Set.of("AllocatedStorage", "Port");

    private final RdsService rds;

    @Inject
    public RdsSnapshotCfnProvisioner(RdsService rds) {
        this.rds = rds;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INSTANCE, CLUSTER);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(INSTANCE, NUMBERS, CLUSTER, NUMBERS);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(CLUSTER, Set.of("AvailabilityZones"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = named(values(r, props, ctx), ctx.engine());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (!creates) {
            change(r, r.getPhysicalId(), tags, ctx, () -> { });
        }
        switch (r.getResourceType()) {
            case INSTANCE -> instance(r, values, tags, creates, ctx.region());
            case CLUSTER -> cluster(r, values, tags, creates, ctx.region());
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    /** {@code values}, each name in them as RDS stores it. */
    private JsonNode named(JsonNode values, CloudFormationTemplateEngine engine) {
        ObjectNode named = values.deepCopy().asObject();
        for (String property : List.of("DBSnapshotIdentifier", "DBInstanceIdentifier", "DBClusterSnapshotIdentifier",
                "DBClusterIdentifier")) {
            if (named.hasNonNull(property)) {
                named.put(property, StoredNames.rds(rds, property, text(values, property), engine));
            }
        }
        return named;
    }

    private void instance(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          String region) {
        String name = text(values, "DBSnapshotIdentifier");
        if (creates) {
            create(INSTANCE, name, "DBSnapshotAlreadyExists", () -> r.setPhysicalId(rds.createDbSnapshot(name,
                    text(values, "DBInstanceIdentifier"), tags, region).getDbSnapshotArn()));
        }
        DbSnapshot snapshot = rds.describeDbSnapshots(name, null, region).iterator().next();
        r.getAttributes().put("DBSnapshotArn", snapshot.getDbSnapshotArn());
        r.getAttributes().put("Engine", snapshot.getEngine().name().toLowerCase(Locale.ROOT));
        r.getAttributes().put("EngineVersion", given(snapshot.getEngineVersion()));
        r.getAttributes().put("AllocatedStorage", given(snapshot.getAllocatedStorage()));
        r.getAttributes().put("Status", snapshot.getStatus());
        r.getAttributes().put("Port", given(snapshot.getPort()));
        r.getAttributes().put("AvailabilityZone", given(snapshot.getAvailabilityZone()));
        r.getAttributes().put("VpcId", given(snapshot.getVpcId()));
        r.getAttributes().put("InstanceCreateTime", given(snapshot.getInstanceCreateTime()));
        r.getAttributes().put("MasterUsername", given(snapshot.getMasterUsername()));
        r.getAttributes().put("SnapshotType", given(snapshot.getSnapshotType()));
        r.getAttributes().put("OptionGroupName", given(snapshot.getOptionGroupName()));
        r.getAttributes().put("SnapshotCreateTime", given(snapshot.getSnapshotCreateTime()));
        r.getAttributes().put("OriginalSnapshotCreateTime", given(snapshot.getSnapshotCreateTime()));
        r.getAttributes().put("Encrypted", given(snapshot.isStorageEncrypted()));
        r.getAttributes().put("KmsKeyId", given(snapshot.getKmsKeyId()));
        r.getAttributes().put("StorageType", given(snapshot.getStorageType()));
        r.getAttributes().put("IAMDatabaseAuthenticationEnabled",
                given(snapshot.isIamDatabaseAuthenticationEnabled()));
        r.getAttributes().put("DbiResourceId", given(snapshot.getDbiResourceId()));
    }

    private void cluster(StackResource r, JsonNode values, Map<String, String> tags, boolean creates, String region) {
        String name = text(values, "DBClusterSnapshotIdentifier");
        if (creates) {
            create(CLUSTER, name, "DBClusterSnapshotAlreadyExistsFault", () -> r.setPhysicalId(
                    rds.createDbClusterSnapshot(name, text(values, "DBClusterIdentifier"), tags, region)
                            .getDbClusterSnapshotArn()));
        }
        DbClusterSnapshot snapshot = rds.describeDbClusterSnapshots(name, null, null, region).iterator().next();
        r.getAttributes().put("DBClusterSnapshotArn", snapshot.getDbClusterSnapshotArn());
        r.getAttributes().put("AvailabilityZones", String.join(",", snapshot.getAvailabilityZones()));
        r.getAttributes().put("Engine", given(snapshot.getEngineIdentifier()));
        r.getAttributes().put("EngineVersion", given(snapshot.getEngineVersion()));
        r.getAttributes().put("EngineMode", Objects.toString(snapshot.getEngineMode(), "provisioned"));
        r.getAttributes().put("SnapshotType", given(snapshot.getSnapshotType()));
        r.getAttributes().put("AllocatedStorage", given(snapshot.getAllocatedStorage()));
        r.getAttributes().put("Status", snapshot.getStatus());
        r.getAttributes().put("Port", given(snapshot.getPort()));
        r.getAttributes().put("VpcId", given(snapshot.getVpcId()));
        r.getAttributes().put("ClusterCreateTime", given(snapshot.getClusterCreateTime()));
        r.getAttributes().put("MasterUsername", given(snapshot.getMasterUsername()));
        r.getAttributes().put("LicenseModel", given(snapshot.getLicenseModel()));
        r.getAttributes().put("StorageEncrypted", given(snapshot.isStorageEncrypted()));
        r.getAttributes().put("KmsKeyId", given(snapshot.getKmsKeyId()));
        r.getAttributes().put("IAMDatabaseAuthenticationEnabled",
                given(snapshot.isIamDatabaseAuthenticationEnabled()));
        r.getAttributes().put("DbClusterResourceId", given(snapshot.getDbClusterResourceId()));
        r.getAttributes().put("SnapshotCreateTime", given(snapshot.getSnapshotCreateTime()));
    }

    private static String given(Object value) {
        return Objects.toString(value, "");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return null;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        // The tags are all that an update changes.
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return rds.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        rds.addTagsToResource(arn, tags, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        rds.removeTagsFromResource(arn, keys, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String resource = AwsArnUtils.parse(physicalId).resource();
        String name = resource.substring(resource.indexOf(':') + 1);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (INSTANCE.equals(resourceType)) {
                rds.deleteDbSnapshot(name, region);
            } else {
                rds.deleteDbClusterSnapshot(name, region);
            }
        }, "DBSnapshotNotFound", "DBClusterSnapshotNotFoundFault");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
