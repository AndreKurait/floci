package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSettings;
import io.floci.aws.services.docdb.model.DocDbClusterSnapshot;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.docdb.model.DocDbInstanceSettings;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Provisions DocumentDB clusters and their instances. An update leaves a setting that the template drops. */
@ApplicationScoped
public class DocDbCfnProvisioner extends InPlaceCfnLifecycle {

    private static final Logger LOG = Logger.getLogger(DocDbCfnProvisioner.class);
    private static final String DB_CLUSTER = "AWS::DocDB::DBCluster";
    private static final String DB_INSTANCE = "AWS::DocDB::DBInstance";
    private static final String SCALING = "ServerlessV2ScalingConfiguration";
    private static final int NAME_MAX = 63;

    private final DocDbService docDb;
    private final RdsFamilyIdentifiers familyIdentifiers;
    private final CfnOperationCaller operationCaller;

    @Inject
    public DocDbCfnProvisioner(DocDbService docDb, RdsFamilyIdentifiers familyIdentifiers,
                               CfnOperationCaller operationCaller) {
        this.docDb = docDb;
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
        if (creates) {
            String name = name(text(values, "DBClusterIdentifier"), r, ctx);
            if (!stub) {
                requireDisplacedSnapshot(r, ctx, name);
            }
            create(DB_CLUSTER, name, "DBClusterAlreadyExistsFault", () -> {
                familyIdentifiers.requireFreeCluster(name, ctx.region());
                createCluster(name, values, tags, operationCaller.caller(ctx.region()));
            });
            r.setPhysicalId(name);
        } else {
            DocDbCluster cluster = docDb.getDbCluster(r.getPhysicalId());
            String password = text(values, "MasterUserPassword");
            if (password != null && cluster.getMasterPassword() != null
                    && !password.equals(cluster.getMasterPassword())) {
                LOG.warnv("DocumentDB cluster {0} keeps its master password: Floci does not change it in an update",
                        r.getPhysicalId());
            }
            change(r, cluster.getDbClusterArn(), tags, ctx, () -> modifyCluster(r.getPhysicalId(), values));
        }
        DocDbCluster cluster = docDb.getDbCluster(r.getPhysicalId());
        r.getAttributes().put("ClusterResourceId", cluster.getDbClusterResourceId());
        r.getAttributes().put("Endpoint", cluster.getEndpoint());
        r.getAttributes().put("ReadEndpoint", cluster.getReaderEndpoint());
        r.getAttributes().put("Port", String.valueOf(cluster.getPort()));
        r.getAttributes().put("PortAsString", String.valueOf(cluster.getPort()));
        String platformVersion = cluster.getServerlessV2PlatformVersion();
        if (platformVersion != null) {
            r.getAttributes().put("ServerlessV2PlatformVersion", platformVersion);
        } else {
            r.getAttributes().remove("ServerlessV2PlatformVersion");
        }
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
                () -> docDb.getDbCluster(clusterId).getDbClusterResourceId());
        return name == null ? null : CfnFinalSnapshots.Numbered.next(name,
                "deleting".equals(docDb.getDbCluster(clusterId).getStatus()),
                docDb.describeDbClusterSnapshots(null, clusterId, null).stream()
                        .map(DocDbClusterSnapshot::getDbClusterSnapshotIdentifier));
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
            snapshot.take("DocumentDB cluster", clusterId,
                    snapshotId -> docDb.createDbClusterSnapshot(snapshotId, clusterId, Map.of()),
                    docDb::deleteDbClusterSnapshot);
        }
    }

    private void createCluster(String name, JsonNode values, Map<String, String> tags, Caller caller) {
        DocDbClusterSettings settings = clusterSettings(values, true);
        String snapshot = text(values, "SnapshotIdentifier");
        String source = text(values, "SourceDBClusterIdentifier");
        if (snapshot != null) {
            docDb.restoreDbClusterFromSnapshot(name, snapshot, text(values, "EngineVersion"), settings, tags,
                    caller);
            return;
        }
        if (source != null) {
            if (text(values, "RestoreToTime") != null
                    || !Boolean.TRUE.equals(flag(values, "UseLatestRestorableTime"))) {
                throw invalid("Floci restores DocumentDB clusters to the latest restorable time only;"
                        + " use UseLatestRestorableTime.");
            }
            docDb.restoreDbClusterToPointInTime(name, source, settings, tags, caller);
            return;
        }
        String username = text(values, "MasterUsername");
        String password = text(values, "MasterUserPassword");
        if (Boolean.TRUE.equals(flag(values, "ManageMasterUserPassword"))) {
            // Nothing keeps it in Secrets Manager, but the cluster must not go without a password.
            password = UUID.randomUUID().toString();
        }
        if (username == null || username.isBlank()) {
            throw invalid("The parameter MasterUsername must be provided and must not be blank.");
        }
        if (password == null || password.isBlank()) {
            throw invalid("The parameter MasterUserPassword must be provided and must not be blank.");
        }
        docDb.createDbCluster(name, text(values, "EngineVersion"), username, password, false, settings, tags, caller);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    private void modifyCluster(String id, JsonNode values) {
        docDb.modifyDbCluster(id, text(values, "EngineVersion"), null, clusterSettings(values, false));
    }

    private static DocDbClusterSettings clusterSettings(JsonNode values, boolean create) {
        JsonNode scaling = structure(values, SCALING);
        return new DocDbClusterSettings(
                create ? text(values, "DBSubnetGroupName") : null,
                text(values, "DBClusterParameterGroupName"),
                texts(values, "VpcSecurityGroupIds"),
                create ? flag(values, "StorageEncrypted") : null,
                create ? text(values, "KmsKeyId") : null,
                number(values, "BackupRetentionPeriod"),
                text(values, "PreferredBackupWindow"),
                text(values, "PreferredMaintenanceWindow"),
                flag(values, "DeletionProtection"),
                create ? texts(values, "AvailabilityZones") : null,
                flag(values, "CopyTagsToSnapshot"),
                text(values, "NetworkType"),
                text(values, "StorageType"),
                capacity(scaling, "MinCapacity"),
                capacity(scaling, "MaxCapacity"));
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
                throw invalid("The parameter DBClusterIdentifier must be provided and must not be blank.");
            }
            create(DB_INSTANCE, name, "DBInstanceAlreadyExists", () -> {
                familyIdentifiers.requireFreeInstance(name, ctx.region());
                docDb.createDbInstance(name,
                        docDb.hasCluster(cluster) ? cluster : cluster.toLowerCase(Locale.ROOT),
                        text(values, "DBInstanceClass"), null, false, text(values, "AvailabilityZone"),
                        instanceSettings(values), tags);
            });
            r.setPhysicalId(name);
        } else {
            change(r, docDb.getDbInstance(r.getPhysicalId()).getDbInstanceArn(), tags, ctx,
                    () -> modifyInstance(r.getPhysicalId(), values));
        }
        DocDbInstance instance = docDb.getDbInstance(r.getPhysicalId());
        r.getAttributes().put("Endpoint", instance.getEndpoint());
        r.getAttributes().put("Port", String.valueOf(instance.getPort()));
    }

    private void modifyInstance(String id, JsonNode values) {
        docDb.modifyDbInstance(id, text(values, "DBInstanceClass"), null, instanceSettings(values));
    }

    private static DocDbInstanceSettings instanceSettings(JsonNode values) {
        return new DocDbInstanceSettings(flag(values, "AutoMinorVersionUpgrade"),
                text(values, "PreferredMaintenanceWindow"), null, null, text(values, "CACertificateIdentifier"),
                flag(values, "EnablePerformanceInsights"), null);
    }

    /** DocumentDB stores an identifier in lower case. */
    private static String name(String declared, StackResource r, ProvisionContext ctx) {
        return declared != null ? declared.toLowerCase(Locale.ROOT)
                : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, true);
    }

    /** The settings an update can change, under the names the template has for them. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        if (DB_INSTANCE.equals(resourceType)) {
            DocDbInstance instance = docDb.getDbInstance(physicalId);
            return held.put("DBInstanceClass", instance.getDbInstanceClass())
                    .put("CACertificateIdentifier", instance.getCaCertificateIdentifier())
                    .put("EnablePerformanceInsights", instance.isPerformanceInsightsEnabled())
                    .put("AutoMinorVersionUpgrade", instance.isAutoMinorVersionUpgrade())
                    .put("PreferredMaintenanceWindow", instance.getPreferredMaintenanceWindow());
        }
        DocDbCluster cluster = docDb.getDbCluster(physicalId);
        cluster.getVpcSecurityGroupIds().forEach(held.putArray("VpcSecurityGroupIds")::add);
        held.putObject(SCALING).put("MinCapacity", cluster.getServerlessV2MinCapacity())
                .put("MaxCapacity", cluster.getServerlessV2MaxCapacity());
        return held.put("EngineVersion", cluster.getEngineVersion())
                .put("DBClusterParameterGroupName", cluster.getDbClusterParameterGroupName())
                .put("BackupRetentionPeriod", cluster.getBackupRetentionPeriod())
                .put("PreferredBackupWindow", cluster.getPreferredBackupWindow())
                .put("PreferredMaintenanceWindow", cluster.getPreferredMaintenanceWindow())
                .put("DeletionProtection", cluster.isDeletionProtection())
                .put("CopyTagsToSnapshot", cluster.isCopyTagsToSnapshot())
                .put("NetworkType", cluster.getNetworkType())
                .put("StorageType", cluster.getStorageType());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (DB_INSTANCE.equals(resourceType)) {
            modifyInstance(physicalId, held);
            return;
        }
        if (held.has(SCALING)) {
            docDb.removeServerlessCapacity(physicalId);
        }
        modifyCluster(physicalId, held);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return docDb.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        docDb.addTagsToResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        docDb.removeTagsFromResource(arn, keys);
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
            CfnDeletes.safeDelete("DocumentDB instance", physicalId, () -> docDb.deleteDbInstance(physicalId),
                    "DBInstanceNotFound");
        } else {
            CfnDeletes.safeDelete("DocumentDB cluster", physicalId, () -> docDb.deleteDbCluster(physicalId),
                    "DBClusterNotFoundFault");
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean undone = undoUpdate(resource);
        String id = resource.getPhysicalId();
        if (DB_CLUSTER.equals(resource.getResourceType()) && docDb.hasCluster(id)
                && docDb.getDbCluster(id).getServerlessV2PlatformVersion() == null) {
            resource.getAttributes().remove("ServerlessV2PlatformVersion");
        }
        return undone;
    }
}
