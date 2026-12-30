package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RdsFamilyQuerySupport;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnStackTags;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.rds.RdsExpressClusters;
import io.floci.aws.services.rds.RdsExpressConfiguration;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.ClusterReadReplicaRequest;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEngineSettings;
import io.floci.aws.services.rds.model.DbClusterMove;
import io.floci.aws.services.rds.model.DbClusterNetworking;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbClusterUpgrade;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceEngineOptions;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.DbInstanceStoredSettings;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbRoleAssociation;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.rds.model.GatewayClusterRequest;
import io.floci.aws.services.rds.model.LogExportChanges;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.model.ReadReplicaRequest;
import io.floci.aws.services.rds.model.RequestedStorage;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for RDS: the two parameter-group types, {@code DBSubnetGroup},
 * {@code DBInstance} and {@code DBCluster}.
 * Extracted from the former CloudFormation monolith.
 *
 * <p>Every type here deletes by physical id alone, so the id-only
 * {@link #delete(String, String, String)} serves all five. Every type replaces through
 * {@link ReplacementCleanup}, the old one going only once the update commits; see
 * {@code provisionDbCluster}, {@code provisionDbInstance} and the group types.
 *
 * <p>Unlike most extractions this one does not take {@code RdsService} out of the monolith.
 * {@code AWS::SecretsManager::SecretTargetAttachment} is still served there and reads an
 * instance's or cluster's endpoint to build its connection detail, so the monolith keeps its own
 * reference to the service.
 */
@ApplicationScoped
public class RdsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(RdsCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * Whether the cluster is created with express configuration, one of {@link #DB_CLUSTER_RECORDED_CREATE_ONLY}. A
     * record without it is of a cluster made before Floci applied it, which an update doesn't replace for that.
     */
    private static final String DB_CLUSTER_EXPRESS = "WithExpressConfiguration";

    /**
     * The createOnlyProperties of {@code AWS::RDS::DBCluster} that nothing on the cluster on file
     * records. {@code DBClusterIdentifier} is the physical id, {@code EngineMode},
     * {@code StorageEncrypted} and {@code DatabaseName} are fields of the cluster, but Floci does not
     * emulate a KMS key, public access or a restore source on a cluster, and the subnet group the
     * template names is compared as the template spelled it, so a change to one of these can only
     * be seen against what the template said last time. The values the last successful provision
     * resolved are kept on the resource under {@link #DB_CLUSTER_CREATE_ONLY}, which is how
     * CloudFormation decides too: on the template's change, not on the live entity.
     */
    static final List<String> DB_CLUSTER_RECORDED_CREATE_ONLY = List.of(
            "ClusterScalabilityType", "DBSubnetGroupName", "DBSystemId", "KmsKeyId",
            "PubliclyAccessible", "RestoreToTime", "RestoreType", "SnapshotIdentifier",
            "SourceDBClusterIdentifier", "SourceDbClusterResourceId", "SourceRegion",
            "UseLatestRestorableTime", DB_CLUSTER_EXPRESS);
    /**
     * {@code AvailabilityZones}, which the schema makes create-only under conditions: Floci replaces
     * the cluster on any change to the list, its order included, as a change set reports it. It is
     * recorded as the JSON array the template resolves to, or an empty value when the template leaves
     * it out, so an empty list and none differ as they do to a change set. A record without it
     * predates it, and the prior template's list stands in.
     */
    private static final String DB_CLUSTER_AVAILABILITY_ZONES = "AvailabilityZones";
    /**
     * The booleans among {@link #DB_CLUSTER_RECORDED_CREATE_ONLY}, recorded as {@code true}/
     * {@code false} however the template spelled them. {@code UseLatestRestorableTime} and
     * {@code WithExpressConfiguration} default to false, so an absent one is recorded as false.
     * {@code PubliclyAccessible} has no fixed default (AWS documents true without a subnet group or
     * with the default one, false with a custom one), so an absent one is recorded as absent and a
     * template that later spells out either value is a change: the cluster may have been created public.
     */
    private static final Set<String> DB_CLUSTER_BOOLEAN_CREATE_ONLY =
            Set.of("PubliclyAccessible", "UseLatestRestorableTime", DB_CLUSTER_EXPRESS);
    private static final Set<String> DB_CLUSTER_DEFAULT_FALSE_CREATE_ONLY =
            Set.of("UseLatestRestorableTime", DB_CLUSTER_EXPRESS);
    /**
     * The recorded createOnly values of a DB cluster resource, a JSON object keyed by property.
     * Internal, like the other {@code __Floci} attributes. A resource provisioned before these were
     * recorded has none, and its first update records them without replacing anything. The record
     * an update overwrote is kept until the update commits, so a rollback puts it back beside the
     * prior cluster.
     */
    private static final CreateOnlyInputs DB_CLUSTER_CREATE_ONLY = new CreateOnlyInputs(
            "__FlociDbClusterCreateOnly", "__FlociDbClusterCreateOnlyPrior");

    /**
     * The {@code AssociatedRoles} the template declared at the last successful provision, a JSON
     * array of {@code {RoleArn, FeatureName}}. An update removes only roles this record names and
     * the template no longer does, so a role associated outside the stack is left in place. The
     * record an update overwrote is kept until the update commits, so a rollback that puts the prior
     * cluster or instance back puts its record back too.
     */
    private static final CreateOnlyInputs ASSOCIATED_ROLES = new CreateOnlyInputs(
            "__FlociAssociatedRoles", "__FlociAssociatedRolesPrior");

    /**
     * The {@code StorageEncrypted} a DB instance resource was last provisioned with, {@code true} or
     * {@code false}. The property is createOnly, so an update that changes it replaces the instance.
     * The change is read against this record, as CloudFormation reads the template's change, and not
     * against the instance: one a stack created before Floci applied the property is unencrypted
     * whatever its template said. Such a resource has no record, so its first update reads the
     * previous template's value instead, resolved with the previous deployment's parameters (see
     * {@link ProvisionContext}), and replaces the instance only when that changed, a change made only
     * through a parameter included.
     */
    private static final CreateOnlyInputs DB_INSTANCE_STORAGE_ENCRYPTED = new CreateOnlyInputs(
            "__FlociDbInstanceStorageEncrypted", "__FlociDbInstanceStorageEncryptedPrior");

    /**
     * The {@code KmsKeyId} a DB instance resource was last provisioned with, as the template spelled it, or
     * empty when the template leaves it out (AWS then uses the default key, when storage is encrypted). The
     * property is createOnly, so an update that changes it replaces the instance, as
     * {@link #DB_INSTANCE_STORAGE_ENCRYPTED} does for {@code StorageEncrypted}. A resource with no record
     * reads the previous template's value instead.
     */
    private static final CreateOnlyInputs DB_INSTANCE_KMS_KEY_ID = new CreateOnlyInputs(
            "__FlociDbInstanceKmsKeyId", "__FlociDbInstanceKmsKeyIdPrior");

    /**
     * The {@code DeleteAutomatedBackups} a DB instance resource was last provisioned with, {@code true} when the
     * template leaves it out, as DeleteDBInstance reads it. The delete has the resource and not its template.
     */
    private static final CreateOnlyInputs DB_INSTANCE_DELETE_BACKUPS = new CreateOnlyInputs(
            "__FlociDbInstanceDeleteAutomatedBackups", "__FlociDbInstanceDeleteAutomatedBackupsPrior");

    /** The note a displaced instance owed its delete carries when its template said not to delete its backups. */
    private static final String KEEP_BACKUPS_NOTE = "deleteAutomatedBackups";

    /**
     * The {@code DeleteAutomatedBackups} a DB cluster resource was last provisioned with, {@code true} when the
     * template leaves it out, as DeleteDBCluster reads it. The delete has the resource and not its template.
     */
    private static final CreateOnlyInputs DB_CLUSTER_DELETE_BACKUPS = new CreateOnlyInputs(
            "__FlociDbClusterDeleteAutomatedBackups", "__FlociDbClusterDeleteAutomatedBackupsPrior");

    /** The properties that name what a DB instance gets its data from, next to {@code UseLatestRestorableTime}. */
    private static final List<String> DB_INSTANCE_SOURCES = List.of("DBSnapshotIdentifier",
            "DBClusterSnapshotIdentifier", "SourceDBInstanceIdentifier", "SourceDBClusterIdentifier",
            "SourceDbiResourceId", "SourceDBInstanceAutomatedBackupsArn", "RestoreTime");
    /** The source of a read replica, which an update that drops it makes an instance of its own. */
    private static final List<String> REPLICA_SOURCES = List.of("SourceDBInstanceIdentifier",
            "SourceDBClusterIdentifier");

    /**
     * What AWS's handler changes on a DB instance it gave the data of another with a ModifyDBInstance request, which
     * it leaves out where the template sets none of these. Its source doesn't have MasterUserAuthenticationType yet,
     * which no request that gives an instance the data of another takes.
     */
    private static final List<String> CHANGED_AFTER_COPY = List.of("CACertificateIdentifier", "DBParameterGroupName",
            "EngineVersion", "MasterUserAuthenticationType", "MasterUserPassword", "PreferredBackupWindow",
            "PreferredMaintenanceWindow", "MonitoringRoleArn");
    /** As {@link #CHANGED_AFTER_COPY}, where the template gives another value than 0 or false. */
    private static final List<String> SWITCHED_ON_AFTER_COPY = List.of("BackupRetentionPeriod", "MonitoringInterval",
            "DeletionProtection", "EnablePerformanceInsights");

    /** What a request may need that says how clients reach a DB cluster, each of its own on the cluster. */
    private static final List<String> NETWORKING_ACTIONS = List.of("rds:EnableVpcNetworking",
            "rds:DisableVpcNetworking", RdsExpressClusters.ENABLE_GATEWAY, "rds:DisableInternetAccessGateway");
    private static final String VPC_NETWORKING = "EnableVPCNetworking";
    private static final String MODIFY_CLUSTER = "rds:ModifyDBCluster";
    private static final String ENABLE_HTTP_ENDPOINT = "rds:EnableHttpEndpoint";
    private static final String DISABLE_HTTP_ENDPOINT = "rds:DisableHttpEndpoint";
    private static final String DELETE_INSTANCE = "rds:DeleteDBInstance";

    /** The properties that say which data a DB cluster starts with. */
    private static final List<String> DB_CLUSTER_DATA = List.of("SourceDBClusterIdentifier",
            "SourceDbClusterResourceId", "RestoreToTime", "RestoreType", "UseLatestRestorableTime",
            "SnapshotIdentifier");
    /**
     * What a restored cluster has from its source and not from its template. The record of the createOnly values has
     * what the template said of them for such a cluster only, so an update does not replace it for having them.
     */
    private static final List<String> DB_CLUSTER_RESTORED = List.of("DatabaseName", "EngineMode", "StorageEncrypted");

    /**
     * The cluster properties that an update changes without ModifyDBCluster, each by actions of its own, and
     * ReplicationSourceIdentifier, for which AWS's handler sends nothing: a cluster stays the read replica it is.
     */
    private static final String[] DB_CLUSTER_NOT_MODIFIED = {"AssociatedRoles", "DeleteAutomatedBackups",
            "EnableHttpEndpoint", "GlobalClusterIdentifier", "ReplicationSourceIdentifier", "Tags"};

    /**
     * The cluster settings changed here that AWS's handler compares with the previous template and sends only when they
     * differ, and MasterUserAuthenticationType, which its source doesn't have yet: a type set outside the stack is not
     * to be undone by an update of something else. The others that an update changes here it sends every time, when the
     * template declares them:
     * https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbcluster/src/main/java/software/amazon/rds/dbcluster/Translator.java#L306-L420
     */
    private static final List<String> DB_CLUSTER_COMPARED = List.of("EnableCloudwatchLogsExports",
            "EnableIAMDatabaseAuthentication", "EnableLocalWriteForwarding", "ManageMasterUserPassword",
            "MasterUserAuthenticationType", "MasterUserPassword", "PreferredBackupWindow",
            "PreferredMaintenanceWindow", "ServerlessV2ScalingConfiguration", "VpcSecurityGroupIds");

    /**
     * The instance properties that an update changes without ModifyDBInstance, each by actions of its own: one that
     * drops the source of a read replica sends PromoteReadReplica.
     */
    private static final String[] DB_INSTANCE_NOT_MODIFIED = {"AssociatedRoles", "AutomaticBackupReplicationKmsKeyId",
            "AutomaticBackupReplicationRegion", "AutomaticBackupReplicationRetentionPeriod",
            "DeleteAutomatedBackups", "SourceDBClusterIdentifier", "SourceDBInstanceIdentifier", "Tags"};

    private static final List<String> BACKUP_REPLICATION = List.of("AutomaticBackupReplicationRegion",
            "AutomaticBackupReplicationRetentionPeriod", "AutomaticBackupReplicationKmsKeyId");
    private static final String DB_TAGS_PRIOR_ATTR = "__FlociDbTagsPrior";
    /**
     * What an update that changed the stored tags of a DB instance or cluster needs to undo it: a JSON object
     * with {@code restore}, the value each key it touched held before, and {@code absent}, the keys it touched
     * that held none. These are the stored tags, which a tag added or changed outside the stack may have made
     * differ from what the template declared before. {@link #rollbackUpdate} puts them back, and drops the
     * record once they are.
     */
    private static final String DB_TAGS_UNDO_ATTR = "__FlociDbTagsUndo";
    /** The ARN of a DB cluster parameter group, which the type has no attribute for. */
    private static final String CLUSTER_PARAMETER_GROUP_ARN_ATTR = "__FlociDbClusterParameterGroupArn";
    private static final String MANAGED_SECRET_ATTR = "MasterUserSecret.SecretArn";

    /**
     * The {@code Tags} the template declared at the last successful provision of a DB instance or
     * cluster, a JSON object of key to value. An update removes only keys this record names and the
     * template no longer declares, so a tag added outside the stack is left in place. The record an
     * update overwrote is kept until the update commits, so a rollback of an in-place update knows
     * which tags to put back.
     */
    private static final CreateOnlyInputs DB_TAGS = new CreateOnlyInputs("__FlociDbTags", DB_TAGS_PRIOR_ATTR);

    /**
     * What an update that kept a DB instance or cluster needs for {@link #rollbackUpdate}: the region
     * and whether it changed anything else, which has no rollback here. An instance's record holds
     * what the update changed ({@link #recordInPlaceUpdate}); a cluster's holds all it can change
     * (see {@link DbClusterInPlaceState}).
     * Neither holds a password: it names the one {@link #HELD_PASSWORDS} holds for the update, and
     * the secret reference the previous template gave it by, if any.
     */
    static final String DB_INSTANCE_PRIOR_IN_PLACE_ATTR = "__FlociDbInstancePriorInPlaceUpdate";
    /**
     * The previous master password of each in-place update in flight, under the id its record
     * names: in memory, for the update alone, and dropped with the record at its commit or rollback.
     * The record is saved with the stack, so it never holds the password itself.
     */
    private static final Map<String, String> HELD_PASSWORDS = new ConcurrentHashMap<>();

    private final RdsService rdsService;
    private final RdsFamilyIdentifiers familyIdentifiers;
    private final CfnDynamicReferences dynamicReferences;
    private final CfnOperationCaller operationCaller;
    private final RdsExpressClusters expressClusters;
    private final CfnResourceAccess access;

    @Inject
    public RdsCfnProvisioner(RdsService rdsService, RdsFamilyIdentifiers familyIdentifiers,
                             CfnDynamicReferences dynamicReferences, CfnOperationCaller operationCaller,
                             RdsExpressClusters expressClusters, CfnResourceAccess access) {
        this.rdsService = rdsService;
        this.familyIdentifiers = familyIdentifiers;
        this.dynamicReferences = dynamicReferences;
        this.operationCaller = operationCaller;
        this.expressClusters = expressClusters;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(
                "AWS::RDS::DBSubnetGroup",
                "AWS::RDS::DBParameterGroup",
                "AWS::RDS::DBClusterParameterGroup",
                "AWS::RDS::DBInstance",
                "AWS::RDS::DBCluster");
    }

    /** Which requests an update sends for the parameters of a group hangs on those the group has. */
    @Override
    public Set<String> requiredParts(String resourceType) {
        return resourceType.endsWith("ParameterGroup") ? Set.of("Parameters") : Set.of();
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        switch (r.getResourceType()) {
            case "AWS::RDS::DBSubnetGroup" -> provisionDbSubnetGroup(r, props, engine, ctx, region);
            case "AWS::RDS::DBParameterGroup" -> provisionDbParameterGroup(r, props, engine, ctx, region);
            case "AWS::RDS::DBClusterParameterGroup" ->
                    provisionDbClusterParameterGroup(r, props, engine, ctx, region);
            case "AWS::RDS::DBInstance" -> provisionDbInstance(r, props, engine, ctx, region);
            case "AWS::RDS::DBCluster" -> provisionDbCluster(r, props, engine, ctx, region);
            default -> throw new IllegalStateException(
                    "RdsCfnProvisioner received an unsupported type: " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case "AWS::RDS::DBInstance" -> CfnDeletes.safeDelete("DB instance", physicalId,
                    () -> rdsService.deleteDbInstance(physicalId, region), "DBInstanceNotFound");
            case "AWS::RDS::DBCluster" -> deleteCluster(physicalId, region, true);
            case "AWS::RDS::DBSubnetGroup" -> CfnDeletes.safeDelete("DB subnet group", physicalId,
                    () -> rdsService.deleteDbSubnetGroup(physicalId, region), "DBSubnetGroupNotFoundFault");
            case "AWS::RDS::DBParameterGroup" -> CfnDeletes.safeDelete("DB parameter group", physicalId,
                    () -> rdsService.deleteDbParameterGroup(physicalId, region), "DBParameterGroupNotFound");
            case "AWS::RDS::DBClusterParameterGroup" -> CfnDeletes.safeDelete("DB cluster parameter group",
                    physicalId, () -> rdsService.deleteDbClusterParameterGroup(physicalId, region),
                    "DBClusterParameterGroupNotFound");
            default -> throw new IllegalStateException(
                    "RdsCfnProvisioner received an unsupported type: " + resourceType);
        }
    }

    /**
     * Deletes the instance or cluster of the stack. {@code DeletionPolicy: Snapshot}: it is deleted only once its
     * snapshot exists, and a snapshot that cannot be taken fails the delete and keeps it. Where {@code Snapshot} is
     * only the default of the type, one Floci can never snapshot is deleted without, and the log says so.
     */
    @Override
    public void delete(StackResource resource, String region) {
        String id = resource.getPhysicalId();
        FinalSnapshot snapshot = finalSnapshot(resource, region);
        if (snapshot != null && snapshot.impossible() == null) {
            takeSnapshot(snapshot.instance(), id, snapshot.snapshot(), region);
        } else if (snapshot != null) {
            LOG.warnv("Deleting {0} {1} of the stack without the final snapshot AWS takes of it by default: {2}",
                    snapshot.instance() ? "DB instance" : "DB cluster", id, snapshot.impossible());
        }
        if ("AWS::RDS::DBInstance".equals(resource.getResourceType())
                && "false".equals(DB_INSTANCE_DELETE_BACKUPS.read(resource.getAttributes()))) {
            deleteInstanceKeepingBackups(id, region);
            return;
        }
        if ("AWS::RDS::DBCluster".equals(resource.getResourceType())
                && "false".equals(DB_CLUSTER_DELETE_BACKUPS.read(resource.getAttributes()))) {
            deleteCluster(id, region, false);
            return;
        }
        delete(resource.getResourceType(), id, region);
    }

    /**
     * The snapshot a delete of an instance or cluster takes first. The delete goes on without it when
     * {@code impossible} says why Floci cannot take one, which it does only for a template that did not ask for the
     * snapshot.
     */
    private record FinalSnapshot(boolean instance, CfnFinalSnapshots.Numbered snapshot, String impossible) {
    }

    /** The snapshot the delete of {@code resource} takes first, or null when it takes none. */
    private FinalSnapshot finalSnapshot(StackResource resource, String region) {
        boolean instance = "AWS::RDS::DBInstance".equals(resource.getResourceType());
        boolean cluster = "AWS::RDS::DBCluster".equals(resource.getResourceType());
        if (!CfnFinalSnapshots.owed(resource) || !(instance || cluster)) {
            return null;
        }
        String id = resource.getPhysicalId();
        CfnFinalSnapshots.Numbered snapshot = instance ? instanceSnapshot(id, region) : clusterSnapshot(id, region);
        if (snapshot == null) {
            return null;
        }
        String impossible = !resource.isDeletionPolicyByDefault() ? null
                : instance ? rdsService.snapshotImpossibleReason(rdsService.getDbInstance(id, region))
                : rdsService.snapshotImpossibleReason(rdsService.getDbCluster(id, region));
        return new FinalSnapshot(instance, snapshot, impossible);
    }

    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        Map<String, JsonNode> requests = new LinkedHashMap<>();
        FinalSnapshot snapshot = finalSnapshot(resource, region);
        if (snapshot != null && snapshot.impossible() == null) {
            requests.putAll(snapshot.instance()
                    ? Map.of("rds:CreateDBSnapshot", MAPPER.createObjectNode()
                            .put("DBInstanceIdentifier", resource.getPhysicalId())
                            .put("DBSnapshotIdentifier", snapshot.snapshot().id()))
                    : CfnClusterSnapshots.request(resource.getPhysicalId(), snapshot.snapshot().id()));
        }
        if ("AWS::RDS::DBCluster".equals(resource.getResourceType())) {
            rdsService.onlyExpressWriter(resource.getPhysicalId(), region)
                    .ifPresent(writer -> requests.put(DELETE_INSTANCE, instanceNamed(writer)));
        }
        return requests;
    }

    private static ObjectNode instanceNamed(String id) {
        return MAPPER.createObjectNode().put("DBInstanceIdentifier", id);
    }

    /**
     * AWS gives a DB cluster, and a DB instance whose template names no {@code DBClusterIdentifier}, the policy
     * {@code Snapshot}: a template that sets none loses no data to the delete of its stack.
     */
    @Override
    public String defaultDeletionPolicy(String resourceType, JsonNode properties) {
        return switch (resourceType) {
            case "AWS::RDS::DBCluster" -> "Snapshot";
            case "AWS::RDS::DBInstance" -> isPropertySet(properties, "DBClusterIdentifier") ? null : "Snapshot";
            default -> null;
        };
    }

    private static boolean isPropertySet(JsonNode properties, String name) {
        JsonNode value = properties == null ? null : properties.path(name);
        return value != null && !value.isMissingNode() && !value.isNull()
                && !(value.isString() && value.asText().isBlank());
    }

    private void takeSnapshot(boolean instance, String id, CfnFinalSnapshots.Numbered snapshot, String region) {
        if (instance) {
            snapshot.take("DB instance", id,
                    snapshotId -> rdsService.createDbSnapshot(snapshotId, id, Map.of(), region),
                    snapshotId -> rdsService.deleteDbSnapshot(snapshotId, region));
        } else {
            snapshot.take("DB cluster", id,
                    snapshotId -> rdsService.createDbClusterSnapshot(snapshotId, id, Map.of(), region),
                    snapshotId -> rdsService.deleteDbClusterSnapshot(snapshotId, region));
        }
    }

    /**
     * Deletes a DB cluster, with the writer that came with its express configuration: "When CloudFormation deletes the
     * DB cluster, it also deletes the writer DB instance." Any other instance of the cluster keeps it from being
     * deleted, and nothing is.
     */
    private void deleteCluster(String id, String region, boolean deleteAutomatedBackups) {
        CfnDeletes.safeDelete("DB cluster", id, () -> {
            if (rdsService.onlyExpressWriter(id, region).isPresent()) {
                rdsService.deleteDbCluster(id, region, deleteAutomatedBackups, null, true);
            } else if (deleteAutomatedBackups) {
                rdsService.deleteDbCluster(id, region);
            } else {
                rdsService.deleteDbCluster(id, region, false);
            }
        }, "DBClusterNotFoundFault");
    }

    private void deleteInstanceKeepingBackups(String id, String region) {
        CfnDeletes.safeDelete("DB instance", id, () -> rdsService.deleteDbInstance(id, region, false),
                "DBInstanceNotFound");
    }

    // ── replacement lifecycle: every type records a replacement through ReplacementCleanup, and a
    // resource that replaced nothing answers "no cleanup owed" through its own empty-record handling ──

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        // An in-place update owes no cleanup, so the engine calls clearUpdate only after a
        // replacement: the records a rollback would have spent go here, or the next update's
        // rollback would put back the ones this update replaced.
        clearPriorRecords(resource);
        return ReplacementCleanup.complete(resource, displacedDeleter(resource));
    }

    /**
     * What deletes an entity a committed update displaced. {@code UpdateReplacePolicy: Snapshot}: a DB instance is
     * deleted only once its snapshot exists, and a snapshot that cannot be taken keeps the instance owed its delete,
     * for the engine's retries. An instance whose template said {@code DeleteAutomatedBackups: false} keeps them.
     */
    private ReplacementCleanup.Deleter displacedDeleter(StackResource resource) {
        boolean snapshot = "Snapshot".equals(resource.getUpdateReplacePolicy());
        return (resourceType, physicalId, region) -> {
            boolean instance = "AWS::RDS::DBInstance".equals(resourceType);
            if (!instance && !"AWS::RDS::DBCluster".equals(resourceType)) {
                delete(resourceType, physicalId, region);
                return;
            }
            CfnFinalSnapshots.Numbered owed = !snapshot ? null
                    : instance ? instanceSnapshot(physicalId, region) : clusterSnapshot(physicalId, region);
            if (owed != null) {
                takeSnapshot(instance, physicalId, owed, region);
            }
            if ("false".equals(ReplacementCleanup.noted(resource, physicalId, KEEP_BACKUPS_NOTE))) {
                if (instance) {
                    deleteInstanceKeepingBackups(physicalId, region);
                } else {
                    deleteCluster(physicalId, region, false);
                }
            } else {
                delete(resourceType, physicalId, region);
            }
        };
    }

    /**
     * The snapshot an instance about to be deleted gets, or null when it gets none. It is named after the instance and
     * its resource id, so that a retry after a failed delete finds the snapshot of that, and a later instance of the
     * same name gets its own. A cluster member has no data of its own to snapshot, RDS takes no final snapshot of a
     * read replica, one already gone has none left, and one being deleted may have its snapshot already.
     */
    private CfnFinalSnapshots.Numbered instanceSnapshot(String instanceId, String region) {
        DbInstance instance;
        try {
            instance = rdsService.getDbInstance(instanceId, region);
        } catch (AwsException notFound) {
            if (!"DBInstanceNotFound".equals(notFound.getErrorCode())) {
                throw notFound;
            }
            return null;
        }
        if (blankToNull(instance.getDbClusterIdentifier()) != null || instance.hasReadReplicaSource()) {
            return null;
        }
        String resourceId = instance.getDbiResourceId();
        String name = instanceId + "-" + (resourceId == null ? "replaced"
                : resourceId.replace("db-", "").toLowerCase(Locale.ROOT));
        return CfnFinalSnapshots.Numbered.next(name, instance.getStatus() == DbInstanceStatus.DELETING,
                rdsService.describeDbSnapshots(null, instanceId, region).stream()
                        .map(DbSnapshot::getDbSnapshotIdentifier));
    }

    /** Like {@link #instanceSnapshot}, for a cluster, which has the data of its members. */
    private CfnFinalSnapshots.Numbered clusterSnapshot(String clusterId, String region) {
        String name = CfnClusterSnapshots.nameOf(clusterId,
                () -> rdsService.getDbCluster(clusterId, region).getDbClusterResourceId());
        return name == null ? null : CfnFinalSnapshots.Numbered.next(name,
                rdsService.getDbCluster(clusterId, region).getStatus() == DbInstanceStatus.DELETING,
                rdsService.describeDbClusterSnapshots(null, clusterId, null, region).stream()
                        .map(DbClusterSnapshot::getDbClusterSnapshotIdentifier));
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return "AWS::RDS::DBInstance".equals(resource.getResourceType())
                && resource.getAttributes().containsKey(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        clearPriorRecords(resource);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record: the resource names the displaced cluster
     * or instance again and the replacement is deleted. The createOnly and roles records follow it
     * back, since {@link ReplacementCleanup} leaves {@code __Floci} attributes alone, even when the
     * replacement's delete fails, as the resource names the displaced one from then on. Without a
     * record the update was in place: the settings, roles and VPC security groups of a cluster or an
     * instance are put back from its snapshot. A role that cannot be put back fails the rollback and
     * keeps the record, so a retry tries again. The tags an in-place update changed are put back
     * first, whichever type it kept. An instance keeps its storage and engine version, as CloudFormation
     * sends neither for a rollback. Its subnet group and place as a read replica are not put back either,
     * and the engine reports such an update as not rolled back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean retagged = false;
        if (!ReplacementCleanup.hasReplacement(resource)) {
            // Before the records go back, so that a refused restore leaves what a retry needs.
            retagged = restoreTagsOfInPlaceUpdate(resource);
        }
        // A parameter group has nothing else that an update changes in place.
        if (RdsCfnParameters.rollback(rdsService, resource)
                || retagged && resource.getResourceType().endsWith("ParameterGroup")) {
            DB_TAGS.restorePrior(resource);
            return true;
        }
        boolean replaced;
        try {
            replaced = ReplacementCleanup.rollback(resource, this::delete);
        } finally {
            restorePriorRecords(resource);
        }
        if (replaced) {
            dropInPlaceRecord(resource);
            return true;
        }
        return restoreDbInstanceInPlaceUpdate(resource);
    }

    /**
     * Whether the former password has to be read by its reference to Parameter Store, as after a restart. The parameter
     * may hold another by now, and the stack may have kept what it held.
     */
    @Override
    public boolean undoTakesPreviousProperties(StackResource resource) {
        JsonNode record = inPlaceRecord(resource);
        String held = textOrNull(record.path("passwordHeld"));
        return held != null && !HELD_PASSWORDS.containsKey(held) && record.has("passwordReference");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource, JsonNode previousProperties, ProvisionContext ctx) {
        if (inPlaceRecord(resource) instanceof ObjectNode record) {
            holdPassword(record, ctx.engine().deployedReferences()
                    .get(JsonNodes.asText(record.path("passwordReference"), "")), null);
            resource.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR, record.toString());
        }
        return rollbackUpdate(resource);
    }

    private static void restorePriorRecords(StackResource resource) {
        DB_CLUSTER_CREATE_ONLY.restorePrior(resource);
        ASSOCIATED_ROLES.restorePrior(resource);
        DB_INSTANCE_STORAGE_ENCRYPTED.restorePrior(resource);
        DB_INSTANCE_KMS_KEY_ID.restorePrior(resource);
        DB_INSTANCE_DELETE_BACKUPS.restorePrior(resource);
        DB_CLUSTER_DELETE_BACKUPS.restorePrior(resource);
        DB_TAGS.restorePrior(resource);
    }

    private static void clearPriorRecords(StackResource resource) {
        DB_CLUSTER_CREATE_ONLY.clearPrior(resource);
        ASSOCIATED_ROLES.clearPrior(resource);
        DB_INSTANCE_STORAGE_ENCRYPTED.clearPrior(resource);
        DB_INSTANCE_KMS_KEY_ID.clearPrior(resource);
        DB_INSTANCE_DELETE_BACKUPS.clearPrior(resource);
        DB_CLUSTER_DELETE_BACKUPS.clearPrior(resource);
        DB_TAGS.clearPrior(resource);
        resource.getAttributes().remove(DB_TAGS_UNDO_ATTR);
        RdsCfnParameters.dropUndo(resource);
        dropInPlaceRecord(resource);
    }

    /** Drops the in-place update's record, and the password {@link #HELD_PASSWORDS} holds for it. */
    private static void dropInPlaceRecord(StackResource resource) {
        forgetHeldPassword(resource.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR));
    }

    private static void forgetHeldPassword(String record) {
        if (record == null) {
            return;
        }
        try {
            String held = textOrNull(MAPPER.readTree(record).path("passwordHeld"));
            if (held != null) {
                HELD_PASSWORDS.remove(held);
            }
        } catch (JacksonException ignored) {
            // a record that cannot be read names no held password
        }
    }

    /** The template's {@code Tags}, read as a DB proxy's are; a template without them declares none. */
    private Map<String, String> declaredTags(JsonNode props, CloudFormationTemplateEngine engine) {
        return Map.copyOf(parseCfnTags(props != null ? props.get("Tags") : null, engine));
    }

    /** The tags a {@code __FlociDbTags} record names: none when the resource has no record or it cannot be read. */
    private static Map<String, String> recordedTags(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            Map<String, String> tags = new HashMap<>();
            if (node.isObject()) {
                node.properties().iterator().forEachRemaining(
                        e -> tags.put(e.getKey(), JsonNodes.asText(e.getValue(), "")));
            }
            return Map.copyOf(tags);
        } catch (JacksonException e) {
            LOG.warnv("Ignoring unreadable DB tags record: {0}", raw);
            return Map.of();
        }
    }

    /**
     * Records the tags the template declared, for the next update to compare against and for a rollback
     * to put back. A resource that never declared tags carries no record, and one the template leaves as
     * it was keeps its record and drops a stale prior one.
     */
    private static void recordDeclaredTags(StackResource r, ProvisionContext ctx,
                                           Map<String, String> attributesBefore, Map<String, String> declared) {
        if (declared.equals(recordedTags(DB_TAGS.read(attributesBefore)))) {
            DB_TAGS.clearPrior(r);
            return;
        }
        ObjectNode record = MAPPER.createObjectNode();
        declared.keySet().stream().sorted().forEach(key -> record.put(key, declared.get(key)));
        DB_TAGS.record(r, ctx, attributesBefore, record.toString());
    }

    /** What a retag did to the stored tags: the value each key it touched held before, and the ones that held none. */
    private record TagUndo(Map<String, String> restore, List<String> absent) {

        ObjectNode toJson() {
            ObjectNode node = MAPPER.createObjectNode();
            ObjectNode values = node.putObject("restore");
            restore.keySet().stream().sorted().forEach(key -> values.put(key, restore.get(key)));
            ArrayNode keys = node.putArray("absent");
            absent.forEach(keys::add);
            return node;
        }

        static TagUndo fromJson(String raw) {
            try {
                JsonNode node = MAPPER.readTree(raw);
                Map<String, String> restore = new LinkedHashMap<>();
                node.path("restore").properties().iterator().forEachRemaining(
                        e -> restore.put(e.getKey(), JsonNodes.asText(e.getValue(), "")));
                List<String> absent = new ArrayList<>();
                node.path("absent").forEach(key -> absent.add(JsonNodes.asText(key)));
                return new TagUndo(restore, absent);
            } catch (JacksonException e) {
                throw new IllegalStateException("Could not read the saved tag change", e);
            }
        }
    }

    /**
     * Moves the stored tags of a kept resource to the {@code declared} ones, in one commit: the keys the template
     * dropped are removed and the tags it gained or changed are set. A tag it did not change is left as it is, and so
     * is one added outside the stack. The answer says what each key it touched held in the store, taken in the same
     * step, so the change can be undone exactly, or is null when there is nothing to change. An update known to leave
     * the tags changes none, not even one on record that the previous template no longer has, as a skipped rollback
     * leaves it: nobody was asked for the right to that.
     *
     * <p>What it declared before is on record. The previous properties have the keys of a failed update that was not
     * undone, too, and those of a resource from before tags were recorded. Whether such an update wrote a tag is not
     * known, so the next one writes them all.
     */
    private TagUndo retag(StackResource r, ProvisionContext ctx, Map<String, String> attributesBefore, String arn,
                          Map<String, String> declared) {
        if (ctx.leavesTags(r)) {
            return null;
        }
        Map<String, String> recorded = recordedTags(DB_TAGS.read(attributesBefore));
        Set<String> removed = new TreeSet<>(
                CfnStackTags.templateKeys(r.getResourceType(), ctx.priorProperties(), ctx.priorEngine()));
        removed.addAll(recorded.keySet());
        removed.removeAll(declared.keySet());
        Map<String, String> set = new TreeMap<>(ctx.givenTags(r, declared));
        if (!ctx.writesAll()) {
            set.entrySet().removeAll(recorded.entrySet());
        }
        return set.isEmpty() && removed.isEmpty() ? null : changeStoredTags(arn, set, List.copyOf(removed));
    }

    private TagUndo changeStoredTags(String arn, Map<String, String> set, List<String> removed) {
        Map<String, String> before = rdsService.replaceTags(arn, set, removed);
        Map<String, String> restore = new LinkedHashMap<>();
        List<String> absent = new ArrayList<>();
        Stream.concat(removed.stream(), set.keySet().stream()).sorted().forEach(key -> {
            if (before.containsKey(key)) {
                restore.put(key, before.get(key));
            } else {
                absent.add(key);
            }
        });
        return new TagUndo(restore, absent);
    }

    private void restoreStoredTags(String arn, TagUndo undo) {
        rdsService.replaceTags(arn, undo.restore(), undo.absent());
    }

    /** The secret RDS keeps the master password in, null for a password it does not manage. */
    private static void putManagedSecret(StackResource r, String secretArn) {
        if (secretArn == null) {
            r.getAttributes().remove(MANAGED_SECRET_ATTR);
        } else {
            r.getAttributes().put(MANAGED_SECRET_ATTR, secretArn);
        }
    }

    /** Keeps what a rollback needs to undo the retag this update made, or drops what an earlier update kept. */
    private static void recordTagUndo(StackResource r, TagUndo undo) {
        if (undo == null) {
            r.getAttributes().remove(DB_TAGS_UNDO_ATTR);
        } else {
            r.getAttributes().put(DB_TAGS_UNDO_ATTR, undo.toJson().toString());
        }
    }

    /**
     * Puts back the tags an update that kept the instance or cluster changed, each as the store held it before.
     * The saved undo is dropped only after the tags are back, so a refused restore fails the rollback and a
     * retried one tries again.
     *
     * @return whether the update had changed any
     */
    private boolean restoreTagsOfInPlaceUpdate(StackResource resource) {
        Map<String, String> attributes = resource.getAttributes();
        String saved = attributes.get(DB_TAGS_UNDO_ATTR);
        if (saved == null) {
            return false;
        }
        String arnAttribute = switch (resource.getResourceType()) {
            case "AWS::RDS::DBCluster" -> "DBClusterArn";
            case "AWS::RDS::DBSubnetGroup" -> "DBSubnetGroupArn";
            case "AWS::RDS::DBParameterGroup" -> "DBParameterGroupArn";
            case "AWS::RDS::DBClusterParameterGroup" -> CLUSTER_PARAMETER_GROUP_ARN_ATTR;
            default -> "DBInstanceArn";
        };
        String arn = attributes.get(arnAttribute);
        if (arn == null) {
            throw new IllegalStateException("Could not restore the tags of " + resource.getLogicalId()
                    + ": its ARN was not recorded.");
        }
        restoreStoredTags(arn, TagUndo.fromJson(saved));
        attributes.remove(DB_TAGS_UNDO_ATTR);
        return true;
    }

    /**
     * Puts back what an update that kept the instance changed, and answers whether that undid the whole
     * update. The saved record is dropped only once all of it is back, so an instance gone since the
     * update fails the rollback, and a retried one tries again. What cannot be put back is thrown, so the stack
     * gives the reason. A record carrying the {@code cluster} flag puts back a DB cluster's settings the same way.
     */
    private boolean restoreDbInstanceInPlaceUpdate(StackResource resource) {
        JsonNode prior = inPlaceRecord(resource);
        if (prior.isMissingNode()) {
            return false;
        }
        String id = resource.getPhysicalId();
        String region = JsonNodes.asText(prior.path("region"));
        if (!JsonNodes.asBoolean(prior.path("cluster"), false)) {
            restoreDbInstance(id, region, prior);
        } else if (!prior.path("httpEndpoint").isMissingNode()) {
            DbClusterInPlaceState.restore(rdsService, id, prior, recordPassword(prior),
                    operationCaller.caller(region));
        } else if (prior.path("vpcSecurityGroups").isArray()) {
            // a cluster record from before the settings were kept holds only the groups
            rdsService.setDbClusterRequestSettings(id, region, groups(prior), null, null);
        }
        dropInPlaceRecord(resource);
        return !JsonNodes.asBoolean(prior.path("otherChanges"), true);
    }

    private static JsonNode inPlaceRecord(StackResource resource) {
        String saved = resource.getAttributes().get(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
        try {
            return saved == null ? MAPPER.missingNode() : MAPPER.readTree(saved);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the saved in-place update of "
                    + resource.getLogicalId(), e);
        }
    }

    private static List<String> groups(JsonNode prior) {
        return prior.path("vpcSecurityGroups").valueStream().map(JsonNodes::asText).toList();
    }

    /**
     * Puts back what the record {@code prior} has. A role that cannot be, or a former password that is not known any
     * more, is thrown after everything else is back.
     */
    private void restoreDbInstance(String id, String region, JsonNode prior) {
        if (prior.path("vpcSecurityGroups").isArray()) {
            rdsService.setDbInstanceVpcSecurityGroups(region, id, groups(prior));
        }
        String instanceClass = textOrNull(prior.path("instanceClass"));
        String password = recordPassword(prior);
        Boolean iamAuthentication = prior.has("iamAuthentication")
                ? JsonNodes.asBoolean(prior.path("iamAuthentication"), false) : null;
        if (instanceClass != null || password != null || iamAuthentication != null) {
            rdsService.modifyDbInstance(id, password, iamAuthentication, null, null, null, region, null,
                    DbInstanceSettings.unchanged(), null, new DbInstanceScalingChanges(instanceClass, null, null, null),
                    null, null);
        }
        if (prior.path("instanceSettings").isObject()) {
            rdsService.restoreDbInstanceSettings(region, id,
                    MAPPER.convertValue(prior.path("instanceSettings"), DbInstanceStoredSettings.class));
        }
        RuntimeException failure = null;
        for (DbRoleAssociation role : readAssociatedRoles(prior.path("rolesAdded").toString())) {
            if (containsRole(rdsService.getDbInstance(id, region).getAssociatedRoles(), role)) {
                failure = undoStep(failure, () -> rdsService.removeRoleFromDbInstance(region, id, role.getRoleArn(),
                        role.getFeatureName()), "remove", role, "DB instance", id);
            }
        }
        for (DbRoleAssociation role : readAssociatedRoles(prior.path("rolesRemoved").toString())) {
            if (!containsRole(rdsService.getDbInstance(id, region).getAssociatedRoles(), role)) {
                failure = undoStep(failure, () -> rdsService.addRoleToDbInstance(region, id, role.getRoleArn(),
                        role.getFeatureName()), "restore", role, "DB instance", id);
            }
        }
        // After the settings, since a source that keeps no backups of its own cannot replicate any.
        if (prior.path("backupReplication").isObject()) {
            restoreBackupReplication(rdsService.getDbInstance(id, region), prior.path("backupReplication"));
        }
        if (password == null && prior.has("passwordHeld")) {
            failure = firstFailure(failure, passwordNotKnown("DB instance", id, "ModifyDBInstance"));
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void provisionDbSubnetGroup(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                        ProvisionContext ctx, String region) {
        String explicitName = resolveOptional(props, "DBSubnetGroupName", engine);
        // A stack an older build provisioned recorded the name as written; RDS names are lower case.
        String priorPhysicalId = ctx.isUpdate() && ctx.priorPhysicalId() != null
                ? RdsService.subnetGroupName(ctx.priorPhysicalId()) : null;
        String name;
        if (explicitName != null && !explicitName.isBlank()) {
            name = RdsService.subnetGroupName(explicitName);
        } else if (priorPhysicalId != null) {
            // No explicit name: keep the name RDS already has on file instead of generating a fresh
            // one on every update, which would otherwise orphan the previously provisioned group.
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }
        String description = firstNonBlank(resolveOptional(props, "DBSubnetGroupDescription", engine),
                "Managed by CloudFormation");
        // SubnetIds may be a literal array, or a list-valued intrinsic such as CDK's
        // Fn::Split over a cross-stack Fn::ImportValue when the source VPC exports its
        // subnet ids as one comma-joined value (issue #2937).
        List<String> subnetIds = props != null && props.has("SubnetIds")
                ? engine.resolveStringList(props.get("SubnetIds"))
                : new ArrayList<>();

        // On UpdateStack, provision() is re-invoked for every resource regardless of whether its
        // properties actually changed, so a same-named group already on file must be reconciled in
        // place rather than re-created (createDbSubnetGroup throws DBSubnetGroupAlreadyExists).
        DbSubnetGroup existing = sameNameExistingResource(priorPhysicalId, name, n -> rdsService.getDbSubnetGroup(n, region));
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        Map<String, String> tags = declaredTags(props, engine);
        DbSubnetGroup group;
        // A renamed group is created first; the one it displaces goes once the update commits.
        boolean renamed = existing == null && priorPhysicalId != null && !priorPhysicalId.equals(name);
        if (existing != null) {
            group = ctx.leavesAllBut(r.getResourceType(), props, "Tags") ? existing
                    : rdsService.modifyDbSubnetGroup(name,
                            ctx.leaves(r.getResourceType(), props, "DBSubnetGroupDescription") ? null : description,
                            subnetIds, region);
        } else {
            ctx.requireCreate(r, props);
            requireDisplacedDelete(r, ctx, name, attributesBefore);
            group = rdsService.createDbSubnetGroup(name, description, subnetIds, region, tags);
        }
        r.setPhysicalId(group.getDbSubnetGroupName());
        r.getAttributes().put("DBSubnetGroupName", group.getDbSubnetGroupName());
        if (group.getDbSubnetGroupArn() != null) {
            r.getAttributes().put("DBSubnetGroupArn", group.getDbSubnetGroupArn());
        }
        recordTags(r, ctx, attributesBefore, tags,
                existing == null ? null : retag(r, ctx, attributesBefore, group.getDbSubnetGroupArn(), tags));
        ReplacementCleanup.record(r, ctx, attributesBefore, renamed);
    }

    private static void recordTags(StackResource r, ProvisionContext ctx, Map<String, String> attributesBefore,
                                   Map<String, String> declared, TagUndo undo) {
        recordDeclaredTags(r, ctx, attributesBefore, declared);
        recordTagUndo(r, undo);
    }

    /**
     * Asks, before the update makes the new entity, for what deleting the one it displaces takes: the cleanup after
     * the update does that delete, and a role that may not should fail the update before anything is made, not
     * there. {@code UpdateReplacePolicy: Retain} keeps the displaced entity and asks nothing.
     *
     * @return whether the displaced entity is to be deleted
     */
    private static boolean requireDisplacedDelete(StackResource r, ProvisionContext ctx, String newPhysicalId,
                                                  Map<String, String> attributesBefore) {
        String prior = ctx.priorPhysicalId();
        if (!ctx.isUpdate() || prior.equals(newPhysicalId) || CfnResourceDispatcher.isStub(prior, attributesBefore)
                || "Retain".equals(ctx.updateReplacePolicy())) {
            return false;
        }
        ctx.requireDelete(r);
        return true;
    }

    /** Asks for the snapshot the cleanup takes of a displaced cluster under {@code UpdateReplacePolicy: Snapshot}. */
    private void requireDisplacedClusterSnapshot(StackResource r, ProvisionContext ctx, String region) {
        if (!"Snapshot".equals(ctx.updateReplacePolicy())) {
            return;
        }
        String clusterId = ctx.priorPhysicalId();
        CfnFinalSnapshots.Numbered snapshot = clusterSnapshot(clusterId, region);
        if (snapshot != null) {
            ctx.requireUpdateCall(r, "rds:CreateDBClusterSnapshot", MAPPER.createObjectNode()
                    .put("DBClusterIdentifier", clusterId).put("DBClusterSnapshotIdentifier", snapshot.id()));
        }
    }

    /** Asks for the snapshot the cleanup takes of a displaced instance under {@code UpdateReplacePolicy: Snapshot}. */
    private void requireDisplacedSnapshot(StackResource r, ProvisionContext ctx, String region) {
        if (!"Snapshot".equals(ctx.updateReplacePolicy())) {
            return;
        }
        String instanceId = ctx.priorPhysicalId();
        CfnFinalSnapshots.Numbered snapshot = instanceSnapshot(instanceId, region);
        if (snapshot != null) {
            ctx.requireUpdateCall(r, "rds:CreateDBSnapshot", MAPPER.createObjectNode()
                    .put("DBInstanceIdentifier", instanceId).put("DBSnapshotIdentifier", snapshot.id()));
        }
    }

    private void provisionDbParameterGroup(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                           ProvisionContext ctx, String region) {
        String explicitName = resolveOptional(props, "DBParameterGroupName", engine);
        String priorPhysicalId = r.getPhysicalId();
        String name;
        if (explicitName != null && !explicitName.isBlank()) {
            name = StoredNames.kept(rdsService, "DBParameterGroupName", explicitName, priorPhysicalId, engine);
        } else if (priorPhysicalId != null) {
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }
        RdsCfnParameters.dropUndo(r);
        String description = firstNonBlank(requiredText(r, "Description", props, ctx), "Managed by CloudFormation");
        String family = requiredText(r, "Family", props, ctx);
        Map<String, String> parameters = RdsCfnParameters.ofTemplate(props, engine);

        // DBParameterGroupName, Family and Description are all immutable on real AWS (any change
        // replaces the resource), so a same-named group already on file gets its tags and parameters, not a re-create.
        DbParameterGroup existing = sameNameExistingResource(priorPhysicalId, name,
                n -> rdsService.getDbParameterGroup(n, region));
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        DbParameterGroup group;
        // A renamed group is created first; the one it displaces goes once the update commits.
        boolean renamed = existing == null && priorPhysicalId != null && !priorPhysicalId.equals(name);
        if (existing != null) {
            group = existing;
            updateGroup(r, props, parameters, ctx, name, region, group.getDbParameterGroupArn(), attributesBefore);
        } else {
            ctx.requireCreate(r, props);
            requireDisplacedDelete(r, ctx, name, attributesBefore);
            // The template's Tags are stored with the group's first write, as CreateDBParameterGroup stores them.
            group = rdsService.createDbParameterGroup(name, family, description, declaredTags(props, engine), region);
            setParameters(r, parameters, ctx, name, region);
            recordTags(r, ctx, attributesBefore, declaredTags(props, engine), null);
        }
        r.setPhysicalId(group.getDbParameterGroupName());
        r.getAttributes().put("DBParameterGroupName", group.getDbParameterGroupName());
        if (group.getDbParameterGroupArn() != null) {
            r.getAttributes().put("DBParameterGroupArn", group.getDbParameterGroupArn());
        }
        ReplacementCleanup.record(r, ctx, attributesBefore, renamed);
    }

    private void provisionDbClusterParameterGroup(StackResource r, JsonNode props,
                                                  CloudFormationTemplateEngine engine,
                                                  ProvisionContext ctx, String region) {
        String explicitName = resolveOptional(props, "DBClusterParameterGroupName", engine);
        String priorPhysicalId = r.getPhysicalId();
        String name;
        if (explicitName != null && !explicitName.isBlank()) {
            name = StoredNames.kept(rdsService, "DBClusterParameterGroupName", explicitName, priorPhysicalId, engine);
        } else if (priorPhysicalId != null) {
            name = priorPhysicalId;
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }
        RdsCfnParameters.dropUndo(r);
        String description = firstNonBlank(requiredText(r, "Description", props, ctx), "Managed by CloudFormation");
        String family = requiredText(r, "Family", props, ctx);
        Map<String, String> parameters = RdsCfnParameters.ofTemplate(props, engine);
        if (parameters == null) {
            throw CfnPropertyTypes.modelValidation("#: required key [Parameters] not found)");
        }

        // Same immutability rationale as provisionDbParameterGroup above.
        DbClusterParameterGroup existing = sameNameExistingResource(priorPhysicalId, name,
                n -> rdsService.getDbClusterParameterGroup(n, region));
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        DbClusterParameterGroup group;
        // A renamed group is created first; the one it displaces goes once the update commits.
        boolean renamed = existing == null && priorPhysicalId != null && !priorPhysicalId.equals(name);
        if (existing != null) {
            group = existing;
            r.getAttributes().put(CLUSTER_PARAMETER_GROUP_ARN_ATTR, group.getDbClusterParameterGroupArn());
            updateGroup(r, props, parameters, ctx, name, region, group.getDbClusterParameterGroupArn(),
                    attributesBefore);
        } else {
            ctx.requireCreate(r, props);
            requireDisplacedDelete(r, ctx, name, attributesBefore);
            group = rdsService.createDbClusterParameterGroup(name, family, description, declaredTags(props, engine),
                    region);
            setParameters(r, parameters, ctx, name, region);
            recordTags(r, ctx, attributesBefore, declaredTags(props, engine), null);
        }
        r.setPhysicalId(group.getDbClusterParameterGroupName());
        r.getAttributes().put("DBClusterParameterGroupName", group.getDbClusterParameterGroupName());
        ReplacementCleanup.record(r, ctx, attributesBefore, renamed);
    }

    /**
     * A text the type requires. A stack that an earlier version made without it may be updated without it too, and may
     * go back to a template without it.
     */
    private static String requiredText(StackResource r, String name, JsonNode props, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        PropertyChanges.Kind change = ctx.changes(r.getResourceType(), props).kindOf(name);
        boolean lackedBefore = ctx.takesFormerValues()
                || ctx.isUpdate() && (change == null || change == PropertyChanges.Kind.UNCHANGED);
        return lackedBefore ? value : CfnPropertyTypes.requireText(name, value);
    }

    /** Moves a kept parameter group to the template's tags and parameters; a failure puts back what it changed. */
    private void updateGroup(StackResource r, JsonNode props, Map<String, String> parameters, ProvisionContext ctx,
                             String name, String region, String arn, Map<String, String> attributesBefore) {
        Map<String, String> declared = declaredTags(props, ctx.engine());
        Map<String, String> before = ctx.priorProperties() == null ? Map.of()
                : RdsCfnParameters.declared(ctx.priorProperties().get("Parameters"), ctx.priorEngine());
        RdsCfnParameters.Group group = RdsCfnParameters.group(rdsService, r.getResourceType(), name, region);
        RdsCfnParameters.Change change =
                RdsCfnParameters.change(r.getResourceType(), group.parameters(), before, parameters);
        RdsCfnParameters.require(r, ctx, group, name, change);
        TagUndo undo = retag(r, ctx, attributesBefore, arn, declared);
        try {
            RdsCfnParameters.update(r, group, name, region, change);
        } catch (RuntimeException failure) {
            // The engine does not roll back the resource that failed, unless some of its undo is left to it here.
            recordTagUndo(r, undo);
            if (ctx.mayUndo(r)) {
                undoStep(r, () -> RdsCfnParameters.rollback(rdsService, r), failure);
                if (undo != null) {
                    undoStep(r, () -> {
                        restoreStoredTags(arn, undo);
                        recordTagUndo(r, null);
                    }, failure);
                }
            }
            throw failure;
        }
        recordTags(r, ctx, attributesBefore, declared, undo);
    }

    /** Sets a new group's parameters; the group goes again when RDS refuses them, as no later step names it. */
    private void setParameters(StackResource r, Map<String, String> parameters, ProvisionContext ctx, String name,
                               String region) {
        if (parameters == null || parameters.isEmpty()) {
            return;
        }
        try {
            RdsCfnParameters.group(rdsService, r.getResourceType(), name, region).modify(parameters, null);
        } catch (RuntimeException failure) {
            CfnRollback.removeCreated(r, ctx, name, failure, () -> delete(r.getResourceType(), name, region));
            throw failure;
        }
    }

    private static void undoStep(StackResource r, Runnable undo, RuntimeException failure) {
        try {
            undo.run();
        } catch (RuntimeException undoFailure) {
            CfnRollback.leaveUndo(r, failure, undoFailure);
        }
    }

    /**
     * Provisions an instance. An update that fails keeps what the rollback of the stack needs to undo the part of it
     * that was made, or nothing where none was.
     */
    private void provisionDbInstance(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                     ProvisionContext ctx, String region) {
        String id = r.getPhysicalId();
        DbInstance kept = sameNameExistingResource(id, id, name -> rdsService.getDbInstance(name, region));
        if (kept == null) {
            createOrUpdateDbInstance(r, props, engine, ctx, region, null);
            return;
        }
        DbInstanceInPlaceState before = DbInstanceInPlaceState.of(kept);
        ProvisionContext update = withHeldSettings(ctx, kept);
        String earlier = r.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
        recordTagUndo(r, null);
        try {
            createOrUpdateDbInstance(r, props, engine, update, region, before);
        } catch (RuntimeException failure) {
            DbInstance live = sameNameExistingResource(id, id, name -> rdsService.getDbInstance(name, region));
            if (live != null) {
                recordInPlaceUpdate(r, props, before, live, live.getVpcSecurityGroupIds(), true, update);
            }
            if (r.getAttributes().containsKey(DB_INSTANCE_PRIOR_IN_PLACE_ATTR)) {
                forgetHeldPassword(earlier);
            }
            throw failure;
        }
        forgetHeldPassword(earlier);
    }

    /**
     * {@code ctx} with what {@code instance} has for each setting that the previous template declared with a value that
     * no longer resolves, as one of a deleted parameter for which the stack kept none
     * ({@link CfnDynamicReferences#resolveDeployed}). CloudFormation has the values of the previous deployment, so
     * that is not this update's to fail. Nothing stands in for a gone value that says whether the instance is replaced
     * ({@code StorageEncrypted}, {@code KmsKeyId}, {@code AvailabilityZone}, {@link #DB_INSTANCE_SOURCES}): an update
     * that compares it fails before it changes anything. The password has {@link #previousPassword}.
     */
    private ProvisionContext withHeldSettings(ProvisionContext ctx, DbInstance instance) {
        if (!(ctx.priorProperties() instanceof ObjectNode prior)) {
            return ctx;
        }
        ObjectNode known = prior.deepCopy();
        heldSettings(instance).properties().stream()
                .filter(held -> ctx.previouslyDeclared(held.getKey()) && !resolves(ctx, held.getKey(), held.getValue()))
                .forEach(held -> known.set(held.getKey(), held.getValue()));
        return ctx.withPriorProperties(known);
    }

    /** Whether the previous template's {@code property}, a list, an object or a value as {@code held} is, resolves. */
    private boolean resolves(ProvisionContext ctx, String property, JsonNode held) {
        JsonNode prior = ctx.priorProperties();
        try {
            if (held.isArray()) {
                ctx.priorEngine().resolveNodeOmittingNoValue(prior.get(property));
            } else if (held.isObject()) {
                held.propertyNames().forEach(name -> resolveOptional(prior.get(property), name, ctx.priorEngine()));
            } else {
                resolveOptional(prior, property, ctx.priorEngine());
            }
            return true;
        } catch (AwsException | IllegalStateException unresolved) {
            LOG.debugv("The previous {0} of DB instance {1} no longer resolves: {2}", property, ctx.priorPhysicalId(),
                    unresolved.getMessage());
            return false;
        }
    }

    /** What {@code instance} has of the settings an update changes in place, by the names a template gives them. */
    private ObjectNode heldSettings(DbInstance instance) {
        ObjectNode held = MAPPER.createObjectNode()
                .put("AllocatedStorage", instance.getAllocatedStorage())
                .put("AutoMinorVersionUpgrade", instance.isAutoMinorVersionUpgrade())
                .put("BackupRetentionPeriod", instance.getBackupRetentionPeriod())
                .put("CACertificateIdentifier", instance.getCaCertificateIdentifier())
                .put("CopyTagsToSnapshot", instance.isCopyTagsToSnapshot())
                .put("DBInstanceClass", instance.getDbInstanceClass())
                .put("DBParameterGroupName", instance.getParameterGroupName())
                .put("DatabaseInsightsMode", instance.getDatabaseInsightsMode())
                .put("DeletionProtection", instance.isDeletionProtection())
                .put("EnableIAMDatabaseAuthentication", instance.isIamDatabaseAuthenticationEnabled())
                .put("EnablePerformanceInsights", instance.isPerformanceInsightsEnabled())
                .put("EngineLifecycleSupport", instance.getEngineLifecycleSupport())
                .put("EngineVersion", instance.getEngineVersion())
                .put("Iops", instance.getIops())
                .put("LicenseModel", instance.getLicenseModel())
                .put("ManageMasterUserPassword", instance.getMasterUserSecretArn() != null)
                .put("MaxAllocatedStorage", instance.getMaxAllocatedStorage())
                .put("MonitoringInterval", instance.getMonitoringInterval())
                .put("MonitoringRoleArn", instance.getMonitoringRoleArn())
                .put("MultiAZ", instance.isMultiAz())
                .put("NetworkType", instance.getNetworkType())
                .put("OptionGroupName", instance.getOptionGroupName())
                .put("PerformanceInsightsKMSKeyId", instance.getPerformanceInsightsKmsKeyId())
                .put("PerformanceInsightsRetentionPeriod", instance.getPerformanceInsightsRetentionPeriod())
                .put("Port", instance.getRequestedPort())
                .put("PreferredBackupWindow", instance.getPreferredBackupWindow())
                .put("PreferredMaintenanceWindow", instance.getPreferredMaintenanceWindow())
                .put("PromotionTier", instance.getPromotionTier())
                .put("PubliclyAccessible", instance.isPubliclyAccessible())
                .put("StorageThroughput", instance.getStorageThroughput())
                .put("StorageType", instance.getStorageType());
        held.putObject("MasterUserSecret").put("KmsKeyId", instance.getMasterUserSecretKmsKeyId());
        held.set("EnableCloudwatchLogsExports",
                MAPPER.valueToTree(DbInstanceStoredSettings.of(instance).enabledCloudwatchLogsExports()));
        held.set("VPCSecurityGroups", MAPPER.valueToTree(instance.getVpcSecurityGroupIds()));
        RdsCfnEngineOptions.putHeld(held, instance.getEngineState());
        // Of several replicas, some were started outside the stack, and the instance does not say which.
        List<String> replicas = instance.getAutomatedBackupReplicationArns();
        if (replicas.size() == 1) {
            String replicaRegion = AwsArnUtils.parse(replicas.getFirst()).region();
            rdsService.replicatingBackup(instance, replicaRegion).ifPresent(replica ->
                    held.put("AutomaticBackupReplicationRegion", replicaRegion)
                            .put("AutomaticBackupReplicationRetentionPeriod", replica.getBackupRetentionPeriod())
                            .put("AutomaticBackupReplicationKmsKeyId", replica.getKmsKeyId()));
        }
        return held;
    }

    /**
     * A DB instance on file under the same id is updated in place, unless {@code StorageEncrypted} or
     * {@code KmsKeyId}, createOnlyProperties of the {@code AWS::RDS::DBInstance} schema, its
     * {@code AvailabilityZone}, {@code CharacterSetName}, {@code Timezone} or what it gets its data from changed (see
     * {@link #DB_INSTANCE_STORAGE_ENCRYPTED}, {@link #availabilityZoneReplaces}, {@link RdsCfnEngineOptions#replaces}
     * and {@link #sourceReplaces}): the replacement is created under a distinct physical
     * id and the displaced instance is deleted once the update commits, or kept when a later resource
     * fails the update, as {@code provisionDbCluster} does for a cluster. A custom-named instance is
     * refused that update, as CloudFormation refuses it.
     */
    private void createOrUpdateDbInstance(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                          ProvisionContext ctx, String region, DbInstanceInPlaceState stateBefore) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        String explicitId = resolveOptional(props, "DBInstanceIdentifier", engine);
        String priorPhysicalId = r.getPhysicalId();
        boolean customNamed = explicitId != null && !explicitId.isBlank();
        String id;
        if (customNamed) {
            id = StoredNames.kept(rdsService, "DBInstanceIdentifier", explicitId, priorPhysicalId, engine);
        } else if (priorPhysicalId != null) {
            id = priorPhysicalId;
        } else {
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }

        // provision() is re-invoked on every UpdateStack for every resource, so a same-id instance
        // already on file must be reconciled rather than re-created (createDbInstance throws
        // DBInstanceAlreadyExists). Password, IAM auth, subnet group, CA certificate, class, storage, engine
        // version, roles, tags and VPC security groups are reconciled here.
        List<DbRoleAssociation> roles = parseAssociatedRoles(props, engine);
        String clusterMember = resolveOptional(props, "DBClusterIdentifier", engine);
        if (!roles.isEmpty() && clusterMember != null && !clusterMember.isBlank()) {
            // The schema: "Amazon Aurora: Not applicable. The associated roles are managed by the DB cluster."
            throw new AwsException("ValidationError", "AssociatedRoles is not applicable to DB instance " + id
                    + ", a member of DB cluster " + clusterMember
                    + "; set AssociatedRoles on the AWS::RDS::DBCluster instead.", 400);
        }
        Boolean storageEncrypted = parseOptionalStrictBoolProp(props, "StorageEncrypted", engine);
        String encryptionRecord = String.valueOf(Boolean.TRUE.equals(storageEncrypted));
        String kmsKeyId = resolveOptional(props, "KmsKeyId", engine);
        String kmsKeyIdRecord = kmsKeyIdRecord(kmsKeyId);
        String performanceInsightsKmsKeyId = resolveOptional(props, "PerformanceInsightsKMSKeyId", engine);
        Boolean publiclyAccessible = parseOptionalStrictBoolProp(props, "PubliclyAccessible", engine);
        Boolean deletionProtection = parseOptionalStrictBoolProp(props, "DeletionProtection", engine);
        boolean manageMasterUserPassword = Boolean.TRUE.equals(
                parseOptionalStrictBoolProp(props, "ManageMasterUserPassword", engine));
        JsonNode secret = props != null && props.has("MasterUserSecret") ? props.get("MasterUserSecret") : null;
        String masterUserSecretKmsKeyId = resolveOptional(secret, "KmsKeyId", engine);
        Map<String, String> declaredTags = declaredTags(props, engine);
        List<String> vpcSecurityGroups = resolveStringList(props, "VPCSecurityGroups", engine);
        DbInstance instance = sameNameExistingResource(priorPhysicalId, id,
                name -> rdsService.getDbInstance(name, region));
        String recordedEncryption = DB_INSTANCE_STORAGE_ENCRYPTED.read(attributesBefore);
        if (recordedEncryption == null && instance != null && ctx.priorProperties() != null) {
            recordedEncryption = String.valueOf(
                    parseBoolProp(ctx.priorProperties(), "StorageEncrypted", ctx.replacementEngine()));
        }
        String recordedKmsKeyId = DB_INSTANCE_KMS_KEY_ID.read(attributesBefore);
        if (recordedKmsKeyId == null && instance != null && ctx.priorProperties() != null) {
            recordedKmsKeyId = kmsKeyIdRecord(resolveOptional(ctx.priorProperties(), "KmsKeyId",
                    ctx.replacementEngine()));
        }
        boolean replacing = instance != null
                && ((recordedEncryption != null && !recordedEncryption.equals(encryptionRecord))
                || (recordedKmsKeyId != null && !recordedKmsKeyId.equals(kmsKeyIdRecord)));
        Boolean multiAz = parseOptionalStrictBoolProp(props, "MultiAZ", engine);
        String availabilityZone = blankToNull(resolveOptional(props, "AvailabilityZone", engine));
        // An update may have dropped either and kept the instance, which RollbackStack then goes back to.
        replacing |= instance != null && !engine.goesBackWith(r)
                && (availabilityZoneReplaces(instance, availabilityZone, multiAz, ctx) || sourceReplaces(props, ctx)
                || RdsCfnEngineOptions.replaces(props, ctx));
        if (replacing) {
            if (customNamed) {
                throw CfnExceptions.customNamedReplacement(id);
            }
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
            LOG.infov("Replacing DB instance {0} with {1}: StorageEncrypted {2} -> {3}, AvailabilityZone {4}",
                    priorPhysicalId, id, recordedEncryption, encryptionRecord, availabilityZone);
            instance = null;
        }
        boolean created = instance == null;
        if (created) {
            ctx.requireCreate(r, props, replacing);
            familyIdentifiers.requireFreeInstance(id, region);
            if (requireDisplacedDelete(r, ctx, id, attributesBefore)) {
                requireDisplacedSnapshot(r, ctx, region);
            }
        }
        String caCertificate = resolveOptional(props, "CACertificateIdentifier", engine);
        Integer promotionTier = parseOptionalIntProp(props, "PromotionTier", engine);
        RdsService.validatePromotionTier(promotionTier);
        boolean copies = created && namesSource(props, engine);
        String networkType = created ? blankToNull(resolveOptional(props, "NetworkType", engine))
                : changedValue(props, "NetworkType", ctx);
        String deleteBackupsRecord = String.valueOf(!Boolean.FALSE.equals(
                parseOptionalStrictBoolProp(props, "DeleteAutomatedBackups", engine)));
        String subnetGroupName = resolveOptional(props, "DBSubnetGroupName", engine);
        // Worked out and checked against the VPC the update leaves the instance in before anything
        // changes, so that nothing can fail between the changes a rollback cannot undo and the groups,
        // which it can.
        // The settings all go to ModifyDBInstance, so an update that changes none of them leaves each as it is.
        boolean modifies = !created && !ctx.leavesAllBut(r.getResourceType(), props, DB_INSTANCE_NOT_MODIFIED);
        // As AWS's handler, which sends the groups when the template changed them. A subnet group of another VPC takes
        // them along, and an instance Floci made before it applied the groups has none on file and is given them.
        boolean regroups = !created && (instance.getVpcSecurityGroupIds().isEmpty()
                || !ctx.leaves(r.getResourceType(), props, "VPCSecurityGroups", "DBSubnetGroupName"));
        List<String> desiredGroups = !regroups ? null
                : desiredVpcSecurityGroups(vpcSecurityGroups, clusterMember, id, subnetGroupName, ctx);
        if (desiredGroups != null) {
            rdsService.requireVpcSecurityGroupsFit(ctx.region(), id, subnetGroupName, desiredGroups);
        }
        if (!created) {
            requireRoleMoves(r, props, ctx, instance.getAssociatedRoles(), roles, "DBInstance", id);
        }
        BackupReplication replication = backupReplication(props, engine);
        boolean replicationChanges = !created && backupReplicationChanges(props, ctx);
        if (created && replication != null) {
            Integer declared = parseOptionalIntProp(props, "BackupRetentionPeriod", engine);
            int retention = declared != null ? declared : 1;
            rdsService.requireReplicableBackups(id, region, clusterMember, retention, replication.region(),
                    replication.retentionDays(retention));
        }
        if (!copies && networkType != null) {
            rdsService.requireInstanceNetworkType(networkType, created ? null : id, subnetGroupName, region);
        }
        if (instance != null) {
            requireManagedPasswordUnchanged(instance, manageMasterUserPassword, masterUserSecretKmsKeyId, ctx, engine);
            DbInstanceSettings changes = changedInstanceSettings(props, ctx, instance)
                    .withPerformanceInsightsKmsKeyId(performanceInsightsKmsKeyId)
                    .withCaCertificateIdentifier(caCertificate);
            // None of the four is sent when the template leaves it as it was or drops it, as AWS's handler does it.
            Boolean protection = ctx.leaves(r.getResourceType(), props, "DeletionProtection")
                    ? null : deletionProtection;
            Boolean publicAccess = ctx.leaves(r.getResourceType(), props, "PubliclyAccessible")
                    ? null : publiclyAccessible;
            Boolean iamAuthentication = ctx.leaves(r.getResourceType(), props, "EnableIAMDatabaseAuthentication")
                    ? null : parseOptionalStrictBoolProp(props, "EnableIAMDatabaseAuthentication", engine);
            boolean changesPassword = !ctx.leaves(r.getResourceType(), props, "MasterUserPassword");
            // A template that drops the source of a read replica makes it an instance of its own.
            boolean promotes = instance.hasReadReplicaSource() && REPLICA_SOURCES.stream().anyMatch(name ->
                    ctx.previouslyDeclared(name) && blankToNull(resolveOptional(props, name, engine)) == null);
            if (promotes) {
                ctx.requireUpdateCall(r, "rds:PromoteReadReplica",
                        MAPPER.createObjectNode().put("DBInstanceIdentifier", id));
            }
            if (replication != null && replicationChanges) {
                Integer declared = parseOptionalIntProp(props, "BackupRetentionPeriod", engine);
                int retention = declared != null ? declared : promotes ? 1 : instance.getBackupRetentionPeriod();
                rdsService.requireReplicableBackups(instance, retention, replication.region(),
                        replication.retentionDays(retention));
            }
            if (promotes) {
                rdsService.promoteReadReplica(id, parseOptionalIntProp(props, "BackupRetentionPeriod", engine),
                        blankToNull(resolveOptional(props, "PreferredBackupWindow", engine)), region);
            }
            if (modifies) {
                // resolved when it is not sent, too: a reference that does not resolve fails the update
                String masterPassword = masterPassword(props, engine, region);
                instance = rdsService.modifyDbInstance(
                        id,
                        changesPassword ? masterPassword : null,
                        iamAuthentication,
                        subnetGroupName, null, changedValue(props, "OptionGroupName", ctx), region,
                        changedBoolean(props, "AutoMinorVersionUpgrade", ctx), changes, publicAccess,
                        changedScaling(props, ctx), protection, changedValue(props, "DBParameterGroupName", ctx));
            }
        } else if (copies) {
            DbInstanceSettings settings = instanceSettings(props, engine, true)
                    .withPerformanceInsightsKmsKeyId(performanceInsightsKmsKeyId)
                    .withCaCertificateIdentifier(caCertificate);
            requireChangeAfterCopy(r, id, props, ctx);
            instance = copiedDbInstance(r, id, props, ctx, settings, vpcSecurityGroups, declaredTags);
        } else {
            Boolean autoMinorVersionUpgrade = parseOptionalStrictBoolProp(props, "AutoMinorVersionUpgrade", engine);
            DbInstanceSettings settings = instanceSettings(props, engine, false)
                    .withPerformanceInsightsKmsKeyId(performanceInsightsKmsKeyId)
                    .withCaCertificateIdentifier(caCertificate);
            String engineName = resolveOptional(props, "Engine", engine);
            RdsFamilyQuerySupport.requireEngine(engineName);
            instance = rdsService.createDbInstance(
                    id,
                    engineName,
                    resolveOptional(props, "EngineVersion", engine),
                    newMasterUsername(props, engine, region),
                    masterPassword(props, engine, region),
                    resolveOptional(props, "DBName", engine),
                    firstNonBlank(resolveOptional(props, "DBInstanceClass", engine), "db.t3.micro"),
                    parseIntProp(props, "AllocatedStorage", engine, 20),
                    parseBoolProp(props, "EnableIAMDatabaseAuthentication", engine),
                    resolveOptional(props, "DBParameterGroupName", engine),
                    subnetGroupName,
                    resolveOptional(props, "DBClusterIdentifier", engine),
                    availabilityZone, Boolean.TRUE.equals(multiAz), manageMasterUserPassword,
                    masterUserSecretKmsKeyId, declaredTags,
                    vpcSecurityGroups, blankToNull(resolveOptional(props, "OptionGroupName", engine)), region,
                    !Boolean.FALSE.equals(autoMinorVersionUpgrade), settings,
                    publiclyAccessible, parseOptionalIntProp(props, "Port", engine), deletionProtection,
                    operationCaller.caller(region));
        }
        // The calls below answer with whatever has the name by then, and a clean-up is to take this one alone.
        DbInstance made = instance;
        if ((created || modifies) && promotionTier != null && promotionTier != instance.getPromotionTier()) {
            instance = rdsService.setInstancePromotionTier(region, id, promotionTier);
        }
        if (networkType != null) {
            instance = rdsService.setInstanceNetworkType(region, id, networkType);
        }
        // A refused list deletes only the new instance: the one it replaces, whether the template
        // renamed it or changed what only a new instance can have, stands until the update commits.
        if (created || !ctx.leaves(r.getResourceType(), props, "AssociatedRoles")) {
            instance = reconcileInstanceRoles(r, instance, roles, created ? made : null, ctx);
        }
        if (created && replication != null) {
            replicateNewInstanceBackups(r, made, replication, ctx);
        }
        recordRoles(r, props, ctx, attributesBefore, roles, created);
        r.setPhysicalId(instance.getDbInstanceIdentifier());
        r.getAttributes().put("DBInstanceIdentifier", instance.getDbInstanceIdentifier());
        if (instance.getEndpoint() != null) {
            r.getAttributes().put("Endpoint.Address", instance.getEndpoint().address());
            r.getAttributes().put("Endpoint.Port", String.valueOf(instance.getEndpoint().port()));
        }
        if (instance.getDbInstanceArn() != null) {
            r.getAttributes().put("DBInstanceArn", instance.getDbInstanceArn());
        }
        if (instance.getDbiResourceId() != null) {
            r.getAttributes().put("DbiResourceId", instance.getDbiResourceId());
        }
        putManagedSecret(r, instance.getMasterUserSecretArn());
        RdsService.InstanceCertificate ca = rdsService.instanceCertificate(instance);
        r.getAttributes().put("CertificateDetails.CAIdentifier", ca.caIdentifier());
        if (ca.validTill() != null) {
            r.getAttributes().put("CertificateDetails.ValidTill", ca.validTill().toString());
        }
        // A kept instance's tags change in place; a created one, a replacement included, had them at its
        // first write.
        recordTagUndo(r, created ? null
                : retag(r, ctx, attributesBefore, instance.getDbInstanceArn(), declaredTags));
        if (created) {
            r.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
        } else {
            if (replicationChanges) {
                changeBackupReplication(r, instance, replication, ctx);
            }
            reconcileInstanceSecurityGroups(r, props, instance, desiredGroups, stateBefore, ctx);
        }
        DB_INSTANCE_STORAGE_ENCRYPTED.record(r, ctx, attributesBefore, encryptionRecord);
        DB_INSTANCE_KMS_KEY_ID.record(r, ctx, attributesBefore, kmsKeyIdRecord);
        DB_INSTANCE_DELETE_BACKUPS.record(r, ctx, attributesBefore, deleteBackupsRecord);
        recordDeclaredTags(r, ctx, attributesBefore, declaredTags);
        // A provision that left the resource with a new physical id, for a new DBInstanceIdentifier or
        // a changed StorageEncrypted, replaced the instance: the displaced one is deleted once the update
        // commits (UpdateReplacePolicy: Retain keeps it, Snapshot takes its snapshot first), or kept if
        // it rolls back.
        ReplacementCleanup.record(r, ctx, attributesBefore);
        // What the displaced instance's template said of its automated backups: the delete after the commit has
        // the displaced instance and not the resource, which names its replacement by then.
        if ("false".equals(DB_INSTANCE_DELETE_BACKUPS.read(attributesBefore))) {
            ReplacementCleanup.note(r, priorPhysicalId, KEEP_BACKUPS_NOTE, "false");
        }
    }

    private boolean namesSource(JsonNode props, CloudFormationTemplateEngine engine) {
        return Boolean.TRUE.equals(parseOptionalStrictBoolProp(props, "UseLatestRestorableTime", engine))
                || DB_INSTANCE_SOURCES.stream()
                .anyMatch(name -> blankToNull(resolveOptional(props, name, engine)) != null);
    }

    /**
     * Whether an update of a kept instance names other data for it, which only a new instance gets, as AWS's handler
     * answers it. A source the template drops keeps the instance.
     */
    private boolean sourceReplaces(JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine previous = ctx.replacementEngine();
        return DB_INSTANCE_SOURCES.stream().anyMatch(name -> changedValue(props, name, ctx, previous) != null)
                || changedValue(props, "UseLatestRestorableTime", ctx, previous) != null
                && Boolean.TRUE.equals(parseOptionalStrictBoolProp(props, "UseLatestRestorableTime", ctx.engine()));
    }

    /**
     * Creates a DB instance with the data of what the template names, looked at in the order of AWS's handler: a point
     * in time, the source of a read replica, a snapshot. Its engine, credentials and encryption are the source's. What
     * the template sets besides is then changed on the new instance, as that handler does with what the request has no
     * member for, and a change RDS refuses takes the instance with it.
     */
    private DbInstance copiedDbInstance(StackResource r, String id, JsonNode props, ProvisionContext ctx, DbInstanceSettings settings,
                                        List<String> vpcSecurityGroups, Map<String, String> tags) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        if (Boolean.TRUE.equals(parseOptionalStrictBoolProp(props, "ManageMasterUserPassword", engine))) {
            throw new AwsException("ValidationError", "ManageMasterUserPassword cannot be set on DB instance " + id
                    + ": Floci does not change it on an instance that gets its data from another.", 400);
        }
        // A source of spaces is one that was named, and authorized as such: the service refuses it.
        String source = emptyToNull(resolveOptional(props, "SourceDBInstanceIdentifier", engine));
        String sourceCluster = emptyToNull(resolveOptional(props, "SourceDBClusterIdentifier", engine));
        String sourceResourceId = emptyToNull(resolveOptional(props, "SourceDbiResourceId", engine));
        String sourceBackups = emptyToNull(resolveOptional(props, "SourceDBInstanceAutomatedBackupsArn", engine));
        Instant restoreTime = restoreTime("RestoreTime", blankToNull(resolveOptional(props, "RestoreTime", engine)));
        Boolean latestTime = parseOptionalStrictBoolProp(props, "UseLatestRestorableTime", engine);
        String instanceClass = blankToNull(resolveOptional(props, "DBInstanceClass", engine));
        String availabilityZone = blankToNull(resolveOptional(props, "AvailabilityZone", engine));
        Boolean multiAz = parseOptionalStrictBoolProp(props, "MultiAZ", engine);
        String subnetGroup = blankToNull(resolveOptional(props, "DBSubnetGroupName", engine));
        Integer port = parseOptionalIntProp(props, "Port", engine);
        Boolean iamAuthentication = parseOptionalStrictBoolProp(props, "EnableIAMDatabaseAuthentication", engine);
        List<String> groups = vpcSecurityGroups.isEmpty() ? null : vpcSecurityGroups;
        Integer allocatedStorage = parseOptionalIntProp(props, "AllocatedStorage", engine);
        Boolean publiclyAccessible = parseOptionalStrictBoolProp(props, "PubliclyAccessible", engine);
        // A copy may be smaller than its source, where a change of it may not.
        DbInstanceEngineOptions options = settings.engineOptions();
        RequestedStorage storage = new RequestedStorage(allocatedStorage, settings.storageType(), settings.iops(),
                settings.storageThroughput(), options.dedicatedLogVolume());
        settings = settings.withEngineOptions(new DbInstanceEngineOptions(null, null, null,
                options.processorFeatures(), options.useDefaultProcessorFeatures(),
                options.additionalStorageVolumes(), options.masterUserAuthenticationType()));

        // AWS's handler sends the template's KmsKeyId for a read replica alone.
        Caller keyCaller = operationCaller.caller(region);
        boolean pointInTime = restoreTime != null || Boolean.TRUE.equals(latestTime) || sourceBackups != null
                || sourceResourceId != null;
        DbInstance copy;
        if (pointInTime) {
            copy = rdsService.restoreDbInstanceToPointInTime(new PointInTimeRestoreRequest(id, source, sourceResourceId,
                    sourceBackups, restoreTime, latestTime, instanceClass, port, availabilityZone, multiAz, null,
                    blankToNull(resolveOptional(props, "DBName", engine)), null, null, publiclyAccessible, subnetGroup,
                    groups, null, iamAuthentication, null, null, null, tags, storage.storageType(), null,
                    allocatedStorage, storage.iops(), storage.storageThroughput(), storage.dedicatedLogVolume()),
                    region, null, keyCaller);
        } else if (source != null || sourceCluster != null) {
            copy = rdsService.createDbInstanceReadReplica(new ReadReplicaRequest(id, source, instanceClass,
                    availabilityZone, multiAz, null, null, null, publiclyAccessible, subnetGroup, groups, null,
                    iamAuthentication, allocatedStorage, resolveOptional(props, "ReplicaMode", engine), tags,
                    storage.storageType(), null, port, storage.iops(), storage.storageThroughput(),
                    storage.dedicatedLogVolume(), sourceCluster),
                    region, resolveOptional(props, "KmsKeyId", engine), keyCaller);
        } else {
            String snapshot = blankToNull(resolveOptional(props, "DBSnapshotIdentifier", engine));
            String clusterSnapshot = blankToNull(resolveOptional(props, "DBClusterSnapshotIdentifier", engine));
            RdsService.requireOneSnapshot(snapshot, clusterSnapshot);
            rdsService.requireSnapshotEngine(resolveOptional(props, "Engine", engine), snapshot, clusterSnapshot,
                    region);
            if (clusterSnapshot != null) {
                copy = rdsService.restoreDbInstanceFromDbClusterSnapshot(id, clusterSnapshot, instanceClass,
                        availabilityZone, Boolean.TRUE.equals(multiAz), subnetGroup, vpcSecurityGroups, tags, region,
                        port, iamAuthentication, storage, null, publiclyAccessible, null, keyCaller);
            } else {
                copy = rdsService.restoreDbInstanceFromDbSnapshot(id, snapshot, instanceClass,
                        availabilityZone, Boolean.TRUE.equals(multiAz), subnetGroup, vpcSecurityGroups, tags, region,
                        port, iamAuthentication, storage, null, publiclyAccessible, null, keyCaller);
            }
        }
        // A replica has the windows of its source. A restored instance has the default ones, so where the template gives
        // one of the two, the other goes clear of it, as on a create.
        boolean oneWindow = settings.preferredBackupWindow() == null != (settings.preferredMaintenanceWindow() == null);
        if (oneWindow && (pointInTime || source == null && sourceCluster == null)) {
            String[] windows = BackupWindows.effectiveWindows(true, settings.preferredBackupWindow(),
                    settings.preferredMaintenanceWindow(), null, null);
            settings = settings.withWindows(windows[0], windows[1]);
        }
        try {
            rdsService.requireInstanceNetworkType(resolveOptional(props, "NetworkType", engine), id, null, region);
            DbInstance changed = rdsService.modifyDbInstance(id,
                    masterPassword(props, engine, region),
                    null, null, null, blankToNull(resolveOptional(props, "OptionGroupName", engine)), region,
                    parseOptionalStrictBoolProp(props, "AutoMinorVersionUpgrade", engine), settings,
                    publiclyAccessible,
                    new DbInstanceScalingChanges(null, allocatedStorage,
                            blankToNull(resolveOptional(props, "EngineVersion", engine)),
                            parseOptionalStrictBoolProp(props, "AllowMajorVersionUpgrade", engine)),
                    parseOptionalStrictBoolProp(props, "DeletionProtection", engine),
                    blankToNull(resolveOptional(props, "DBParameterGroupName", engine)));
            requireSame("DBInstanceNotFound", "DB instance " + id, copy.getDbiResourceId(), changed.getDbiResourceId());
            return changed;
        } catch (RuntimeException refusal) {
            CfnRollback.removeCreated(r, ctx, id, refusal, () -> rdsService.deleteCreated(copy));
            throw refusal;
        }
    }

    /** The right to give an instance another's data is none to change it then, as its master password. */
    private void requireChangeAfterCopy(StackResource r, String id, JsonNode props, ProvisionContext ctx) {
        boolean changes = CHANGED_AFTER_COPY.stream()
                .map(name -> blankToNull(resolveOptionalWithoutDynamicReferences(props, name, ctx.engine())))
                .anyMatch(Objects::nonNull);
        boolean switchesOn = SWITCHED_ON_AFTER_COPY.stream()
                .map(name -> blankToNull(resolveOptional(props, name, ctx.engine())))
                .anyMatch(value -> value != null && !"0".equals(value) && !"false".equalsIgnoreCase(value));
        if (changes || switchesOn) {
            ctx.requireUpdateCall(r, "rds:ModifyDBInstance",
                    MAPPER.createObjectNode().put("DBInstanceIdentifier", id));
        }
    }

    /** The replication of automated backups to another Region that a template declares. */
    private record BackupReplication(String region, Integer retentionDays, String kmsKeyId) {

        /** The API reference gives the replicas the BackupRetentionPeriod of the instance unless one is declared. */
        int retentionDays(int sourceRetention) {
            return retentionDays != null ? retentionDays : sourceRetention;
        }
    }

    private BackupReplication backupReplication(JsonNode props, CloudFormationTemplateEngine engine) {
        String region = blankToNull(resolveOptional(props, "AutomaticBackupReplicationRegion", engine));
        return region == null ? null : new BackupReplication(region,
                parseOptionalIntProp(props, "AutomaticBackupReplicationRetentionPeriod", engine),
                blankToNull(resolveOptional(props, "AutomaticBackupReplicationKmsKeyId", engine)));
    }

    /**
     * Whether an update changes the replication, as AWS's handler answers it: a changed BackupRetentionPeriod does too,
     * unless the template gives the replicas one of their own.
     */
    private boolean backupReplicationChanges(JsonNode props, ProvisionContext ctx) {
        JsonNode prior = ctx.priorProperties();
        if (prior == null) {
            return false;
        }
        return BACKUP_REPLICATION.stream().anyMatch(name -> !Objects.equals(
                        blankToNull(resolveOptional(props, name, ctx.engine())),
                        blankToNull(resolveOptional(prior, name, ctx.priorEngine()))))
                || (changedValue(props, "BackupRetentionPeriod", ctx) != null && blankToNull(resolveOptional(props,
                "AutomaticBackupReplicationRetentionPeriod", ctx.engine())) == null);
    }

    /** A database that has gone while the stack changed it is not the one that has its name by then. */
    private static void requireSame(String code, String name, String createdResourceId, String changedResourceId) {
        if (!Objects.equals(createdResourceId, changedResourceId)) {
            throw new AwsException(code, name + " not found.", 404);
        }
    }

    /** Starts what the template of a new instance declares. A replication RDS refuses takes the instance with it. */
    private void replicateNewInstanceBackups(StackResource r, DbInstance instance, BackupReplication wanted,
                                             ProvisionContext ctx) {
        try {
            startBackupReplication(instance, wanted);
        } catch (RuntimeException refusal) {
            CfnRollback.removeCreated(r, ctx, instance.getDbInstanceIdentifier(), refusal,
                    () -> rdsService.deleteCreated(instance));
            throw refusal;
        }
    }

    private void startBackupReplication(DbInstance instance, BackupReplication wanted) {
        rdsService.startDbInstanceAutomatedBackupsReplication(wanted.region(), instance.getDbInstanceArn(),
                wanted.retentionDays(instance.getBackupRetentionPeriod()), wanted.kmsKeyId(),
                operationCaller.caller(wanted.region()));
    }

    /**
     * Moves the replication of a kept instance's automated backups to what the template now declares: stopped where the
     * previous template had it, which keeps the replica there as retained, then started. The record of the update has
     * what {@link #restoreBackupReplication} puts back.
     */
    private void changeBackupReplication(StackResource r, DbInstance instance, BackupReplication wanted,
                                         ProvisionContext ctx) {
        String previous = blankToNull(resolveOptional(ctx.priorProperties(), "AutomaticBackupReplicationRegion",
                ctx.priorEngine()));
        ObjectNode undo = MAPPER.createObjectNode();
        // A stack from before Floci applied the property has no replica there, nor has one a request stopped.
        if (previous != null) {
            rdsService.replicatingBackup(instance, previous).ifPresent(replica -> {
                undo.putObject("stopped").put("region", previous)
                        .put("retentionDays", replica.getBackupRetentionPeriod()).put("kmsKeyId", replica.getKmsKeyId());
                rdsService.stopDbInstanceAutomatedBackupsReplication(previous, instance.getDbInstanceArn());
                recordBackupReplication(r, undo);
            });
        }
        if (wanted != null) {
            startBackupReplication(instance, wanted);
            recordBackupReplication(r, undo.put("started", wanted.region()));
        }
    }

    private static void recordBackupReplication(StackResource r, ObjectNode undo) {
        r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR,
                MAPPER.createObjectNode().<ObjectNode>set("backupReplication", undo).toString());
    }

    /** Puts the replication back as {@link #changeBackupReplication} found it. A step already done is passed over. */
    private void restoreBackupReplication(DbInstance instance, JsonNode undo) {
        String started = textOrNull(undo.path("started"));
        if (started != null && rdsService.replicatingBackup(instance, started).isPresent()) {
            rdsService.stopDbInstanceAutomatedBackupsReplication(started, instance.getDbInstanceArn());
        }
        JsonNode stopped = undo.path("stopped");
        String region = textOrNull(stopped.path("region"));
        if (region != null && rdsService.replicatingBackup(instance, region).isEmpty()) {
            startBackupReplication(instance, new BackupReplication(region,
                    JsonNodes.intValue(stopped.path("retentionDays")), textOrNull(stopped.path("kmsKeyId"))));
        }
    }

    private static Instant restoreTime(String property, String declared) {
        try {
            return declared == null ? null : Instant.parse(declared);
        } catch (DateTimeParseException e) {
            throw new AwsException("ValidationError", property + " must be a time such as 2009-09-07T23:45:00Z, not "
                    + declared + ".", 400);
        }
    }

    /**
     * The VPC security groups a kept instance should have, or null to leave them as they are. A
     * declared list is the groups, but a cluster member's groups are its cluster's: a template that
     * changes a member's list fails the update, as on AWS, where the handler sends the change to
     * ModifyDBInstance and RDS refuses it for a member. The change is read from the templates, each
     * resolved with its own deployment's parameters and resources (see {@link ProvisionContext}), as
     * there: a change made only through a parameter, or a group this update replaced, is one, and a
     * member a stack created before Floci applied the list still takes it. A list the
     * previous template declared and this one drops puts a standalone instance on the default security
     * group of the VPC {@code subnetGroupName} leaves it in, as AWS's handler does, and leaves them
     * when there is no such group, as there; a
     * cluster member keeps its groups, as there too. A list the stack never declared, or that the update
     * does not change, leaves groups set outside it alone.
     */
    private List<String> desiredVpcSecurityGroups(List<String> declared, String clusterMember, String id,
                                                  String subnetGroupName, ProvisionContext ctx) {
        boolean member = clusterMember != null && !clusterMember.isBlank();
        if (!declared.isEmpty()) {
            if (member && ctx.priorProperties() != null && !Set.copyOf(declared).equals(
                    Set.copyOf(resolveStringList(ctx.priorProperties(), "VPCSecurityGroups", ctx.priorEngine())))) {
                throw new AwsException("InvalidParameterCombination", "The specified DB Instance is a member of a"
                        + " cluster. Modify vpc security group for the DB Cluster using the ModifyDbCluster API", 400);
            }
            return declared;
        }
        if (!ctx.previouslyDeclared("VPCSecurityGroups") || member) {
            return null;
        }
        List<String> defaultGroup = rdsService.defaultVpcSecurityGroupIds(ctx.region(), id, subnetGroupName);
        return defaultGroup.isEmpty() ? null : defaultGroup;
    }

    /**
     * Brings a kept instance's VPC security groups to {@code desired}, the last change of the update, once the resource
     * has what undoing all of it takes.
     */
    private void reconcileInstanceSecurityGroups(StackResource r, JsonNode props, DbInstance instance,
                                                 List<String> desired, DbInstanceInPlaceState stateBefore,
                                                 ProvisionContext ctx) {
        boolean groupsChange = desired != null
                && !Set.copyOf(desired).equals(Set.copyOf(stateBefore.vpcSecurityGroups()));
        recordInPlaceUpdate(r, props, stateBefore, instance,
                groupsChange ? desired : stateBefore.vpcSecurityGroups(), false, ctx);
        if (groupsChange) {
            rdsService.setDbInstanceVpcSecurityGroups(ctx.region(), instance.getDbInstanceIdentifier(), desired);
        }
    }

    /**
     * Saves for {@link #rollbackUpdate} what it puts back on the instance, {@code live} with {@code groups} after the
     * update, and whether the update changed anything that is not put back. The groups of an instance that the update
     * moved to another VPC are left out: a rollback does not move it back, and the old VPC's groups cannot go on it in
     * the new one. A failed update with nothing to put back leaves no record, so its rollback asks for nothing.
     */
    private void recordInPlaceUpdate(StackResource r, JsonNode props, DbInstanceInPlaceState before, DbInstance live,
                                     List<String> groups, boolean failed, ProvisionContext ctx) {
        DbInstanceInPlaceState now = DbInstanceInPlaceState.of(live);
        // Without the previous template, all goes back to what it was.
        DbInstanceInPlaceState back = ctx.priorProperties() == null || failed && before.sameSettingsAs(now)
                ? before : afterRollback(r, props, before, live, groups, ctx);
        ObjectNode saved = MAPPER.createObjectNode();
        JsonNode replication = inPlaceRecord(r).path("backupReplication");
        if (replication.isObject()) {
            saved.set("backupReplication", replication);
        }
        dropInPlaceRecord(r);
        if (!Set.copyOf(back.vpcSecurityGroups()).equals(Set.copyOf(groups))
                && Objects.equals(before.vpcId(), now.vpcId())) {
            ArrayNode groupsBack = saved.putArray("vpcSecurityGroups");
            back.vpcSecurityGroups().forEach(groupsBack::add);
        }
        if (!Objects.equals(back.instanceClass(), now.instanceClass())) {
            saved.put("instanceClass", back.instanceClass());
        }
        if (!back.settings().equals(now.settings())) {
            saved.set("instanceSettings", MAPPER.valueToTree(back.settings()));
        }
        if (back.iamAuthentication() != now.iamAuthentication()) {
            saved.put("iamAuthentication", back.iamAuthentication());
        }
        if (back.masterPassword() != null && !back.masterPassword().equals(now.masterPassword())) {
            holdPassword(saved, back.masterPassword(), previousPasswordReference(ctx));
        }
        putRoles(saved, "rolesAdded", rolesWithout(now.roles(), before.roles()));
        putRoles(saved, "rolesRemoved", rolesWithout(before.roles(), now.roles()));
        boolean otherChanges = !before.sameInWhatStaysAs(now);
        if (failed && saved.isEmpty() && !otherChanges && !r.getAttributes().containsKey(DB_TAGS_UNDO_ATTR)) {
            return;
        }
        saved.put("region", ctx.region()).put("otherChanges", otherChanges);
        r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR, saved.toString());
    }

    /**
     * What the rollback leaves the instance with, which is {@code live} with {@code groups} after the update. AWS's
     * handler makes the same update the other way round: what the previous template declares and this one changed goes
     * back to its value there, and what that template leaves out stays as the update set it. But the log types this one
     * added are turned off, a storage limit it added goes to the storage there is, and groups it added to the VPC's
     * default group:
     * https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbinstance/src/main/java/software/amazon/rds/dbinstance/Translator.java#L452-L590
     */
    private DbInstanceInPlaceState afterRollback(StackResource r, JsonNode props, DbInstanceInPlaceState before,
                                                 DbInstance live, List<String> groups, ProvisionContext ctx) {
        JsonNode previous = ctx.priorProperties();
        ProvisionContext undo = ctx.reversed(props);
        CloudFormationTemplateEngine engine = undo.engine();
        DbInstanceInPlaceState now = DbInstanceInPlaceState.of(live);
        boolean member = blankToNull(live.getDbClusterIdentifier()) != null;
        String instanceClass = changedValue(previous, "DBInstanceClass", undo);
        Boolean iamAuthentication = ctx.leaves(r.getResourceType(), props, "EnableIAMDatabaseAuthentication")
                ? null : parseOptionalStrictBoolProp(previous, "EnableIAMDatabaseAuthentication", engine);
        String password = now.masterPassword();
        if (!member && ctx.previouslyDeclared("MasterUserPassword")
                && !ctx.leaves(r.getResourceType(), props, "MasterUserPassword")) {
            String declared = previousPassword(previous, engine, ctx.region());
            password = declared != null ? declared : before.masterPassword();
        }
        List<String> groupsBack = null;
        List<String> declaredGroups = resolveStringList(previous, "VPCSecurityGroups", engine);
        if (!member && !Set.copyOf(declaredGroups)
                .equals(Set.copyOf(resolveStringList(props, "VPCSecurityGroups", ctx.engine())))) {
            groupsBack = desiredVpcSecurityGroups(declaredGroups, null, live.getDbInstanceIdentifier(), null, undo);
        }
        return new DbInstanceInPlaceState(instanceClass != null ? instanceClass : now.instanceClass(), password,
                iamAuthentication != null ? iamAuthentication : now.iamAuthentication(), now.subnetGroup(),
                now.replicaSource(), now.vpcId(), now.roles(), groupsBack != null ? groupsBack : groups,
                settingsAfterRollback(previous, undo, before.settings(), live, member));
    }

    /** The settings of {@link #afterRollback}: those of {@code live} with the changes that {@code undo} makes. */
    private DbInstanceStoredSettings settingsAfterRollback(JsonNode previous, ProvisionContext undo,
                                                           DbInstanceStoredSettings before, DbInstance live,
                                                           boolean member) {
        DbInstance back = new DbInstance();
        DbInstanceStoredSettings.of(live).restoreTo(back);
        DbInstanceSettings changes = changedInstanceSettings(previous, undo, live)
                .withCaCertificateIdentifier(changedValue(previous, "CACertificateIdentifier", undo))
                // the instance has the ARN of the key, which a template may name otherwise
                .withPerformanceInsightsKmsKeyId(changedValue(previous, "PerformanceInsightsKMSKeyId", undo) == null
                        ? null : before.performanceInsightsKmsKeyId());
        // A cluster places its members, and has their storage and port.
        (member ? changes.withStorageType(null) : changes).applyTo(back);
        new DbInstanceScalingChanges(null, null, null, null,
                member ? null : changedBoolean(previous, "MultiAZ", undo),
                member ? null : changedInteger(previous, "Port", undo)).applyTo(back);
        if (undo.previouslyDeclared("MaxAllocatedStorage")
                && blankToNull(resolveOptional(previous, "MaxAllocatedStorage", undo.engine())) == null) {
            back.setMaxAllocatedStorage(live.getAllocatedStorage());
        }
        if (DbClusterInPlaceState.overlap(back.getPreferredBackupWindow(), back.getPreferredMaintenanceWindow())) {
            // A declared window goes back, and with it the other one that the update moved into its way.
            back.setPreferredBackupWindow(before.preferredBackupWindow());
            back.setPreferredMaintenanceWindow(before.preferredMaintenanceWindow());
        }
        back.setEngineState(RdsCfnEngineOptions.afterRollback(changes.engineOptions(), before.engineState(),
                live.getEngineState(), back.getStorageType()));
        setIfChanged(changedBoolean(previous, "AutoMinorVersionUpgrade", undo), back::setAutoMinorVersionUpgrade);
        setIfChanged(changedBoolean(previous, "DeletionProtection", undo), back::setDeletionProtection);
        setIfChanged(changedBoolean(previous, "PubliclyAccessible", undo), back::setPubliclyAccessible);
        setIfChanged(changedInteger(previous, "PromotionTier", undo), back::setPromotionTier);
        setIfChanged(changedValue(previous, "NetworkType", undo), back::setNetworkType);
        setIfChanged(changedValue(previous, "OptionGroupName", undo), back::setOptionGroupName);
        setIfChanged(changedValue(previous, "DBParameterGroupName", undo), back::setParameterGroupName);
        return DbInstanceStoredSettings.of(back);
    }

    private static <T> void setIfChanged(T value, Consumer<T> setter) {
        if (value != null) {
            setter.accept(value);
        }
    }

    private static List<DbRoleAssociation> rolesWithout(List<DbRoleAssociation> roles, List<DbRoleAssociation> others) {
        return roles.stream().filter(role -> !containsRole(others, role)).toList();
    }

    private static void putRoles(ObjectNode record, String name, List<DbRoleAssociation> roles) {
        if (!roles.isEmpty()) {
            ArrayNode entries = record.putArray(name);
            roles.forEach(role -> entries.addObject().put("RoleArn", role.getRoleArn())
                    .put("FeatureName", role.getFeatureName()));
        }
    }

    /**
     * What an update that keeps a DB instance can change on it: the settings it hands
     * {@code modifyDbInstance}, the roles, and the VPC security groups, copied so the instance's later
     * changes do not reach them. The storage and the engine version are not among them, as CloudFormation leaves both
     * as they are on a rollback.
     */
    private record DbInstanceInPlaceState(String instanceClass, String masterPassword,
                                          boolean iamAuthentication, String subnetGroup, String replicaSource,
                                          String vpcId, List<DbRoleAssociation> roles,
                                          List<String> vpcSecurityGroups,
                                          DbInstanceStoredSettings settings) {

        static DbInstanceInPlaceState of(DbInstance instance) {
            return new DbInstanceInPlaceState(instance.getDbInstanceClass(), instance.getMasterPassword(),
                    instance.isIamDatabaseAuthenticationEnabled(), instance.getDbSubnetGroupName(),
                    instance.getReadReplicaSourceDbClusterIdentifier() != null
                            ? instance.getReadReplicaSourceDbClusterIdentifier()
                            : instance.getReadReplicaSourceDbInstanceIdentifier(), instance.getVpcId(),
                    List.copyOf(instance.getAssociatedRoles()), List.copyOf(instance.getVpcSecurityGroupIds()),
                    DbInstanceStoredSettings.of(instance));
        }

        /** Whether {@code other} is the same in all that {@code modifyDbInstance} changes. */
        boolean sameSettingsAs(DbInstanceInPlaceState other) {
            return Objects.equals(instanceClass, other.instanceClass)
                    && Objects.equals(masterPassword, other.masterPassword)
                    && iamAuthentication == other.iamAuthentication
                    && vpcSecurityGroups.equals(other.vpcSecurityGroups) && settings.equals(other.settings);
        }

        /** Whether {@code other} is the same in all that has no rollback here. */
        boolean sameInWhatStaysAs(DbInstanceInPlaceState other) {
            return Objects.equals(subnetGroup, other.subnetGroup)
                    && Objects.equals(replicaSource, other.replicaSource);
        }

        @Override
        public String toString() {
            return "DbInstanceInPlaceState[groups=" + vpcSecurityGroups + "]";
        }
    }

    /**
     * What an update that keeps a DB cluster can change on it, copied so the cluster's later changes
     * do not reach it, and put back by {@link #restore}, as CloudFormation sends the previous
     * template's declared values on rollback. The master password goes back too, but is not in the
     * record: rollback has the resource and not the previous template to resolve it from, so it is
     * held in memory for the update ({@link RdsCfnProvisioner#clusterRecord}). Scaling a cluster did not have is left in
     * place, as CloudFormation sends nothing for it.
     */
    private record DbClusterInPlaceState(String masterPassword, boolean iamAuthentication, Double minCapacity,
                                         Double maxCapacity, Integer secondsUntilAutoPause,
                                         List<String> vpcSecurityGroups, String backupWindow,
                                         String maintenanceWindow, boolean deletionProtection,
                                         Boolean httpEndpoint, String liveBackupWindow,
                                         String liveMaintenanceWindow, Boolean managed, String secretKmsKeyId,
                                         String parameterGroup, DbClusterApiSettings settings, Set<String> unsent,
                                         ClusterNetwork movedFrom) {

        private static final List<String> DECLARED_RESTORED = List.of("MasterUserPassword",
                "EnableIAMDatabaseAuthentication", "DeletionProtection", "PreferredBackupWindow",
                "PreferredMaintenanceWindow", "ManageMasterUserPassword", "MasterUserSecret",
                "DBClusterParameterGroupName");

        /**
         * The state of {@code c} before an update that makes {@code changes} and leaves the {@code unsent} ones, and
         * that {@code moves} it into a VPC or out of one. It has no security groups when the update leaves them, as
         * they may be changed outside the stack before it is undone.
         */
        static DbClusterInPlaceState of(DbCluster c, Set<String> unsent, DbClusterApiSettings changes, boolean moves) {
            boolean scales = !unsent.contains("ServerlessV2ScalingConfiguration");
            // a move back needs them, too
            boolean setsGroups = moves || !unsent.contains("VpcSecurityGroupIds");
            return new DbClusterInPlaceState(unsent.contains("MasterUserPassword") ? null : c.getMasterPassword(),
                    c.isIamDatabaseAuthenticationEnabled(),
                    scales ? c.getServerlessV2MinCapacity() : null, scales ? c.getServerlessV2MaxCapacity() : null,
                    scales ? c.getServerlessV2SecondsUntilAutoPause() : null,
                    setsGroups ? List.copyOf(c.getVpcSecurityGroupIds()) : null,
                    c.getPreferredBackupWindow(), c.getPreferredMaintenanceWindow(), c.isDeletionProtection(),
                    c.isHttpEndpointEnabled(), c.getPreferredBackupWindow(), c.getPreferredMaintenanceWindow(),
                    c.getMasterUserSecretArn() != null, c.getMasterUserSecretKmsKeyId(), c.getParameterGroupName(),
                    changes.undeclaredBefore(c), unsent, moves ? ClusterNetwork.of(c) : null);
        }

        /**
         * This state with the settings the previous template declared taken from it, as resolved by
         * the caller, instead of from the live cluster: an operator's change made outside the stack
         * is not what CloudFormation sends back on rollback. The live windows stay in the record to
         * settle an overlap (see {@link #restore}). {@code declaredSettings} are the ones the previous
         * template declared, and the only ones put back besides {@link DbClusterApiSettings#undeclaredBefore}.
         */
        DbClusterInPlaceState declaring(String password, Boolean iam, String backup, String maintenance,
                                        Boolean protection, Boolean endpoint, Boolean manage, String secretKms,
                                        String group, DbClusterApiSettings declaredSettings) {
            return new DbClusterInPlaceState(password != null ? password : masterPassword,
                    iam != null ? iam : iamAuthentication, minCapacity, maxCapacity, secondsUntilAutoPause,
                    vpcSecurityGroups, backup != null ? backup : backupWindow,
                    maintenance != null ? maintenance : maintenanceWindow,
                    protection != null ? protection : deletionProtection, endpoint,
                    liveBackupWindow, liveMaintenanceWindow,
                    manage != null ? manage : managed, secretKms != null ? secretKms : secretKmsKeyId,
                    group != null ? group : parameterGroup, declaredSettings, unsent, movedFrom);
        }

        ObjectNode record(String region, ProvisionContext ctx, List<DbRoleAssociation> rolesAdded,
                          List<DbRoleAssociation> rolesRemoved) {
            ObjectNode n = MAPPER.createObjectNode().put("region", region).put("cluster", true)
                    .put("otherChanges", false)
                    .put("iam", iamAuthentication).put("deletionProtection", deletionProtection)
                    .put("httpEndpoint", httpEndpoint);
            // A property the previous template did not declare is not sent back on rollback, nor one the update left.
            for (String property : DECLARED_RESTORED) {
                n.put("declared" + property, ctx.previouslyDeclared(property) && !unsent.contains(property));
            }
            n.put("managed", managed).put("secretKmsKeyId", secretKmsKeyId).put("parameterGroup", parameterGroup);
            settings.writeTo(n);
            if (movedFrom != null) {
                movedFrom.writeTo(n.putObject("movedFrom"));
            }
            n.put("min", minCapacity).put("max", maxCapacity).put("autoPause", secondsUntilAutoPause)
                    .put("backupWindow", backupWindow).put("maintenanceWindow", maintenanceWindow)
                    .put("liveBackupWindow", liveBackupWindow).put("liveMaintenanceWindow", liveMaintenanceWindow);
            if (vpcSecurityGroups != null) {
                ArrayNode groups = n.putArray("vpcSecurityGroups");
                vpcSecurityGroups.forEach(groups::add);
            }
            // What this update itself added or removed, not a before-snapshot: restore() undoes
            // exactly that, so a role a third party associates while a sibling resource's failure
            // is still unwinding the stack is left alone rather than read as "not in the snapshot".
            ArrayNode added = n.putArray("rolesAdded");
            rolesAdded.forEach(role -> added.addObject().put("RoleArn", role.getRoleArn())
                    .put("FeatureName", role.getFeatureName()));
            ArrayNode removed = n.putArray("rolesRemoved");
            rolesRemoved.forEach(role -> removed.addObject().put("RoleArn", role.getRoleArn())
                    .put("FeatureName", role.getFeatureName()));
            return n;
        }

        /**
         * Puts the settings and roles back, {@code password} being the master password the record names
         * ({@link RdsCfnProvisioner#recordPassword}). A role or a setting that cannot be, or a former password that is
         * not known any more, is thrown after everything else is back, so the rollback has not completed.
         * {@code caller} is checked for a managed password it brings back, before anything is put back.
         */
        static void restore(RdsService rds, String id, JsonNode p, String password, Caller caller) {
            String region = JsonNodes.asText(p.path("region"));
            Double min = p.path("min").isNull() || p.path("min").isMissingNode() ? null : JsonNodes.doubleValue(p.path("min"));
            Double max = p.path("max").isNull() || p.path("max").isMissingNode() ? null : JsonNodes.doubleValue(p.path("max"));
            Integer autoPause = p.path("autoPause").isNull() || p.path("autoPause").isMissingNode() ? null : JsonNodes.intValue(p.path("autoPause"));
            // an unset scaling is skipped: modifyDbCluster rejects one on a cluster without Serverless v2
            boolean scaling = min != null && max != null;
            Boolean managed = p.path("managed").isNull() || p.path("managed").isMissingNode() ? null
                    : JsonNodes.asBoolean(p.path("managed"), false);
            String restoredPassword = declared(p, "MasterUserPassword") ? password : null;
            // As AWS's handler, which turns off management that only the failed update declared. RDS asks for a
            // password then, so without one to go back to the cluster stays managed.
            Boolean restoredManage = declared(p, "ManageMasterUserPassword")
                    || Boolean.FALSE.equals(managed) && restoredPassword != null ? managed : null;
            String restoredSecretKms = declared(p, "MasterUserSecret") && Boolean.TRUE.equals(restoredManage)
                    ? textOrNull(p.path("secretKmsKeyId")) : null;
            rds.modifyDbCluster(id, restoredPassword,
                    declared(p, "EnableIAMDatabaseAuthentication") ? JsonNodes.asBoolean(p.path("iam"), false) : null,
                    scaling ? min : null, scaling ? max : null, scaling ? autoPause : null,
                    restoredManage, restoredSecretKms, null, false, false, region, caller);
            RuntimeException failure = null;
            // the record has no groups, and null for the HTTP endpoint, when the update left them
            List<String> groups = p.path("vpcSecurityGroups").isArray() ? groups(p) : null;
            if (p.path("movedFrom").isObject()) {
                try {
                    ClusterNetwork.moveBack(rds, region, id, p.path("movedFrom"), groups);
                } catch (AwsException e) {
                    LOG.warnv("Could not move DB cluster {0} back while undoing a failed update: {1}", id,
                            e.getMessage());
                    failure = e;
                }
                // The move brings them, and a cluster without a VPC has none.
                groups = null;
            }
            String backup = declared(p, "PreferredBackupWindow") ? textOrNull(p.path("backupWindow")) : null;
            String maintenance = declared(p, "PreferredMaintenanceWindow")
                    ? textOrNull(p.path("maintenanceWindow")) : null;
            DbCluster live = rds.getDbCluster(id, region);
            // Declared values return and undeclared ones stay, but a declared window that overlaps the
            // other one the update left behind cannot be set: the other goes back to what it was
            // before the update, which is what the update changed.
            if (maintenance == null && overlap(backup, live.getPreferredMaintenanceWindow())) {
                maintenance = textOrNull(p.path("liveMaintenanceWindow"));
            } else if (backup == null && overlap(live.getPreferredBackupWindow(), maintenance)) {
                backup = textOrNull(p.path("liveBackupWindow"));
            }
            rds.setDbClusterRequestSettings(id, region, groups, backup, maintenance);
            // a template that dropped DeletionProtection kept the stored value, so only a declared one is put back
            if (declared(p, "DeletionProtection")) {
                rds.setDeletionProtection(region, id, JsonNodes.asBoolean(p.path("deletionProtection"), false));
            }
            if (!p.path("httpEndpoint").isNull() && rds.getDbCluster(id, region).isHttpEndpointEnabled()
                    != JsonNodes.asBoolean(p.path("httpEndpoint"), false)) {
                rds.setHttpEndpoint(region, id, JsonNodes.asBoolean(p.path("httpEndpoint"), false));
            }
            // the roles this update itself added come off and the ones it removed go back; a role
            // a third party associates or drops while a sibling resource's failure is still
            // unwinding the stack is left alone, as it was never this update's to touch
            for (DbRoleAssociation role : readAssociatedRoles(p.path("rolesAdded").toString())) {
                if (containsRole(rds.getDbCluster(id, region).getAssociatedRoles(), role)) {
                    failure = undoStep(failure, () -> rds.removeRoleFromDbCluster(region, id, role.getRoleArn(),
                            role.getFeatureName()), "remove", role, "DB cluster", id);
                }
            }
            for (DbRoleAssociation role : readAssociatedRoles(p.path("rolesRemoved").toString())) {
                if (!containsRole(rds.getDbCluster(id, region).getAssociatedRoles(), role)) {
                    failure = undoStep(failure, () -> rds.addRoleToDbCluster(region, id, role.getRoleArn(),
                            role.getFeatureName()), "restore", role, "DB cluster", id);
                }
            }
            // what the previous template declared of the backup, log export and insights settings
            // goes back last, so a refusal leaves the roles restored and the rollback incomplete
            try {
                DbClusterApiSettings.readFrom(p).apply(rds, region, id, false);
            } catch (AwsException e) {
                LOG.warnv("Could not put the settings of DB cluster {0} back while undoing a failed update: {1}",
                        id, e.getMessage());
                failure = firstFailure(failure, e);
            }
            // A new engine version stays, as AWS's handler sends none in a rollback, and a group of the former major
            // version's family is refused then.
            String group = declared(p, "DBClusterParameterGroupName") ? textOrNull(p.path("parameterGroup")) : null;
            if (group != null && !group.equals(rds.getDbCluster(id, region).getParameterGroupName())) {
                try {
                    rds.modifyDbCluster(id, null, null, null, null, null, null, null, group, false, false, region,
                            caller);
                } catch (AwsException e) {
                    LOG.warnv("Could not put parameter group {0} of DB cluster {1} back while undoing a failed "
                            + "update: {2}", group, id, e.getMessage());
                    failure = firstFailure(failure, e);
                }
            }
            if (password == null && p.has("passwordHeld") && declared(p, "MasterUserPassword")) {
                failure = firstFailure(failure, passwordNotKnown("DB cluster", id, "ModifyDBCluster"));
            }
            if (failure != null) {
                throw failure;
            }
        }

        // a record from before the flags were kept restores, as it did
        private static boolean declared(JsonNode p, String property) {
            return JsonNodes.asBoolean(p.path("declared" + property), true);
        }

        private static boolean overlap(String backup, String maintenance) {
            return backup != null && maintenance != null && BackupWindows.overlap(backup, maintenance);
        }

        @Override
        public String toString() {
            return "DbClusterInPlaceState[groups=" + vpcSecurityGroups + "]";
        }
    }

    /** Where a DB cluster was before an update moved it: in the VPC of a subnet group, or behind its gateway. */
    private record ClusterNetwork(boolean gateway, String subnetGroup, String networkType) {

        static ClusterNetwork of(DbCluster cluster) {
            return new ClusterNetwork(cluster.usesInternetAccessGateway(), cluster.getDbSubnetGroupName(),
                    cluster.getNetworkType());
        }

        void writeTo(ObjectNode record) {
            record.put("gateway", gateway).put("subnetGroup", subnetGroup).put("networkType", networkType);
        }

        /** Moves the cluster to where {@code record} has it, with its former security groups, unless it is there. */
        static void moveBack(RdsService rds, String region, String id, JsonNode record, List<String> groups) {
            boolean gateway = JsonNodes.asBoolean(record.path("gateway"), false);
            DbClusterMove move = rds.requireClusterMove(region, id, new DbClusterNetworking(!gateway, gateway),
                    gateway ? null : textOrNull(record.path("subnetGroup")), gateway ? List.of() : groups,
                    gateway ? null : textOrNull(record.path("networkType")));
            if (move != null) {
                rds.moveCluster(region, id, move);
            }
        }
    }

    /**
     * A DB cluster follows CloudFormation's replacement lifecycle. A change to any of the
     * createOnlyProperties in the {@code AWS::RDS::DBCluster} schema ({@code DBClusterIdentifier},
     * {@code EngineMode}, {@code StorageEncrypted} and {@code DatabaseName} against the cluster on
     * file, the rest against what the template said last time, see
     * {@link #DB_CLUSTER_RECORDED_CREATE_ONLY}) creates the replacement under a distinct physical
     * id first and leaves the displaced cluster standing: it is deleted once the stack update
     * commits ({@link #completeUpdate}), or the resource is pointed back at it and the replacement
     * is removed when a later resource fails the update ({@link #rollbackUpdate}). A cluster the
     * template names explicitly has no distinct id to move to, which is the update CloudFormation
     * refuses for a custom-named resource, so it is refused here the same way.
     */
    private void provisionDbCluster(StackResource r, JsonNode props, CloudFormationTemplateEngine engine,
                                    ProvisionContext ctx, String region) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        String explicitId = resolveOptional(props, "DBClusterIdentifier", engine);
        String priorPhysicalId = r.getPhysicalId();
        boolean customNamed = explicitId != null && !explicitId.isBlank();
        String id;
        if (customNamed) {
            id = StoredNames.kept(rdsService, "DBClusterIdentifier", explicitId, priorPhysicalId, engine);
        } else if (priorPhysicalId != null) {
            id = priorPhysicalId;
        } else {
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
        }

        // Same re-invocation rationale as provisionDbInstance above; modifyDbCluster reconciles the
        // password, IAM auth and the Serverless v2 scaling.
        DbCluster cluster = sameNameExistingResource(priorPhysicalId, id,
                name -> rdsService.getDbCluster(name, region));
        String engineMode = resolveOptional(props, "EngineMode", engine);
        boolean storageEncrypted = parseBoolProp(props, "StorageEncrypted", engine);
        String databaseName = resolveOptional(props, "DatabaseName", engine);
        List<String> availabilityZones = resolveStringList(props, "AvailabilityZones", engine);
        Map<String, String> createOnly = dbClusterRecordedCreateOnly(props, engine);
        createOnly.put(DB_CLUSTER_AVAILABILITY_ZONES, availabilityZonesRecord(props, engine));
        Map<String, String> recorded = readDbClusterCreateOnly(DB_CLUSTER_CREATE_ONLY.read(attributesBefore));
        String recordedZones;
        if (recorded != null && recorded.containsKey(DB_CLUSTER_AVAILABILITY_ZONES)) {
            recordedZones = recorded.get(DB_CLUSTER_AVAILABILITY_ZONES);
        } else if (ctx.priorProperties() != null) {
            recordedZones = availabilityZonesRecord(ctx.priorProperties(), ctx.replacementEngine());
        } else {
            recordedZones = null;
        }
        String replacementReason = cluster == null ? null : dbClusterReplacementReason(cluster,
                engineMode, storageEncrypted, databaseName, recorded, recordedZones, createOnly);
        if (replacementReason != null) {
            if (customNamed) {
                throw CfnExceptions.customNamedReplacement(id);
            }
            id = ctx.generatePhysicalName(r.getLogicalId(), 60, true);
            LOG.infov("Replacing DB cluster {0} with {1}: {2}", priorPhysicalId, id, replacementReason);
            cluster = null;
        }
        boolean restores = cluster == null && restoresCluster(props, engine);
        String replicationSource = cluster != null || restores ? null
                : blankToNull(resolveOptional(props, "ReplicationSourceIdentifier", engine));
        boolean express = cluster == null && !restores
                && Boolean.TRUE.equals(parseOptionalStrictBoolProp(props, DB_CLUSTER_EXPRESS, engine));
        if (express) {
            RdsExpressConfiguration.requireExpressCreate(clusterMembers(props, engine));
        }
        // What the template says, with what an express configuration sets where it says nothing.
        JsonNode asked = express ? withExpressDefaults(props, engine) : props;
        boolean gateway = cluster != null && cluster.usesInternetAccessGateway();
        if (restores || replicationSource != null || express
                || cluster != null && recorded != null && recorded.keySet().containsAll(DB_CLUSTER_RESTORED)) {
            createOnly.put("DatabaseName", firstNonBlank(databaseName, ""));
            createOnly.put("EngineMode", firstNonBlank(engineMode, "provisioned"));
            createOnly.put("StorageEncrypted", String.valueOf(storageEncrypted));
        }
        List<DbRoleAssociation> roles = parseAssociatedRoles(props, engine);
        if (!roles.isEmpty()) {
            rdsService.validateClusterRoleAssociations(id, resolveOptional(props, "Engine", engine), roles);
        }
        boolean httpEndpoint = parseStrictBoolProp(props, "EnableHttpEndpoint", engine);
        if (httpEndpoint) {
            // Refused before a new cluster exists, rather than leaving one behind.
            RdsService.requireDataApiEngine(resolveOptional(props, "Engine", engine));
        }
        // null when the template drops it: an update then keeps the stored value, as AWS's null does
        Boolean requestedDeletionProtection = parseOptionalStrictBoolProp(props, "DeletionProtection", engine);
        boolean deletionProtection = Boolean.TRUE.equals(requestedDeletionProtection);
        // Read before anything is created, so a malformed value fails first; a template that leaves it out
        // means the default, which deletes the backups with the cluster.
        String deleteBackupsRecord = String.valueOf(!Boolean.FALSE.equals(
                parseOptionalStrictBoolProp(props, "DeleteAutomatedBackups", engine)));
        Boolean requestedManage = parseOptionalStrictBoolProp(props, "ManageMasterUserPassword", engine);
        JsonNode clusterSecret = props != null && props.has("MasterUserSecret") ? props.get("MasterUserSecret") : null;
        String secretKmsKeyId = resolveOptional(clusterSecret, "KmsKeyId", engine);
        Map<String, String> declaredTags = declaredTags(props, engine);
        boolean created = cluster == null;
        if (created) {
            ctx.requireCreate(r, props, replacementReason != null);
            familyIdentifiers.requireFreeCluster(id, region);
            if (requireDisplacedDelete(r, ctx, id, attributesBefore)) {
                requireDisplacedClusterSnapshot(r, ctx, region);
                rdsService.onlyExpressWriter(ctx.priorPhysicalId(), region)
                        .ifPresent(writer -> ctx.requireUpdateCall(r, DELETE_INSTANCE, instanceNamed(writer)));
            }
            if (restores) {
                // The right to restore a cluster is none to change it then, as its master password.
                ctx.requireUpdateCall(r, MODIFY_CLUSTER, clusterNamed(id));
            }
            DbClusterNetworking networking = clusterNetworking(props, engine);
            gateway = restores ? networking.gatewayAtRestore()
                    : networking.gatewayAtCreate(resolveOptional(props, "Engine", engine), express);
            if (gateway) {
                RdsExpressConfiguration.requireGatewayCreate(clusterMembers(asked, engine), restores);
            }
            requireNetworkingActions(!restores ? RdsExpressClusters.CREATE_CLUSTER : namesSourceCluster(props, engine)
                    ? "rds:RestoreDBClusterToPointInTime" : "rds:RestoreDBClusterFromSnapshot",
                    putNetworking(clusterNamed(id), networking), region);
            if (express) {
                expressClusters.requireFreeWriter(id, region);
                // A cluster in a VPC starts on the gateway, too.
                requireNetworkingActions(RdsExpressClusters.CREATE_CLUSTER,
                        putNetworking(clusterNamed(id), new DbClusterNetworking(null, true)), region);
                ctx.requireUpdateCall(r, RdsExpressClusters.CREATE_WRITER, MAPPER.valueToTree(
                        RdsExpressClusters.writerRequest(id, resolveOptional(props, "Engine", engine))));
                ctx.undoneBy(r, DELETE_INSTANCE, instanceNamed(RdsExpressConfiguration.writerIdentifier(id)));
            }
        }
        if (!created) {
            requireRoleMoves(r, props, ctx, cluster.getAssociatedRoles(), roles, "DBCluster", id);
        }
        // The settings all go to ModifyDBCluster, so an update that changes none of them leaves each as it is.
        boolean modifies = !created && !ctx.leavesAllBut(r.getResourceType(), props, DB_CLUSTER_NOT_MODIFIED);
        boolean setsHttpEndpoint = created || !ctx.leaves(r.getResourceType(), props, "EnableHttpEndpoint");
        if (!created && setsHttpEndpoint && httpEndpoint != cluster.isHttpEndpointEnabled()) {
            requireHttpEndpoint(r, cluster, httpEndpoint, ctx);
        }
        Set<String> unsent = created ? Set.of()
                : unsentClusterSettings(r.getResourceType(), props, requestedManage, ctx);
        // An update the template leaves ManageMasterUserPassword out of sends the default, when the previous
        // template turned it on; a null leaves the stored setting alone, as a template that never declared it does.
        Boolean manageOnUpdate = unsent.contains("ManageMasterUserPassword") ? null
                : requestedManage != null ? requestedManage
                : managedBefore(ctx, cluster) ? Boolean.FALSE : null;
        String backupWindow = unsent.contains("PreferredBackupWindow") ? null
                : resolveOptional(props, "PreferredBackupWindow", engine);
        String maintenanceWindow = unsent.contains("PreferredMaintenanceWindow") ? null
                : resolveOptional(props, "PreferredMaintenanceWindow", engine);
        if (created) {
            // validated before the cluster exists, so a bad window leaves none behind
            String[] windows = BackupWindows.effectiveWindows(true, backupWindow, maintenanceWindow, null, null);
            backupWindow = windows[0];
            maintenanceWindow = windows[1];
        } else if (modifies) {
            // validated against the stored windows before the modify, so a bad window changes nothing
            BackupWindows.effectiveWindows(false, backupWindow, maintenanceWindow,
                    cluster.getPreferredBackupWindow(), cluster.getPreferredMaintenanceWindow());
        }
        List<String> securityGroupIds = resolveStringList(props, "VpcSecurityGroupIds", engine);
        DbClusterMove move = null;
        if (modifies) {
            DbClusterNetworking networking = new DbClusterNetworking(changedBoolean(props, VPC_NETWORKING, ctx),
                    changedBoolean(props, RdsExpressClusters.GATEWAY_MEMBER, ctx));
            gateway = networking.gatewayAfter(cluster);
            if (gateway) {
                RdsExpressConfiguration.requireGatewayModify(changedClusterMembers(r.getResourceType(), props,
                        manageOnUpdate, ctx), cluster);
            }
            move = requireClusterMove(r, props, ctx, cluster, networking, securityGroupIds);
        }
        // refused before a cluster is created or modified, as the API refuses a request it cannot take
        if (!created && move == null && !unsent.contains("VpcSecurityGroupIds")) {
            rdsService.requireClusterSecurityGroups(region, id, securityGroupIds);
        }
        DbClusterApiSettings apiSettings = parseClusterApiSettings(props, engine);
        if (created && !restores && replicationSource == null) {
            // A new cluster has it from the start, and one that gets the data of another as a change of it.
            apiSettings = apiSettings.without(Set.of("MasterUserAuthenticationType"));
        }
        if (!created) {
            apiSettings = apiSettings.orElse(
                    previousApiSettings(ctx.priorProperties(), ctx.priorEngine(), DbClusterApiSettings.NONE)
                            .leftOut(cluster)).without(unsent);
        }
        if (gateway || move != null) {
            // A cluster without a VPC has no network type, and a move sets that of one that goes into a VPC.
            apiSettings = apiSettings.withoutNetworkType();
        }
        // the port and the global cluster are set when the cluster is created; ModifyDBCluster has neither
        Integer requestedPort = parseOptionalIntProp(props, "Port", engine);
        String globalClusterId = resolveOptional(props, "GlobalClusterIdentifier", engine);
        if (created || modifies) {
            apiSettings.validate(rdsService, region, id, created,
                    created ? resolveOptional(props, "Engine", engine) : cluster.getEngineIdentifier(),
                    created ? !restores && blankToNull(globalClusterId) != null
                            : cluster.getGlobalClusterIdentifier() != null);
        }
        // Sent by every update that changes a setting, and what the cluster has already is no change.
        String wantedGroup = blankToNull(resolveOptional(props, "DBClusterParameterGroupName", engine));
        String changedGroup = modifies && !Objects.equals(wantedGroup, cluster.getParameterGroupName())
                ? wantedGroup : null;
        // As AWS's handler, which sends the version that the template changes and allows a major version upgrade. One
        // that the template keeps isn't sent after a skipped rollback either, as the cluster may have a later one.
        DbClusterUpgrade upgrade = modifies ? new DbClusterUpgrade(changedValue(props, "EngineVersion", ctx), true,
                changedGroup, changedValue(props, "DBInstanceParameterGroupName", ctx)) : null;
        boolean upgrades = modifies && rdsService.requireClusterUpgrade(region, id, upgrade);
        // What an in-place update can change, copied before modifyDbCluster, for rollbackUpdate.
        boolean changesPassword = !created && !unsent.contains("MasterUserPassword");
        DbClusterInPlaceState stateBefore = cluster == null ? null
                : declaredByPreviousTemplate(DbClusterInPlaceState.of(cluster, notUndone(modifies, unsent),
                                apiSettings, move != null),
                        apiSettings.heldBy(cluster), ctx, region, modifies, changesPassword, setsHttpEndpoint);
        String passwordReference = changesPassword ? previousPasswordReference(ctx) : null;
        // the role changes the update made and has not undone, so a failed update puts them back
        RoleReconcile roleChanges = new RoleReconcile(null, new ArrayList<>(), new ArrayList<>());
        TagUndo tagUndo = null;
        // What this provision created. The later calls answer with whatever has the name by then.
        DbCluster made = null;
        try {
            if (cluster != null) {
                if (modifies) {
                    // resolved when it is not sent, too: a reference that does not resolve fails the update
                    String masterPassword = masterPassword(props, engine, region);
                    String newPassword = changesPassword ? masterPassword : null;
                    if (gateway && newPassword == null && Boolean.FALSE.equals(manageOnUpdate)
                            && cluster.getMasterUserSecretArn() != null) {
                        // The secret goes, and the password it had with it: none signs in over the gateway.
                        newPassword = RdsService.generatedMasterPassword();
                    }
                    boolean scales = !unsent.contains("ServerlessV2ScalingConfiguration");
                    cluster = rdsService.modifyDbCluster(
                            id,
                            newPassword,
                            unsent.contains("EnableIAMDatabaseAuthentication") ? null
                                    : parseOptionalStrictBoolProp(props, "EnableIAMDatabaseAuthentication", engine),
                            scales ? parseServerlessV2Capacity(props, "MinCapacity", engine) : null,
                            scales ? parseServerlessV2Capacity(props, "MaxCapacity", engine) : null,
                            scales ? parseServerlessV2SecondsUntilAutoPause(props, engine) : null,
                            manageOnUpdate, secretKmsKeyId,
                            upgrades ? null : changedGroup, false, false, region, operationCaller.caller(region));
                }
            } else if (restores) {
                cluster = restoredDbCluster(r, id, props, ctx, availabilityZones, requestedPort, declaredTags,
                        Boolean.TRUE.equals(requestedManage), secretKmsKeyId, gateway);
                made = cluster;
            } else {
                Double serverlessV2MinCapacity = parseServerlessV2Capacity(props, "MinCapacity", engine);
                Double serverlessV2MaxCapacity = parseServerlessV2Capacity(props, "MaxCapacity", engine);
                Integer serverlessV2SecondsUntilAutoPause =
                        parseServerlessV2SecondsUntilAutoPause(props, engine);
                String engineName = resolveOptional(props, "Engine", engine);
                RdsFamilyQuerySupport.requireEngine(engineName);
                String engineVersion = resolveOptional(props, "EngineVersion", engine);
                String masterUsername = newMasterUsername(asked, engine, region);
                String masterPassword = masterPassword(props, engine, region);
                String database = resolveOptional(asked, "DatabaseName", engine);
                boolean encrypted = parseBoolProp(asked, "StorageEncrypted", engine);
                boolean iamEnabled = parseBoolProp(asked, "EnableIAMDatabaseAuthentication", engine);
                String signIn = resolveOptional(asked, "MasterUserAuthenticationType", engine);
                String parameterGroup = resolveOptional(props, "DBClusterParameterGroupName", engine);
                String subnetGroup = resolveOptional(props, "DBSubnetGroupName", engine);
                String kmsKeyId = blankToNull(resolveOptional(props, "KmsKeyId", engine));
                // checked before the cluster exists: neither a key nor a zone it can't have leaves one behind
                String kmsKeyArn = rdsService.newClusterKeyArn("CreateDBCluster", id, kmsKeyId, region,
                        operationCaller.caller(region));
                List<String> zones = gateway ? List.of()
                        : rdsService.requireClusterAvailabilityZones(region, subnetGroup, null, availabilityZones);
                if (gateway) {
                    cluster = rdsService.createDbClusterWithGateway(new GatewayClusterRequest(id, engineName,
                            engineVersion, masterUsername, database,
                            parameterGroup, availabilityZones, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                            serverlessV2SecondsUntilAutoPause, engineMode, encrypted, requestedPort,
                            deletionProtection, declaredTags), region);
                } else if (replicationSource != null) {
                    cluster = rdsService.createDbClusterReadReplica(new ClusterReadReplicaRequest(id, replicationSource,
                            engineName, engineVersion, masterUsername, masterPassword, database, globalClusterId,
                            iamEnabled, parameterGroup, subnetGroup, RdsService.clusterWriterZone(null, false, zones),
                            false, serverlessV2MinCapacity, serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                            Boolean.TRUE.equals(requestedManage), secretKmsKeyId, engineMode, encrypted,
                            kmsKeyArn, requestedPort, deletionProtection, declaredTags), region,
                            operationCaller.caller(region));
                } else if (globalClusterId == null || globalClusterId.isBlank()) {
                    cluster = rdsService.createDbCluster(id, engineName, engineVersion, masterUsername,
                            masterPassword, database, iamEnabled, parameterGroup, subnetGroup,
                            RdsService.clusterWriterZone(null, false, zones), false, region,
                            serverlessV2MinCapacity, serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                            Boolean.TRUE.equals(requestedManage), secretKmsKeyId, engineMode, encrypted,
                            requestedPort, deletionProtection, declaredTags, operationCaller.caller(region),
                            signIn);
                } else {
                    cluster = rdsService.createDbClusterInGlobalCluster(globalClusterId, id, engineName,
                            engineVersion, masterUsername, masterPassword, database, iamEnabled, parameterGroup,
                            subnetGroup, RdsService.clusterWriterZone(null, false, zones), false, region,
                            serverlessV2MinCapacity, serverlessV2MaxCapacity, serverlessV2SecondsUntilAutoPause,
                            Boolean.TRUE.equals(requestedManage), secretKmsKeyId, engineMode, encrypted,
                            requestedPort, deletionProtection, declaredTags, operationCaller.caller(region),
                            signIn);
                }
                made = cluster;
                if (kmsKeyArn != null) {
                    cluster = rdsService.setNewDbClusterKmsKeyId(region, cluster.getDbClusterIdentifier(), kmsKeyArn);
                }
                if (!zones.isEmpty()) {
                    cluster = rdsService.setClusterAvailabilityZones(region, cluster.getDbClusterIdentifier(), zones);
                }
            }
            r.getAttributes().remove(DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
            if (unsent.contains("VpcSecurityGroupIds") || gateway || move != null) {
                securityGroupIds = null;
            } else if (securityGroupIds.isEmpty()) {
                // A list the previous template declared and this one drops puts the cluster on its VPC's
                // default group, as AWS's handler does, and leaves them when there is none. Groups the
                // stack never declared, and the other settings, keep what is stored.
                List<String> defaultGroup = !created && ctx.previouslyDeclared("VpcSecurityGroupIds")
                        ? rdsService.defaultClusterVpcSecurityGroupIds(region, cluster.getDbClusterIdentifier())
                        : List.of();
                securityGroupIds = defaultGroup.isEmpty() ? null : defaultGroup;
            }
            if (created) {
                // in the VPC the new cluster was placed in
                rdsService.requireClusterSecurityGroups(region, cluster.getDbClusterIdentifier(), securityGroupIds);
            }
            rdsService.setDbClusterRequestSettings(cluster.getDbClusterIdentifier(), region,
                    securityGroupIds, backupWindow, maintenanceWindow);
            RoleReconcile roleChange = created || !ctx.leaves(r.getResourceType(), props, "AssociatedRoles")
                    ? reconcileClusterRoles(r, cluster, roles, created, region, roleChanges)
                    : new RoleReconcile(cluster, List.of(), List.of());
            cluster = roleChange.cluster();
            if (!created) {
                // Recorded after the roles settle, not before: restore() undoes exactly what this
                // update added or removed, not a diff against a prior snapshot a third party could
                // have changed by the time a sibling resource's failure triggers a stack rollback.
                r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR, clusterRecord(stateBefore, passwordReference,
                        region, ctx, roleChange.added(), roleChange.removed()).toString());
            }
            recordRoles(r, props, ctx, attributesBefore, roles, created);
            // EnableHttpEndpoint updates with no interruption; a template that leaves it out wants it off.
            if (setsHttpEndpoint && httpEndpoint != cluster.isHttpEndpointEnabled()) {
                cluster = rdsService.setHttpEndpoint(region, cluster.getDbClusterIdentifier(), httpEndpoint);
            }
            if (created || modifies) {
                if (requestedDeletionProtection != null && deletionProtection != cluster.isDeletionProtection()) {
                    cluster = rdsService.setDeletionProtection(region, cluster.getDbClusterIdentifier(),
                            deletionProtection);
                }
                apiSettings.apply(rdsService, region, cluster.getDbClusterIdentifier(), created);
            }
            if (upgrades) {
                cluster = rdsService.upgradeDbCluster(region, id, upgrade);
            }
            if (move != null) {
                // After the settings of who signs in, which a cluster has to have before the internet reaches it.
                cluster = rdsService.moveCluster(region, id, move);
            }
            if (express) {
                // Last, so that a create that fails before has only the cluster to take away.
                rdsService.createExpressWriter(region, id, RdsExpressConfiguration.writerIdentifier(id));
                cluster = rdsService.getDbCluster(id, region);
            }
            // The last change of the update, after every other one has been accepted: a refused retag
            // changes no tag, and the catch below puts the other settings back. A kept cluster's tags
            // change in place; a created one, a replacement included, had them at its first write.
            tagUndo = created ? null
                    : retag(r, ctx, attributesBefore, cluster.getDbClusterArn(), declaredTags);
        } catch (RuntimeException e) {
            if (!created) {
                restoreFailedClusterUpdate(r, stateBefore, passwordReference, ctx, region, id, roleChanges);
            } else if (made != null) {
                DbCluster refused = made;
                CfnRollback.removeCreated(r, ctx, id, e, () -> rdsService.deleteCreated(refused));
            }
            throw e;
        }
        r.setPhysicalId(cluster.getDbClusterIdentifier());
        r.getAttributes().put("DBClusterIdentifier", cluster.getDbClusterIdentifier());
        if (cluster.getEndpoint() != null) {
            r.getAttributes().put("Endpoint.Address", cluster.getEndpoint().address());
            r.getAttributes().put("Endpoint.Port", String.valueOf(cluster.getEndpoint().port()));
        }
        if (cluster.getReaderEndpoint() != null) {
            r.getAttributes().put("ReadEndpoint.Address", cluster.getReaderEndpoint().address());
        }
        if (cluster.getDbClusterArn() != null) {
            r.getAttributes().put("DBClusterArn", cluster.getDbClusterArn());
        }
        if (cluster.getDbClusterResourceId() != null) {
            r.getAttributes().put("DBClusterResourceId", cluster.getDbClusterResourceId());
        }
        putManagedSecret(r, cluster.getMasterUserSecretArn());
        recordDbClusterCreateOnly(r, ctx, attributesBefore, createOnly);
        DB_CLUSTER_DELETE_BACKUPS.record(r, ctx, attributesBefore, deleteBackupsRecord);
        recordDeclaredTags(r, ctx, attributesBefore, declaredTags);
        recordTagUndo(r, tagUndo);
        // A provision that left the resource with a new physical id replaced the cluster: the
        // displaced one is deleted once the update commits, or restored if the update rolls back.
        ReplacementCleanup.record(r, ctx, attributesBefore);
        if ("false".equals(DB_CLUSTER_DELETE_BACKUPS.read(attributesBefore))) {
            ReplacementCleanup.note(r, priorPhysicalId, KEEP_BACKUPS_NOTE, "false");
        }
    }

    /**
     * The settings of {@link #DB_CLUSTER_COMPARED} that an update leaves, so that one changed outside the stack stays
     * until the template changes it. The management of the password is sent with every update that asks for it.
     */
    private static Set<String> unsentClusterSettings(String resourceType, JsonNode props, Boolean managesPassword,
                                                     ProvisionContext ctx) {
        return DB_CLUSTER_COMPARED.stream().filter(name -> ctx.leaves(resourceType, props, name))
                .filter(name -> !"ManageMasterUserPassword".equals(name) || !Boolean.TRUE.equals(managesPassword))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * The settings that the rollback of an update leaves: the {@code unsent} ones, and all of ModifyDBCluster where the
     * update sends none of them, as one of the tags alone. A deletion protection that was turned on since stays then.
     */
    private static Set<String> notUndone(boolean modifies, Set<String> unsent) {
        return modifies ? unsent : Stream.concat(DB_CLUSTER_COMPARED.stream(),
                DbClusterInPlaceState.DECLARED_RESTORED.stream()).collect(Collectors.toUnmodifiableSet());
    }

    private static ObjectNode clusterNamed(String id) {
        return MAPPER.createObjectNode().put("DBClusterIdentifier", id);
    }

    private static DbClusterNetworking clusterNetworking(JsonNode props, CloudFormationTemplateEngine engine) {
        return new DbClusterNetworking(parseOptionalStrictBoolProp(props, "EnableVPCNetworking", engine),
                parseOptionalStrictBoolProp(props, "EnableInternetAccessGateway", engine));
    }

    private static ObjectNode putNetworking(ObjectNode request, DbClusterNetworking networking) {
        if (networking.vpcNetworking() != null) {
            request.put(VPC_NETWORKING, networking.vpcNetworking());
        }
        if (networking.internetAccessGateway() != null) {
            request.put(RdsExpressClusters.GATEWAY_MEMBER, networking.internetAccessGateway());
        }
        return request;
    }

    /** Asks for the {@link #NETWORKING_ACTIONS} that {@code request} needs beside {@code operation} itself. */
    private void requireNetworkingActions(String operation, ObjectNode request, String region) {
        NETWORKING_ACTIONS.forEach(action -> access.requireAction(action, operation, request, region));
    }

    /**
     * Where an update that says how clients reach the cluster moves it, or null where it leaves it, once that is
     * allowed. The rollback moves it back, and asks for that. Moving into a VPC takes the subnet group and the security
     * groups of the template, also where the update changes neither: a cluster without a VPC has none.
     */
    private DbClusterMove requireClusterMove(StackResource r, JsonNode props, ProvisionContext ctx, DbCluster cluster,
                                             DbClusterNetworking networking, List<String> securityGroupIds) {
        if (networking.vpcNetworking() == null && networking.internetAccessGateway() == null) {
            return null;
        }
        String id = cluster.getDbClusterIdentifier();
        boolean onGateway = cluster.usesInternetAccessGateway();
        String subnetGroup = onGateway ? blankToNull(resolveOptional(props, "DBSubnetGroupName", ctx.engine())) : null;
        DbClusterMove move = expressClusters.requireMove(ctx.region(), id, networking, subnetGroup, securityGroupIds,
                resolveOptional(props, "NetworkType", ctx.engine()));
        ctx.requireUpdateCall(r, MODIFY_CLUSTER, putNetworking(movedTo(id, subnetGroup), networking));
        if (move != null) {
            ctx.undoneBy(r, MODIFY_CLUSTER, putNetworking(movedTo(id, cluster.getDbSubnetGroupName()),
                    new DbClusterNetworking(!onGateway, onGateway)));
        }
        return move;
    }

    /**
     * Requires the request that turns the HTTP endpoint of a cluster on or off, and of the rollback the one that turns
     * it back. The parameter of ModifyDBCluster "applies only to Aurora Serverless v1 DB clusters. To enable or disable
     * the HTTP endpoint for an Aurora Serverless v2 or provisioned DB cluster, use the EnableHttpEndpoint and
     * DisableHttpEndpoint operations."
     *
     * @see <a href="https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_ModifyDBCluster.html">ModifyDBCluster</a>
     */
    private static void requireHttpEndpoint(StackResource r, DbCluster cluster, boolean on, ProvisionContext ctx) {
        if ("serverless".equalsIgnoreCase(cluster.getEngineMode())) {
            ctx.requireMove(r, MODIFY_CLUSTER, MODIFY_CLUSTER, clusterNamed(cluster.getDbClusterIdentifier()));
        } else {
            ctx.requireMove(r, on ? ENABLE_HTTP_ENDPOINT : DISABLE_HTTP_ENDPOINT,
                    on ? DISABLE_HTTP_ENDPOINT : ENABLE_HTTP_ENDPOINT,
                    MAPPER.createObjectNode().put("ResourceArn", cluster.getDbClusterArn()));
        }
    }

    private static ObjectNode movedTo(String clusterId, String subnetGroup) {
        ObjectNode request = clusterNamed(clusterId);
        return subnetGroup == null ? request : request.put("DBSubnetGroupName", subnetGroup);
    }

    private JsonNode withExpressDefaults(JsonNode props, CloudFormationTemplateEngine engine) {
        ObjectNode asked = (ObjectNode) props.deepCopy();
        RdsExpressConfiguration.DEFAULTS.forEach((name, value) -> {
            if (blankToNull(resolveOptionalWithoutDynamicReferences(props, name, engine)) == null) {
                asked.put(name, value);
            }
        });
        return asked;
    }

    /** Reads a template by the members a request to create its cluster has, a list with commas between its values. */
    private UnaryOperator<String> clusterMembers(JsonNode props, CloudFormationTemplateEngine engine) {
        return member -> switch (member) {
            case "AvailabilityZones", "VpcSecurityGroupIds" ->
                    String.join(",", resolveStringList(props, member, engine));
            case "MasterUserSecretKmsKeyId" -> resolveOptional(props.get("MasterUserSecret"), "KmsKeyId", engine);
            case "EnablePerformanceInsights" -> resolveOptional(props, "PerformanceInsightsEnabled", engine);
            // Only whether there is one counts, so nothing reads what it refers to.
            case "MasterUserPassword", "MasterUsername" ->
                    resolveOptionalWithoutDynamicReferences(props, member, engine);
            default -> resolveOptional(props, member, engine);
        };
    }

    /** As {@link #clusterMembers}, without what the update leaves, as the request it makes has it. */
    private UnaryOperator<String> changedClusterMembers(String resourceType, JsonNode props, Boolean managesPassword,
                                                        ProvisionContext ctx) {
        UnaryOperator<String> members = clusterMembers(props, ctx.engine());
        return member -> switch (member) {
            case "ManageMasterUserPassword" -> managesPassword == null ? null : managesPassword.toString();
            // Its handler sends it with every update.
            case "ApplyImmediately" -> "true";
            case "MasterUserSecretKmsKeyId" -> ctx.leaves(resourceType, props, "MasterUserSecret") ? null
                    : members.apply(member);
            default -> ctx.leaves(resourceType, props, member) ? null : members.apply(member);
        };
    }

    /** Whether a new cluster gets the data of what the template names, a source cluster or a snapshot. */
    private boolean restoresCluster(JsonNode props, CloudFormationTemplateEngine engine) {
        return namesSourceCluster(props, engine) ? copiesToPointInTime(props, engine)
                : blankToNull(resolveOptional(props, "SnapshotIdentifier", engine)) != null;
    }

    private boolean namesSourceCluster(JsonNode props, CloudFormationTemplateEngine engine) {
        return blankToNull(resolveOptional(props, "SourceDBClusterIdentifier", engine)) != null
                || blankToNull(resolveOptional(props, "SourceDbClusterResourceId", engine)) != null;
    }

    /** RestoreDBClusterToPointInTime copies PostgreSQL clusters only here. */
    private boolean copiesToPointInTime(JsonNode props, CloudFormationTemplateEngine engine) {
        String name = resolveOptional(props, "Engine", engine);
        return name == null || name.isBlank() || name.toLowerCase(Locale.ROOT).contains("postgres");
    }

    @Override
    public List<String> ignoredProperties(String resourceType, JsonNode properties,
                                          CloudFormationTemplateEngine engine) {
        if (!"AWS::RDS::DBCluster".equals(resourceType) || !namesSourceCluster(properties, engine)
                || copiesToPointInTime(properties, engine)) {
            return List.of();
        }
        return DB_CLUSTER_DATA.stream()
                .filter(name -> blankToNull(resolveOptional(properties, name, engine)) != null).toList();
    }

    /**
     * A new DB cluster with the data of what the template names, looked at in the order of AWS's handler: another
     * cluster at a point in time, then a snapshot. Its credentials and encryption are the source's. What the template
     * sets besides is then changed on the new cluster, as that handler does, and a change RDS refuses takes the
     * cluster with it.
     */
    private DbCluster restoredDbCluster(StackResource r, String id, JsonNode props, ProvisionContext ctx, List<String> zones,
                                        Integer port, Map<String, String> tags, boolean manageMasterUserPassword,
                                        String secretKmsKeyId, boolean gateway) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        Boolean iamAuthentication = parseOptionalStrictBoolProp(props, "EnableIAMDatabaseAuthentication", engine);
        String parameterGroup = blankToNull(resolveOptional(props, "DBClusterParameterGroupName", engine));
        String subnetGroup = blankToNull(resolveOptional(props, "DBSubnetGroupName", engine));
        String kmsKeyId = blankToNull(resolveOptional(props, "KmsKeyId", engine));
        DbCluster copy;
        if (namesSourceCluster(props, engine)) {
            boolean latest = Boolean.TRUE.equals(parseOptionalStrictBoolProp(props, "UseLatestRestorableTime", engine));
            copy = rdsService.restoreDbClusterToPointInTime(id,
                    blankToNull(resolveOptional(props, "SourceDBClusterIdentifier", engine)),
                    blankToNull(resolveOptional(props, "SourceDbClusterResourceId", engine)),
                    blankToNull(resolveOptional(props, "RestoreType", engine)),
                    latest ? null : restoreTime("RestoreToTime", blankToNull(resolveOptional(props, "RestoreToTime",
                            engine))),
                    latest ? Boolean.TRUE : null, port, subnetGroup, parameterGroup, iamAuthentication, null, false,
                    tags, region, kmsKeyId, gateway, operationCaller.caller(region));
        } else {
            copy = rdsService.restoreDbClusterFromSnapshot(id, resolveOptional(props, "SnapshotIdentifier", engine),
                    resolveOptional(props, "Engine", engine), resolveOptional(props, "EngineVersion", engine), port,
                    resolveOptional(props, "DatabaseName", engine), subnetGroup, parameterGroup, zones,
                    iamAuthentication, resolveOptional(props, "EngineMode", engine), false, tags, region, kmsKeyId,
                    gateway, operationCaller.caller(region));
        }
        try {
            DbCluster changed = rdsService.modifyDbCluster(id, masterPassword(props, engine, region),
                    iamAuthentication, parseServerlessV2Capacity(props, "MinCapacity", engine),
                    parseServerlessV2Capacity(props, "MaxCapacity", engine),
                    parseServerlessV2SecondsUntilAutoPause(props, engine),
                    manageMasterUserPassword ? Boolean.TRUE : null, secretKmsKeyId, null, false, false, region,
                    operationCaller.caller(region));
            requireSame("DBClusterNotFoundFault", "DB cluster " + id, copy.getDbClusterResourceId(),
                    changed.getDbClusterResourceId());
            return changed;
        } catch (RuntimeException refusal) {
            CfnRollback.removeCreated(r, ctx, id, refusal, () -> rdsService.deleteCreated(copy));
            throw refusal;
        }
    }

    /**
     * {@code live} with the settings the previous template declared taken from that template, resolved
     * with the previous deployment's parameters, so a rollback puts back what CloudFormation sends and
     * not a value changed outside the stack. A setting it did not declare keeps the live value, and so do the ones
     * the update leaves: all but the HTTP endpoint unless it {@code modifies} the cluster. That endpoint is null, and
     * not put back, unless the update {@code setsHttpEndpoint}. A declared value that no longer resolves, as one of a
     * deleted parameter, is not this update's to fail: the live value stands in for it, {@code held} for those of
     * {@link DbClusterApiSettings}.
     */
    private DbClusterInPlaceState declaredByPreviousTemplate(DbClusterInPlaceState live, DbClusterApiSettings held,
                                                             ProvisionContext ctx, String region, boolean modifies,
                                                             boolean changesPassword, boolean setsHttpEndpoint) {
        JsonNode prior = ctx.priorProperties();
        CloudFormationTemplateEngine priorEngine = ctx.deployedEngine();
        if (prior == null) {
            return live;
        }
        // provisioning reads an omitted EnableHttpEndpoint as off, so that is what rolls back
        Boolean declaredEndpoint = setsHttpEndpoint ? orNullWhenGone(() -> ctx.previouslyDeclared("EnableHttpEndpoint")
                && parseStrictBoolProp(prior, "EnableHttpEndpoint", priorEngine)) : null;
        Boolean httpEndpoint = declaredEndpoint != null || !setsHttpEndpoint ? declaredEndpoint : live.httpEndpoint();
        if (!modifies) {
            return live.declaring(null, null, null, null, null, httpEndpoint, null, null, null,
                    DbClusterApiSettings.NONE);
        }
        return live.declaring(
                changesPassword && ctx.previouslyDeclared("MasterUserPassword")
                        ? previousPassword(prior, priorEngine, region) : null,
                declaredBefore(ctx, "EnableIAMDatabaseAuthentication",
                        name -> parseBoolProp(prior, name, priorEngine)),
                declaredBefore(ctx, "PreferredBackupWindow", name -> resolveOptional(prior, name, priorEngine)),
                declaredBefore(ctx, "PreferredMaintenanceWindow", name -> resolveOptional(prior, name, priorEngine)),
                declaredBefore(ctx, "DeletionProtection",
                        name -> parseOptionalStrictBoolProp(prior, name, priorEngine)),
                httpEndpoint,
                declaredBefore(ctx, "ManageMasterUserPassword",
                        name -> parseOptionalStrictBoolProp(prior, name, priorEngine)),
                declaredBefore(ctx, "MasterUserSecret",
                        name -> resolveOptional(prior.get(name), "KmsKeyId", priorEngine)),
                declaredBefore(ctx, "DBClusterParameterGroupName", name -> resolveOptional(prior, name, priorEngine)),
                previousApiSettings(prior, priorEngine, held).without(live.unsent()).orElse(live.settings()));
    }

    /**
     * The settings of {@link DbClusterApiSettings} the previous template declared, or {@code whenGone} when one of
     * them no longer resolves.
     */
    private DbClusterApiSettings previousApiSettings(JsonNode prior, CloudFormationTemplateEngine priorEngine,
                                                     DbClusterApiSettings whenGone) {
        DbClusterApiSettings declared = orNullWhenGone(() -> parseClusterApiSettings(prior, priorEngine));
        return declared != null ? declared : whenGone;
    }

    /**
     * Whether the previous template had Secrets Manager manage the password of {@code cluster}, which answers when what
     * that template declared no longer resolves.
     */
    private boolean managedBefore(ProvisionContext ctx, DbCluster cluster) {
        if (cluster == null || !ctx.previouslyDeclared("ManageMasterUserPassword")) {
            return false;
        }
        Boolean declared = declaredBefore(ctx, "ManageMasterUserPassword",
                name -> parseOptionalStrictBoolProp(ctx.priorProperties(), name, ctx.priorEngine()));
        return declared != null ? declared : cluster.getMasterUserSecretArn() != null;
    }

    /** {@link #orNullWhenGone} for a property, or null when the previous template did not declare it. */
    private static <T> T declaredBefore(ProvisionContext ctx, String property, Function<String, T> value) {
        return ctx.previouslyDeclared(property) ? orNullWhenGone(() -> value.apply(property)) : null;
    }

    /** What {@code previous} reads in the previous template, or null when a value there no longer resolves. */
    private static <T> T orNullWhenGone(Supplier<T> previous) {
        try {
            return previous.get();
        } catch (AwsException | IllegalStateException ignored) {
            return null;
        }
    }

    /** What the template declares of {@link DbClusterApiSettings}; a member it leaves out is null. */
    private DbClusterApiSettings parseClusterApiSettings(JsonNode props, CloudFormationTemplateEngine engine) {
        boolean exportsDeclared = props != null && props.has("EnableCloudwatchLogsExports")
                && !props.get("EnableCloudwatchLogsExports").isNull();
        return new DbClusterApiSettings(
                parseOptionalIntProp(props, "BackupRetentionPeriod", engine),
                parseOptionalStrictBoolProp(props, "CopyTagsToSnapshot", engine),
                exportsDeclared ? resolveStringList(props, "EnableCloudwatchLogsExports", engine) : null,
                parseOptionalStrictBoolProp(props, "PerformanceInsightsEnabled", engine),
                parseOptionalIntProp(props, "PerformanceInsightsRetentionPeriod", engine),
                resolveOptional(props, "DatabaseInsightsMode", engine),
                new DbClusterEngineSettings(
                        resolveOptional(props, "StorageType", engine),
                        resolveOptional(props, "NetworkType", engine),
                        resolveOptional(props, "EngineLifecycleSupport", engine),
                        parseOptionalStrictBoolProp(props, "AutoMinorVersionUpgrade", engine),
                        toLong(parseOptionalIntProp(props, "BacktrackWindow", engine)),
                        parseOptionalIntProp(props, "AllocatedStorage", engine),
                        parseOptionalIntProp(props, "Iops", engine),
                        resolveOptional(props, "DBClusterInstanceClass", engine),
                        parseOptionalStrictBoolProp(props, "EnableLocalWriteForwarding", engine),
                        parseOptionalStrictBoolProp(props, "EnableGlobalWriteForwarding", engine)),
                parseOptionalIntProp(props, "MonitoringInterval", engine),
                blankToNull(resolveOptional(props, "MonitoringRoleArn", engine)),
                blankToNull(resolveOptional(props, "PerformanceInsightsKmsKeyId", engine)),
                blankToNull(resolveOptional(props, "MasterUserAuthenticationType", engine)));
    }

    private static Long toLong(Integer value) {
        return value == null ? null : Long.valueOf(value);
    }

    /**
     * The previous template's password, or null when its reference no longer resolves: this update
     * does not touch that password, so an unresolvable one keeps the live value instead of failing it.
     */
    private String previousPassword(JsonNode prior, CloudFormationTemplateEngine priorEngine, String region) {
        try {
            return masterPassword(prior, priorEngine, region);
        } catch (AwsException | IllegalStateException ignored) {
            // an unresolvable reference (gone secret, lost JSON key, binary-only) is not this
            // update's to fail: the live password stays
            return null;
        }
    }

    /**
     * The previous template's {@code MasterUserPassword} when it is one dynamic reference
     * ({@code {{resolve:secretsmanager:...}}}, {@code {{resolve:ssm-secure:...}}}), which names the
     * password and does not hold it; null for any other value.
     */
    private String previousPasswordReference(ProvisionContext ctx) {
        JsonNode prior = ctx.priorProperties();
        if (prior == null || !ctx.previouslyDeclared("MasterUserPassword")) {
            return null;
        }
        String value;
        try {
            value = resolveOptionalWithoutDynamicReferences(prior, "MasterUserPassword", ctx.priorEngine());
        } catch (AwsException | IllegalStateException ignored) {
            // a property that no longer resolves names no reference: the password is held instead
            return null;
        }
        return value != null && value.startsWith("{{resolve:") && value.indexOf("}}") == value.length() - 2
                ? value : null;
    }

    /**
     * {@code state}'s record, naming its master password without holding it: the password is held in
     * {@link #HELD_PASSWORDS} under an id the record gives, and {@code passwordReference}, the previous
     * template's dynamic reference to it, is kept in the record to resolve again once that is gone.
     */
    private static ObjectNode clusterRecord(DbClusterInPlaceState state, String passwordReference, String region,
                                            ProvisionContext ctx, List<DbRoleAssociation> rolesAdded,
                                            List<DbRoleAssociation> rolesRemoved) {
        ObjectNode record = state.record(region, ctx, rolesAdded, rolesRemoved);
        holdPassword(record, state.masterPassword(), passwordReference);
        return record;
    }

    private static void holdPassword(ObjectNode record, String password, String reference) {
        if (password != null) {
            String held = UUID.randomUUID().toString();
            HELD_PASSWORDS.put(held, password);
            record.put("passwordHeld", held);
        }
        if (reference != null) {
            record.put("passwordReference", reference);
        }
    }

    /**
     * The master password a cluster record names: the one held for its update, else its previous
     * template's reference resolved again, else null, which leaves the live password. A record saved
     * before passwords were held gives its own.
     */
    private String recordPassword(JsonNode record) {
        String held = textOrNull(record.path("passwordHeld"));
        String password = held == null ? null : HELD_PASSWORDS.get(held);
        if (password != null) {
            return password;
        }
        String reference = textOrNull(record.path("passwordReference"));
        if (reference != null) {
            try {
                return dynamicReferences.resolveDynamicReferences(reference, JsonNodes.asText(record.path("region")),
                        true);
            } catch (AwsException | IllegalStateException ignored) {
                // a reference that no longer resolves leaves the live password, as an update does
                return null;
            }
        }
        return textOrNull(record.path("password"));
    }

    /**
     * The template's {@code AssociatedRoles}, in order, with {@code Fn::If} resolved around the list
     * and its entries. An absent property, or one that resolves to {@code AWS::NoValue}, is an empty
     * list; any other value that is not a list of objects is a {@code ValidationError}, so a
     * malformed property never reads as "no roles" and removes the ones the stack declared.
     */
    private List<DbRoleAssociation> parseAssociatedRoles(JsonNode props, CloudFormationTemplateEngine engine) {
        List<DbRoleAssociation> roles = new ArrayList<>();
        if (props == null || !props.has("AssociatedRoles")) {
            return roles;
        }
        JsonNode list = engine.resolveNodeOmittingNoValue(props.get("AssociatedRoles"));
        if (list == null || list.isMissingNode()) {
            return roles;
        }
        if (!list.isArray()) {
            throw new AwsException("ValidationError", "AssociatedRoles must be a list of roles.", 400);
        }
        for (JsonNode role : list) {
            if (role == null || role.isMissingNode()) {
                continue;
            }
            if (!role.isObject()) {
                throw new AwsException("ValidationError",
                        "Each AssociatedRoles entry must be an object with a RoleArn.", 400);
            }
            roles.add(new DbRoleAssociation(textOrNull(role.get("RoleArn")), textOrNull(role.get("FeatureName"))));
        }
        return roles;
    }

    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : JsonNodes.asText(node);
    }

    /**
     * Brings a cluster's roles in line with the template. A new cluster takes them all in one step. On an
     * update the roles the last template declared and this one does not are removed, and the ones
     * this template adds are associated.
     */
    private RoleReconcile reconcileClusterRoles(StackResource r, DbCluster cluster, List<DbRoleAssociation> roles,
                                                boolean created, String region, RoleReconcile changes) {
        String id = cluster.getDbClusterIdentifier();
        if (created) {
            if (!roles.isEmpty()) {
                cluster = rdsService.addRolesToNewDbCluster(region, id, roles);
            }
            return new RoleReconcile(cluster, List.of(), List.of());
        }
        List<DbRoleAssociation> removed = changes.removed();
        List<DbRoleAssociation> added = changes.added();
        List<DbRoleAssociation> current = cluster.getAssociatedRoles();
        for (DbRoleAssociation dropped : droppedRoles(r, roles)) {
            if (containsRole(current, dropped)) {
                cluster = rdsService.removeRoleFromDbCluster(region, id, dropped.getRoleArn(),
                        dropped.getFeatureName());
                removed.add(dropped);
            }
        }
        // A role the last template already declared is left as it is. One the template newly
        // declares is always added, so a role attached by hand first fails the update with
        // DBClusterRoleAlreadyExists, as it does on AWS.
        List<DbRoleAssociation> declared = readAssociatedRoles(ASSOCIATED_ROLES.read(r.getAttributes()));
        for (DbRoleAssociation role : roles) {
            if (!containsRole(declared, role) || !containsRole(cluster.getAssociatedRoles(), role)) {
                cluster = rdsService.addRoleToDbCluster(region, id, role.getRoleArn(), role.getFeatureName());
                added.add(role);
            }
        }
        return new RoleReconcile(cluster, added, removed);
    }

    /** What {@link #reconcileClusterRoles} actually did: the roles it added and the ones it removed. */
    private record RoleReconcile(DbCluster cluster, List<DbRoleAssociation> added, List<DbRoleAssociation> removed) {
    }

    /**
     * As {@link #reconcileClusterRoles}, for an instance; each role is added on its own. {@code made} is the one this
     * provision created, if it did.
     */
    private DbInstance reconcileInstanceRoles(StackResource r, DbInstance instance, List<DbRoleAssociation> roles,
                                              DbInstance made, ProvisionContext ctx) {
        String region = ctx.region();
        String id = instance.getDbInstanceIdentifier();
        if (made != null) {
            try {
                for (DbRoleAssociation role : roles) {
                    instance = addInstanceRole(instance, id, role, region);
                }
            } catch (AwsException e) {
                CfnRollback.removeCreated(r, ctx, id, e, () -> rdsService.deleteCreated(made));
                throw e;
            }
        } else {
            List<DbRoleAssociation> current = instance.getAssociatedRoles();
            for (DbRoleAssociation dropped : droppedRoles(r, roles)) {
                if (containsRole(current, dropped)) {
                    instance = rdsService.removeRoleFromDbInstance(region, id, dropped.getRoleArn(),
                            dropped.getFeatureName());
                }
            }
            for (DbRoleAssociation role : roles) {
                if (!containsRole(instance.getAssociatedRoles(), role)) {
                    instance = addInstanceRole(instance, id, role, region);
                }
            }
        }
        return instance;
    }

    /**
     * Puts a failed in-place cluster update back at once, because the engine drops a failed attempt's
     * record: the settings from {@code stateBefore} and the role changes. A cluster
     * that cannot be put back fails the rollback, as {@code UPDATE_ROLLBACK_FAILED}, and its record is
     * carried to the restored resource for a retry.
     */
    private void restoreFailedClusterUpdate(StackResource r, DbClusterInPlaceState stateBefore,
                                            String passwordReference, ProvisionContext ctx, String region, String id,
                                            RoleReconcile roleChanges) {
        // a record this attempt saved before it failed is replaced by this one
        dropInPlaceRecord(r);
        ObjectNode record = clusterRecord(stateBefore, passwordReference, region, ctx, roleChanges.added(),
                roleChanges.removed());
        if (!ctx.mayUndo(r)) {
            r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR, record.toString());
            return;
        }
        try {
            DbClusterInPlaceState.restore(rdsService, id, record, recordPassword(record),
                    operationCaller.caller(region));
            forgetHeldPassword(record.toString());
        } catch (RuntimeException restoreFailure) {
            LOG.warnv("Could not restore DB cluster {0} after a failed update: {1}", id, restoreFailure.getMessage());
            // kept, and carried to the restored resource, so ContinueUpdateRollback can try again
            r.getAttributes().put(DB_INSTANCE_PRIOR_IN_PLACE_ATTR, record.toString());
            r.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                    "Could not restore DB cluster after failed update: " + restoreFailure.getMessage());
        }
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, DB_INSTANCE_PRIOR_IN_PLACE_ATTR);
    }

    /** Runs a step of an undo that goes on after a refused one, and gives the failure to throw at its end, if any. */
    private static RuntimeException undoStep(RuntimeException failure, Runnable step, String verb,
                                             DbRoleAssociation role, String kind, String id) {
        try {
            step.run();
            return failure;
        } catch (AwsException e) {
            LOG.warnv("Could not {0} role {1} on {2} {3} while undoing a failed update: {4}",
                    verb, role.getRoleArn(), kind, id, e.getMessage());
            return firstFailure(failure, e);
        }
    }

    private static RuntimeException firstFailure(RuntimeException failure, RuntimeException next) {
        if (failure == null) {
            return next;
        }
        if (failure != next) {
            failure.addSuppressed(next);
        }
        return failure;
    }

    private static IllegalStateException passwordNotKnown(String kind, String id, String operation) {
        return new IllegalStateException(kind + " " + id + " still has the master password of the failed"
                + " update, as Floci no longer knows the former one since a restart. Set it with "
                + operation + ", and name the resource in ResourcesToSkip when you continue the rollback.");
    }

    /**
     * Associates one instance role. AWS's {@code AWS::RDS::DBInstance} handler ignores
     * {@code DBInstanceRoleAlreadyExists}, so a role or feature the list repeats, or one already on
     * the instance, is skipped rather than failing the resource.
     */
    private DbInstance addInstanceRole(DbInstance instance, String id, DbRoleAssociation role, String region) {
        try {
            return rdsService.addRoleToDbInstance(region, id, role.getRoleArn(), role.getFeatureName());
        } catch (AwsException e) {
            if ("DBInstanceRoleAlreadyExists".equals(e.getErrorCode())) {
                return instance;
            }
            throw e;
        }
    }

    /**
     * Records the roles of the template. Where the update leaves them, a role that a skipped rollback left stays on
     * record, so that the update that changes them takes it off.
     */
    private static void recordRoles(StackResource r, JsonNode props, ProvisionContext ctx,
                                    Map<String, String> attributesBefore, List<DbRoleAssociation> roles,
                                    boolean created) {
        String before = ASSOCIATED_ROLES.read(attributesBefore);
        boolean left = !created && before != null && ctx.leaves(r.getResourceType(), props, "AssociatedRoles");
        ASSOCIATED_ROLES.record(r, ctx, attributesBefore, left ? before : associatedRolesRecord(roles));
    }

    /**
     * Requires what an update of the roles of the database {@code id} of this {@code kind} needs, before it writes
     * anything: each role it takes off, one that a skipped rollback left among them, and each it gives, one that both
     * templates have and the database lost among them. Either way needs the right to pass the role.
     */
    private static void requireRoleMoves(StackResource r, JsonNode props, ProvisionContext ctx,
                                         List<DbRoleAssociation> current, List<DbRoleAssociation> roles,
                                         String kind, String id) {
        if (ctx.leaves(r.getResourceType(), props, "AssociatedRoles")) {
            return;
        }
        String give = "rds:AddRoleTo" + kind;
        String take = "rds:RemoveRoleFrom" + kind;
        droppedRoles(r, roles).stream().filter(role -> containsRole(current, role))
                .forEach(role -> ctx.requireMove(r, take, give, roleRequest(kind, id, role)));
        roles.stream().filter(role -> !containsRole(current, role))
                .forEach(role -> ctx.requireMove(r, give, take, roleRequest(kind, id, role)));
    }

    private static ObjectNode roleRequest(String kind, String id, DbRoleAssociation role) {
        ObjectNode request = MAPPER.createObjectNode().put(kind + "Identifier", id);
        putRole(request, role);
        return request;
    }

    /** The roles the last template declared that this one does not. */
    private static List<DbRoleAssociation> droppedRoles(StackResource r, List<DbRoleAssociation> roles) {
        List<DbRoleAssociation> dropped = new ArrayList<>();
        for (DbRoleAssociation previous : readAssociatedRoles(ASSOCIATED_ROLES.read(r.getAttributes()))) {
            if (!containsRole(roles, previous)) {
                dropped.add(previous);
            }
        }
        return dropped;
    }

    /** Whether {@code roles} holds {@code role}: the same RoleArn for the same feature, or both without one. */
    private static boolean containsRole(List<DbRoleAssociation> roles, DbRoleAssociation role) {
        return roles.stream().anyMatch(candidate -> Objects.equals(candidate.getRoleArn(), role.getRoleArn())
                && Objects.equals(blankToNull(candidate.getFeatureName()), blankToNull(role.getFeatureName())));
    }

    /** The KmsKeyId a record holds: the key as the template spelled it, or empty when it is left out. */
    private static String kmsKeyIdRecord(String kmsKeyId) {
        return kmsKeyId == null || kmsKeyId.isBlank() ? "" : kmsKeyId;
    }

    /**
     * ModifyDBInstance does not change whether an instance's master password is managed by Secrets Manager, or
     * the key its secret is encrypted with, so an update that changes either in the template is refused before
     * anything changes. The change is read against the previous template, as CloudFormation reads it.
     */
    private void requireManagedPasswordUnchanged(DbInstance instance, boolean manage, String secretKmsKeyId,
                                                 ProvisionContext ctx, CloudFormationTemplateEngine engine) {
        if (ctx.priorProperties() == null) {
            return;
        }
        boolean priorManage = Boolean.TRUE.equals(parseOptionalStrictBoolProp(ctx.priorProperties(),
                "ManageMasterUserPassword", ctx.replacementEngine()));
        if (manage != priorManage) {
            throw new AwsException("ValidationError", "ManageMasterUserPassword cannot change on DB instance "
                    + instance.getDbInstanceIdentifier() + ": Floci does not change it on an existing instance.", 400);
        }
        JsonNode priorSecret = ctx.priorProperties().has("MasterUserSecret")
                ? ctx.priorProperties().get("MasterUserSecret") : null;
        String priorKmsKeyId = resolveOptional(priorSecret, "KmsKeyId", ctx.replacementEngine());
        if (!kmsKeyIdRecord(priorKmsKeyId).equals(kmsKeyIdRecord(secretKmsKeyId))) {
            throw new AwsException("ValidationError", "MasterUserSecret.KmsKeyId cannot change on DB instance "
                    + instance.getDbInstanceIdentifier() + ": Floci does not change it on an existing instance.", 400);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static String associatedRolesRecord(List<DbRoleAssociation> roles) {
        ArrayNode record = MAPPER.createArrayNode();
        for (DbRoleAssociation role : roles) {
            putRole(record.addObject(), role);
        }
        return record.toString();
    }

    private static void putRole(ObjectNode named, DbRoleAssociation role) {
        named.put("RoleArn", role.getRoleArn());
        if (blankToNull(role.getFeatureName()) != null) {
            named.put("FeatureName", role.getFeatureName());
        }
    }

    private static List<DbRoleAssociation> readAssociatedRoles(String raw) {
        List<DbRoleAssociation> roles = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return roles;
        }
        try {
            for (JsonNode entry : MAPPER.readTree(raw)) {
                roles.add(new DbRoleAssociation(JsonNodes.asText(entry.path("RoleArn"), null),
                        JsonNodes.asText(entry.path("FeatureName"), null)));
            }
        } catch (JacksonException e) {
            LOG.warnv("Ignoring unreadable AssociatedRoles record: {0}", raw);
        }
        return roles;
    }

    /**
     * Why the template's createOnly properties call for a replacement of the cluster on file, or
     * null when they describe it. {@code EngineMode}, {@code StorageEncrypted} and
     * {@code DatabaseName} are read from the cluster itself: a template without {@code EngineMode}
     * means the RDS default {@code provisioned}, and a cluster persisted before the mode was tracked
     * reports no mode at all, which is the same default. A restored cluster has them from its source, so
     * there the record says what the template said ({@link #DB_CLUSTER_RESTORED}). The rest are read
     * from the record the last provision left ({@link #DB_CLUSTER_RECORDED_CREATE_ONLY}); a resource
     * without one predates the record, and nothing on file can say what it was created with, so it is kept.
     * {@code recordedZones} is the {@link #DB_CLUSTER_AVAILABILITY_ZONES} record, or the prior
     * template's when the record has none, and null when neither says.
     */
    private static String dbClusterReplacementReason(DbCluster existing, String engineMode,
                                                     boolean storageEncrypted, String databaseName,
                                                     Map<String, String> recorded, String recordedZones,
                                                     Map<String, String> desired) {
        List<String> changed = new ArrayList<>();
        String desiredMode = firstNonBlank(engineMode, "provisioned");
        String currentMode = templated(recorded, "EngineMode", firstNonBlank(existing.getEngineMode(), "provisioned"));
        if (!desiredMode.equalsIgnoreCase(currentMode)) {
            changed.add("EngineMode " + currentMode + " -> " + desiredMode);
        }
        String currentEncryption = templated(recorded, "StorageEncrypted",
                String.valueOf(existing.isStorageEncrypted()));
        if (!currentEncryption.equals(String.valueOf(storageEncrypted))) {
            changed.add("StorageEncrypted " + currentEncryption + " -> " + storageEncrypted);
        }
        String currentDatabase = firstNonBlank(templated(recorded, "DatabaseName", existing.getDatabaseName()), null);
        String desiredDatabase = firstNonBlank(databaseName, null);
        if (!Objects.equals(currentDatabase, desiredDatabase)) {
            changed.add("DatabaseName " + currentDatabase + " -> " + desiredDatabase);
        }
        if (recorded != null) {
            for (String property : DB_CLUSTER_RECORDED_CREATE_ONLY) {
                boolean unrecorded = DB_CLUSTER_EXPRESS.equals(property) && !recorded.containsKey(property);
                if (!unrecorded && !Objects.equals(recorded.get(property), desired.get(property))) {
                    changed.add(property + " " + recorded.get(property) + " -> " + desired.get(property));
                }
            }
        }
        String desiredZones = desired.get(DB_CLUSTER_AVAILABILITY_ZONES);
        if (recordedZones != null && !recordedZones.equals(desiredZones)) {
            changed.add("AvailabilityZones " + recordedZones + " -> " + desiredZones);
        }
        return changed.isEmpty() ? null : String.join(", ", changed);
    }

    private static String templated(Map<String, String> recorded, String property, String live) {
        return recorded == null ? live : recorded.getOrDefault(property, live);
    }

    /**
     * The template's values for {@link #DB_CLUSTER_RECORDED_CREATE_ONLY}: a value only when set,
     * booleans normalised to {@code true}/{@code false}, and the ones with a fixed default of false
     * recorded as false when absent (see {@link #DB_CLUSTER_BOOLEAN_CREATE_ONLY}).
     */
    private Map<String, String> dbClusterRecordedCreateOnly(JsonNode props,
                                                            CloudFormationTemplateEngine engine) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String property : DB_CLUSTER_RECORDED_CREATE_ONLY) {
            String value = resolveOptional(props, property, engine);
            boolean set = value != null && !value.isBlank();
            if (DB_CLUSTER_BOOLEAN_CREATE_ONLY.contains(property)) {
                if (set) {
                    values.put(property, String.valueOf(Boolean.parseBoolean(value.trim())));
                } else if (DB_CLUSTER_DEFAULT_FALSE_CREATE_ONLY.contains(property)) {
                    values.put(property, "false");
                }
            } else if (set) {
                values.put(property, value);
            }
        }
        return values;
    }

    /** The {@link #DB_CLUSTER_AVAILABILITY_ZONES} record of {@code props}. */
    private String availabilityZonesRecord(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode declared = props.get("AvailabilityZones");
        if (declared == null || declared.isNull()) {
            return "";
        }
        ArrayNode zones = MAPPER.createArrayNode();
        resolveStringList(props, "AvailabilityZones", engine).forEach(zones::add);
        return zones.toString();
    }

    /**
     * Writes the createOnly record the next update compares against. An update that leaves it as it
     * was writes nothing. One that changed it (a replacement, or the first record of a resource that
     * predates it) keeps the previous record beside it until the update commits, so
     * {@link #rollbackUpdate} can put it back.
     */
    private static void recordDbClusterCreateOnly(StackResource r, ProvisionContext ctx,
                                                  Map<String, String> attributesBefore,
                                                  Map<String, String> createOnly) {
        Map<String, String> recorded = readDbClusterCreateOnly(DB_CLUSTER_CREATE_ONLY.read(attributesBefore));
        if (ctx.isUpdate() && createOnly.equals(recorded)) {
            return;
        }
        ObjectNode record = MAPPER.createObjectNode();
        createOnly.forEach(record::put);
        DB_CLUSTER_CREATE_ONLY.record(r, ctx, attributesBefore, record.toString());
    }

    /** The record as a map, or null when the resource carries none or it cannot be read. */
    private static Map<String, String> readDbClusterCreateOnly(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (!node.isObject()) {
                return null;
            }
            Map<String, String> values = new LinkedHashMap<>();
            node.properties().iterator().forEachRemaining(e -> values.put(e.getKey(), JsonNodes.asText(e.getValue())));
            return values;
        } catch (Exception e) {
            LOG.warnv("Ignoring unreadable DB cluster createOnly record: {0}", raw);
            return null;
        }
    }

    private Double parseServerlessV2Capacity(JsonNode props, String field,
                                             CloudFormationTemplateEngine engine) {
        JsonNode config = props.get("ServerlessV2ScalingConfiguration");
        if (config == null || config.isNull()) {
            return null;
        }
        String resolved = resolveOptional(config, field, engine);
        if (resolved == null || resolved.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(resolved.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "ServerlessV2ScalingConfiguration " + field + " must be a number.", 400);
        }
    }

    private Integer parseServerlessV2SecondsUntilAutoPause(
            JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode config = props.get("ServerlessV2ScalingConfiguration");
        if (config == null || config.isNull()) {
            return null;
        }
        String resolved = resolveOptional(config, "SecondsUntilAutoPause", engine);
        if (resolved == null || resolved.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(resolved.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "ServerlessV2ScalingConfiguration SecondsUntilAutoPause must be an integer.", 400);
        }
    }

    private static String firstNonBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private Integer parseOptionalIntProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        String value = resolveOptional(props, name, engine);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " must be an integer.", 400);
        }
    }

    /**
     * A Boolean property read strictly: absent, or resolving to {@code AWS::NoValue}, is false; true
     * and false (in any case, as JSON booleans or strings) are themselves; anything else is a
     * {@code ValidationError} rather than a silent false.
     */
    private boolean parseStrictBoolProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        return Boolean.TRUE.equals(parseOptionalStrictBoolProp(props, name, engine));
    }

    /** As {@link #parseStrictBoolProp}, with null for a property the template leaves out. */
    static Boolean parseOptionalStrictBoolProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode value = engine.resolveNodeOmittingNoValue(props.get(name));
        if (value == null || value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        String text = JsonNodes.asText(value);
        if ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            return Boolean.parseBoolean(text);
        }
        throw new AwsException("ValidationError", name + " must be true or false, not " + text + ".", 400);
    }

    private boolean parseBoolProp(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        return Boolean.parseBoolean(resolveOptional(props, name, engine));
    }

    // ── helpers copied from the monolith, which keeps its own copies for the types still there ──

    private String resolveOptional(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return StoredNames.rds(rdsService, name, engine.resolve(props.get(name)), engine);
    }

    private List<String> resolveStringList(JsonNode props, String field, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(field)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(engine.resolveStringList(props.get(field)));
    }

    /**
     * Resolves a property without the engine's general dynamic-reference stage, for the two RDS
     * master-credential properties that resolve their own references with {@code ssm-secure}
     * allowed. The general stage rejects {@code ssm-secure}, so running it first would fail the
     * one case AWS permits it. Mirrors the monolith helper of the same name.
     */
    private String resolveOptionalWithoutDynamicReferences(JsonNode props, String name,
                                                           CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return engine.resolveWithoutDynamicReferences(props.get(name));
    }

    private String masterPassword(JsonNode props, CloudFormationTemplateEngine engine, String region) {
        return masterCredential(props, "MasterUserPassword", engine, region, true);
    }

    /** The master user of a new database. */
    private String newMasterUsername(JsonNode props, CloudFormationTemplateEngine engine, String region) {
        String masterUsername = masterCredential(props, "MasterUsername", engine, region, false);
        RdsService.requireFreeMasterUsername(masterUsername);
        return masterUsername;
    }

    private String masterCredential(JsonNode props, String name, CloudFormationTemplateEngine engine, String region,
                                    boolean allowSsmSecure) {
        return dynamicReferences.resolveAsDeployed(resolveOptionalWithoutDynamicReferences(props, name, engine), region,
                allowSsmSecure, engine.deployedReferences());
    }

    private Map<String, String> parseCfnTags(JsonNode tagsNode, CloudFormationTemplateEngine engine) {
        tagsNode = engine.resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = engine.resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }

    private <T> T sameNameExistingResource(String priorPhysicalId, String name,
                                           Function<String, T> lookup) {
        if (priorPhysicalId == null || !priorPhysicalId.equals(name)) {
            return null;
        }
        try {
            return lookup.apply(name);
        } catch (AwsException notFound) {
            // Expected when the resource was deleted out of band since the prior update; the
            // caller falls back to creating it fresh under the same name.
            LOG.debugv(notFound, "No existing {0} found on file, falling back to create", name);
            return null;
        }
    }

    /** The class, storage and engine version that the update changes. What RDS refuses fails the update, as on AWS. */
    private DbInstanceScalingChanges changedScaling(JsonNode props, ProvisionContext ctx) {
        Integer storage = changedValue(props, "AllocatedStorage", ctx) == null ? null
                : parseIntProp(props, "AllocatedStorage", ctx.engine(), 20);
        return new DbInstanceScalingChanges(changedValue(props, "DBInstanceClass", ctx), storage,
                changedValue(props, "EngineVersion", ctx),
                parseOptionalStrictBoolProp(props, "AllowMajorVersionUpgrade", ctx.engine()),
                changedBoolean(props, "MultiAZ", ctx), changedInteger(props, "Port", ctx));
    }

    /**
     * The storage, backup and monitoring settings of a DB instance as its template gives them, for a create. Without
     * the encryption for one that {@code copies} another, which is encrypted as its source is.
     */
    private DbInstanceSettings instanceSettings(JsonNode props, CloudFormationTemplateEngine engine, boolean copies) {
        List<String> logExports = resolveStringList(props, "EnableCloudwatchLogsExports", engine);
        return new DbInstanceSettings(
                copies ? null : parseOptionalStrictBoolProp(props, "StorageEncrypted", engine),
                copies ? null : resolveOptional(props, "KmsKeyId", engine),
                parseOptionalIntProp(props, "BackupRetentionPeriod", engine),
                blankToNull(resolveOptional(props, "PreferredBackupWindow", engine)),
                blankToNull(resolveOptional(props, "PreferredMaintenanceWindow", engine)),
                parseOptionalStrictBoolProp(props, "CopyTagsToSnapshot", engine),
                parseOptionalIntProp(props, "MonitoringInterval", engine),
                blankToNull(resolveOptional(props, "MonitoringRoleArn", engine)),
                parseOptionalStrictBoolProp(props, "EnablePerformanceInsights", engine),
                parseOptionalIntProp(props, "PerformanceInsightsRetentionPeriod", engine),
                blankToNull(resolveOptional(props, "EngineLifecycleSupport", engine)),
                logExports.isEmpty() ? null : logExports, null,
                parseOptionalIntProp(props, "MaxAllocatedStorage", engine),
                storageType(resolveOptional(props, "StorageType", engine)), null,
                blankToNull(resolveOptional(props, "LicenseModel", engine)),
                parseOptionalIntProp(props, "Iops", engine),
                parseOptionalIntProp(props, "StorageThroughput", engine), null,
                blankToNull(resolveOptional(props, "DatabaseInsightsMode", engine)),
                RdsCfnEngineOptions.declared(props, engine));
    }

    /**
     * The settings of {@link #instanceSettings} an update of {@code instance} changes, as AWS's handler sends them: the
     * values the template changed, so one it drops stays as it is, but for the storage limit, which goes to the storage
     * the instance has, the way to turn autoscaling off, and the log types, which are no longer exported. The settings
     * that are judged together go together: what a new storage type carries, and the ones of Performance Insights.
     */
    private DbInstanceSettings changedInstanceSettings(JsonNode props, ProvisionContext ctx, DbInstance instance) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String storageType = storageType(changedValue(props, "StorageType", ctx));
        String insightsMode = changedValue(props, "DatabaseInsightsMode", ctx);
        Boolean performanceInsights = changedBoolean(props, "EnablePerformanceInsights", ctx);
        Integer performanceInsightsRetention = changedInteger(props, "PerformanceInsightsRetentionPeriod", ctx);
        if (insightsMode != null || performanceInsights != null || performanceInsightsRetention != null) {
            performanceInsights = parseOptionalStrictBoolProp(props, "EnablePerformanceInsights", engine);
            performanceInsightsRetention = parseOptionalIntProp(props, "PerformanceInsightsRetentionPeriod", engine);
        }
        return new DbInstanceSettings(null, null,
                changedInteger(props, "BackupRetentionPeriod", ctx),
                changedValue(props, "PreferredBackupWindow", ctx),
                changedValue(props, "PreferredMaintenanceWindow", ctx),
                changedBoolean(props, "CopyTagsToSnapshot", ctx),
                changedInteger(props, "MonitoringInterval", ctx),
                changedValue(props, "MonitoringRoleArn", ctx),
                performanceInsights, performanceInsightsRetention,
                changedValue(props, "EngineLifecycleSupport", ctx),
                null, changedLogExports(props, ctx), changedStorageLimit(props, ctx, instance), storageType, null,
                changedValue(props, "LicenseModel", ctx),
                storageType != null ? parseOptionalIntProp(props, "Iops", engine) : changedInteger(props, "Iops", ctx),
                storageType != null ? parseOptionalIntProp(props, "StorageThroughput", engine)
                        : changedInteger(props, "StorageThroughput", ctx),
                null, insightsMode, RdsCfnEngineOptions.changed(props, ctx));
    }

    /** The log types the update turns on and off, or null when the template names the same ones as before. */
    private LogExportChanges changedLogExports(JsonNode props, ProvisionContext ctx) {
        if (ctx.priorProperties() == null) {
            return null;
        }
        List<String> enable = resolveStringList(props, "EnableCloudwatchLogsExports", ctx.engine());
        List<String> disable = resolveStringList(ctx.priorProperties(), "EnableCloudwatchLogsExports",
                ctx.priorEngine());
        List<String> kept = enable.stream().filter(disable::contains).toList();
        enable.removeAll(kept);
        disable.removeAll(kept);
        return enable.isEmpty() && disable.isEmpty() ? null : new LogExportChanges(enable, disable);
    }

    private Integer changedStorageLimit(JsonNode props, ProvisionContext ctx, DbInstance instance) {
        if (blankToNull(resolveOptional(props, "MaxAllocatedStorage", ctx.engine())) != null
                || !ctx.previouslyDeclared("MaxAllocatedStorage")) {
            return changedInteger(props, "MaxAllocatedStorage", ctx);
        }
        int current = instance.getAllocatedStorage();
        // Storage grows by 10 percent at least, so that is the least it has after an update that changes it.
        return changedValue(props, "AllocatedStorage", ctx) == null ? current
                : Math.max(parseIntProp(props, "AllocatedStorage", ctx.engine(), 20), Math.ceilDiv(current * 11, 10));
    }

    /** As the schema's propertyTransform reads a storage type, in lower case. */
    private static String storageType(String declared) {
        return declared == null || declared.isBlank() ? null : declared.toLowerCase(Locale.ROOT);
    }

    /**
     * Whether an update of a kept instance to {@code availabilityZone}, null for none, needs a new one, as AWS's
     * handler answers it: the zone of an instance does not change, except that one that turns Multi-AZ drops it. The
     * zone it is in needs none either: a previous template that took its zone from a parameter names the one that the
     * parameter has by now, and the instance stayed where it was.
     */
    private boolean availabilityZoneReplaces(DbInstance instance, String availabilityZone, Boolean multiAz,
                                             ProvisionContext ctx) {
        JsonNode prior = ctx.priorProperties();
        if (prior == null || availabilityZone == null && Boolean.TRUE.equals(multiAz)) {
            return false;
        }
        String previous = blankToNull(resolveOptional(prior, "AvailabilityZone", ctx.replacementEngine()));
        if (availabilityZone == null || previous == null) {
            return !Objects.equals(availabilityZone, previous);
        }
        return !availabilityZone.equals(previous) && !availabilityZone.equals(instance.getAvailabilityZone());
    }

    private Boolean changedBoolean(JsonNode props, String name, ProvisionContext ctx) {
        return changedValue(props, name, ctx) == null ? null : parseOptionalStrictBoolProp(props, name, ctx.engine());
    }

    private Integer changedInteger(JsonNode props, String name, ProvisionContext ctx) {
        return changedValue(props, name, ctx) == null ? null : parseOptionalIntProp(props, name, ctx.engine());
    }

    /** The value a template gives a property, or null when it gives none or the previous template gave the same one. */
    private String changedValue(JsonNode props, String name, ProvisionContext ctx) {
        return changedValue(props, name, ctx, ctx.priorEngine());
    }

    private String changedValue(JsonNode props, String name, ProvisionContext ctx,
                                CloudFormationTemplateEngine priorEngine) {
        String value = blankToNull(resolveOptional(props, name, ctx.engine()));
        JsonNode prior = ctx.priorProperties();
        return prior == null || value == null
                || value.equals(blankToNull(resolveOptional(prior, name, priorEngine))) ? null : value;
    }

    private int parseIntProp(JsonNode props, String name, CloudFormationTemplateEngine engine, int fallback) {
        String value = resolveOptional(props, name, engine);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            LOG.debugv(e, "Non-numeric {0} value {1}; falling back to {2}", name, value, fallback);
            return fallback;
        }
    }
}
