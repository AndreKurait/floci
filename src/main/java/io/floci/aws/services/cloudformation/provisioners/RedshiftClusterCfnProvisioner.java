package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftClusterSettings;
import io.floci.aws.services.redshift.RedshiftKeyAccess;
import io.floci.aws.services.redshift.RedshiftResourcePolicies;
import io.floci.aws.services.redshift.RedshiftResourceType;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterParameterGroup;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.Parameter;
import io.floci.aws.services.redshift.model.Snapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.common.Strings.blankToNull;

/**
 * Provisions AWS::Redshift::Cluster and its metadata companion types, replacing the generic
 * unsupported-type stub for AWS::Redshift::*. Injects only RedshiftService; discovered by
 * CloudFormationResourceRegistry via CDI.
 */
@ApplicationScoped
public class RedshiftClusterCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(RedshiftClusterCfnProvisioner.class);
    private static final String CLUSTER_IDENTIFIER_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftClusterIdentifier";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The snapshot a displaced cluster gets under {@code UpdateReplacePolicy: Snapshot}, noted on its cleanup entry. */
    private static final String DISPLACED_SNAPSHOT_NOTE = "displacedSnapshotId";
    /** Carries the snapshot id asked for from the provision to the cleanup record; never left on the resource. */
    private static final String DISPLACED_SNAPSHOT_PLAN_ATTR = CfnRollback.USES_ATTR_PREFIX + "DisplacedSnapshotPlan";
    private static final String SNAPSHOT_IDENTIFIER_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftSnapshotIdentifier";
    private static final String SNAPSHOT_SOURCE_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftSnapshotSource";
    private static final String RESTORE_MASTER_USERNAME_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftRestoreMasterUsername";
    private static final String MASTER_USER_PASSWORD_HASH_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftMasterUserPasswordHash";
    private static final String DB_NAME_ATTR = CfnRollback.USES_ATTR_PREFIX + "RedshiftDBName";

    private static final String CLUSTER = "AWS::Redshift::Cluster";
    private static final String PARAMETER_GROUP = "AWS::Redshift::ClusterParameterGroup";
    private static final String SUBNET_GROUP = "AWS::Redshift::ClusterSubnetGroup";
    private static final String SECURITY_GROUP = "AWS::Redshift::ClusterSecurityGroup";
    /** AutomatedSnapshotRetentionPeriod of a template that leaves it out: "Default value is 1". */
    private static final int DEFAULT_AUTOMATED_RETENTION_DAYS = 1;
    /** The properties that an update changes without ModifyCluster, each by actions of its own. */
    private static final String[] CLUSTER_NOT_MODIFIED = {"DestinationRegion", "IamRoles", "LoggingProperties",
            "NamespaceResourcePolicy", "ResourceAction", "SnapshotCopyGrantName", "SnapshotCopyManual",
            "SnapshotCopyRetentionPeriod", "Tags"};
    /** What ResourceAction names: "Resource Action supports pause-cluster, resume-cluster, failover-primary-compute APIs". */
    private static final String PAUSE_CLUSTER = "pause-cluster";
    private static final String RESUME_CLUSTER = "resume-cluster";
    private static final String FAILOVER_PRIMARY_COMPUTE = "failover-primary-compute";
    private static final int IDENTIFIER_MAX_LENGTH = 63;
    private static final int METADATA_NAME_MAX_LENGTH = 255;

    private final RedshiftService redshiftService;
    private final CfnOperationCaller operationCaller;
    private final RedshiftResourcePolicies resourcePolicies;
    private final RedshiftKeyAccess keyAccess;

    @Inject
    public RedshiftClusterCfnProvisioner(RedshiftService redshiftService, CfnOperationCaller operationCaller,
                                         RedshiftResourcePolicies resourcePolicies, RedshiftKeyAccess keyAccess) {
        this.redshiftService = redshiftService;
        this.operationCaller = operationCaller;
        this.resourcePolicies = resourcePolicies;
        this.keyAccess = keyAccess;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLUSTER, PARAMETER_GROUP, SUBNET_GROUP, SECURITY_GROUP);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case CLUSTER -> {
                Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
                String plannedSnapshot;
                try {
                    provisionCluster(r, props, ctx, attributesBefore);
                } finally {
                    plannedSnapshot = r.getAttributes().remove(DISPLACED_SNAPSHOT_PLAN_ATTR);
                }
                ReplacementCleanup.record(r, ctx, attributesBefore);
                if (plannedSnapshot != null) {
                    ReplacementCleanup.note(r, ctx.priorPhysicalId(), DISPLACED_SNAPSHOT_NOTE, plannedSnapshot);
                }
            }
            case PARAMETER_GROUP -> {
                Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
                provisionParameterGroup(r, props, ctx);
                ReplacementCleanup.record(r, ctx, attributesBefore);
            }
            case SUBNET_GROUP -> provisionSubnetGroup(r, props, ctx);
            case SECURITY_GROUP -> provisionSecurityGroup(r, props, ctx);
            default -> throw new IllegalStateException(
                    "RedshiftClusterCfnProvisioner cannot provision " + r.getResourceType());
        }
    }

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
        boolean snapshot = "Snapshot".equals(resource.getUpdateReplacePolicy());
        return ReplacementCleanup.complete(resource, (resourceType, physicalId, region) -> {
            if (snapshot && CLUSTER.equals(resourceType)) {
                snapshotDisplacedCluster(resource, physicalId);
            }
            delete(resourceType, physicalId, region);
        });
    }

    /**
     * Takes the snapshot an {@code UpdateReplacePolicy: Snapshot} cluster is deleted after. A snapshot that cannot be
     * taken keeps the cluster owed its delete. One that an earlier attempt took is kept only while the cluster is
     * being deleted. Otherwise that delete failed and the cluster stayed, so the snapshot predates what was written
     * since: a fresh one is taken under an id of its own, and only once it exists and is noted does the old one go.
     */
    private void snapshotDisplacedCluster(StackResource resource, String clusterId) {
        Cluster cluster = findExistingCluster(clusterId);
        if (cluster == null) {
            return;
        }
        String noted = ReplacementCleanup.noted(resource, clusterId, DISPLACED_SNAPSHOT_NOTE);
        boolean taken = noted != null && redshiftService.getSnapshot(noted).isPresent();
        if (taken && "deleting".equals(cluster.getClusterStatus())) {
            LOG.debugv("Snapshot {0} of Redshift cluster {1} is already taken", noted, clusterId);
            return;
        }
        String snapshotId = noted == null || taken ? newDisplacedSnapshotId(clusterId) : noted;
        redshiftService.createSnapshot(snapshotId, clusterId);
        ReplacementCleanup.note(resource, clusterId, DISPLACED_SNAPSHOT_NOTE, snapshotId);
        if (taken) {
            LOG.debugv("Snapshot {0} of Redshift cluster {1} predates its data, {2} takes its place", noted,
                    clusterId, snapshotId);
            redshiftService.deleteSnapshot(noted, clusterId);
        }
    }

    private static String newDisplacedSnapshotId(String clusterId) {
        return clusterId + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Asks for what the cleanup does to the displaced cluster once the update commits. */
    private void requireDisplacedCluster(StackResource r, ProvisionContext ctx, String newId, Cluster prior,
                                         Map<String, String> attributesBefore) {
        String priorId = ctx.priorPhysicalId();
        if (!ctx.isUpdate() || priorId.equals(newId) || CfnResourceDispatcher.isStub(priorId, attributesBefore)
                || "Retain".equals(ctx.updateReplacePolicy())) {
            return;
        }
        ctx.requireDelete(r);
        if (prior == null || !"Snapshot".equals(ctx.updateReplacePolicy())) {
            return;
        }
        String snapshotId = newDisplacedSnapshotId(priorId);
        r.getAttributes().put(DISPLACED_SNAPSHOT_PLAN_ATTR, snapshotId);
        ctx.requireUpdateCall(r, "redshift:CreateClusterSnapshot", MAPPER.createObjectNode()
                .put("ClusterIdentifier", priorId).put("SnapshotIdentifier", snapshotId));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete) || MovedTags.restore(resource, this::tagCalls);
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> redshiftService.storedTags(arn),
                keys -> redshiftService.deleteTags(arn, keys), tags -> redshiftService.createTags(arn, tags));
    }

    private void provisionCluster(StackResource r, JsonNode props, ProvisionContext ctx,
                                  Map<String, String> attributesBefore) {
        boolean manageMasterPassword = Boolean.parseBoolean(ctx.resolveOptional(props, "ManageMasterPassword"));
        String nodeType = ctx.resolveOptional(props, "NodeType");
        String masterUsername = ctx.resolveOptional(props, "MasterUsername");
        String masterUserPassword = ctx.resolveOptional(props, "MasterUserPassword");
        String snapshotIdentifier = ctx.resolveOptional(props, "SnapshotIdentifier");
        if (snapshotIdentifier != null && snapshotIdentifier.isBlank()) {
            throw new AwsException("ValidationException", "SnapshotIdentifier must not be blank", 400);
        }
        if (snapshotIdentifier != null && manageMasterPassword && masterUserPassword != null) {
            throw new AwsException("ValidationException",
                    "MasterUserPassword cannot be used with ManageMasterPassword", 400);
        }
        if (snapshotIdentifier == null && !manageMasterPassword
                && (masterUserPassword == null || masterUserPassword.isBlank())) {
            throw new AwsException("ValidationException",
                    "MasterUserPassword is required unless ManageMasterPassword is set", 400);
        }
        String snapshotClusterIdentifier = blankToNull(ctx.resolveOptional(props, "SnapshotClusterIdentifier"));
        String ownerAccount = blankToNull(ctx.resolveOptional(props, "OwnerAccount"));
        String snapshotSource = snapshotIdentifier == null || snapshotClusterIdentifier == null && ownerAccount == null
                ? null : Objects.toString(ownerAccount, "") + "/" + Objects.toString(snapshotClusterIdentifier, "");
        RedshiftClusterSettings settings = clusterSettings(props, ctx);
        String subnetGroup = ctx.resolveOptional(props, "ClusterSubnetGroupName");
        List<String> securityGroups = ctx.resolveStringList(props, "VpcSecurityGroupIds");

        String dbName = ctx.resolveOptional(props, "DBName");
        String priorDbName = attributesBefore.getOrDefault(DB_NAME_ATTR, attributesBefore.get("Floci::DBName"));
        boolean dbNameChanged = ctx.isUpdate() && dbName != null && priorDbName != null && !dbName.equals(priorDbName);

        String explicitId = ctx.resolveOptional(props, "ClusterIdentifier");
        Cluster prior = ctx.isUpdate() ? findExistingCluster(ctx.priorPhysicalId()) : null;
        boolean snapshotChanged = ctx.isUpdate()
                && (!Objects.equals(snapshotIdentifier, attributesBefore.get(SNAPSHOT_IDENTIFIER_ATTR))
                || !Objects.equals(snapshotSource, attributesBefore.get(SNAPSHOT_SOURCE_ATTR)));
        boolean masterUsernameChanged = snapshotIdentifier == null
                ? prior != null && masterUsername != null && !masterUsername.equals(prior.getMasterUsername())
                : ctx.isUpdate() && !Objects.equals(masterUsername, attributesBefore.get(RESTORE_MASTER_USERNAME_ATTR));
        boolean createOnlyChanged = dbNameChanged || snapshotChanged || masterUsernameChanged
                || prior != null && subnetGroup != null && !Objects.equals(subnetGroup, prior.getClusterSubnetGroupName());
        boolean sameTemplateIdentifier = explicitId == null || explicitId.equals(ctx.priorPhysicalId())
                || explicitId.equals(attributesBefore.get(CLUSTER_IDENTIFIER_ATTR));

        String id;
        if (createOnlyChanged && sameTemplateIdentifier) {
            if (explicitId != null && !explicitId.isBlank()) {
                id = replacementId(explicitId, IDENTIFIER_MAX_LENGTH, true);
            } else {
                id = ctx.generatePhysicalName(r.getLogicalId(), IDENTIFIER_MAX_LENGTH, true);
            }
        } else if (ctx.isUpdate() && sameTemplateIdentifier) {
            id = ctx.priorPhysicalId();
        } else {
            id = ctx.stablePhysicalName(explicitId, r.getLogicalId(), IDENTIFIER_MAX_LENGTH, true);
        }

        warnUnsupported(props, ctx, id);

        // provision() is the update path too. A same-id cluster already on file is reconciled;
        // a derived id that differs from the prior physical id is a replacement handled via ReplacementCleanup.
        Cluster cluster;
        String resourceAction = null;
        // An update that changes no setting of ModifyCluster leaves each of them as it is.
        boolean modifies = !ctx.reusesPriorEntity(id) || !ctx.leavesAllBut(CLUSTER, props, CLUSTER_NOT_MODIFIED);
        if (!ctx.reusesPriorEntity(id)) {
            ctx.requireCreate(r, props, prior != null);
            requireDisplacedCluster(r, ctx, id, prior, attributesBefore);
        }
        requireKey(id, props, ctx, settings.kmsKeyId(), snapshotIdentifier != null);
        ShorterRetention shorter = ShorterRetention.NONE;
        if (ctx.reusesPriorEntity(id)) {
            resourceAction = requireResourceAction(r, props, ctx, id);
            if (prior != null) {
                shorter = shorterRetention(props, ctx, prior, modifies);
                if (!ctx.takesFormerValues()) {
                    requireLastChanges(id, props, ctx, prior, modifies, shorter, resourceAction);
                }
            }
            if (RESUME_CLUSTER.equals(resourceAction)) {
                // A paused cluster refuses every other change, so it is brought back first.
                redshiftService.resumeCluster(id);
            }
            String passwordToApply = null;
            if (!manageMasterPassword && masterUserPassword != null) {
                String passwordHash = Digests.sha256Hex(masterUserPassword);
                boolean passwordExplicitlyChanged = !Objects.equals(passwordHash,
                        attributesBefore.get(MASTER_USER_PASSWORD_HASH_ATTR));
                if (passwordExplicitlyChanged) {
                    passwordToApply = masterUserPassword;
                }
            }

            cluster = !modifies ? redshiftService.describeClusters(id).getFirst()
                    : redshiftService.modifyCluster(id, nodeType, numberOfNodes(props, ctx),
                            passwordToApply, ctx.resolveOptional(props, "ClusterParameterGroupName"),
                            securityGroups, null, null, null, operationCaller.caller(ctx.region()));
        } else if (snapshotIdentifier != null) {
            cluster = redshiftService.restoreFromClusterSnapshot(id, snapshotIdentifier, snapshotClusterIdentifier,
                    ownerAccount, nodeType, subnetGroup, manageMasterPassword,
                    ctx.resolveOptional(props, "MasterPasswordSecretKmsKeyId"), ctx.region(),
                    operationCaller.caller(ctx.region()));
        } else if (manageMasterPassword) {
            String kmsKeyId = ctx.resolveOptional(props, "MasterPasswordSecretKmsKeyId");
            cluster = redshiftService.createClusterWithManagedMasterPassword(id, nodeType, masterUsername,
                    subnetGroup, securityGroups, List.of(), kmsKeyId, ctx.region(), null, null, null,
                    operationCaller.caller(ctx.region()));
        } else {
            cluster = redshiftService.createCluster(id, nodeType, masterUsername, masterUserPassword,
                    subnetGroup, securityGroups);
        }

        // The calls below answer with whatever has the name by then, and the clean-up is to take this one alone.
        Cluster made = ctx.reusesPriorEntity(id) ? null : cluster;
        try {
            Map<String, String> tags = ctx.resolveTags(props, "Tags");
            if (made != null) {
                redshiftService.requireCreated(made);
            }
            if (made != null && snapshotIdentifier != null) {
                String parameterGroup = ctx.resolveOptional(props, "ClusterParameterGroupName");
                if (parameterGroup != null || !securityGroups.isEmpty()) {
                    cluster = redshiftService.modifyCluster(id, nodeType, numberOfNodes(props, ctx),
                            null, parameterGroup, securityGroups);
                }
            }
            cluster = reconcileCluster(id, props, ctx, cluster, settings, modifies, shorter);
            if (ctx.reusesPriorEntity(id) && ctx.changesTagsAlone(r)) {
                // The only update of a cluster whose rollback puts everything back.
                MovedTags.move(r, tags, ctx, redshiftService.clusterArn(id), this::tagCalls);
            } else if (ctx.reusesPriorEntity(id)) {
                MovedTags.moveForGood(r, tags, ctx, redshiftService.clusterArn(id), this::tagCalls);
            } else {
                giveTags(redshiftService.clusterArn(id), tags);
            }
            // After what can be refused, since no rollback brings back a snapshot. A paused cluster takes no change.
            cluster = shortenRetention(id, shorter, cluster);
            cluster = carryOutResourceAction(id, resourceAction, cluster);
            if (made != null) {
                redshiftService.requireCreated(made);
            }
        } catch (RuntimeException failure) {
            if (made != null) {
                CfnRollback.removeCreated(r, ctx, id, failure, () -> redshiftService.hasGone(made),
                        () -> redshiftService.deleteCreated(made));
            }
            throw failure;
        }

        r.setPhysicalId(id);
        r.getAttributes().remove(CLUSTER_IDENTIFIER_ATTR);
        if (explicitId != null) {
            r.getAttributes().put(CLUSTER_IDENTIFIER_ATTR, explicitId);
        }
        r.getAttributes().remove(SNAPSHOT_IDENTIFIER_ATTR);
        r.getAttributes().remove(SNAPSHOT_SOURCE_ATTR);
        r.getAttributes().remove(RESTORE_MASTER_USERNAME_ATTR);
        if (snapshotIdentifier != null) {
            r.getAttributes().put(SNAPSHOT_IDENTIFIER_ATTR, snapshotIdentifier);
            if (snapshotSource != null) {
                r.getAttributes().put(SNAPSHOT_SOURCE_ATTR, snapshotSource);
            }
            if (masterUsername != null) {
                r.getAttributes().put(RESTORE_MASTER_USERNAME_ATTR, masterUsername);
            }
        }
        r.getAttributes().remove(MASTER_USER_PASSWORD_HASH_ATTR);
        if (!manageMasterPassword && masterUserPassword != null) {
            r.getAttributes().put(MASTER_USER_PASSWORD_HASH_ATTR, Digests.sha256Hex(masterUserPassword));
        }
        if (dbName != null && !dbName.isBlank()) {
            r.getAttributes().put(DB_NAME_ATTR, dbName);
        }
        if (cluster.getEndpoint() != null) {
            r.getAttributes().put("Endpoint.Address", cluster.getEndpoint().getAddress());
            r.getAttributes().put("Endpoint.Port", String.valueOf(cluster.getEndpoint().getPort()));
        }
        if (cluster.getMasterPasswordSecretArn() != null) {
            r.getAttributes().put("MasterPasswordSecretArn", cluster.getMasterPasswordSecretArn());
        } else {
            r.getAttributes().remove("MasterPasswordSecretArn");
        }
        r.getAttributes().put("ClusterNamespaceArn", namespaceArn(ctx, id));
    }

    /**
     * The step {@code ResourceAction} asks of an update that keeps the cluster, required of the caller before anything
     * changes, or null when it asks none. As the update handler of AWS does, a value is acted on only when the previous
     * template did not give it too: resume-cluster follows a previous pause-cluster, and failover-primary-compute needs
     * a template with MultiAZ. Anything else, a value the property does not name included, carries nothing out.
     */
    private String requireResourceAction(StackResource r, JsonNode props, ProvisionContext ctx, String id) {
        String action = blankToNull(ctx.resolveOptional(props, "ResourceAction"));
        String previous = previousResourceAction(ctx);
        if (action == null || action.equals(previous) || ctx.restoresPrevious()) {
            return null;
        }
        String operation = switch (action) {
            case PAUSE_CLUSTER -> "redshift:PauseCluster";
            case RESUME_CLUSTER -> PAUSE_CLUSTER.equals(previous) ? "redshift:ResumeCluster" : null;
            case FAILOVER_PRIMARY_COMPUTE -> Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "MultiAZ"))
                    ? "redshift:FailoverPrimaryCompute" : null;
            default -> {
                LOG.warnv("Cluster {0}: ResourceAction {1} is not one of {2}, {3} or {4}", id, action, PAUSE_CLUSTER,
                        RESUME_CLUSTER, FAILOVER_PRIMARY_COMPUTE);
                yield null;
            }
        };
        if (operation == null) {
            LOG.debugv("Cluster {0}: ResourceAction {1} carries nothing out of this update", id, action);
            return null;
        }
        ctx.requireUpdateCall(r, operation, MAPPER.createObjectNode().put("ClusterIdentifier", id));
        return action;
    }

    /** What the previous template gave as ResourceAction, null for none. */
    private static String previousResourceAction(ProvisionContext ctx) {
        return ctx.previouslyDeclared("ResourceAction")
                ? blankToNull(ctx.priorEngine().resolve(ctx.priorProperties().get("ResourceAction"))) : null;
    }

    /**
     * Runs the step {@link #requireResourceAction} chose once the rest of the update is in place; a resume was done
     * before it. Floci keeps no second compute, so a failover of a Multi-AZ cluster changes nothing.
     */
    private Cluster carryOutResourceAction(String id, String action, Cluster cluster) {
        if (PAUSE_CLUSTER.equals(action)) {
            return redshiftService.pauseCluster(id);
        }
        if (FAILOVER_PRIMARY_COMPUTE.equals(action)) {
            LOG.warnv("Cluster {0}: failover-primary-compute changes nothing, Floci keeps no second compute", id);
        }
        return cluster;
    }

    /** The periods an update shortens, of the automated snapshots and of their copies; null for one it does not. */
    private record ShorterRetention(Integer snapshots, Integer copies) {

        private static final ShorterRetention NONE = new ShorterRetention(null, null);
    }

    /** What an update of {@code held} shortens. A new DestinationRegion has no copies whose period could be shorter. */
    private static ShorterRetention shorterRetention(JsonNode props, ProvisionContext ctx, Cluster held,
                                                     boolean modifies) {
        Integer days = modifies ? retentionOfAnUpdate(props, ctx) : null;
        Integer copyDays = null;
        Integer heldCopyDays = held.getSnapshotCopyRetentionPeriod();
        String region = blankToNull(ctx.resolveOptional(props, "DestinationRegion"));
        if (heldCopyDays != null && region != null && region.equals(held.getSnapshotCopyDestinationRegion())
                && writesSnapshotCopy(props, ctx, held.getClusterIdentifier())) {
            copyDays = copyRetention(props, ctx);
            if (copyDays == null && targetsSnapshotCopy(props, ctx, held.getClusterIdentifier())
                    && !Objects.equals(snapshotCopyGrant(props, ctx), held.getSnapshotCopyGrantName())) {
                copyDays = RedshiftService.DEFAULT_SNAPSHOT_COPY_RETENTION_DAYS;
            }
        }
        return new ShorterRetention(days != null && days < held.getAutomatedSnapshotRetentionPeriod() ? days : null,
                copyDays != null && copyDays < heldCopyDays ? copyDays : null);
    }

    /** Refuses before the first change what the last ones would refuse: a shorter period, and the pause. */
    private void requireLastChanges(String id, JsonNode props, ProvisionContext ctx, Cluster held, boolean modifies,
                                    ShorterRetention shorter, String resourceAction) {
        if (shorter.snapshots() != null) {
            String nodeType = blankToNull(ctx.resolveOptional(props, "NodeType"));
            RedshiftService.validateAutomatedRetention(nodeType == null ? held.getNodeType() : nodeType,
                    shorter.snapshots());
        }
        if (shorter.copies() != null) {
            RedshiftService.validateSnapshotCopyRetention(shorter.copies());
        }
        if (PAUSE_CLUSTER.equals(resourceAction)) {
            redshiftService.requirePausable(id, modifies ? retentionOfAnUpdate(props, ctx)
                    : held.getAutomatedSnapshotRetentionPeriod());
        }
    }

    private Cluster shortenRetention(String id, ShorterRetention shorter, Cluster cluster) {
        Cluster current = cluster;
        if (shorter.copies() != null) {
            current = redshiftService.modifySnapshotCopyRetentionPeriod(id, shorter.copies(), false);
        }
        if (shorter.snapshots() != null) {
            current = redshiftService.modifyCluster(id, null, null, null, null, null, null, shorter.snapshots(), null);
        }
        return current;
    }

    /** Whoever the stack acts as is asked for the key a new cluster has, or an update gives the one it keeps. */
    private void requireKey(String id, JsonNode props, ProvisionContext ctx, String key, boolean restored) {
        String operation = restored ? "RestoreFromClusterSnapshot" : "CreateCluster";
        if (ctx.reusesPriorEntity(id)) {
            if (ctx.restoresPrevious() || ctx.leaves(CLUSTER, props, "KmsKeyId")) {
                return;
            }
            operation = "ModifyCluster";
        }
        keyAccess.requireForCluster(operation, operationCaller.caller(ctx.region()), id, key, ctx.region());
    }

    /** What the template says of the settings Floci stores and reports; refused here, before a cluster is created. */
    private RedshiftClusterSettings clusterSettings(JsonNode props, ProvisionContext ctx) {
        Boolean relocation = ctx.resolveOptionalBoolean(props, "AvailabilityZoneRelocation");
        if (relocation == null) {
            relocation = relocationFromStatus(ctx.resolveOptional(props, "AvailabilityZoneRelocationStatus"));
        }
        return new RedshiftClusterSettings(ctx.resolveOptionalBoolean(props, "Encrypted"),
                ctx.resolveOptional(props, "KmsKeyId"), ctx.resolveOptional(props, "PreferredMaintenanceWindow"),
                ctx.resolveOptionalBoolean(props, "AllowVersionUpgrade"),
                ctx.resolveOptionalBoolean(props, "EnhancedVpcRouting"), ctx.resolveOptional(props, "AvailabilityZone"),
                relocation, ctx.resolveOptional(props, "MaintenanceTrackName"),
                ctx.resolveOptional(props, "ClusterType"), numberOfNodes(props, ctx),
                ctx.resolveOptional(props, "ClusterVersion"));
    }

    /** The status a cluster reports is the relocation setting, so a template may give either. */
    private static Boolean relocationFromStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "enabled" -> Boolean.TRUE;
            case "disabled" -> Boolean.FALSE;
            default -> throw new AwsException("ValidationException",
                    "AvailabilityZoneRelocationStatus must be enabled or disabled", 400);
        };
    }

    /**
     * Brings the cluster to what the template says, for each setting it gives. A setting the template leaves
     * out is left as it is, except where the property's page names a default and the cluster has moved off it.
     * What the update leaves is not written: the settings of ModifyCluster unless it {@code modifies} any, and
     * each of the others, which have actions of their own. A {@code shorter} retention is left to the caller.
     */
    private Cluster reconcileCluster(String id, JsonNode props, ProvisionContext ctx, Cluster cluster,
                                     RedshiftClusterSettings settings, boolean modifies, ShorterRetention shorter) {
        boolean reused = ctx.reusesPriorEntity(id);
        Cluster current = cluster;
        if (modifies) {
            current = reconcileModifiable(id, props, ctx, cluster, reused, shorter);
            RedshiftClusterSettings effective = reused ? withDefaults(settings, current) : settings;
            if (!effective.isEmpty()) {
                current = redshiftService.applyClusterSettings(id, effective);
            }
        }
        if (writes(CLUSTER, props, ctx, id, "IamRoles")) {
            current = reconcileIamRoles(id, props, ctx, current);
        }
        if (writes(CLUSTER, props, ctx, id, "LoggingProperties")) {
            current = reconcileLogging(id, props, ctx, current);
        }
        if (writesSnapshotCopy(props, ctx, id)) {
            current = reconcileSnapshotCopy(id, props, ctx, current, shorter);
        }
        if (writes(CLUSTER, props, ctx, id, "NamespaceResourcePolicy")) {
            reconcileResourcePolicy(id, props, ctx);
        }
        return current;
    }

    /** Whether the provision writes {@code property}: not when it is known to leave it on the resource it keeps. */
    private static boolean writes(String type, JsonNode props, ProvisionContext ctx, String id, String property) {
        return !ctx.reusesPriorEntity(id) || !ctx.leaves(type, props, property);
    }

    /** Whether the provision writes where the snapshots are copied to, or the grant for it. */
    private static boolean targetsSnapshotCopy(JsonNode props, ProvisionContext ctx, String id) {
        return writes(CLUSTER, props, ctx, id, "DestinationRegion")
                || writes(CLUSTER, props, ctx, id, "SnapshotCopyGrantName");
    }

    private static boolean writesSnapshotCopy(JsonNode props, ProvisionContext ctx, String id) {
        return targetsSnapshotCopy(props, ctx, id)
                || Stream.of("SnapshotCopyManual", "SnapshotCopyRetentionPeriod", "ManualSnapshotRetentionPeriod")
                        .anyMatch(property -> writes(CLUSTER, props, ctx, id, property));
    }

    private static String snapshotCopyGrant(JsonNode props, ProvisionContext ctx) {
        return blankToNull(ctx.resolveOptional(props, "SnapshotCopyGrantName"));
    }

    /** The period of the copies of automated snapshots, null where SnapshotCopyManual makes it that of manual ones. */
    private static Integer copyRetention(JsonNode props, ProvisionContext ctx) {
        return Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "SnapshotCopyManual")) ? null
                : ctx.resolveOptionalInt(props, "SnapshotCopyRetentionPeriod");
    }

    /** AutomatedSnapshotRetentionPeriod as an update sets it. */
    private static Integer retentionOfAnUpdate(JsonNode props, ProvisionContext ctx) {
        Integer days = ctx.resolveOptionalInt(props, "AutomatedSnapshotRetentionPeriod");
        return days == null ? Integer.valueOf(DEFAULT_AUTOMATED_RETENTION_DAYS) : days;
    }

    /** One modification for what the cluster's retention, Multi-AZ and public access need changed. */
    private Cluster reconcileModifiable(String id, JsonNode props, ProvisionContext ctx, Cluster cluster,
                                        boolean reused, ShorterRetention shorter) {
        Integer retention = reused ? retentionOfAnUpdate(props, ctx)
                : ctx.resolveOptionalInt(props, "AutomatedSnapshotRetentionPeriod");
        if (shorter.snapshots() != null
                || retention != null && retention == cluster.getAutomatedSnapshotRetentionPeriod()) {
            retention = null;
        }
        // A template without the property means a single-AZ, private cluster, on an update too.
        boolean multiAz = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "MultiAZ"));
        boolean publiclyAccessible = Boolean.parseBoolean(ctx.resolveOptional(props, "PubliclyAccessible"));
        Boolean multiAzChange = multiAz != cluster.isMultiAZ() ? multiAz : null;
        Boolean publicChange = publiclyAccessible != cluster.isPubliclyAccessible() ? publiclyAccessible : null;
        if (retention == null && multiAzChange == null && publicChange == null) {
            return cluster;
        }
        return redshiftService.modifyCluster(id, null, null, null, null, null, multiAzChange, retention,
                publicChange);
    }

    /** A setting left out of the template returns to the page's default when the cluster has moved off it. */
    private static RedshiftClusterSettings withDefaults(RedshiftClusterSettings given, Cluster cluster) {
        Boolean allowVersionUpgrade = given.allowVersionUpgrade() == null
                && Boolean.FALSE.equals(cluster.getAllowVersionUpgrade()) ? Boolean.TRUE : given.allowVersionUpgrade();
        Boolean enhancedVpcRouting = given.enhancedVpcRouting() == null
                && Boolean.TRUE.equals(cluster.getEnhancedVpcRouting()) ? Boolean.FALSE : given.enhancedVpcRouting();
        String maintenanceTrackName = given.maintenanceTrackName() == null
                && !Cluster.DEFAULT_MAINTENANCE_TRACK.equals(cluster.getMaintenanceTrackName())
                ? Cluster.DEFAULT_MAINTENANCE_TRACK : given.maintenanceTrackName();
        return new RedshiftClusterSettings(given.encrypted(), given.kmsKeyId(), given.preferredMaintenanceWindow(),
                allowVersionUpgrade, enhancedVpcRouting, given.availabilityZone(),
                given.availabilityZoneRelocation(), maintenanceTrackName, given.clusterType(), given.numberOfNodes(),
                given.clusterVersion());
    }

    /** Adds and removes the roles that differ, when the template lists the cluster's roles. */
    private Cluster reconcileIamRoles(String id, JsonNode props, ProvisionContext ctx, Cluster cluster) {
        List<String> roles = ctx.resolveStringList(props, "IamRoles");
        if (roles.isEmpty() && !props.path("IamRoles").isArray()) {
            return cluster;
        }
        Set<String> current = new LinkedHashSet<>(cluster.getIamRoleArns());
        List<String> add = new ArrayList<>(roles);
        add.removeAll(current);
        List<String> remove = new ArrayList<>(current);
        remove.removeAll(roles);
        return add.isEmpty() && remove.isEmpty() ? cluster : redshiftService.modifyClusterIamRoles(id, add, remove);
    }

    /** Turns audit logging on as the template describes it, leaving the generation alone when it already is. */
    private Cluster reconcileLogging(String id, JsonNode props, ProvisionContext ctx, Cluster cluster) {
        JsonNode logging = props.path("LoggingProperties");
        if (!logging.isObject()) {
            return cluster;
        }
        String bucket = ctx.resolveOptional(logging, "BucketName");
        String prefix = ctx.resolveOptional(logging, "S3KeyPrefix");
        String destination = ctx.resolveOptional(logging, "LogDestinationType");
        List<String> exports = ctx.resolveStringList(logging, "LogExports");
        return loggingMatches(cluster, bucket, prefix, destination, exports) ? cluster
                : redshiftService.enableLogging(id, bucket, prefix, destination, exports);
    }

    private static boolean loggingMatches(Cluster cluster, String bucket, String prefix, String destination,
                                          List<String> exports) {
        String wanted = destination == null || destination.isBlank() ? "s3" : destination.trim().toLowerCase();
        boolean s3 = "s3".equals(wanted);
        List<String> storedExports = cluster.getLoggingExports() == null ? List.of() : cluster.getLoggingExports();
        return cluster.isLoggingEnabled() && wanted.equals(cluster.getLoggingDestinationType())
                && (!s3 || Objects.equals(bucket, cluster.getLoggingBucketName())
                && Objects.equals(prefix, cluster.getLoggingS3KeyPrefix()))
                && exports.equals(storedExports);
    }

    /**
     * Copies snapshots to DestinationRegion, with the retention the template gives: SnapshotCopyManual says the
     * SnapshotCopyRetentionPeriod is for manual snapshots, and ManualSnapshotRetentionPeriod is theirs otherwise.
     * An update that changes only a retention does not turn the copy on or point it elsewhere. Where the copies are to
     * be kept {@code shorter}, they have the period they had until the caller shortens it.
     */
    private Cluster reconcileSnapshotCopy(String id, JsonNode props, ProvisionContext ctx, Cluster cluster,
                                          ShorterRetention shorter) {
        boolean targets = targetsSnapshotCopy(props, ctx, id);
        String region = blankToNull(ctx.resolveOptional(props, "DestinationRegion"));
        Integer retention = ctx.resolveOptionalInt(props, "SnapshotCopyRetentionPeriod");
        boolean manual = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "SnapshotCopyManual"));
        Integer manualRetention = ctx.resolveOptionalInt(props, "ManualSnapshotRetentionPeriod");
        String grant = snapshotCopyGrant(props, ctx);
        if (region == null) {
            if (retention != null || manualRetention != null || grant != null) {
                LOG.warnv("Cluster {0}: snapshot copy settings ignored, no DestinationRegion", id);
            }
            return cluster;
        }
        Integer automatedDays = shorter.copies() != null ? cluster.getSnapshotCopyRetentionPeriod()
                : copyRetention(props, ctx);
        Integer manualDays = manual && retention != null ? retention : manualRetention;
        Cluster current = cluster;
        boolean retargeted = targets && current.getSnapshotCopyDestinationRegion() != null
                && (!region.equals(current.getSnapshotCopyDestinationRegion())
                || !Objects.equals(grant, current.getSnapshotCopyGrantName()));
        if (retargeted) {
            if (!ctx.takesFormerValues()) {
                // No rollback turns the copy on again, so a new target that is refused leaves the old one.
                redshiftService.requireSnapshotCopyTarget(id, region, automatedDays, manualDays, grant);
            }
            current = redshiftService.disableSnapshotCopy(id);
        }
        if (targets && current.getSnapshotCopyDestinationRegion() == null) {
            return redshiftService.enableSnapshotCopy(id, region, automatedDays, manualDays, grant);
        }
        if (automatedDays != null && !automatedDays.equals(current.getSnapshotCopyRetentionPeriod())) {
            current = redshiftService.modifySnapshotCopyRetentionPeriod(id, automatedDays, false);
        }
        if (manualDays != null && !manualDays.equals(current.getSnapshotCopyManualRetentionPeriod())) {
            current = redshiftService.modifySnapshotCopyRetentionPeriod(id, manualDays, true);
        }
        return current;
    }

    /** Attaches the resource policy the template gives to the cluster, as PutResourcePolicy does. */
    private void reconcileResourcePolicy(String id, JsonNode props, ProvisionContext ctx) {
        JsonNode policy = props.path("NamespaceResourcePolicy");
        if (policy.isMissingNode() || policy.isNull()) {
            return;
        }
        String document = ctx.engine().resolveJsonAttribute(policy);
        if (document != null && !document.isBlank()) {
            resourcePolicies.put(redshiftService.clusterArn(id), document);
        }
    }

    private Integer numberOfNodes(JsonNode props, ProvisionContext ctx) {
        String raw = ctx.resolveOptional(props, "NumberOfNodes");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException notANumber) {
            throw new AwsException("ValidationException", "NumberOfNodes must be a whole number: " + raw, 400);
        }
    }

    /** Deterministic from the cluster identity: enough for a template that feeds it to a policy. */
    private String namespaceArn(ProvisionContext ctx, String clusterId) {
        UUID ns = UUID.nameUUIDFromBytes(
                (ctx.accountId() + ":" + clusterId).getBytes(StandardCharsets.UTF_8));
        return AwsArnUtils.Arn.of("redshift", ctx.region(), ctx.accountId(), RedshiftResourceType.NAMESPACE.resource(ns.toString())).toString();
    }

    private void warnUnsupported(JsonNode props, ProvisionContext ctx, String id) {
        String dbName = ctx.resolveOptional(props, "DBName");
        if (dbName != null && !dbName.isBlank() && !"dev".equals(dbName)) {
            LOG.warnv("Cluster {0}: DBName={1} ignored, the emulated container database is always dev", id, dbName);
        }
        if (ctx.resolveOptional(props, "Port") != null) {
            LOG.warnv("Cluster {0}: Port ignored, Floci assigns the host proxy port", id);
        }
        if (!ctx.isUpdate() && ctx.resolveOptional(props, "SnapshotIdentifier") == null
                && ctx.resolveOptional(props, "ClusterParameterGroupName") != null) {
            LOG.warnv("Cluster {0}: ClusterParameterGroupName is only applied on update", id);
        }
        if (!ctx.reusesPriorEntity(id) && ctx.resolveOptional(props, "ResourceAction") != null) {
            LOG.warnv("Cluster {0}: ResourceAction is only carried out on an update of a cluster that stays", id);
        }
    }

    private void provisionParameterGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String explicitName = ctx.resolveOptional(props, "ParameterGroupName");
        String family = ctx.resolveOptional(props, "ParameterGroupFamily");
        String description = ctx.resolveOptional(props, "Description");

        // Description and ParameterGroupFamily are AWS replacement properties; ParameterGroupName
        // already forces replacement because a changed explicit name yields a different id below.
        ClusterParameterGroup prior = ctx.isUpdate() ? findExistingParameterGroup(ctx.priorPhysicalId()) : null;
        boolean createOnlyChanged = prior != null && (
                (family != null && !family.equals(prior.getParameterGroupFamily()))
                || (description != null && !description.equals(prior.getDescription())));

        String id;
        if (createOnlyChanged && (explicitName == null || explicitName.equals(ctx.priorPhysicalId()))) {
            id = explicitName != null && !explicitName.isBlank()
                    ? replacementId(explicitName, METADATA_NAME_MAX_LENGTH, false)
                    : ctx.requireNamed(replacementId(r.getLogicalId(), METADATA_NAME_MAX_LENGTH, false));
        } else {
            id = ctx.stablePhysicalName(explicitName, r.getLogicalId(), METADATA_NAME_MAX_LENGTH, false);
        }

        if (!ctx.reusesPriorEntity(id)) {
            ctx.requireCreate(r, props, prior != null);
            redshiftService.createClusterParameterGroup(id, family, description);
        }

        if (writes(PARAMETER_GROUP, props, ctx, id, "Parameters")) {
            List<Parameter> parameters = parseParameters(props, ctx);
            if (ctx.reusesPriorEntity(id)) {
                resetParametersBut(id, parameters);
            }
            if (!parameters.isEmpty()) {
                redshiftService.modifyClusterParameterGroup(id, parameters);
            }
        }

        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (!ctx.reusesPriorEntity(id)) {
            giveTags(redshiftService.parameterGroupArn(id), tags);
        } else if (ctx.changesTagsAlone(r)) {
            MovedTags.move(r, tags, ctx, redshiftService.parameterGroupArn(id), this::tagCalls);
        } else {
            // The rollback of any other update gives the group the previous template again.
            MovedTags.moveForGood(r, tags, ctx, redshiftService.parameterGroupArn(id), this::tagCalls);
        }

        r.setPhysicalId(id);
    }

    /** Resets each parameter the group has a value of its own for that the template does not declare, as AWS does. */
    private void resetParametersBut(String id, List<Parameter> declared) {
        Set<String> names = declared.stream().map(parameter -> parameter.getParameterName().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        List<String> undeclared = redshiftService.describeClusterParameters(id).stream()
                .filter(parameter -> "user".equals(parameter.getSource())).map(Parameter::getParameterName)
                .filter(name -> !names.contains(name.toLowerCase(Locale.ROOT))).toList();
        if (!undeclared.isEmpty()) {
            redshiftService.resetClusterParameterGroup(id, false, undeclared);
        }
    }

    private void giveTags(String resourceArn, Map<String, String> tags) {
        if (!tags.isEmpty()) {
            redshiftService.createTags(resourceArn, tags);
        }
    }

    private ClusterParameterGroup findExistingParameterGroup(String parameterGroupName) {
        if (parameterGroupName == null || parameterGroupName.isBlank()) {
            return null;
        }
        return redshiftService.getClusterParameterGroup(parameterGroupName).orElse(null);
    }

    private static List<Parameter> parseParameters(JsonNode props, ProvisionContext ctx) {
        JsonNode params = props != null ? ctx.engine().resolveNode(props.get("Parameters")) : null;
        if (params == null || !params.isArray()) {
            return List.of();
        }
        List<Parameter> parsed = new ArrayList<>();
        for (JsonNode p : params) {
            String name = JsonNodes.asText(p.path("ParameterName"), null);
            if (name == null || name.isBlank()) {
                continue;
            }
            parsed.add(new Parameter(name, JsonNodes.asText(p.path("ParameterValue"), null)));
        }
        return parsed;
    }

    private void provisionSubnetGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String explicitName = ctx.resolveOptional(props, "ClusterSubnetGroupName");
        String id = ctx.stablePhysicalName(explicitName, r.getLogicalId(), METADATA_NAME_MAX_LENGTH, false);
        String description = ctx.resolveOptional(props, "Description");
        List<String> subnetIds = ctx.resolveStringList(props, "SubnetIds");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        if (ctx.reusesPriorEntity(id)) {
            if (ctx.changesTagsAlone(r)) {
                MovedTags.moveAll(r, tags, ctx, redshiftService.subnetGroupArn(id), this::tagCalls);
            } else {
                // The rollback of this update gives the group the previous template again.
                redshiftService.modifyClusterSubnetGroup(id, description, subnetIds);
                MovedTags.moveAllForGood(r, tags, ctx, redshiftService.subnetGroupArn(id), this::tagCalls);
            }
        } else {
            redshiftService.createClusterSubnetGroup(id, description, null, subnetIds, tags);
        }

        r.setPhysicalId(id);
        r.getAttributes().put("ClusterSubnetGroupName", id);
    }

    private void provisionSecurityGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String id = ctx.stablePhysicalName(null, r.getLogicalId(), METADATA_NAME_MAX_LENGTH, false);
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
    }

    /**
     * Deletes the resource of the stack. {@code DeletionPolicy: Snapshot}: a cluster is deleted only once its snapshot
     * exists, and a snapshot that cannot be taken fails the delete and keeps it.
     */
    @Override
    public void delete(StackResource resource, String region) {
        String id = resource.getPhysicalId();
        CfnFinalSnapshots.Numbered snapshot = finalSnapshot(resource);
        if (snapshot != null) {
            snapshot.take("Redshift cluster", id, snapshotId -> redshiftService.createSnapshot(snapshotId, id),
                    snapshotId -> redshiftService.deleteSnapshot(snapshotId, id));
        }
        delete(resource.getResourceType(), id, region);
    }

    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        CfnFinalSnapshots.Numbered snapshot = finalSnapshot(resource);
        return snapshot == null ? Map.of() : Map.of("redshift:CreateClusterSnapshot", MAPPER.createObjectNode()
                .put("ClusterIdentifier", resource.getPhysicalId()).put("SnapshotIdentifier", snapshot.id()));
    }

    /**
     * The snapshot the stack's delete of {@code resource} takes first, or null when it takes none: another policy or
     * type, a cluster already gone, or one being deleted whose snapshot is taken. It is named after the cluster and what
     * tells it from another of the same name.
     */
    private CfnFinalSnapshots.Numbered finalSnapshot(StackResource resource) {
        String clusterId = resource.getPhysicalId();
        Cluster cluster = CLUSTER.equals(resource.getResourceType()) && CfnFinalSnapshots.owed(resource)
                ? findExistingCluster(clusterId) : null;
        if (cluster == null) {
            return null;
        }
        String generation = cluster.getSnapshotGeneration();
        return CfnFinalSnapshots.Numbered.next(
                clusterId + "-" + (generation == null ? "final" : generation.replace("-", "")),
                "deleting".equals(cluster.getClusterStatus()),
                redshiftService.describeSnapshots(null, clusterId).stream().map(Snapshot::getSnapshotIdentifier));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (resourceType == null || physicalId == null) {
            return;
        }
        switch (resourceType) {
            case CLUSTER -> CfnDeletes.safeDelete("Redshift cluster", physicalId,
                    () -> redshiftService.deleteCluster(physicalId), "ClusterNotFound");
            case PARAMETER_GROUP -> CfnDeletes.safeDelete("Redshift parameter group", physicalId,
                    () -> redshiftService.deleteClusterParameterGroup(physicalId),
                    "ClusterParameterGroupNotFound", "ClusterParameterGroupNotFoundFault");
            case SUBNET_GROUP -> CfnDeletes.safeDelete("Redshift subnet group", physicalId,
                    () -> redshiftService.deleteClusterSubnetGroup(physicalId),
                    "ClusterSubnetGroupNotFound", "ClusterSubnetGroupNotFoundFault");
            case SECURITY_GROUP -> {
                // Accept-only, delete is a no-op
            }
            default -> {
            }
        }
    }

    private Cluster findExistingCluster(String clusterIdentifier) {
        if (clusterIdentifier == null || clusterIdentifier.isBlank()) {
            return null;
        }
        try {
            List<Cluster> list = redshiftService.describeClusters(clusterIdentifier);
            return (list != null && !list.isEmpty()) ? list.get(0) : null;
        } catch (AwsException e) {
            if ("ClusterNotFound".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private String replacementId(String baseId, int maxLength, boolean lowercase) {
        String suffix = "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        int keep = Math.max(0, maxLength - suffix.length());
        String prefix = baseId.length() > keep ? baseId.substring(0, keep) : baseId;
        while (prefix.endsWith("-")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        String result = prefix + suffix;
        return lowercase ? result.toLowerCase() : result;
    }
}
