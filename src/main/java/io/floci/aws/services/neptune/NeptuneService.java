package io.floci.aws.services.neptune;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.concurrent.ResetGate;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.OldNameKeys;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.neptune.container.NeptuneContainerHandle;
import io.floci.aws.services.neptune.container.NeptuneContainerManager;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.model.NeptuneClusterSettings;
import io.floci.aws.services.neptune.model.NeptuneClusterSnapshot;
import io.floci.aws.services.neptune.model.NeptuneDbType;
import io.floci.aws.services.neptune.model.NeptuneInstance;
import io.floci.aws.services.neptune.model.NeptuneInstanceSettings;
import io.floci.aws.services.neptune.proxy.NeptuneAccess;
import io.floci.aws.services.neptune.proxy.NeptuneProxyManager;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.RenameRollback;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

@ApplicationScoped
public class NeptuneService implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(NeptuneService.class);
    private static final String ENGINE_VERSION_DEFAULT = "1.3.2.1";

    private final StorageBackend<String, NeptuneCluster> clusters;
    private final StorageBackend<String, NeptuneInstance> instances;
    private final StorageBackend<String, NeptuneClusterSnapshot> snapshots;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final NeptuneContainerManager containerManager;
    private final NeptuneProxyManager proxyManager;
    /** The proxy ports handed out, each to the identity of the cluster that holds it. */
    private final ConcurrentHashMap<Integer, String> portOwners = new ConcurrentHashMap<>();
    private final Set<String> provisioningClusterNames = ConcurrentHashMap.newKeySet();
    /**
     * One monitor per cluster and per instance, by identity: a cluster's is taken by its delete, its instances'
     * creation and deletion and its restore, and an instance's by its creation, its deletion and the restore's
     * status writes, always before its cluster's.
     */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    /** The identities of the clusters whose containers the startup restore is bringing back. */
    private final Set<String> restoringClusters = ConcurrentHashMap.newKeySet();
    // What starts, reads or removes a cluster's container is inside, so that a reset or a purge can wait for it.
    ResetGate gate = new ResetGate("Neptune");

    /** The VPCs of the clusters, for their listeners, and RDS, which holds their subnet groups; set by CDI. */
    @Inject
    VpcResources vpcResources;
    @Inject
    RdsService rds;

    @Inject
    public NeptuneService(EmulatorConfig config,
                          RegionResolver regionResolver,
                          NeptuneContainerManager containerManager,
                          NeptuneProxyManager proxyManager,
                          StorageFactory storageFactory) {
        this.config = config;
        this.regionResolver = regionResolver;
        this.containerManager = containerManager;
        this.proxyManager = proxyManager;
        this.clusters = storageFactory.create("neptune", "neptune-clusters.json",
                new TypeReference<Map<String, NeptuneCluster>>() {});
        this.instances = storageFactory.create("neptune", "neptune-instances.json",
                new TypeReference<Map<String, NeptuneInstance>>() {});
        this.snapshots = storageFactory.create("neptune", "neptune-cluster-snapshots.json",
                new TypeReference<Map<String, NeptuneClusterSnapshot>>() {});
    }

    // ── Clusters ──────────────────────────────────────────────────────────────

    public NeptuneCluster createDbCluster(String id, String engineVersion, boolean iamEnabled) {
        return createDbCluster(id, engineVersion, iamEnabled, NeptuneClusterSettings.defaults(), Map.of());
    }

    public NeptuneCluster createDbCluster(String id, String engineVersion, boolean iamEnabled,
                                          NeptuneClusterSettings settings, Map<String, String> tags) {
        return createDbCluster(id, engineVersion, iamEnabled, settings, tags, null);
    }

    /**
     * @param caller who uses the key the request names, checked for the permissions on it; for null it is looked up
     *               alone
     */
    public NeptuneCluster createDbCluster(String id, String engineVersion, boolean iamEnabled,
                                          NeptuneClusterSettings settings, Map<String, String> tags, Caller caller) {
        return whileNoReset(() -> createDbClusterLocked(id, engineVersion, iamEnabled, settings, tags, caller));
    }

    private NeptuneCluster createDbClusterLocked(String id, String engineVersion, boolean iamEnabled,
                                                 NeptuneClusterSettings settings, Map<String, String> tags,
                                                 Caller caller) {
        settings.validate();
        String identity = resourceIdentity(currentAccount(), currentRegion(), id);
        if (!provisioningClusterNames.add(identity)) {
            throw clusterAlreadyExists(id);
        }
        try {
            synchronized (clusterMutationLock(id)) {
                return provisionDbCluster(id, engineVersion, iamEnabled,
                        underKey("CreateDBCluster", id, settings, caller), tags, null);
            }
        } finally {
            provisioningClusterNames.remove(identity);
        }
    }

    /**
     * The settings with the ARN of the key they name for the new cluster {@code id}, which {@code caller} uses.
     *
     * @throws AwsException {@code KMSKeyNotAccessibleFault} for a key {@code caller} may not use, or that cannot
     *         encrypt the cluster
     */
    private NeptuneClusterSettings underKey(String operation, String id, NeptuneClusterSettings settings,
                                            Caller caller) {
        if (settings.kmsKeyId() == null || settings.kmsKeyId().isBlank()) {
            return settings;
        }
        return settings.encrypted(Boolean.TRUE.equals(settings.storageEncrypted()),
                rds.newNeptuneClusterKeyArn(operation, id, settings.kmsKeyId(), currentRegion(), caller));
    }

    private static AwsException clusterAlreadyExists(String id) {
        return new AwsException("DBClusterAlreadyExistsFault",
                "Neptune cluster " + id + " already exists.", 400);
    }

    private NeptuneCluster provisionDbCluster(String id, String engineVersion, boolean iamEnabled,
                                             NeptuneClusterSettings settings, Map<String, String> tags,
                                             NeptuneClusterSnapshot restore) {
        if (getStoredCluster(id).isPresent()) {
            throw clusterAlreadyExists(id);
        }
        // A restore that names no group takes the one its snapshot has, which may be gone by now.
        String subnetGroup = settings.dbSubnetGroupName();
        if (subnetGroup != null && !subnetGroup.isBlank()) {
            rds.getDbSubnetGroup(subnetGroup, currentRegion());
        }
        requireNetworkType(settings, subnetGroup);
        settings.requireCapacity(null);

        // Open the try immediately after reserving the port so config reads below can't leak it.
        int proxyPort = allocateProxyPort(settings.port(), resourceIdentity(currentAccount(), currentRegion(), id));
        NeptuneContainerHandle handle = null;
        String volumeId = null;
        boolean provisioned = false;
        try {
            volumeId = keepsClusters() ? UUID.randomUUID().toString() : null;
            String configuredDbType = config.services().neptune().dbType();
            NeptuneDbType dbType = NeptuneDbType.fromConfig(configuredDbType).orElseGet(() -> {
                LOG.warnv("Unsupported Neptune db-type ''{0}'', falling back to {1}. Supported: gremlin, neo4j.",
                        configuredDbType, NeptuneDbType.GREMLIN);
                return NeptuneDbType.GREMLIN;
            });
            String image = switch (dbType) {
                case GREMLIN -> config.services().neptune().defaultImage();
                case NEO4J -> config.services().neptune().defaultNeo4jImage();
            };

            LOG.infov("Creating Neptune cluster {0} on proxy port {1}, dbType={2}, image={3}",
                    id, String.valueOf(proxyPort), dbType, image);

            // A cluster record is metadata: its identifier, ARN, endpoint host and proxy port
            // are derived from configuration and need no Docker, so the cluster is created and
            // reaches 'available' even when no daemon is reachable. Only connecting to the
            String region = currentRegion();
            String accountId = currentAccount();
            String identity = resourceIdentity(accountId, region, id);
            // graph database needs the container.
            handle = config.services().neptune().mock() ? null
                    : containerManager.tryStart(id, image, dbType, accountId, region, volumeId);
            if (restore != null && !restore.metadataOnly()) {
                if (handle == null || dbType != NeptuneDbType.GREMLIN) {
                    throw new AwsException("InvalidRestoreFault",
                            "A real Neptune snapshot requires a running Gremlin backend.", 400);
                }
                try {
                    containerManager.restoreGraph(handle, restore.archiveBase64());
                } catch (RuntimeException exception) {
                    throw new AwsException("InvalidRestoreFault",
                            "The Neptune snapshot archive could not be restored: " + exception.getMessage(), 400);
                }
            }
            String endpointHost = resolveEndpointHost();

            NeptuneCluster cluster = new NeptuneCluster();
            cluster.setDbClusterIdentifier(id);
            cluster.setStatus("available");
            cluster.setEngineVersion(engineVersion != null ? engineVersion : ENGINE_VERSION_DEFAULT);
            cluster.setEndpoint(endpointHost);
            cluster.setReaderEndpoint(endpointHost);
            cluster.setPort(proxyPort);
            cluster.setIamDatabaseAuthenticationEnabled(iamEnabled);
            cluster.setDbClusterArn(regionResolver.buildArn("rds", region, NeptuneResourceType.CLUSTER.prefix() + id));
            cluster.setDbClusterResourceId("cluster-" + UUID.randomUUID().toString()
                    .replace("-", "").substring(0, 24).toUpperCase());
            cluster.setCreatedAt(Instant.now());
            cluster.setDbClusterMembers(new ArrayList<>());
            cluster.setProxyPort(proxyPort);
            cluster.setVolumeId(volumeId);
            cluster.setDbType(dbType);
            settings.applyTo(cluster);
            if (tags != null && !tags.isEmpty()) {
                cluster.setTags(tags);
            }

            if (handle != null) {
                cluster.setContainerId(handle.getContainerId());
                cluster.setContainerHost(handle.getHost());
                cluster.setContainerPort(handle.getPort());

                proxyManager.startProxy(identity, proxyPort, handle.getHost(), handle.getPort(), dbType,
                        access(cluster), () -> clusterVpc(cluster));
            } else if (!config.services().neptune().mock()) {
                LOG.warnv("Neptune cluster {0} created without a backing graph database container: "
                        + "no Docker daemon is reachable. Metadata operations work; connections to "
                        + "the cluster do not until a daemon appears.", id);
            }

            if (restore == null) {
                putCluster(cluster);
            } else {
                putRestoredCluster(cluster);
            }
            provisioned = true;
            LOG.infov("Neptune cluster {0} created ({1}), endpoint={2}:{3}",
                    id, dbType, endpointHost, String.valueOf(proxyPort));
            return cluster;
        } catch (RuntimeException e) {
            LOG.warnv("Neptune cluster {0} provisioning failed, rolling back: {1}", id, e.getMessage());
            throw e;
        } finally {
            // Roll back on ANY non-success exit — including a JVM Error, which a
            // catch (RuntimeException) would miss — so a failed create never leaks the
            // reserved port or leaves a container behind. Idempotent and a no-op on success.
            if (!provisioned) {
                rollbackDbCluster(resourceIdentity(currentAccount(), currentRegion(), id), handle, proxyPort,
                        volumeId);
            }
        }
    }

    private void rollbackDbCluster(String identity, NeptuneContainerHandle handle, int proxyPort, String volumeId) {
        try {
            try {
                // The proxy only starts after the container is ready, so a null handle means it
                // never started — nothing to stop.
                if (handle != null) {
                    proxyManager.stopProxy(identity);
                }
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping proxy for Neptune cluster {0}: {1}", identity, e.getMessage());
            }
            try {
                // Stop by id, not handle: a readiness timeout in containerManager.start() throws
                // after the container was created and registered but before the handle is returned,
                // so cleaning up by handle here would miss (and orphan) it. stopByClusterId is
                // idempotent, so it's safe when the container never started.
                containerManager.stopByClusterId(identity);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping container for Neptune cluster {0}: {1}", identity, e.getMessage());
            }
            // The cluster never reached the caller, so the volume made for it goes too.
            containerManager.discardStorage(volumeId);
        } finally {
            // Always release the port — even if a cleanup step throws a non-RuntimeException
            // (e.g. an Error) — since leaking the port is the exact failure this rollback prevents.
            releaseProxyPort(proxyPort, identity);
        }
    }

    public NeptuneCluster getDbCluster(String id) {
        return getStoredCluster(id).orElseThrow(() ->
                new AwsException("DBClusterNotFoundFault",
                        "Neptune cluster " + id + " not found.", 404));
    }

    public boolean hasCluster(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        return getStoredCluster(id).isPresent();
    }

    public boolean hasInstance(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        return getStoredInstance(id).isPresent();
    }

    public boolean hasResourceWithArn(String arn) {
        if (!AwsArnUtils.looksLikeArn(arn)) {
            return false;
        }
        return scanSnapshots().stream().anyMatch(snapshot -> arn.equals(snapshot.dbClusterSnapshotArn()))
                || scanClusters().stream()
                        .anyMatch(c -> arn.equals(c.getDbClusterArn()))
                || scanInstances().stream()
                        .anyMatch(i -> arn.equals(i.getDbInstanceArn()));
    }

    public Collection<NeptuneCluster> listDbClusters(String filterId) {
        if (filterId != null && !filterId.isBlank()) {
            // The db-cluster-id filter accepts ARNs as well as identifiers. Match the
            // full ARN against each cluster's stored ARN rather than reducing it to
            // the bare identifier, so a cross-account or cross-region ARN does not
            // resolve a same-named local cluster.
            if (AwsArnUtils.looksLikeArn(filterId)) {
                return scanClusters().stream()
                        .filter(c -> filterId.equals(c.getDbClusterArn()))
                        .toList();
            }
            return RdsService.closestNamed(filterId, scanClusters().stream(), NeptuneCluster::getDbClusterIdentifier)
                    .map(List::of).orElseGet(List::of);
        }
        return scanClusters();
    }

    public NeptuneCluster modifyDbCluster(String id, String engineVersion, Boolean iamEnabled) {
        return modifyDbCluster(id, engineVersion, iamEnabled, NeptuneClusterSettings.unchanged());
    }

    public NeptuneCluster modifyDbCluster(String id, String engineVersion, Boolean iamEnabled,
                                          NeptuneClusterSettings settings) {
        return modifyDbCluster(id, engineVersion, iamEnabled, settings, null);
    }

    /**
     * @param instanceParameterGroup the DB parameter group every instance of the cluster gets with a major upgrade: an
     *                               engine version whose parameter groups are of another family. Without one it is not
     *                               used, and null leaves the instances theirs
     */
    public NeptuneCluster modifyDbCluster(String id, String engineVersion, Boolean iamEnabled,
                                          NeptuneClusterSettings settings, String instanceParameterGroup) {
        return whileNoReset(() -> {
            NeptuneCluster cluster;
            boolean upgraded;
            synchronized (clusterMutationLock(id)) {
                String family = parameterGroupFamily(getDbCluster(id).getEngineVersion());
                cluster = modifyClusterLocked(id, engineVersion, iamEnabled, settings);
                upgraded = !family.equals(parameterGroupFamily(cluster.getEngineVersion()));
            }
            if (upgraded && instanceParameterGroup != null && !instanceParameterGroup.isBlank()) {
                for (String member : cluster.getDbClusterMembers()) {
                    setInstanceParameterGroup(member, instanceParameterGroup);
                }
            }
            return cluster;
        });
    }

    /** The DB parameter group of each instance of the cluster, null for one that has its engine's default. */
    public Map<String, String> instanceParameterGroups(String clusterId) {
        Map<String, String> groups = new LinkedHashMap<>();
        for (String member : getDbCluster(clusterId).getDbClusterMembers()) {
            getStoredInstance(member).ifPresent(instance -> groups.put(member, instance.getDbParameterGroupName()));
        }
        return groups;
    }

    /** Gives an instance, if it is still there, a DB parameter group; null is its engine's default. */
    public void setInstanceParameterGroup(String id, String group) {
        synchronized (instanceLock(resourceIdentity(currentAccount(), currentRegion(), id))) {
            getStoredInstance(id).ifPresent(instance -> {
                instance.setDbParameterGroupName(group);
                putInstance(instance);
            });
        }
    }

    private void requireNetworkType(NeptuneClusterSettings settings, String subnetGroup) {
        if ("DUAL".equals(settings.networkType())) {
            rds.requireInstanceNetworkType(settings.networkType(), null, subnetGroup, currentRegion());
        }
    }

    private NeptuneCluster modifyClusterLocked(String id, String engineVersion, Boolean iamEnabled,
                                                NeptuneClusterSettings settings) {
        settings.validate();
        NeptuneCluster cluster = getDbCluster(id);
        requireNetworkType(settings, cluster.getDbSubnetGroupName());
        settings.requireCapacity(cluster);
        if (engineVersion != null && !engineVersion.isBlank()) {
            cluster.setEngineVersion(engineVersion);
        }
        if (iamEnabled != null) {
            cluster.setIamDatabaseAuthenticationEnabled(iamEnabled);
        }
        settings.applyTo(cluster);
        putCluster(cluster);
        LOG.infov("Neptune cluster {0} modified", id);
        return cluster;
    }

    /**
     * Puts back the settings {@code earlier} had before a change. One it had none of is cleared, which no request to
     * change a cluster can do.
     */
    public void restoreSettings(NeptuneCluster earlier) {
        synchronized (clusterMutationLock(earlier.getDbClusterIdentifier())) {
            NeptuneCluster cluster = getDbCluster(earlier.getDbClusterIdentifier());
            cluster.setEngineVersion(earlier.getEngineVersion());
            cluster.setIamDatabaseAuthenticationEnabled(earlier.isIamDatabaseAuthenticationEnabled());
            cluster.setBackupRetentionPeriod(earlier.getBackupRetentionPeriod());
            cluster.setPreferredBackupWindow(earlier.getPreferredBackupWindow());
            cluster.setPreferredMaintenanceWindow(earlier.getPreferredMaintenanceWindow());
            cluster.setDbClusterParameterGroupName(earlier.getDbClusterParameterGroupName());
            cluster.setVpcSecurityGroupIds(earlier.getVpcSecurityGroupIds());
            cluster.setDeletionProtection(earlier.isDeletionProtection());
            cluster.setCopyTagsToSnapshot(earlier.isCopyTagsToSnapshot());
            cluster.setEnabledCloudwatchLogsExports(earlier.getEnabledCloudwatchLogsExports());
            cluster.setAssociatedRoleArns(earlier.getAssociatedRoleArns());
            cluster.setServerlessV2MinCapacity(earlier.getServerlessV2MinCapacity());
            cluster.setServerlessV2MaxCapacity(earlier.getServerlessV2MaxCapacity());
            cluster.setNetworkType(earlier.getNetworkType());
            putCluster(cluster);
        }
    }

    /** Refuses a rename of the cluster {@code id} that cannot be made now. */
    public void requireRenamableCluster(String id) {
        String status = getDbCluster(id).getStatus();
        if (status != null && !"available".equals(status)) {
            throw new AwsException("InvalidDBClusterStateFault",
                    "DB cluster " + id + " is not in available state.", 400);
        }
    }

    /**
     * Gives a cluster the identifier {@code newId}, kept in lower case, as ModifyDBCluster does with
     * NewDBClusterIdentifier: its ARN changes with it and its instances and tags follow, while its resource ID, its
     * graph, its snapshots and its endpoint, which holds no name in Floci, stay. Its database keeps running; the
     * connections open to it are closed. A rename that fails leaves the cluster under the name it had. The caller
     * checks the name against the services that share it ({@link RdsFamilyIdentifiers}).
     */
    public NeptuneCluster renameDbCluster(String id, String newId) {
        return whileNoReset(() -> moveDbCluster(id, newId.toLowerCase(Locale.ROOT)));
    }

    private NeptuneCluster moveDbCluster(String id, String name) {
        while (true) {
            List<String> members = List.copyOf(getDbCluster(id).getDbClusterMembers());
            NeptuneCluster renamed = RenameRollback.holding(instanceMonitors(members),
                    () -> RenameRollback.holding(clusterMonitors(id, name), () -> {
                        NeptuneCluster cluster = getDbCluster(id);
                        if (!members.equals(cluster.getDbClusterMembers())) {
                            return null;
                        }
                        if (!name.equals(id)) {
                            moveClusterTo(cluster, name);
                        }
                        return cluster;
                    }));
            if (renamed != null) {
                return renamed;
            }
        }
    }

    private void moveClusterTo(NeptuneCluster cluster, String name) {
        String account = arnAccount(cluster.getDbClusterArn());
        String region = arnRegion(cluster.getDbClusterArn());
        String oldId = cluster.getDbClusterIdentifier();
        String oldArn = cluster.getDbClusterArn();
        String newArn = regionResolver.buildArn("rds", region, account, NeptuneResourceType.CLUSTER.resource(name));
        String oldIdentity = resourceIdentity(cluster);
        String newIdentity = resourceIdentity(account, region, name);
        requireRenamableCluster(oldId);
        if (getStoredCluster(name).isPresent()) {
            throw RdsFamilyIdentifiers.clusterExists(name);
        }
        if (cluster.getRenamedFrom() != null) {
            finishRename(cluster);
        }
        rds.dropLeftoverTags(region, newArn);
        RenameRollback.run(rollback -> {
            boolean served = cluster.getContainerId() != null;
            if (served) {
                rollback.onFailure(() -> serveCluster(cluster));
                proxyManager.stopProxy(oldIdentity);
            }
            portOwners.replace(cluster.getProxyPort(), oldIdentity, newIdentity);
            rollback.onFailure(() -> {
                portOwners.replace(cluster.getProxyPort(), newIdentity, oldIdentity);
                cluster.setDbClusterIdentifier(oldId);
                cluster.setDbClusterArn(oldArn);
                cluster.setRenamedFrom(null);
                AccountAwareStorageBackend.moveInAccount(clusters, account, clusterKey(region, name),
                        clusterKey(region, oldId), cluster);
            });
            cluster.setDbClusterIdentifier(name);
            cluster.setDbClusterArn(newArn);
            cluster.setRenamedFrom(oldId);
            AccountAwareStorageBackend.moveInAccount(clusters, account, clusterKey(region, oldId),
                    clusterKey(region, name), cluster);
            renameReferences(rollback, cluster, oldId);
            if (served) {
                rollback.onFailure(() -> proxyManager.stopProxy(newIdentity));
                serveCluster(cluster);
            }
            cluster.setRenamedFrom(null);
            putCluster(cluster);
        });
        LOG.infov("Neptune cluster {0} renamed to {1}", oldId, name);
    }

    /** Lets the instances, the tags and the container of a renamed cluster follow it from {@code oldId}. */
    private void renameReferences(RenameRollback rollback, NeptuneCluster cluster, String oldId) {
        String account = arnAccount(cluster.getDbClusterArn());
        String region = arnRegion(cluster.getDbClusterArn());
        for (String member : cluster.getDbClusterMembers()) {
            getStoredInstance(member).ifPresent(instance -> rollback.change(instance::setDbClusterIdentifier, oldId,
                    cluster.getDbClusterIdentifier(), () -> putInstance(instance)));
        }
        rds.renameTags(rollback, region,
                regionResolver.buildArn("rds", region, account, NeptuneResourceType.CLUSTER.resource(oldId)),
                cluster.getDbClusterArn());
        String containerId = cluster.getContainerId();
        if (containerId != null) {
            String oldIdentity = resourceIdentity(account, region, oldId);
            String newIdentity = resourceIdentity(cluster);
            rollback.onFailure(() -> containerManager.renameCluster(containerId, newIdentity, oldIdentity));
            containerManager.renameCluster(containerId, oldIdentity, newIdentity);
        }
    }

    /**
     * At a start, finishes the renames that a stop of Floci cut short. A cluster's container that still has the old
     * name takes the new one, by which the restore finds and replaces it.
     */
    private void finishRenames() {
        for (NeptuneCluster cluster : List.copyOf(scanEveryAccount(clusters))) {
            if (cluster.getRenamedFrom() != null) {
                RenameRollback.finishAtStart(cluster.getDbClusterArn(), () -> finishRename(cluster));
            }
        }
        for (NeptuneInstance instance : List.copyOf(scanEveryAccount(instances))) {
            if (instance.getRenamedFrom() != null) {
                RenameRollback.finishAtStart(instance.getDbInstanceArn(), () -> finishRename(instance));
            }
        }
    }

    private static <T> List<T> scanEveryAccount(StorageBackend<String, T> store) {
        return store instanceof AccountAwareStorageBackend<T> aware
                ? aware.scanAllAccountEntries(storedKey -> true).stream().map(AccountEntry::value).toList()
                : store.scan(storedKey -> true);
    }

    private void finishRename(NeptuneCluster cluster) {
        String oldId = cluster.getRenamedFrom();
        // What names a cluster that has taken the former name since is that cluster's.
        if (getStoredCluster(oldId).isEmpty()) {
            RenameRollback.finish(rest -> renameReferences(rest, cluster, oldId));
        }
        cluster.setRenamedFrom(null);
        putCluster(cluster);
        LOG.infov("Finished the rename of Neptune cluster {0} to {1}", oldId, cluster.getDbClusterIdentifier());
    }

    private void finishRename(NeptuneInstance instance) {
        String oldId = instance.getRenamedFrom();
        if (getStoredInstance(oldId).isEmpty()) {
            RenameRollback.finish(rest -> renameReferences(rest, instance, oldId));
        }
        instance.setRenamedFrom(null);
        putInstance(instance);
        LOG.infov("Finished the rename of Neptune instance {0} to {1}", oldId, instance.getDbInstanceIdentifier());
    }

    /** Puts the proxy of a cluster that has a container in front of it. */
    private void serveCluster(NeptuneCluster cluster) {
        proxyManager.startProxy(resourceIdentity(cluster), cluster.getProxyPort(), cluster.getContainerHost(),
                cluster.getContainerPort(), cluster.getDbType(), access(cluster), () -> clusterVpc(cluster));
    }

    private Map<String, Object> clusterMonitors(String id, String name) {
        Map<String, Object> monitors = new HashMap<>();
        for (String each : List.of(id, name)) {
            // By the letters the lock goes by, so that two renames take their locks in one order.
            monitors.put(each.toLowerCase(Locale.ROOT), clusterMutationLock(each));
        }
        return monitors;
    }

    private Map<String, Object> instanceMonitors(List<String> ids) {
        Map<String, Object> monitors = new HashMap<>();
        for (String id : ids) {
            monitors.put(id, instanceLock(resourceIdentity(currentAccount(), currentRegion(), id)));
        }
        return monitors;
    }

    public void deleteDbCluster(String id) {
        deleteDbCluster(id, null);
    }

    /** Deletes a cluster, after a snapshot {@code finalSnapshotId} of it unless that is null. */
    public void deleteDbCluster(String id, String finalSnapshotId) {
        whileNoReset(() -> {
            if (finalSnapshotId == null) {
                deleteDbClusterLocked(id, null);
            } else {
                // Taking a snapshot locks the service before the cluster, so its delete does too.
                synchronized (this) {
                    deleteDbClusterLocked(id, finalSnapshotId);
                }
            }
            return null;
        });
    }

    /**
     * Whether a delete that failed after it had taken this final snapshot left the cluster deleting. Another cluster
     * may have a snapshot of the name since, if this one's was deleted.
     */
    private boolean tookFinalSnapshot(NeptuneCluster cluster, String snapshotId) {
        return "deleting".equals(cluster.getStatus()) && snapshotId.equals(cluster.getFinalSnapshotTaken())
                && findSnapshot(snapshotId)
                .filter(taken -> cluster.getDbClusterArn().equals(taken.dbClusterArn())
                        && Objects.equals(cluster.getCreatedAt(), taken.clusterCreateTime()))
                .isPresent();
    }

    private void deleteDbClusterLocked(String id, String finalSnapshotId) {
        String identity = resourceIdentity(currentAccount(), currentRegion(), id);
        synchronized (clusterLock(identity)) {
            NeptuneCluster cluster = getStoredCluster(id).orElseThrow(() ->
                    new AwsException("DBClusterNotFoundFault",
                            "Neptune cluster " + id + " not found.", 404));

            if (cluster.isDeletionProtection()) {
                throw new AwsException("InvalidParameterCombination",
                        "Cannot delete protected Cluster, please disable deletion protection and try again.", 400);
            }
            if (cluster.getDbClusterMembers() != null && !cluster.getDbClusterMembers().isEmpty()) {
                throw new AwsException("InvalidDBClusterStateFault",
                        "Cannot delete Neptune cluster " + id + ": it still has DB instances.", 400);
            }
            // Before the cluster changes, so one that cannot be taken leaves it as it was.
            if (finalSnapshotId != null && !tookFinalSnapshot(cluster, finalSnapshotId)) {
                takeDbClusterSnapshot(finalSnapshotId, id, null);
                cluster.setFinalSnapshotTaken(finalSnapshotId);
            }
            if (restoringClusters.contains(identity)) {
                // Its container is starting again after a restart: the restore removes the cluster once it has.
                cluster.setStatus("deleting");
                putCluster(cluster);
                LOG.infov("Neptune cluster {0} is deleted once its container has started", id);
                return;
            }

            removeCluster(cluster);
        }
    }

    /**
     * Stops a cluster's proxy and container and removes its record and port, and its volume as the storage policy
     * says; the caller holds the cluster's lock.
     */
    private void removeCluster(NeptuneCluster cluster) {
        cluster.setStatus("deleting");
        putCluster(cluster);

        String identity = resourceIdentity(cluster);
        proxyManager.stopProxy(identity);

        if (cluster.getContainerId() != null) {
            containerManager.stop(new NeptuneContainerHandle(
                    cluster.getContainerId(), identity,
                    cluster.getContainerHost(), cluster.getContainerPort()));
        }

        containerManager.removeStorage(cluster.getVolumeId());
        releaseProxyPort(cluster.getProxyPort(), identity);
        deleteCluster(cluster);
        LOG.infov("Neptune cluster {0} deleted", cluster.getDbClusterIdentifier());
    }

    // ── Restart ───────────────────────────────────────────────────────────────

    /**
     * Brings the stored clusters' graph database containers back after Floci restarts. Shutdown removes them and
     * their proxies and keeps their volumes, so a cluster read back from storage reported itself available with
     * nothing behind its port. Each cluster reports {@code maintenance}, and its instances {@code starting}, at once,
     * with its proxy port held for it, and its container comes back in the background on its volume, in the engine
     * its graph was kept in, so Floci does not wait for Docker or an image pull. Its proxy then listens on its port
     * again, and the cluster and its instances report {@code available}. With no Docker daemon reachable they report
     * {@code available} with no container, as a cluster created then does.
     *
     * <p>A cluster whose port another cluster already holds gets a new one. A cluster recorded before its graph was
     * kept in a volume gets a volume now, and one recorded before its engine was kept is taken to be in the
     * configured one. A cluster whose container or proxy does not start is left with none and its instances
     * {@code failed}, and is tried again at the next start; one still {@code deleting} at startup is removed then. A
     * cluster deleted during its restore is {@code deleting} until its container has started, and goes then. Every
     * cluster is tried, and the ones that could not be restored fail the returned future together. A shutdown during
     * the restore leaves the clusters not started yet as they are, for the next start.
     */
    public CompletableFuture<Void> restorePersistedRuntime() {
        finishRenames();
        if (!(clusters instanceof AccountAwareStorageBackend<NeptuneCluster> aware)) {
            return CompletableFuture.completedFuture(null);
        }
        Map<String, RestoringCluster> stored = new LinkedHashMap<>();
        for (AccountEntry<NeptuneCluster> entry : aware.scanAllAccountEntries(storedKey -> true)) {
            RestoringCluster candidate = candidate(entry);
            stored.putIfAbsent(resourceIdentity(candidate.accountId(), candidate.region(), candidate.id()), candidate);
        }
        // Each is let in at once, so that a reset waits for the clusters not reached yet too.
        Map<RestoringCluster, ResetGate.Pass> pending = new LinkedHashMap<>();
        List<RuntimeException> prepareFailures = new ArrayList<>();
        // Marking calls no Docker, so it runs before startup goes on; the Docker work is all in the background.
        for (RestoringCluster candidate : stored.values()) {
            try {
                RestoringCluster restoring = RequestScopes.callAs(candidate.accountId(), candidate.region(),
                        () -> prepareRestore(candidate));
                if (restoring != null) {
                    pending.put(restoring, gate.enter(restoring.accountId()));
                }
            } catch (RuntimeException e) {
                prepareFailures.add(restoreFailure(candidate, e));
            }
        }
        return CompletableFuture.runAsync(() -> {
            List<RuntimeException> failures = new ArrayList<>(prepareFailures);
            for (Map.Entry<RestoringCluster, ResetGate.Pass> entry : pending.entrySet()) {
                RestoringCluster restoring = entry.getKey();
                if (containerManager.isShuttingDown()) {
                    // Clusters not reached yet stay as they are, which the next start restores; a delete meanwhile
                    // removes one at once, as no container of it is starting.
                    pending.keySet().forEach(left -> restoringClusters.remove(
                            resourceIdentity(left.accountId(), left.region(), left.id())));
                    break;
                }
                try (ResetGate.Pass pass = entry.getValue()) {
                    pass.call(() -> {
                        RequestScopes.runAs(restoring.accountId(), restoring.region(), () -> {
                            if (restoring.deleting()) {
                                finishDelete(restoring);
                            } else {
                                restoreCluster(restoring);
                            }
                        });
                        return null;
                    });
                } catch (RuntimeException e) {
                    failures.add(restoreFailure(restoring, e));
                }
            }
            if (!failures.isEmpty()) {
                RuntimeException failure = failures.getFirst();
                failures.subList(1, failures.size()).forEach(failure::addSuppressed);
                throw failure;
            }
        });
    }

    /** A stored cluster by the account and Region its ARN names, or by where it is stored when it has none. */
    private RestoringCluster candidate(AccountEntry<NeptuneCluster> entry) {
        NeptuneCluster cluster = entry.value();
        String account = arnAccount(cluster.getDbClusterArn());
        String region = arnRegion(cluster.getDbClusterArn());
        if (account.isEmpty() || region.isEmpty()) {
            account = entry.accountId();
            region = regionResolver.getDefaultRegion();
        }
        return new RestoringCluster(account, region, cluster.getDbClusterIdentifier(), null, false);
    }

    private static RuntimeException restoreFailure(RestoringCluster restoring, RuntimeException cause) {
        return new IllegalStateException("Could not restore Neptune cluster " + restoring.id() + " of account "
                + restoring.accountId() + " in " + restoring.region(), cause);
    }

    /**
     * Marks a stored cluster as being restored, under its lock, holding its proxy port for it, or, for a delete
     * Floci did not live to finish, as one to remove; null for one gone meanwhile. A cluster recorded before its
     * graph was kept in a volume is given one here, and one recorded before its engine was kept the configured
     * one, both kept before any Docker call.
     */
    private RestoringCluster prepareRestore(RestoringCluster candidate) {
        String identity = resourceIdentity(candidate.accountId(), candidate.region(), candidate.id());
        RestoringCluster restoring;
        List<String> members;
        int port;
        synchronized (clusterLock(identity)) {
            // Read as DescribeDBClusters reads it, which moves a record stored under a legacy key onto its key.
            NeptuneCluster cluster = getStoredCluster(candidate.id()).orElse(null);
            if (cluster == null) {
                return null;
            }
            // Held at once, whatever happens next: a cluster created now must not be handed this cluster's port.
            String owner = portOwners.putIfAbsent(cluster.getProxyPort(), identity);
            if (owner != null && !owner.equals(identity)) {
                int taken = cluster.getProxyPort();
                cluster.setProxyPort(allocateProxyPort(null, identity));
                cluster.setPort(cluster.getProxyPort());
                LOG.warnv("Neptune cluster {0} moves from port {1}, which another cluster holds, to {2}",
                        candidate.id(), String.valueOf(taken), String.valueOf(cluster.getProxyPort()));
            }
            if (cluster.getRenamedFrom() != null) {
                // Its container may still run under the former name, and two must not open one volume.
                throw new IllegalStateException("its rename from " + cluster.getRenamedFrom() + " is unfinished");
            }
            boolean deleting = "deleting".equals(cluster.getStatus());
            restoring = new RestoringCluster(candidate.accountId(), candidate.region(), candidate.id(),
                    cluster.getDbClusterResourceId(), deleting);
            if (deleting) {
                return restoring;
            }
            members = List.copyOf(cluster.getDbClusterMembers());
            if (cluster.getVolumeId() == null && keepsClusters()) {
                cluster.setVolumeId(UUID.randomUUID().toString());
            }
            if (cluster.getDbType() == null) {
                cluster.setDbType(configuredDbType());
            }
            cluster.setStatus("maintenance");
            putCluster(cluster);
            port = cluster.getProxyPort();
        }
        updateInstances(members, candidate.id(), "starting", port);
        // Owned by the restore only once nothing here can fail, so one that did leaves no delete waiting on a restore
        // that never runs. Nothing is started before the restore runs, so a delete before this removes the cluster.
        restoringClusters.add(identity);
        return restoring;
    }

    /** Removes a cluster a delete Floci did not live to finish left behind, its container and volume with it. */
    private void finishDelete(RestoringCluster restoring) {
        synchronized (clusterLock(resourceIdentity(restoring.accountId(), restoring.region(), restoring.id()))) {
            NeptuneCluster cluster = restoreTarget(restoring);
            if (cluster != null) {
                removeCluster(cluster);
            }
        }
    }

    private void restoreCluster(RestoringCluster restoring) {
        String identity = resourceIdentity(restoring.accountId(), restoring.region(), restoring.id());
        NeptuneContainerHandle handle = null;
        try {
            NeptuneCluster cluster = restoreTarget(restoring);
            if (cluster == null) {
                restoringClusters.remove(identity);
                return;
            }
            NeptuneDbType dbType = cluster.getDbType();
            String image = switch (dbType) {
                case GREMLIN -> config.services().neptune().defaultImage();
                case NEO4J -> config.services().neptune().defaultNeo4jImage();
            };
            handle = containerManager.tryStart(restoring.id(), image, dbType, restoring.accountId(),
                    restoring.region(), cluster.getVolumeId());
            finishRestore(restoring, handle);
        } catch (RuntimeException e) {
            try {
                proxyManager.stopProxy(identity);
                // By identity, not handle: a start that fails after its container exists returns no handle.
                containerManager.stopByClusterId(identity);
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            if (containerManager.isShuttingDown()) {
                // Left as it is, which the next start restores.
                restoringClusters.remove(identity);
                LOG.debugv("Neptune cluster {0} not restored: {1}", restoring.id(), e.getMessage());
                return;
            }
            try {
                failRestore(restoring);
            } catch (RuntimeException recordFailure) {
                e.addSuppressed(recordFailure);
            }
            throw e;
        }
    }

    /**
     * Puts the cluster's proxy in front of the container started for it, or leaves it with none when no Docker
     * daemon is reachable, and makes it and its instances available; a cluster deleted while it started is
     * removed now.
     */
    private void finishRestore(RestoringCluster restoring, NeptuneContainerHandle handle) {
        String identity = resourceIdentity(restoring.accountId(), restoring.region(), restoring.id());
        NeptuneCluster cluster;
        List<String> members;
        synchronized (clusterLock(identity)) {
            // The restore ends here: from now on a delete removes the cluster itself.
            restoringClusters.remove(identity);
            cluster = restoreTarget(restoring);
            if (cluster == null) {
                if (handle != null) {
                    containerManager.stop(handle);
                }
                return;
            }
            if (handle != null) {
                cluster.setContainerId(handle.getContainerId());
                cluster.setContainerHost(handle.getHost());
                cluster.setContainerPort(handle.getPort());
                if (!"deleting".equals(cluster.getStatus())) {
                    serveCluster(cluster);
                }
            } else {
                clearContainer(cluster);
            }
            if ("deleting".equals(cluster.getStatus())) {
                removeCluster(cluster);
                return;
            }
            cluster.setStatus("available");
            putCluster(cluster);
            members = List.copyOf(cluster.getDbClusterMembers());
        }
        updateInstances(members, restoring.id(), "available", cluster.getProxyPort());
    }

    /** Leaves a cluster whose container or proxy did not start with none, its instances failed, for the next start. */
    private void failRestore(RestoringCluster restoring) {
        NeptuneCluster cluster;
        List<String> members;
        String identity = resourceIdentity(restoring.accountId(), restoring.region(), restoring.id());
        synchronized (clusterLock(identity)) {
            restoringClusters.remove(identity);
            cluster = restoreTarget(restoring);
            if (cluster == null) {
                return;
            }
            if ("deleting".equals(cluster.getStatus())) {
                removeCluster(cluster);
                return;
            }
            clearContainer(cluster);
            cluster.setStatus("available");
            putCluster(cluster);
            members = List.copyOf(cluster.getDbClusterMembers());
        }
        updateInstances(members, restoring.id(), "failed", cluster.getProxyPort());
    }

    /** The cluster the restore is for, or null when it is gone or another cluster has taken its identifier. */
    private NeptuneCluster restoreTarget(RestoringCluster restoring) {
        return getStoredCluster(restoring.id())
                .filter(cluster -> Objects.equals(cluster.getDbClusterResourceId(), restoring.resourceId()))
                .orElse(null);
    }

    private static void clearContainer(NeptuneCluster cluster) {
        cluster.setContainerId(null);
        cluster.setContainerHost(null);
        cluster.setContainerPort(0);
    }

    /** Sets the status of a cluster's instances, and the port they report, which is the cluster's proxy port. */
    private void updateInstances(List<String> members, String clusterId, String status, int port) {
        for (String instanceId : members) {
            // Under the instance's lock, which its deletion and creation take, so a write never puts back an
            // instance deleted since it was read, nor overwrites one created again under its name.
            synchronized (instanceLock(resourceIdentity(currentAccount(), currentRegion(), instanceId))) {
                getStoredInstance(instanceId)
                        .filter(instance -> clusterId.equals(instance.getDbClusterIdentifier()))
                        .ifPresent(instance -> {
                            instance.setStatus(status);
                            instance.setPort(port);
                            putInstance(instance);
                        });
            }
        }
    }

    private NeptuneDbType configuredDbType() {
        return NeptuneDbType.fromConfig(config.services().neptune().dbType()).orElse(NeptuneDbType.GREMLIN);
    }

    /** The one lock of a cluster, however a request writes the letters of its identifier. */
    private Object clusterLock(String identity) {
        return locks.computeIfAbsent(NeptuneResourceType.CLUSTER.prefix() + identity.toLowerCase(Locale.ROOT),
                ignored -> new Object());
    }

    private Object instanceLock(String identity) {
        return locks.computeIfAbsent("instance:" + identity, ignored -> new Object());
    }

    /**
     * A cluster the startup restore brings back, or removes when {@code deleting}, by the account and Region it is
     * stored in and the resource ID it had when marked.
     */
    private record RestoringCluster(String accountId, String region, String id, String resourceId,
                                    boolean deleting) {
    }

    // ── Reset and account closing ─────────────────────────────────────────────

    /** Does what a request changes on a cluster's container or a record, which no request does during a reset. */
    private <T> T whileNoReset(Supplier<T> change) {
        return gate.call(currentAccount(), change);
    }

    @Override
    public void checkReset() {
        gate.close();
    }

    @Override
    public void cancelResetCheck() {
        gate.open();
    }

    /**
     * Removes every account's proxies and containers, and their volumes as a delete does, while the clusters still
     * name them. A cluster whose container or volume stays is kept and fails the reset, which can then run again.
     */
    @Override
    public void beforeReset() {
        ContainerTeardowns.stopForReset(storedClusters(accountId -> true), entry -> {
            removeBackend(entry, containerManager::removeClusterForReset);
            RestoringCluster stored = candidate(entry);
            for (String member : entry.value().getDbClusterMembers()) {
                AccountAwareStorageBackend.deleteInRecordAccount(instances, entry.accountId(),
                        instanceKey(stored.region(), member));
            }
            AccountAwareStorageBackend.deleteInRecordAccount(clusters, entry.accountId(), entry.key());
        });
        if (!config.services().neptune().mock()) {
            containerManager.removeContainersForReset();
        }
    }

    @Override
    public void clear() {
        gate.openAccounts();
    }

    @Override
    public void afterReset() {
        gate.open();
    }

    /** Removes the proxies and containers of the account's clusters, and their volumes as a delete does. */
    @Override
    public void purgeAccount(String accountId) {
        gate.closeAccount(accountId);
        AccountPurgeable.purgeEach(storedClusters(accountId::equals),
                entry -> removeBackend(entry, containerManager::removeCluster));
    }

    /** Stops a stored cluster's proxy, has {@code removeContainer} remove its container, and frees its port. */
    private void removeBackend(AccountEntry<NeptuneCluster> entry, BiConsumer<String, NeptuneCluster> removeContainer) {
        RestoringCluster stored = candidate(entry);
        String identity = resourceIdentity(stored.accountId(), stored.region(), stored.id());
        proxyManager.stopProxy(identity);
        if (!config.services().neptune().mock()) {
            removeContainer.accept(identity, entry.value());
        }
        releaseProxyPort(entry.value().getProxyPort(), identity);
    }

    private List<AccountEntry<NeptuneCluster>> storedClusters(Predicate<String> ofAccount) {
        return AccountAwareStorageBackend.entriesInEveryAccount(clusters, regionResolver.getDefaultAccountId(),
                storedKey -> true).stream().filter(entry -> ofAccount.test(entry.accountId())).toList();
    }

    // ── Cluster snapshots ─────────────────────────────────────────────────────

    /** Explicit manual snapshots preserve a real GraphSON archive unless mock mode was requested. */
    public NeptuneClusterSnapshot createDbClusterSnapshot(String snapshotId, String clusterId,
                                                          Map<String, String> tags) {
        return whileNoReset(() -> takeDbClusterSnapshot(snapshotId, clusterId, tags));
    }

    private synchronized NeptuneClusterSnapshot takeDbClusterSnapshot(String snapshotId, String clusterId,
                                                                      Map<String, String> tags) {
        String id = snapshotIdentifier(snapshotId);
        if (findSnapshot(id).isPresent()) {
            throw new AwsException("DBClusterSnapshotAlreadyExistsFault", "Snapshot " + id + " already exists.", 400);
        }
        NeptuneCluster source = snapshotSource(clusterId);
        synchronized (clusterMutationLock(source.getDbClusterIdentifier())) {
            source = snapshotSource(clusterId);
            if (!"available".equals(source.getStatus())) {
                throw new AwsException("InvalidDBClusterStateFault", "The source Neptune cluster is not available.", 400);
            }
            boolean mock = config.services().neptune().mock();
            String archive = null;
            if (!mock) {
                if (source.getContainerId() == null
                        || "neo4j".equalsIgnoreCase(config.services().neptune().dbType())) {
                    throw new AwsException("InvalidDBClusterStateFault",
                            "Neptune snapshots require a running Gremlin backend; Neo4j snapshots are unsupported.", 400);
                }
                try {
                    archive = containerManager.snapshotGraph(new NeptuneContainerHandle(source.getContainerId(),
                            resourceIdentity(source), source.getContainerHost(), source.getContainerPort()));
                } catch (RuntimeException exception) {
                    throw new AwsException("InvalidDBClusterStateFault",
                            "The Neptune graph could not be archived: " + exception.getMessage(), 400);
                }
            }
            Map<String, String> snapshotTags = new LinkedHashMap<>();
            if (source.isCopyTagsToSnapshot()) {
                snapshotTags.putAll(source.getTags());
            }
            if (tags != null) {
                snapshotTags.putAll(tags);
            }
            NeptuneClusterSnapshot snapshot = new NeptuneClusterSnapshot(id,
                    regionResolver.buildArn("rds", currentRegion(), NeptuneResourceType.CLUSTER_SNAPSHOT.prefix() + id),
                    source.getDbClusterIdentifier(), source.getDbClusterArn(), source.getEngineVersion(),
                    source.isIamDatabaseAuthenticationEnabled(), source.getCreatedAt(), Instant.now(),
                    snapshotSettings(source, source.isDeletionProtection()), snapshotTags, mock, archive);
            putSnapshot(snapshot);
            return snapshot;
        }
    }

    public NeptuneClusterSnapshot getDbClusterSnapshot(String identifier) {
        return findSnapshot(identifier).orElseThrow(() -> new AwsException("DBClusterSnapshotNotFoundFault",
                "Neptune snapshot " + identifier + " not found.", 404));
    }

    public boolean hasClusterSnapshot(String identifier) {
        return identifier != null && !identifier.isBlank() && findSnapshot(identifier).isPresent();
    }

    public List<NeptuneClusterSnapshot> listDbClusterSnapshots(String identifier, String clusterIdentifier) {
        if (identifier != null && !identifier.isBlank()) {
            return List.of(getDbClusterSnapshot(identifier));
        }
        // Of the cluster a describe finds under the name, not also of one whose name differs in letter case.
        Optional<String> cluster = clusterIdentifier == null || clusterIdentifier.isBlank() ? Optional.empty()
                : listDbClusters(clusterIdentifier).stream().map(NeptuneCluster::getDbClusterIdentifier).findFirst();
        return scanSnapshots().stream()
                .filter(snapshot -> clusterIdentifier == null || clusterIdentifier.isBlank()
                        || cluster.map(name -> name.equals(snapshot.dbClusterIdentifier()))
                                .orElseGet(() -> clusterIdentifier.equalsIgnoreCase(snapshot.dbClusterIdentifier()))
                        || clusterIdentifier.equals(snapshot.dbClusterArn()))
                .sorted(Comparator.comparing(NeptuneClusterSnapshot::dbClusterSnapshotIdentifier))
                .toList();
    }

    public NeptuneClusterSnapshot deleteDbClusterSnapshot(String identifier) {
        return whileNoReset(() -> removeDbClusterSnapshot(identifier));
    }

    private synchronized NeptuneClusterSnapshot removeDbClusterSnapshot(String identifier) {
        NeptuneClusterSnapshot snapshot = getDbClusterSnapshot(identifier);
        String key = clusterKey(currentRegion(), snapshot.dbClusterSnapshotIdentifier());
        if (snapshots instanceof AccountAwareStorageBackend<NeptuneClusterSnapshot> aware) {
            aware.deleteAllAtomicallyForAccounts(Map.of(currentAccount(), Set.of(key)));
        } else {
            snapshots.deleteAllAtomically(Set.of(key));
        }
        return snapshot;
    }

    public NeptuneCluster restoreDbClusterFromSnapshot(String targetIdentifier, String snapshotIdentifier,
                                                       String engineVersion, Boolean iamEnabled,
                                                       NeptuneClusterSettings overrides, Map<String, String> tags) {
        return restoreDbClusterFromSnapshot(targetIdentifier, snapshotIdentifier, engineVersion, iamEnabled, overrides,
                tags, null);
    }

    /**
     * @param caller who uses the new cluster's key, the one the request names or its snapshot's, checked for the
     *               permissions on it; for null it is looked up alone
     */
    public NeptuneCluster restoreDbClusterFromSnapshot(String targetIdentifier, String snapshotIdentifier,
                                                       String engineVersion, Boolean iamEnabled,
                                                       NeptuneClusterSettings overrides, Map<String, String> tags,
                                                       Caller caller) {
        return whileNoReset(() -> restoreFromSnapshot(targetIdentifier, snapshotIdentifier, engineVersion, iamEnabled,
                overrides, tags, caller));
    }

    private synchronized NeptuneCluster restoreFromSnapshot(String targetIdentifier, String snapshotIdentifier,
                                                            String engineVersion, Boolean iamEnabled,
                                                            NeptuneClusterSettings requested,
                                                            Map<String, String> tags, Caller caller) {
        String id = snapshotIdentifier(targetIdentifier);
        NeptuneClusterSnapshot snapshot = getDbClusterSnapshot(snapshotIdentifier);
        boolean mock = config.services().neptune().mock();
        if (snapshot.metadataOnly() != mock) {
            throw new AwsException("InvalidRestoreFault",
                    "Metadata-only Neptune snapshots can only be restored in explicit mock mode.", 400);
        }
        if (!mock && (snapshot.archiveBase64() == null
                || !"gremlin".equalsIgnoreCase(config.services().neptune().dbType()))) {
            throw new AwsException("InvalidRestoreFault",
                    "A real Neptune snapshot requires its stored archive and a Gremlin backend.", 400);
        }
        NeptuneCluster settingsCarrier = new NeptuneCluster();
        snapshot.settings().applyTo(settingsCarrier);
        settingsCarrier.setPort(snapshot.settings().port());
        NeptuneClusterSettings overrides = restoredFrom(snapshot.settings(), requested);
        overrides.validate();
        overrides.applyTo(settingsCarrier);
        if (overrides.port() != null) {
            settingsCarrier.setPort(overrides.port());
        }
        NeptuneClusterSettings settings = snapshotSettings(settingsCarrier,
                Boolean.TRUE.equals(overrides.deletionProtection())).withNetworkType(overrides.networkType());
        String identity = resourceIdentity(currentAccount(), currentRegion(), id);
        if (!provisioningClusterNames.add(identity)) {
            throw clusterAlreadyExists(id);
        }
        try {
            synchronized (clusterMutationLock(id)) {
                return provisionDbCluster(id, engineVersion != null ? engineVersion : snapshot.engineVersion(),
                        iamEnabled != null ? iamEnabled : snapshot.iamDatabaseAuthenticationEnabled(),
                        underKey("RestoreDBClusterFromSnapshot", id, settings, caller), tags, snapshot);
            }
        } finally {
            provisioningClusterNames.remove(identity);
        }
    }

    /**
     * What the request asks for, with the encryption the new cluster has: a restore has no {@code StorageEncrypted} of
     * its own and takes its snapshot's, and with it the key where it names none. "You can restore an unencrypted
     * Neptune DB Cluster snapshot to an encrypted Neptune DB Cluster. To do this, specify a KMS encryption key when
     * you restore" (https://docs.aws.amazon.com/neptune/latest/userguide/encrypt.html#encrypt-limitations).
     */
    private static NeptuneClusterSettings restoredFrom(NeptuneClusterSettings snapshot,
                                                       NeptuneClusterSettings requested) {
        boolean named = requested.kmsKeyId() != null && !requested.kmsKeyId().isBlank();
        boolean encrypted = Boolean.TRUE.equals(snapshot.storageEncrypted());
        return requested.encrypted(named || encrypted,
                named ? requested.kmsKeyId() : encrypted ? snapshot.kmsKeyId() : null);
    }

    private static NeptuneClusterSettings snapshotSettings(NeptuneCluster source, boolean deletionProtection) {
        return new NeptuneClusterSettings(List.copyOf(source.getAvailabilityZones()), source.getPort(),
                source.getBackupRetentionPeriod(), source.getPreferredBackupWindow(),
                source.getPreferredMaintenanceWindow(), source.getDbSubnetGroupName(),
                source.getDbClusterParameterGroupName(), List.copyOf(source.getVpcSecurityGroupIds()),
                source.isStorageEncrypted(), source.getKmsKeyId(), source.getStorageType(), deletionProtection,
                source.isCopyTagsToSnapshot(), List.copyOf(source.getEnabledCloudwatchLogsExports()), null,
                null, source.getServerlessV2MinCapacity(), source.getServerlessV2MaxCapacity());
    }

    private NeptuneCluster snapshotSource(String identifier) {
        return findSnapshotSource(identifier).orElseThrow(() -> new AwsException("DBClusterNotFoundFault",
                "Neptune cluster " + identifier + " not found.", 404));
    }

    /**
     * The cluster a snapshot is taken of: the one of the ARN given, or of exactly the name given, else of that name in
     * lower case, which is how the access check reads the name.
     */
    public Optional<NeptuneCluster> findSnapshotSource(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            return Optional.empty();
        }
        return AwsArnUtils.isArn(identifier) ? listDbClusters(identifier).stream().findFirst()
                : findDbCluster(identifier).or(() -> findDbCluster(identifier.toLowerCase(Locale.ROOT)));
    }

    private static String snapshotIdentifier(String identifier) {
        if (identifier == null || !identifier.matches("[A-Za-z][A-Za-z0-9-]{0,62}")
                || identifier.endsWith("-") || identifier.contains("--")) {
            throw new AwsException("InvalidParameterValue", "Invalid Neptune cluster or snapshot identifier.", 400);
        }
        return identifier.toLowerCase(Locale.ROOT);
    }

    private Optional<NeptuneClusterSnapshot> findSnapshot(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            return Optional.empty();
        }
        if (AwsArnUtils.looksLikeArn(identifier)) {
            return scanSnapshots().stream().filter(snapshot ->
                    identifier.equals(snapshot.dbClusterSnapshotArn())).findFirst();
        }
        String key = clusterKey(currentRegion(), identifier.toLowerCase(Locale.ROOT));
        if (snapshots instanceof AccountAwareStorageBackend<NeptuneClusterSnapshot> aware) {
            return aware.getForAccount(currentAccount(), key);
        }
        return snapshots.get(key);
    }

    private List<NeptuneClusterSnapshot> scanSnapshots() {
        String region = currentRegion();
        if (snapshots instanceof AccountAwareStorageBackend<NeptuneClusterSnapshot> aware) {
            return aware.scanForAccount(currentAccount(), key -> key.startsWith(region + "/"));
        }
        return snapshots.scan(key -> key.startsWith(region + "/"));
    }

    private void putSnapshot(NeptuneClusterSnapshot snapshot) {
        String key = clusterKey(currentRegion(), snapshot.dbClusterSnapshotIdentifier());
        if (snapshots instanceof AccountAwareStorageBackend<NeptuneClusterSnapshot> aware) {
            aware.putAllAtomicallyForAccount(currentAccount(), Map.of(key, snapshot));
        } else {
            snapshots.putAllAtomically(Map.of(key, snapshot));
        }
    }

    private Object clusterMutationLock(String identifier) {
        return clusterLock(resourceIdentity(currentAccount(), currentRegion(), identifier));
    }

    public NeptuneCluster addRoleToDbCluster(String id, String roleArn) {
        if (roleArn == null || roleArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "RoleArn is required.", 400);
        }
        return whileNoReset(() -> {
            synchronized (clusterMutationLock(id)) {
                return addRole(id, roleArn);
            }
        });
    }

    private NeptuneCluster addRole(String id, String roleArn) {
        NeptuneCluster cluster = getDbCluster(id);
        if (cluster.getAssociatedRoleArns().contains(roleArn)) {
            throw new AwsException("DBClusterRoleAlreadyExists",
                    "Role ARN " + roleArn + " is already associated with Neptune cluster " + id + ".", 400);
        }
        cluster.getAssociatedRoleArns().add(roleArn);
        putCluster(cluster);
        LOG.infov("Role {0} added to Neptune cluster {1}", roleArn, id);
        return cluster;
    }

    public NeptuneCluster removeRoleFromDbCluster(String id, String roleArn) {
        return whileNoReset(() -> {
            synchronized (clusterMutationLock(id)) {
                return removeRole(id, roleArn);
            }
        });
    }

    private NeptuneCluster removeRole(String id, String roleArn) {
        NeptuneCluster cluster = getDbCluster(id);
        if (roleArn == null || !cluster.getAssociatedRoleArns().remove(roleArn)) {
            throw new AwsException("DBClusterRoleNotFound",
                    "Role ARN " + roleArn + " is not associated with Neptune cluster " + id + ".", 404);
        }
        putCluster(cluster);
        LOG.infov("Role {0} removed from Neptune cluster {1}", roleArn, id);
        return cluster;
    }

    public static String parameterGroupFamily(String engineVersion) {
        String version = engineVersion == null || engineVersion.isBlank() ? ENGINE_VERSION_DEFAULT : engineVersion.trim();
        String[] parts = version.split("\\.");
        int major;
        int minor;
        try {
            major = Integer.parseInt(parts[0]);
            minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        } catch (NumberFormatException e) {
            return parameterGroupFamily(ENGINE_VERSION_DEFAULT);
        }
        if (major == 1 && minor < 2) {
            return "neptune1";
        }
        return "neptune" + major + "." + minor;
    }

    // ── Instances ─────────────────────────────────────────────────────────────

    public NeptuneInstance createDbInstance(String id, String dbClusterIdentifier,
                                            String dbInstanceClass, String engineVersion,
                                            boolean iamEnabled) {
        return createDbInstance(id, dbClusterIdentifier, dbInstanceClass, engineVersion, iamEnabled, Map.of());
    }

    public NeptuneInstance createDbInstance(String id, String dbClusterIdentifier,
                                            String dbInstanceClass, String engineVersion,
                                            boolean iamEnabled, Map<String, String> tags) {
        return createDbInstance(id, dbClusterIdentifier, dbInstanceClass, engineVersion, iamEnabled,
                NeptuneInstanceSettings.defaults(), tags);
    }

    public NeptuneInstance createDbInstance(String id, String dbClusterIdentifier,
                                            String dbInstanceClass, String engineVersion,
                                            boolean iamEnabled, NeptuneInstanceSettings settings,
                                            Map<String, String> tags) {
        return whileNoReset(() -> addDbInstance(id, dbClusterIdentifier, dbInstanceClass, engineVersion, iamEnabled,
                settings, tags));
    }

    private NeptuneInstance addDbInstance(String id, String dbClusterIdentifier, String dbInstanceClass,
                                          String engineVersion, boolean iamEnabled, NeptuneInstanceSettings settings,
                                          Map<String, String> tags) {
        settings.validate();
        String region = currentRegion();
        // The instance's lock before its cluster's, the one order every path that holds both uses.
        synchronized (instanceLock(resourceIdentity(currentAccount(), region, id))) {
            if (getStoredInstance(id).isPresent()) {
                throw new AwsException("DBInstanceAlreadyExists",
                        "Neptune instance " + id + " already exists.", 400);
            }
            requireInstanceSubnetGroup(settings.dbSubnetGroupName());

            synchronized (clusterLock(resourceIdentity(currentAccount(), region, dbClusterIdentifier))) {
                NeptuneCluster cluster = getDbCluster(dbClusterIdentifier);
                if (cluster.getStatus() != null && !"available".equals(cluster.getStatus())) {
                    throw new AwsException("InvalidDBClusterStateFault",
                            "DB cluster is not available for member creation.", 400);
                }

                NeptuneInstance instance = new NeptuneInstance();
                instance.setDbInstanceIdentifier(id);
                instance.setDbClusterIdentifier(dbClusterIdentifier);
                instance.setDbInstanceClass(dbInstanceClass != null ? dbInstanceClass : "db.r5.large");
                instance.setEngineVersion(engineVersion != null ? engineVersion : cluster.getEngineVersion());
                instance.setStatus("available");
                instance.setEndpoint(cluster.getEndpoint());
                instance.setPort(cluster.getPort());
                instance.setIamDatabaseAuthenticationEnabled(iamEnabled);
                instance.setDbInstanceArn(regionResolver.buildArn("rds", region, NeptuneResourceType.DB_INSTANCE.resource(id)));
                instance.setDbiResourceId("db-" + UUID.randomUUID().toString()
                        .replace("-", "").substring(0, 24).toUpperCase());
                instance.setCreatedAt(Instant.now());
                settings.applyTo(instance);
                if (tags != null && !tags.isEmpty()) {
                    instance.setTags(tags);
                }

                cluster.getDbClusterMembers().add(id);
                putCluster(cluster);

                putInstance(instance);
                LOG.infov("Neptune instance {0} created in cluster {1}", id, dbClusterIdentifier);
                return instance;
            }
        }
    }

    /** Refuses a DB subnet group that a request for an instance names and that is not there. */
    void requireInstanceSubnetGroup(String name) {
        if (name != null && !name.isBlank()) {
            rds.getInstanceSubnetGroup(name, currentRegion());
        }
    }

    public Optional<NeptuneCluster> findDbCluster(String id) {
        return id == null ? Optional.empty() : getStoredCluster(id);
    }

    public NeptuneInstance getDbInstance(String id) {
        return getStoredInstance(id).orElseThrow(() ->
                new AwsException("DBInstanceNotFound",
                        "Neptune instance " + id + " not found.", 404));
    }

    public Collection<NeptuneInstance> listDbInstances(String filterId) {
        if (filterId != null && !filterId.isBlank()) {
            // The db-instance-id filter accepts ARNs as well as identifiers; see
            // listDbClusters for why the match is against the stored ARN.
            if (AwsArnUtils.looksLikeArn(filterId)) {
                return scanInstances().stream()
                        .filter(i -> filterId.equals(i.getDbInstanceArn()))
                        .toList();
            }
            return RdsService.closestNamed(filterId, scanInstances().stream(), NeptuneInstance::getDbInstanceIdentifier)
                    .map(List::of).orElseGet(List::of);
        }
        return scanInstances();
    }

    public NeptuneInstance modifyDbInstance(String id, String dbInstanceClass, Boolean iamEnabled) {
        return modifyDbInstance(id, dbInstanceClass, iamEnabled, NeptuneInstanceSettings.unchanged());
    }

    public NeptuneInstance modifyDbInstance(String id, String dbInstanceClass, Boolean iamEnabled,
                                            NeptuneInstanceSettings settings) {
        return whileNoReset(() -> {
            synchronized (instanceLock(resourceIdentity(currentAccount(), currentRegion(), id))) {
                return changeDbInstance(id, dbInstanceClass, iamEnabled, settings);
            }
        });
    }

    private NeptuneInstance changeDbInstance(String id, String dbInstanceClass, Boolean iamEnabled,
                                             NeptuneInstanceSettings settings) {
        settings.validate();
        NeptuneInstance instance = getDbInstance(id);
        if (dbInstanceClass != null && !dbInstanceClass.isBlank()) {
            instance.setDbInstanceClass(dbInstanceClass);
        }
        if (iamEnabled != null) {
            instance.setIamDatabaseAuthenticationEnabled(iamEnabled);
        }
        settings.applyTo(instance);
        putInstance(instance);
        LOG.infov("Neptune instance {0} modified", id);
        return instance;
    }

    /** As {@link #restoreSettings(NeptuneCluster)} for an instance. */
    public void restoreSettings(NeptuneInstance earlier) {
        String id = earlier.getDbInstanceIdentifier();
        synchronized (instanceLock(resourceIdentity(currentAccount(), currentRegion(), id))) {
            NeptuneInstance instance = getDbInstance(id);
            instance.setDbInstanceClass(earlier.getDbInstanceClass());
            instance.setAutoMinorVersionUpgrade(earlier.isAutoMinorVersionUpgrade());
            instance.setPubliclyAccessible(earlier.isPubliclyAccessible());
            instance.setDbParameterGroupName(earlier.getDbParameterGroupName());
            instance.setPreferredMaintenanceWindow(earlier.getPreferredMaintenanceWindow());
            putInstance(instance);
        }
    }

    /** Refuses a rename of the instance {@code id} that cannot be made now. */
    public void requireRenamableInstance(String id) {
        String status = getDbInstance(id).getStatus();
        if (status != null && !"available".equals(status)) {
            throw new AwsException("InvalidDBInstanceState", "DB instance " + id + " is not in available state.", 400);
        }
    }

    /**
     * As {@link #renameDbCluster} for an instance, as ModifyDBInstance does with NewDBInstanceIdentifier: its cluster's
     * members name it by the new identifier. AWS restarts it; in Floci it is served by its cluster's database, which
     * keeps running.
     */
    public NeptuneInstance renameDbInstance(String id, String newId) {
        return whileNoReset(() -> moveDbInstance(id, newId.toLowerCase(Locale.ROOT)));
    }

    private NeptuneInstance moveDbInstance(String id, String name) {
        return RenameRollback.holding(instanceMonitors(List.of(id, name)), () -> {
            NeptuneInstance instance = getDbInstance(id);
            if (!name.equals(id)) {
                String clusterId = instance.getDbClusterIdentifier();
                RenameRollback.holding(clusterMonitors(clusterId, clusterId), () -> {
                    moveInstanceTo(instance, name);
                    return instance;
                });
            }
            return instance;
        });
    }

    private void moveInstanceTo(NeptuneInstance instance, String name) {
        String account = arnAccount(instance.getDbInstanceArn());
        String region = arnRegion(instance.getDbInstanceArn());
        String oldId = instance.getDbInstanceIdentifier();
        String oldArn = instance.getDbInstanceArn();
        String newArn = regionResolver.buildArn("rds", region, account, NeptuneResourceType.DB_INSTANCE.resource(name));
        requireRenamableInstance(oldId);
        if (getStoredInstance(name).isPresent()) {
            throw RdsFamilyIdentifiers.instanceExists();
        }
        if (instance.getRenamedFrom() != null) {
            finishRename(instance);
        }
        rds.dropLeftoverTags(region, newArn);
        RenameRollback.run(rollback -> {
            rollback.onFailure(() -> {
                instance.setDbInstanceIdentifier(oldId);
                instance.setDbInstanceArn(oldArn);
                instance.setRenamedFrom(null);
                AccountAwareStorageBackend.moveInAccount(instances, account, instanceKey(region, name),
                        instanceKey(region, oldId), instance);
            });
            instance.setDbInstanceIdentifier(name);
            instance.setDbInstanceArn(newArn);
            instance.setRenamedFrom(oldId);
            AccountAwareStorageBackend.moveInAccount(instances, account, instanceKey(region, oldId),
                    instanceKey(region, name), instance);
            renameReferences(rollback, instance, oldId);
            instance.setRenamedFrom(null);
            putInstance(instance);
        });
        LOG.infov("Neptune instance {0} renamed to {1}", oldId, name);
    }

    /** Lets the cluster and the tags of a renamed instance follow it from {@code oldId}. */
    private void renameReferences(RenameRollback rollback, NeptuneInstance instance, String oldId) {
        String account = arnAccount(instance.getDbInstanceArn());
        String region = arnRegion(instance.getDbInstanceArn());
        getStoredCluster(instance.getDbClusterIdentifier()).ifPresent(cluster -> rollback.change(
                cluster::setDbClusterMembers, cluster.getDbClusterMembers(),
                RenameRollback.replaced(cluster.getDbClusterMembers(), oldId, instance.getDbInstanceIdentifier()),
                () -> putCluster(cluster)));
        rds.renameTags(rollback, region,
                regionResolver.buildArn("rds", region, account, NeptuneResourceType.DB_INSTANCE.resource(oldId)),
                instance.getDbInstanceArn());
    }

    public void deleteDbInstance(String id) {
        whileNoReset(() -> {
            removeDbInstance(id);
            return null;
        });
    }

    private void removeDbInstance(String id) {
        String region = currentRegion();
        synchronized (instanceLock(resourceIdentity(currentAccount(), region, id))) {
            NeptuneInstance instance = getStoredInstance(id).orElseThrow(() ->
                    new AwsException("DBInstanceNotFound",
                            "Neptune instance " + id + " not found.", 404));

            String clusterId = instance.getDbClusterIdentifier();
            synchronized (clusterLock(resourceIdentity(currentAccount(), region, clusterId))) {
                NeptuneCluster cluster = getStoredCluster(clusterId).orElse(null);
                if (cluster != null) {
                    cluster.getDbClusterMembers().remove(id);
                    putCluster(cluster);
                }
            }

            deleteInstance(instance);
            LOG.infov("Neptune instance {0} deleted", id);
        }
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    /** @param lock what a change of the resource's tags holds, as its delete does */
    private record TagTarget(Object lock, Map<String, String> tags, Consumer<Map<String, String>> save,
                             Consumer<Map<String, String>> restore) {}

    public Map<String, String> listTagsForResource(String resourceName) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(resolveTagTarget(resourceName).tags()));
    }

    /**
     * The tags of the cluster, instance or snapshot {@code arn} names, for IAM; empty when Neptune holds none by it.
     * Read in place: the request is not allowed yet, so a record under an older key stays there.
     */
    public Optional<Map<String, String>> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "rds")) {
            return Optional.empty();
        }
        return switch (ArnResourcePrefix.forStem(NeptuneResourceType.values(), AwsArnUtils.parse(arn).resourceType())) {
            case CLUSTER -> storedCluster(arn).map(NeptuneCluster::getTags);
            case DB_INSTANCE -> storedInstance(arn).map(NeptuneInstance::getTags);
            case CLUSTER_SNAPSHOT -> storedClusterSnapshot(arn).map(NeptuneClusterSnapshot::tags);
            case null -> Optional.empty();
        };
    }

    /** The DB instance {@code instanceArn} names, for IAM; empty for none. Read in place, as {@link #storedTags}. */
    public Optional<NeptuneInstance> storedInstance(String instanceArn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(instanceArn);
        String id = parsed.resourceAfterType();
        return readInPlace(instances, parsed.accountId(), instanceKey(parsed.region(), id), id,
                instance -> instanceArn.equals(instance.getDbInstanceArn()));
    }

    /** The DB cluster {@code clusterArn} names, read as {@link #storedInstance} reads an instance. */
    public Optional<NeptuneCluster> storedCluster(String clusterArn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(clusterArn);
        String id = parsed.resourceAfterType();
        return readInPlace(clusters, parsed.accountId(), clusterKey(parsed.region(), id), id,
                cluster -> clusterArn.equals(cluster.getDbClusterArn()));
    }

    /** The DB cluster snapshot {@code snapshotArn} names, read as {@link #storedInstance} reads an instance. */
    public Optional<NeptuneClusterSnapshot> storedClusterSnapshot(String snapshotArn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(snapshotArn);
        String id = parsed.resourceAfterType();
        return readInPlace(snapshots, parsed.accountId(), clusterKey(parsed.region(), id), id,
                snapshot -> snapshotArn.equals(snapshot.dbClusterSnapshotArn()));
    }

    /** Whether the stored cluster of {@code instance} is encrypted, as its instances are; false for one gone. */
    public boolean storageEncrypted(NeptuneInstance instance) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(instance.getDbInstanceArn());
        String clusterId = instance.getDbClusterIdentifier();
        return readInPlace(clusters, arn.accountId(), clusterKey(arn.region(), clusterId), clusterId,
                cluster -> belongsTo(cluster.getDbClusterArn(), arn.accountId(), arn.region()))
                .map(NeptuneCluster::isStorageEncrypted).orElse(false);
    }

    /**
     * The ARN of the cluster or instance {@link #listDbClusters} or {@link #listDbInstances} finds by the name
     * {@code arn} ends in, in whatever letter case; empty when there is none. Read in place, as {@link #storedTags}.
     */
    public Optional<String> describedArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "rds")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String name = parsed.resourceAfterType();
        return switch (ArnResourcePrefix.forStem(NeptuneResourceType.values(), parsed.resourceType())) {
            case CLUSTER -> RdsService.closestNamed(name, clusters.scan(key -> true).stream()
                            .filter(cluster -> belongsTo(cluster.getDbClusterArn(), parsed.accountId(), parsed.region())),
                    NeptuneCluster::getDbClusterIdentifier).map(NeptuneCluster::getDbClusterArn);
            case DB_INSTANCE -> RdsService.closestNamed(name, instances.scan(key -> true).stream()
                            .filter(instance -> belongsTo(instance.getDbInstanceArn(), parsed.accountId(),
                                    parsed.region())),
                    NeptuneInstance::getDbInstanceIdentifier).map(NeptuneInstance::getDbInstanceArn);
            case null, default -> Optional.empty();
        };
    }

    private static <T> Optional<T> readInPlace(StorageBackend<String, T> store, String account, String key, String id,
                                               Predicate<T> named) {
        return store instanceof AccountAwareStorageBackend<T> aware
                ? aware.getForAccountWithLegacyKeys(account, key, List.of(id), named) : store.get(key).filter(named);
    }

    public void addTagsToResource(String resourceName, Map<String, String> tags) {
        changeTags(resourceName, current -> current.putAll(tags));
    }

    public void removeTagsFromResource(String resourceName, Collection<String> tagKeys) {
        changeTags(resourceName, current -> tagKeys.forEach(current::remove));
    }

    private void changeTags(String resourceName, Consumer<Map<String, String>> change) {
        whileNoReset(() -> {
            updateTags(resourceName, change);
            return null;
        });
    }

    private void updateTags(String resourceName, Consumer<Map<String, String>> change) {
        synchronized (resolveTagTarget(resourceName).lock()) {
            // Read again under the lock: a resource deleted in between is not stored again.
            TagTarget target = resolveTagTarget(resourceName);
            Map<String, String> previous = target.tags();
            Map<String, String> updated = new LinkedHashMap<>(previous);
            change.accept(updated);
            // The new tags are set on the resource and stored; a store that refuses the write gets the old ones back.
            TagCommits.commit(() -> target.save().accept(updated), previous, target.restore());
        }
    }

    private TagTarget resolveTagTarget(String resourceName) {
        if (resourceName == null || resourceName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceName is required.", 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceName);
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
        }
        String resource = arn.resource();
        int separator = resource.indexOf(':');
        if (separator < 0) {
            throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
        }
        String type = resource.substring(0, separator);
        String id = resource.substring(separator + 1);
        return switch (ArnResourcePrefix.forStem(NeptuneResourceType.values(), type)) {
            case CLUSTER_SNAPSHOT -> {
                NeptuneClusterSnapshot snapshot = getDbClusterSnapshot(resourceName);
                yield new TagTarget(this, snapshot.tags(), updated -> putSnapshot(snapshot.withTags(updated)),
                        restored -> { });
            }
            case CLUSTER -> {
                NeptuneCluster cluster = scanClusters().stream()
                        .filter(c -> resourceName.equals(c.getDbClusterArn()))
                        .findFirst()
                        .orElseThrow(() -> new AwsException("DBClusterNotFoundFault",
                                "Neptune cluster " + id + " not found.", 404));
                yield new TagTarget(clusterLock(resourceIdentity(cluster)), cluster.getTags(), updated -> {
                    cluster.setTags(updated);
                    putCluster(cluster);
                }, cluster::setTags);
            }
            case DB_INSTANCE -> {
                NeptuneInstance instance = scanInstances().stream()
                        .filter(i -> resourceName.equals(i.getDbInstanceArn()))
                        .findFirst()
                        .orElseThrow(() -> new AwsException("DBInstanceNotFound",
                                "Neptune instance " + id + " not found.", 404));
                String identity = resourceIdentity(arnAccount(resourceName), arnRegion(resourceName),
                        instance.getDbInstanceIdentifier());
                yield new TagTarget(instanceLock(identity), instance.getTags(), updated -> {
                    instance.setTags(updated);
                    putInstance(instance);
                }, instance::setTags);
            }
            case null, default -> throw new AwsException("InvalidParameterValue",
                    "Tagging for resource type '" + type + "' is not supported by Neptune in Floci: " + resourceName, 400);
        };
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String currentAccount() {
        String account = regionResolver.getAccountId();
        return account != null ? account : regionResolver.getDefaultAccountId();
    }

    private String currentRegion() {
        String region = regionResolver.getRegion();
        return region != null ? region : regionResolver.getDefaultRegion();
    }

    private String clusterKey(String region, String id) {
        return region + "/" + id;
    }

    private String instanceKey(String region, String id) {
        return region + "/" + id;
    }

    private Optional<NeptuneCluster> getStoredCluster(String id) {
        String account = currentAccount();
        String region = currentRegion();
        String key = clusterKey(region, id);
        if (clusters instanceof AccountAwareStorageBackend<NeptuneCluster> aware) {
            return OldNameKeys.find(aware, account, key, id, NeptuneCluster::getDbClusterIdentifier,
                    value -> belongsTo(value.getDbClusterArn(), account, region), true);
        }
        return clusters.get(key);
    }

    private Optional<NeptuneInstance> getStoredInstance(String id) {
        String account = currentAccount();
        String region = currentRegion();
        String key = instanceKey(region, id);
        if (instances instanceof AccountAwareStorageBackend<NeptuneInstance> aware) {
            return OldNameKeys.find(aware, account, key, id, NeptuneInstance::getDbInstanceIdentifier,
                    value -> belongsTo(value.getDbInstanceArn(), account, region), true);
        }
        return instances.get(key);
    }

    private Collection<NeptuneCluster> scanClusters() {
        String account = currentAccount();
        String region = currentRegion();
        if (clusters instanceof AccountAwareStorageBackend<NeptuneCluster> aware) {
            migrateLegacyClusters(aware, account, region);
            return aware.scanForAccount(account, key -> key.startsWith(region + "/"));
        }
        return clusters.scan(key -> key.startsWith(region + "/"));
    }

    private Collection<NeptuneInstance> scanInstances() {
        String account = currentAccount();
        String region = currentRegion();
        if (instances instanceof AccountAwareStorageBackend<NeptuneInstance> aware) {
            migrateLegacyInstances(aware, account, region);
            return aware.scanForAccount(account, key -> key.startsWith(region + "/"));
        }
        return instances.scan(key -> key.startsWith(region + "/"));
    }

    private void migrateLegacyClusters(AccountAwareStorageBackend<NeptuneCluster> aware,
                                       String account, String region) {
        if (account.equals(regionResolver.getDefaultAccountId())) {
            for (NeptuneCluster cluster : aware.scanUnscopedLegacy(value -> belongsTo(
                    value.getDbClusterArn(), account, region))) {
                migrateLegacyCluster(aware, account, region, cluster);
            }
        }
        for (String legacyKey : aware.keysForAccount(account)) {
            if (legacyKey.contains("/")) {
                continue;
            }
            aware.getForAccount(account, legacyKey)
                    .filter(value -> belongsTo(value.getDbClusterArn(), account, region))
                    .ifPresent(value -> migrateLegacyCluster(aware, account, region, value));
        }
    }

    private void migrateLegacyInstances(AccountAwareStorageBackend<NeptuneInstance> aware,
                                        String account, String region) {
        if (account.equals(regionResolver.getDefaultAccountId())) {
            for (NeptuneInstance instance : aware.scanUnscopedLegacy(value -> belongsTo(
                    value.getDbInstanceArn(), account, region))) {
                migrateLegacyInstance(aware, account, region, instance);
            }
        }
        for (String legacyKey : aware.keysForAccount(account)) {
            if (legacyKey.contains("/")) {
                continue;
            }
            aware.getForAccount(account, legacyKey)
                    .filter(value -> belongsTo(value.getDbInstanceArn(), account, region))
                    .ifPresent(value -> migrateLegacyInstance(aware, account, region, value));
        }
    }

    private void migrateLegacyCluster(AccountAwareStorageBackend<NeptuneCluster> aware,
                                      String account, String region, NeptuneCluster cluster) {
        String key = clusterKey(region, cluster.getDbClusterIdentifier());
        aware.getForAccountMigratingLegacyKeys(account, key,
                List.of(cluster.getDbClusterIdentifier()),
                value -> belongsTo(value.getDbClusterArn(), account, region))
                .ifPresent(value -> aware.putForAccount(account, key, value));
    }

    private void migrateLegacyInstance(AccountAwareStorageBackend<NeptuneInstance> aware,
                                       String account, String region, NeptuneInstance instance) {
        String key = instanceKey(region, instance.getDbInstanceIdentifier());
        aware.getForAccountMigratingLegacyKeys(account, key,
                List.of(instance.getDbInstanceIdentifier()),
                value -> belongsTo(value.getDbInstanceArn(), account, region))
                .ifPresent(value -> aware.putForAccount(account, key, value));
    }

    private void putCluster(NeptuneCluster cluster) {
        String account = arnAccount(cluster.getDbClusterArn());
        String region = arnRegion(cluster.getDbClusterArn());
        String key = clusterKey(region, cluster.getDbClusterIdentifier());
        if (clusters instanceof AccountAwareStorageBackend<NeptuneCluster> aware) {
            aware.putForAccount(account, key, cluster);
        } else {
            clusters.put(key, cluster);
        }
    }

    private void putRestoredCluster(NeptuneCluster cluster) {
        String account = arnAccount(cluster.getDbClusterArn());
        String key = clusterKey(arnRegion(cluster.getDbClusterArn()), cluster.getDbClusterIdentifier());
        if (clusters instanceof AccountAwareStorageBackend<NeptuneCluster> aware) {
            aware.putAllAtomicallyForAccount(account, Map.of(key, cluster));
        } else {
            clusters.putAllAtomically(Map.of(key, cluster));
        }
    }

    private void deleteCluster(NeptuneCluster cluster) {
        String account = arnAccount(cluster.getDbClusterArn());
        String region = arnRegion(cluster.getDbClusterArn());
        String key = clusterKey(region, cluster.getDbClusterIdentifier());
        if (clusters instanceof AccountAwareStorageBackend<NeptuneCluster> aware) {
            aware.deleteForAccount(account, key);
        } else {
            clusters.delete(key);
        }
    }

    private void putInstance(NeptuneInstance instance) {
        String account = arnAccount(instance.getDbInstanceArn());
        String region = arnRegion(instance.getDbInstanceArn());
        String key = instanceKey(region, instance.getDbInstanceIdentifier());
        if (instances instanceof AccountAwareStorageBackend<NeptuneInstance> aware) {
            aware.putForAccount(account, key, instance);
        } else {
            instances.put(key, instance);
        }
    }

    private void deleteInstance(NeptuneInstance instance) {
        String account = arnAccount(instance.getDbInstanceArn());
        String region = arnRegion(instance.getDbInstanceArn());
        String key = instanceKey(region, instance.getDbInstanceIdentifier());
        if (instances instanceof AccountAwareStorageBackend<NeptuneInstance> aware) {
            aware.deleteForAccount(account, key);
        } else {
            instances.delete(key);
        }
    }

    private static boolean belongsTo(String arn, String account, String region) {
        return account.equals(arnAccount(arn)) && region.equals(arnRegion(arn));
    }

    /**
     * What the cluster's proxy lets a connection in as, read from the cluster's record as each connection opens, so a
     * change to its IAM database authentication applies to the connections opened after it: {@code null} while there
     * is no record to read, before it is first stored and once it is gone, so no connection is let in then.
     */
    private Supplier<NeptuneAccess> access(NeptuneCluster cluster) {
        String account = arnAccount(cluster.getDbClusterArn());
        String region = arnRegion(cluster.getDbClusterArn());
        String id = cluster.getDbClusterIdentifier();
        return () -> {
            try {
                return RequestScopes.callAs(account, region, () -> getStoredCluster(id)).map(current -> {
                    Set<String> hosts = new HashSet<>();
                    for (String host : new String[] {current.getEndpoint(), current.getReaderEndpoint()}) {
                        if (host != null && !host.isBlank()) {
                            hosts.add(host);
                        }
                    }
                    return new NeptuneAccess(current.isIamDatabaseAuthenticationEnabled(), account, region,
                            current.getDbClusterResourceId(), current.getEngineVersion(), Set.copyOf(hosts),
                            current.getProxyPort());
                }).orElse(null);
            } catch (RuntimeException e) {
                LOG.warnv("Neptune cluster {0}''s record could not be read for a connection: {1}", id,
                        e.getMessage());
                return null;
            }
        };
    }

    /**
     * Where the cluster is, read from its record as each connection opens: in the VPC of its DB subnet group, which
     * RDS holds, or in the default VPC without one. A group that is not there tells no VPC. Null while one of its
     * instances is publicly accessible, whose endpoint any VPC reaches on the port the cluster's share.
     */
    private VpcResource clusterVpc(NeptuneCluster started) {
        String account = arnAccount(started.getDbClusterArn());
        String region = arnRegion(started.getDbClusterArn());
        return RequestScopes.callAs(account, region, () -> {
            NeptuneCluster cluster = getStoredCluster(started.getDbClusterIdentifier()).orElse(null);
            if (cluster == null) {
                return VpcResource.UNKNOWN;
            }
            if (cluster.getDbClusterMembers() != null && cluster.getDbClusterMembers().stream()
                    .anyMatch(id -> getStoredInstance(id).filter(NeptuneInstance::isPubliclyAccessible).isPresent())) {
                return null;
            }
            String name = cluster.getDbSubnetGroupName();
            if (name == null || name.isBlank() || "default".equalsIgnoreCase(name)) {
                return vpcResources.in(account, region, null, List.of());
            }
            DbSubnetGroup group = rds.storedSubnetGroup(account, region, name);
            return group != null ? vpcResources.in(account, region, group.getVpcId(), group.getSubnetIds())
                    : vpcResources.withoutItsSubnetGroup("Neptune cluster " + cluster.getDbClusterArn(), name);
        });
    }

    private static String arnAccount(String arn) {
        try {
            return AwsArnUtils.parse(arn).accountId();
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String arnRegion(String arn) {
        try {
            return AwsArnUtils.parse(arn).region();
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String resourceIdentity(String account, String region, String id) {
        return account + "-" + region + "-" + id;
    }

    private static String resourceIdentity(NeptuneCluster cluster) {
        return resourceIdentity(arnAccount(cluster.getDbClusterArn()), arnRegion(cluster.getDbClusterArn()),
                cluster.getDbClusterIdentifier());
    }

    /**
     * Whether Neptune's records outlive Floci, under its own storage mode or the global one, so that a cluster's
     * data is kept in a volume of its own as well.
     */
    private boolean keepsClusters() {
        return !"memory".equals(NeptuneContainerManager.storageMode(config));
    }

    private String resolveEndpointHost() {
        return config.hostname().orElse("localhost");
    }

    private int allocateProxyPort(Integer requested, String owner) {
        int base = config.services().neptune().proxyBasePort();
        int max = config.services().neptune().proxyMaxPort();
        if (requested != null && requested >= base && requested <= max
                && portOwners.putIfAbsent(requested, owner) == null) {
            return requested;
        }
        if (requested != null) {
            LOG.infov("Requested Neptune port {0} is outside the proxy range {1}-{2} or already in use; "
                    + "allocating the next free proxy port instead",
                    String.valueOf(requested), String.valueOf(base), String.valueOf(max));
        }
        for (int port = base; port <= max; port++) {
            if (portOwners.putIfAbsent(port, owner) == null) {
                return port;
            }
        }
        // Wire code the SDK maps to InsufficientStorageClusterCapacityFault (the only
        // capacity fault CreateDBCluster declares); "InsufficientNeptuneCapacity" isn't a
        // real Neptune code, so callers got an unmapped generic NeptuneException.
        throw new AwsException("InsufficientStorageClusterCapacity",
                "No available proxy ports in range " + base + "-" + max, 400);
    }

    private void releaseProxyPort(int port, String owner) {
        portOwners.remove(port, owner);
    }
}
