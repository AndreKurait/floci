package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.model.NeptuneClusterSettings;
import io.floci.aws.services.neptune.model.NeptuneClusterSnapshot;
import io.floci.aws.services.neptune.model.NeptuneInstance;
import io.floci.aws.services.neptune.model.NeptuneInstanceSettings;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Provisions Neptune clusters and their instances. An update leaves a setting that the template drops, but for the log
 * exports and the roles, which follow the template.
 */
@ApplicationScoped
public class NeptuneCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String DB_CLUSTER = "AWS::Neptune::DBCluster";
    private static final String DB_INSTANCE = "AWS::Neptune::DBInstance";
    private static final String INSTANCE_GROUP = "DBInstanceParameterGroupName";
    private static final String ADD_ROLE = "rds:AddRoleToDBCluster";
    private static final String REMOVE_ROLE = "rds:RemoveRoleFromDBCluster";
    /** What an undo gives the instances of a cluster back that an upgrade gave another parameter group. */
    private static final String INSTANCE_GROUPS = "instanceParameterGroups";
    private static final int NAME_MAX = 63;

    private final NeptuneService neptune;
    private final RdsFamilyIdentifiers familyIdentifiers;
    private final CfnOperationCaller operationCaller;

    @Inject
    public NeptuneCfnProvisioner(NeptuneService neptune, RdsFamilyIdentifiers familyIdentifiers,
                                 CfnOperationCaller operationCaller) {
        this.neptune = neptune;
        this.familyIdentifiers = familyIdentifiers;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DB_CLUSTER, DB_INSTANCE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case DB_CLUSTER -> cluster(r, values, tags, creates, stub, ctx);
            case DB_INSTANCE -> instance(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void cluster(StackResource r, JsonNode values, Map<String, String> tags, boolean creates, boolean stub,
                         ProvisionContext ctx) {
        List<String> logs = texts(values, "EnableCloudwatchLogsExports");
        List<String> roles = new ArrayList<>();
        values.path("AssociatedRoles").forEach(role -> roles.add(text(role, "RoleArn")));
        if (creates) {
            String name = name(text(values, "DBClusterIdentifier"), r, ctx);
            if (!stub) {
                requireDisplacedSnapshot(r, ctx, name);
            }
            create(DB_CLUSTER, name, "DBClusterAlreadyExistsFault", () -> {
                familyIdentifiers.requireFreeCluster(name, ctx.region());
                createCluster(name, values, logs, tags, operationCaller.caller(ctx.region()));
            });
            r.setPhysicalId(name);
            roles.forEach(role -> neptune.addRoleToDbCluster(name, role));
        } else {
            String id = r.getPhysicalId();
            NeptuneCluster cluster = neptune.getDbCluster(id);
            List<String> desiredLogs = logs == null && ctx.previouslyDeclared("EnableCloudwatchLogsExports")
                    ? List.of() : logs;
            List<String> droppedLogs = desiredLogs == null ? null : missing(cluster.getEnabledCloudwatchLogsExports(),
                    desiredLogs);
            // The roles have actions of their own, so an update of the settings leaves them, and the other way round.
            boolean setsRoles = !ctx.leaves(DB_CLUSTER, values, "AssociatedRoles")
                    && (!roles.isEmpty() || ctx.previouslyDeclared("AssociatedRoles"));
            boolean modifies = !ctx.leavesAllBut(DB_CLUSTER, values, "AssociatedRoles", "Tags");
            List<String> heldRoles = List.copyOf(cluster.getAssociatedRoleArns());
            List<String> droppedRoles = setsRoles ? missing(heldRoles, roles) : List.of();
            List<String> givenRoles = setsRoles ? missing(roles, heldRoles) : List.of();
            // The roles follow the template, so one that was given or taken outside the stack moves, too.
            droppedRoles.forEach(role -> ctx.requireMove(r, REMOVE_ROLE, ADD_ROLE, roleRequest(id, role)));
            givenRoles.forEach(role -> ctx.requireMove(r, ADD_ROLE, REMOVE_ROLE, roleRequest(id, role)));
            change(r, cluster.getDbClusterArn(), tags, ctx, () -> {
                if (modifies) {
                    String instanceGroup = text(values, INSTANCE_GROUP);
                    if (instanceGroup != null) {
                        rememberForUndo(r, INSTANCE_GROUPS, MAPPER.valueToTree(neptune.instanceParameterGroups(id)));
                    }
                    neptune.modifyDbCluster(id, text(values, "EngineVersion"), flag(values, "IamAuthEnabled"),
                            clusterSettings(values, false, desiredLogs, droppedLogs), instanceGroup);
                }
                droppedRoles.forEach(role -> neptune.removeRoleFromDbCluster(id, role));
                givenRoles.forEach(role -> neptune.addRoleToDbCluster(id, role));
            });
        }
        NeptuneCluster cluster = neptune.getDbCluster(r.getPhysicalId());
        r.getAttributes().put("ClusterResourceId", cluster.getDbClusterResourceId());
        r.getAttributes().put("Endpoint", cluster.getEndpoint());
        r.getAttributes().put("ReadEndpoint", cluster.getReaderEndpoint());
        r.getAttributes().put("Port", String.valueOf(cluster.getPort()));
    }

    /**
     * Asks, before the update makes the new cluster, for what the cleanup after it does to the cluster it displaces
     * under {@code UpdateReplacePolicy: Snapshot}: the delete, and the snapshot taken before it. A role that may not
     * should fail the update before anything is made, not there.
     */
    private void requireDisplacedSnapshot(StackResource r, ProvisionContext ctx, String newName) {
        String prior = ctx.priorPhysicalId();
        if (!ctx.isUpdate() || prior.equals(newName) || !"Snapshot".equals(ctx.updateReplacePolicy())) {
            return;
        }
        ctx.requireDelete(r);
        CfnFinalSnapshots.Numbered snapshot = clusterSnapshot(prior);
        if (snapshot != null) {
            ctx.requireUpdateCall(r, "rds:CreateDBClusterSnapshot", MAPPER.createObjectNode()
                    .put("DBClusterIdentifier", prior).put("DBClusterSnapshotIdentifier", snapshot.id()));
        }
    }

    /**
     * The snapshot a cluster about to be deleted gets, or null when it gets none: it is gone, or being deleted and its
     * snapshot is taken.
     */
    private CfnFinalSnapshots.Numbered clusterSnapshot(String clusterId) {
        String name = CfnClusterSnapshots.nameOf(clusterId,
                () -> neptune.getDbCluster(clusterId).getDbClusterResourceId());
        return name == null ? null : CfnFinalSnapshots.Numbered.next(name,
                "deleting".equals(neptune.getDbCluster(clusterId).getStatus()),
                neptune.listDbClusterSnapshots(null, clusterId).stream()
                        .map(NeptuneClusterSnapshot::dbClusterSnapshotIdentifier));
    }

    /**
     * What deletes a cluster a committed update displaced. Under {@code UpdateReplacePolicy: Snapshot} the cluster is
     * deleted only once its snapshot exists, and a snapshot that cannot be taken keeps the cluster owed its delete, for
     * the engine's retries.
     */
    @Override
    ReplacementCleanup.Deleter displacedDeleter(StackResource resource) {
        if (!"Snapshot".equals(resource.getUpdateReplacePolicy())) {
            return super.displacedDeleter(resource);
        }
        return (resourceType, physicalId, region) -> {
            if (DB_CLUSTER.equals(resourceType)) {
                takeClusterSnapshot(physicalId);
            }
            delete(resourceType, physicalId, region);
        };
    }

    private void takeClusterSnapshot(String clusterId) {
        CfnFinalSnapshots.Numbered snapshot = clusterSnapshot(clusterId);
        if (snapshot != null) {
            snapshot.take("Neptune cluster", clusterId,
                    snapshotId -> neptune.createDbClusterSnapshot(snapshotId, clusterId, Map.of()),
                    neptune::deleteDbClusterSnapshot);
        }
    }

    private static ObjectNode roleRequest(String clusterId, String role) {
        return MAPPER.createObjectNode().put("DBClusterIdentifier", clusterId).put("RoleArn", role);
    }

    /** The members of {@code from} that {@code other} does not have. */
    private static List<String> missing(List<String> from, List<String> other) {
        return from.stream().filter(member -> !other.contains(member)).toList();
    }

    private void createCluster(String name, JsonNode values, List<String> logs, Map<String, String> tags,
                               Caller caller) {
        NeptuneClusterSettings settings = clusterSettings(values, true, logs, null);
        String snapshot = text(values, "SnapshotIdentifier");
        if (snapshot != null) {
            neptune.restoreDbClusterFromSnapshot(name, snapshot, text(values, "EngineVersion"),
                    flag(values, "IamAuthEnabled"), settings, tags, caller);
        } else if (text(values, "SourceDBClusterIdentifier") != null) {
            throw new AwsException("InvalidParameterValue",
                    "Floci does not restore Neptune clusters to a point in time; use SnapshotIdentifier.", 400);
        } else {
            neptune.createDbCluster(name, text(values, "EngineVersion"),
                    Boolean.TRUE.equals(flag(values, "IamAuthEnabled")), settings, tags, caller);
        }
    }

    private static NeptuneClusterSettings clusterSettings(JsonNode values, boolean create, List<String> enabledLogs,
                                                          List<String> disabledLogs) {
        JsonNode scaling = structure(values, "ServerlessScalingConfiguration");
        return new NeptuneClusterSettings(
                create ? texts(values, "AvailabilityZones") : null,
                create ? number(values, "DBPort") : null,
                number(values, "BackupRetentionPeriod"),
                text(values, "PreferredBackupWindow"),
                text(values, "PreferredMaintenanceWindow"),
                create ? text(values, "DBSubnetGroupName") : null,
                text(values, "DBClusterParameterGroupName"),
                texts(values, "VpcSecurityGroupIds"),
                create ? flag(values, "StorageEncrypted") : null,
                create ? text(values, "KmsKeyId") : null,
                null,
                flag(values, "DeletionProtection"),
                flag(values, "CopyTagsToSnapshot"),
                enabledLogs, disabledLogs, null,
                capacity(scaling, "MinCapacity"), capacity(scaling, "MaxCapacity"),
                text(values, "NetworkType"));
    }

    private static Double capacity(JsonNode scaling, String name) {
        return scaling.hasNonNull(name) ? scaling.get(name).asDouble() : null;
    }

    private void instance(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        if (creates) {
            String name = name(text(values, "DBInstanceIdentifier"), r, ctx);
            String cluster = text(values, "DBClusterIdentifier");
            if (cluster == null) {
                throw new AwsException("InvalidParameterValue",
                        "DBClusterIdentifier is required for Neptune instances.", 400);
            }
            create(DB_INSTANCE, name, "DBInstanceAlreadyExists", () -> {
                familyIdentifiers.requireFreeInstance(name, ctx.region());
                neptune.createDbInstance(name,
                        neptune.hasCluster(cluster) ? cluster : cluster.toLowerCase(Locale.ROOT),
                        text(values, "DBInstanceClass"), null, false, instanceSettings(values, true), tags);
            });
            r.setPhysicalId(name);
        } else {
            String id = r.getPhysicalId();
            change(r, neptune.getDbInstance(id).getDbInstanceArn(), tags, ctx, () -> neptune.modifyDbInstance(id,
                    text(values, "DBInstanceClass"), null, instanceSettings(values, false)));
        }
        NeptuneInstance instance = neptune.getDbInstance(r.getPhysicalId());
        r.getAttributes().put("Endpoint", instance.getEndpoint());
        r.getAttributes().put("Port", String.valueOf(instance.getPort()));
    }

    private static NeptuneInstanceSettings instanceSettings(JsonNode values, boolean create) {
        return new NeptuneInstanceSettings(
                create ? text(values, "AvailabilityZone") : null,
                flag(values, "AutoMinorVersionUpgrade"),
                null,
                flag(values, "PubliclyAccessible"),
                text(values, "DBParameterGroupName"),
                create ? text(values, "DBSubnetGroupName") : null,
                null,
                text(values, "PreferredMaintenanceWindow"));
    }

    /** Neptune stores an identifier in lower case. */
    private static String name(String declared, StackResource r, ProvisionContext ctx) {
        return declared != null ? declared.toLowerCase(Locale.ROOT)
                : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, true);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return DB_INSTANCE.equals(resourceType) ? neptune.getDbInstance(physicalId) : neptune.getDbCluster(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (DB_INSTANCE.equals(resourceType)) {
            neptune.restoreSettings(MAPPER.convertValue(held, NeptuneInstance.class));
            return;
        }
        ObjectNode cluster = held.deepCopy().asObject();
        JsonNode groups = cluster.remove(INSTANCE_GROUPS);
        neptune.restoreSettings(MAPPER.convertValue(cluster, NeptuneCluster.class));
        if (groups != null) {
            groups.properties().forEach(group ->
                    neptune.setInstanceParameterGroup(group.getKey(), JsonNodes.asText(group.getValue(), null)));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return neptune.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        neptune.addTagsToResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        neptune.removeTagsFromResource(arn, keys);
    }

    /**
     * Deletes the cluster or instance of the stack. {@code DeletionPolicy: Snapshot}: a cluster is deleted only once
     * its snapshot exists, and a snapshot that cannot be taken fails the delete and keeps it.
     */
    @Override
    public void delete(StackResource resource, String region) {
        if (owesSnapshot(resource)) {
            takeClusterSnapshot(resource.getPhysicalId());
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        CfnFinalSnapshots.Numbered snapshot = owesSnapshot(resource) ? clusterSnapshot(resource.getPhysicalId()) : null;
        return snapshot == null ? Map.of() : CfnClusterSnapshots.request(resource.getPhysicalId(), snapshot.id());
    }

    private static boolean owesSnapshot(StackResource resource) {
        return DB_CLUSTER.equals(resource.getResourceType()) && CfnFinalSnapshots.owed(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (DB_INSTANCE.equals(resourceType)) {
            CfnDeletes.safeDelete("Neptune instance", physicalId, () -> neptune.deleteDbInstance(physicalId),
                    "DBInstanceNotFound");
        } else {
            CfnDeletes.safeDelete("Neptune cluster", physicalId, () -> neptune.deleteDbCluster(physicalId),
                    "DBClusterNotFoundFault");
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
