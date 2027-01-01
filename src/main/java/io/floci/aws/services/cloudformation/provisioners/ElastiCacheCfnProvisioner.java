package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedService;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.UserAuthentication;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.AuthTokenUpdate;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.CacheSubnetGroup;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ElastiCacheUserGroup;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.LogDeliveryConfiguration;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.model.ReplicationGroupStatus;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Provisions AWS::ElastiCache::CacheCluster, ReplicationGroup, SubnetGroup, User and UserGroup. A cache cluster needs
 * the Memcached service as well as the Redis one, because the two engines keep their clusters in
 * separate stores.
 */
@ApplicationScoped
public class ElastiCacheCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(ElastiCacheCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String CACHE_CLUSTER = "AWS::ElastiCache::CacheCluster";
    private static final String REPLICATION_GROUP = "AWS::ElastiCache::ReplicationGroup";
    private static final String SUBNET_GROUP = "AWS::ElastiCache::SubnetGroup";
    private static final String USER = "AWS::ElastiCache::User";
    private static final String USER_GROUP = "AWS::ElastiCache::UserGroup";
    private static final String USER_GROUP_IDS = "UserGroupIds";
    private static final String NUM_CACHE_CLUSTERS = "NumCacheClusters";
    private static final String VPC_SECURITY_GROUP_IDS = "VpcSecurityGroupIds";
    private static final String CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR = "__FlociCacheClusterUpdateSnapshot";
    private static final String REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR = "__FlociReplicationGroupUpdateSnapshot";
    private static final String SUBNET_GROUP_UPDATE_SNAPSHOT_ATTR = "__FlociCacheSubnetGroupUpdateSnapshot";
    private static final String USER_UPDATE_SNAPSHOT_ATTR = "__FlociUserUpdateSnapshot";
    private static final String USER_GROUP_UPDATE_SNAPSHOT_ATTR = "__FlociUserGroupUpdateSnapshot";
    private static final List<String> UNSUPPORTED_CLUSTER_PROPERTIES = List.of("CacheSecurityGroupNames");
    private static final List<String> UNSUPPORTED_REPLICATION_GROUP_PROPERTIES = List.of("CacheSecurityGroupNames",
            "GlobalReplicationGroupId", "PrimaryClusterId", "SnapshottingClusterId");
    private static final List<String> REPLICATION_GROUP_ENDPOINT_ATTRIBUTES = List.of(
            "PrimaryEndPoint.Address", "PrimaryEndPoint.Port", "ReaderEndPoint.Address", "ReaderEndPoint.Port",
            "ReadEndPoint.Addresses", "ReadEndPoint.Addresses.List", "ReadEndPoint.Ports", "ReadEndPoint.Ports.List",
            "ConfigurationEndPoint.Address", "ConfigurationEndPoint.Port");
    /** What an update of a replication group changes in place, or by {@link MovedTags}. */
    private static final Set<String> APPLIED_REPLICATION_GROUP_PROPERTIES = Set.of("AuthToken",
            "AutoMinorVersionUpgrade", "IpDiscovery", "LogDeliveryConfigurations", "NotificationTopicArn",
            "PreferredMaintenanceWindow", "SecurityGroupIds", "SnapshotRetentionLimit", "SnapshotWindow", "Tags",
            "TransitEncryptionEnabled", "TransitEncryptionMode", USER_GROUP_IDS);
    /** What {@link #warnIgnoredReplicationGroupChanges} compares with the group itself. */
    private static final Set<String> COMPARED_REPLICATION_GROUP_PROPERTIES =
            Set.of("ReplicationGroupDescription", "CacheNodeType", "EngineVersion");
    private static final String MODIFY_CACHE_CLUSTER = "elasticache:ModifyCacheCluster";
    private static final String MODIFY_REPLICATION_GROUP = "elasticache:ModifyReplicationGroup";
    private static final String SNAPSHOT_POLICY = "Snapshot";
    private static final String CREATE_SNAPSHOT = "elasticache:CreateSnapshot";
    private static final int CLUSTER_ID_MAX_LENGTH = 50;
    private static final int REPLICATION_GROUP_ID_MAX_LENGTH = 40;
    private static final int SUBNET_GROUP_NAME_MAX_LENGTH = 255;

    private final ElastiCacheService elastiCacheService;
    private final ElastiCacheMemcachedService memcachedService;
    private final ElastiCacheKeyAccess keyAccess;
    private final CfnOperationCaller operationCaller;

    @Inject
    public ElastiCacheCfnProvisioner(ElastiCacheService elastiCacheService,
                                     ElastiCacheMemcachedService memcachedService,
                                     ElastiCacheKeyAccess keyAccess, CfnOperationCaller operationCaller) {
        this.elastiCacheService = elastiCacheService;
        this.memcachedService = memcachedService;
        this.keyAccess = keyAccess;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CACHE_CLUSTER, REPLICATION_GROUP, SUBNET_GROUP, USER, USER_GROUP);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return switch (resourceType) {
            case CACHE_CLUSTER -> properties.identifying(id -> findCluster(id.getFirst()) != null);
            case REPLICATION_GROUP -> properties.identifying(id ->
                    elastiCacheService.getReplicationGroup(id.getFirst()) != null);
            case SUBNET_GROUP -> properties.identifying(id ->
                    !elastiCacheService.describeCacheSubnetGroups(id.getFirst()).isEmpty());
            case USER -> properties.identifying(id -> elastiCacheService.getUser(id.getFirst()) != null);
            case USER_GROUP -> properties.identifying(id -> elastiCacheService.getUserGroup(id.getFirst()) != null);
            default -> Optional.empty();
        };
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(REPLICATION_GROUP, Set.of("ReadEndPoint.Addresses.List", "ReadEndPoint.Ports.List"));
    }

    /**
     * The replacements that AWS makes beside those of the create-only properties: an {@code AuthToken} that is added to
     * a replication group, other shards of one unless its update policy says {@code UseOnlineResharding}, and another
     * number of nodes of a cache cluster that names no Availability Zone.
     */
    @Override
    public Map<String, CfnReplacement> conditionalReplacements(String resourceType, JsonNode priorProperties,
                                                               JsonNode properties) {
        return switch (resourceType) {
            case CACHE_CLUSTER -> namesZones(priorProperties) || namesZones(properties)
                    ? Map.of() : Map.of("NumCacheNodes", CfnReplacement.ALWAYS);
            case REPLICATION_GROUP -> {
                Map<String, CfnReplacement> replacements = new HashMap<>(Map.of(
                        "NodeGroupConfiguration", CfnReplacement.CONDITIONAL,
                        "NumNodeGroups", CfnReplacement.CONDITIONAL));
                if (!givesAuthToken(priorProperties) && givesAuthToken(properties)) {
                    replacements.put("AuthToken", CfnReplacement.ALWAYS);
                }
                if (properties.hasNonNull("NodeGroupConfiguration")) {
                    replacements.put("ReplicasPerNodeGroup", CfnReplacement.ALWAYS);
                }
                yield replacements;
            }
            default -> Map.of();
        };
    }

    /** A blank token is none, as for a new group. */
    private static boolean givesAuthToken(JsonNode properties) {
        JsonNode token = properties.path("AuthToken");
        return properties.hasNonNull("AuthToken") && !(token.isString() && token.asString().isBlank());
    }

    private static boolean namesZones(JsonNode properties) {
        return properties.hasNonNull("PreferredAvailabilityZone")
                || properties.hasNonNull("PreferredAvailabilityZones");
    }

    /**
     * Whether the update replaces the cache, which has {@code count} nodes or shards. After a failed update that is not
     * undone the previous properties include what that update only tried to give, so one of the nodes or shards
     * replaces the cache then only if the template asks for another number than the cache has. A token does only if it
     * is not blank once it is resolved.
     */
    private boolean replaces(String resourceType, JsonNode props, ProvisionContext ctx, int count) {
        PropertyChanges changes = ctx.changes(resourceType, props);
        if (changes.requiresReplacement() || ctx.priorProperties() == null) {
            return changes.requiresReplacement();
        }
        Map<String, CfnReplacement> conditional = conditionalReplacements(resourceType, ctx.priorProperties(), props);
        boolean sameCount = ctx.writesAll() && count == declaredCount(resourceType, props, ctx);
        return ctx.valueChanges(resourceType, props).stream()
                .filter(name -> "AuthToken".equals(name) ? authToken(props, ctx) != null : !sameCount)
                .map(name -> conditional.getOrDefault(name, CfnReplacement.NEVER))
                .anyMatch(replacement -> replacement == CfnReplacement.ALWAYS
                        || replacement == CfnReplacement.CONDITIONAL && !reshardsOnline(ctx));
    }

    /** The number of nodes of a cluster, or of shards of a group, that the template asks for. */
    private static int declaredCount(String resourceType, JsonNode props, ProvisionContext ctx) {
        Integer declared = ctx.resolveOptionalInt(props,
                CACHE_CLUSTER.equals(resourceType) ? "NumCacheNodes" : "NumNodeGroups");
        return declared != null ? declared : Math.max(1, nodeGroupConfiguration(props, ctx).size());
    }

    private static boolean reshardsOnline(ProvisionContext ctx) {
        JsonNode policy = ctx.updatePolicy() == null ? null
                : ctx.engine().resolveNodeOmittingNoValue(ctx.updatePolicy());
        return policy != null && JsonNodes.asBoolean(policy.path("UseOnlineResharding"), false);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(SUBNET_GROUP_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(USER_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(USER_GROUP_UPDATE_SNAPSHOT_ATTR);
        switch (r.getResourceType()) {
            case CACHE_CLUSTER -> provisionCacheCluster(r, props, ctx);
            case REPLICATION_GROUP -> provisionReplicationGroup(r, props, ctx);
            case SUBNET_GROUP -> provisionSubnetGroup(r, props, ctx);
            case USER -> provisionUser(r, props, ctx);
            case USER_GROUP -> provisionUserGroup(r, props, ctx);
            default -> throw new IllegalStateException(
                    "ElastiCacheCfnProvisioner cannot provision " + r.getResourceType());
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

    /**
     * Deletes the cache a committed update replaced. {@code UpdateReplacePolicy: Snapshot}: only once its snapshot
     * exists, and a snapshot that cannot be taken keeps it owed its delete, for the engine's retries.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if ("UPDATE_COMPLETE".equals(resource.getStatus())) {
            resource.getAttributes().remove(CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR);
            resource.getAttributes().remove(REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR);
            resource.getAttributes().remove(SUBNET_GROUP_UPDATE_SNAPSHOT_ATTR);
            resource.getAttributes().remove(USER_UPDATE_SNAPSHOT_ATTR);
            resource.getAttributes().remove(USER_GROUP_UPDATE_SNAPSHOT_ATTR);
        }
        boolean snapshot = SNAPSHOT_POLICY.equals(resource.getUpdateReplacePolicy());
        return ReplacementCleanup.complete(resource, (resourceType, physicalId, region) -> {
            if (snapshot) {
                takeFinalSnapshot(resourceType, physicalId);
            }
            delete(resourceType, physicalId, region);
        });
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return MovedTags.recorded(resource) || Stream.of(CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR,
                REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR, SUBNET_GROUP_UPDATE_SNAPSHOT_ATTR, USER_UPDATE_SNAPSHOT_ATTR,
                USER_GROUP_UPDATE_SNAPSHOT_ATTR).anyMatch(resource.getAttributes()::containsKey);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(SUBNET_GROUP_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(USER_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(USER_GROUP_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean retagged = MovedTags.restore(resource, this::tagCalls);
        boolean restored = switch (resource.getResourceType()) {
            case CACHE_CLUSTER -> undoClusterChange(resource);
            case REPLICATION_GROUP -> undoReplicationGroupChange(resource);
            case SUBNET_GROUP -> restore(resource, SUBNET_GROUP_UPDATE_SNAPSHOT_ATTR, SubnetGroupSnapshot.class,
                    snapshot -> elastiCacheService.modifyCacheSubnetGroup(snapshot.name(), snapshot.description(),
                            snapshot.subnetIds()));
            case USER -> restore(resource, USER_UPDATE_SNAPSHOT_ATTR, UserSnapshot.class,
                    snapshot -> elastiCacheService.modifyUser(snapshot.userId(), snapshot.authMode(),
                            snapshot.passwords(), snapshot.accessString(), null, snapshot.engine()));
            case USER_GROUP -> restore(resource, USER_GROUP_UPDATE_SNAPSHOT_ATTR, UserGroupSnapshot.class,
                    snapshot -> elastiCacheService.setUserGroupMembers(snapshot.userGroupId(), snapshot.userIds(),
                            snapshot.engine()));
            default -> false;
        };
        // An update in place records all that it changes of a cache, so one that recorded nothing has nothing to undo.
        return restored || ReplacementCleanup.rollback(resource, this::delete) || retagged
                || CACHE_CLUSTER.equals(resource.getResourceType())
                || REPLICATION_GROUP.equals(resource.getResourceType());
    }

    /** Puts back what the update kept under {@code attribute}, which stays there where that fails, for a retry. */
    private static <T> boolean restore(StackResource resource, String attribute, Class<T> type, Consumer<T> restore) {
        String snapshot = resource.getAttributes().get(attribute);
        if (snapshot == null) {
            return false;
        }
        restore.accept(MAPPER.readValue(snapshot, type));
        resource.getAttributes().remove(attribute);
        return true;
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> elastiCacheService.storedTags(arn),
                keys -> elastiCacheService.removeTagsFromResource(arn, keys, region),
                tags -> elastiCacheService.addTagsToResource(arn, tags, region));
    }

    private void provisionCacheCluster(StackResource r, JsonNode props, ProvisionContext ctx) {
        String engine = ctx.resolveOptional(props, "Engine");
        if (engine == null || engine.isBlank()) {
            throw new AwsException("ValidationException", "Engine is required", 400);
        }
        String nodeType = ctx.resolveOptional(props, "CacheNodeType");
        if (nodeType == null || nodeType.isBlank()) {
            throw new AwsException("ValidationException", "CacheNodeType is required", 400);
        }
        String explicitNodes = ctx.resolveOptional(props, "NumCacheNodes");
        if (explicitNodes == null || explicitNodes.isBlank()) {
            throw new AwsException("ValidationException", "NumCacheNodes is required", 400);
        }
        String explicitName = named(props, "ClusterName", ElastiCacheResourceType.CLUSTER, ctx);
        if (explicitName != null && explicitName.length() > CLUSTER_ID_MAX_LENGTH) {
            throw new AwsException("ValidationException",
                    "ClusterName exceeds maximum length of " + CLUSTER_ID_MAX_LENGTH, 400);
        }
        String subnetGroup = named(props, "CacheSubnetGroupName", ElastiCacheResourceType.SUBNET_GROUP, ctx);
        Integer port = optionalInt(ctx.resolveOptional(props, "Port"));

        CacheCluster prior = ctx.isUpdate() ? findCluster(ctx.priorPhysicalId()) : null;
        // The engine's change decides, as it does for the change set's Replacement: Port, SnapshotArns,
        // SnapshotName, Engine, CacheSubnetGroupName, NetworkType and ClusterName are create-only in the
        // registry. Port is read from the template, not the live cluster: the emulator reports its own
        // host proxy port rather than the requested one. An unnamed cluster gets a fresh generated id.
        boolean createOnlyChanged = prior != null && replaces(CACHE_CLUSTER, props, ctx, prior.getNumCacheNodes());
        if (createOnlyChanged && explicitName != null && explicitName.equals(ctx.priorPhysicalId())) {
            throw new AwsException("InvalidParameterValue", "Updating a create-only property of cache cluster "
                    + explicitName + " requires a new ClusterName", 400);
        }
        String id;
        if (createOnlyChanged && explicitName == null) {
            id = ctx.generatePhysicalName(r.getLogicalId(), CLUSTER_ID_MAX_LENGTH, true);
        } else {
            id = ctx.stablePhysicalName(explicitName, r.getLogicalId(), CLUSTER_ID_MAX_LENGTH, true);
        }

        CacheCluster cluster;
        if (ctx.reusesPriorEntity(id)) {
            cluster = prior != null ? prior : findCluster(id);
            if (cluster == null) {
                LOG.warnv("ElastiCache cache cluster {0} was deleted outside the stack, recreating it", id);
                ctx.requireCreate(r, props);
                cluster = createCluster(id, engine, port, props, ctx);
            } else {
                warnIgnoredClusterChanges(id, cluster, props, ctx);
                updateCluster(r, id, cluster, props, ctx);
            }
        } else {
            requireDisplacedSnapshot(r, ctx);
            ctx.requireCreate(r, props, prior != null);
            cluster = createCluster(id, engine, port, props, ctx);
        }

        r.setPhysicalId(id);
        putEndpointAttributes(r, cluster);
    }

    /**
     * Changes the security groups of a cache cluster and its tags. A template that drops the groups leaves it with none
     * of its own, as one created without. The groups it had are kept on the resource, for a failed update.
     */
    private void updateCluster(StackResource r, String id, CacheCluster cluster, JsonNode props, ProvisionContext ctx) {
        JsonNode written = ctx.written(CACHE_CLUSTER, props);
        boolean dropped = ctx.changes(CACHE_CLUSTER, props).dropped().contains(VPC_SECURITY_GROUP_IDS);
        ClusterSecurityGroups held = new ClusterSecurityGroups(id, List.copyOf(cluster.getSecurityGroupIds()));
        List<String> groupIds = changed(held.securityGroupIds(), dropped || written.hasNonNull(VPC_SECURITY_GROUP_IDS)
                ? ctx.resolveStringList(written, VPC_SECURITY_GROUP_IDS) : null);
        ClusterSecurityGroups wanted = groupIds == null ? null : new ClusterSecurityGroups(id, groupIds);
        if (wanted != null) {
            ctx.requireUpdateCall(r, MODIFY_CACHE_CLUSTER, wanted.request());
            ctx.undoneBy(r, MODIFY_CACHE_CLUSTER, held.request());
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoClusterChange(r), () -> {
            if (wanted != null) {
                r.getAttributes().put(CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(held));
                modify(wanted);
            }
            MovedTags.move(r, props, ctx, cluster.getArn(), this::tagCalls);
        }, () -> wanted == null);
    }

    private void modify(ClusterSecurityGroups groups) {
        if (elastiCacheService.findCacheClusters(groups.clusterId()).isEmpty()) {
            memcachedService.setSecurityGroups(groups.clusterId(), groups.securityGroupIds());
        } else {
            elastiCacheService.setCacheClusterSecurityGroups(groups.clusterId(), groups.securityGroupIds());
        }
    }

    /** Puts back what the update of a cache cluster replaced; false when it recorded nothing. */
    private boolean undoClusterChange(StackResource resource) {
        String recorded = resource.getAttributes().get(CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR);
        if (recorded == null) {
            return false;
        }
        modify(MAPPER.readValue(recorded, ClusterSecurityGroups.class));
        resource.getAttributes().remove(CACHE_CLUSTER_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private static void warnUnsupportedProperties(String kind, String id, JsonNode props, List<String> names) {
        for (String name : names) {
            if (props.hasNonNull(name)) {
                LOG.warnv("ElastiCache {0} {1}: {2} is accepted and ignored", kind, id, name);
            }
        }
    }

    private void warnIgnoredClusterChanges(String id, CacheCluster cluster, JsonNode props, ProvisionContext ctx) {
        List<String> changed = new ArrayList<>();
        String nodeType = ctx.resolveOptional(props, "CacheNodeType");
        if (nodeType != null && !nodeType.equals(cluster.getCacheNodeType())) {
            changed.add("CacheNodeType");
        }
        String nodes = ctx.resolveOptional(props, "NumCacheNodes");
        if (nodes != null && Integer.parseInt(nodes) != cluster.getNumCacheNodes()) {
            changed.add("NumCacheNodes");
        }
        String version = ctx.resolveOptional(props, "EngineVersion");
        if (version != null && !version.equals(cluster.getEngineVersion())) {
            changed.add("EngineVersion");
        }
        String parameterGroup = ctx.resolveOptional(props, "CacheParameterGroupName");
        if (parameterGroup != null && !parameterGroup.equals(cluster.getCacheParameterGroupName())) {
            changed.add("CacheParameterGroupName");
        }
        Boolean autoMinorVersionUpgrade = ctx.resolveOptionalBoolean(props, "AutoMinorVersionUpgrade");
        if (autoMinorVersionUpgrade != null && autoMinorVersionUpgrade != cluster.isAutoMinorVersionUpgrade()) {
            changed.add("AutoMinorVersionUpgrade");
        }
        // Memcached has no TLS here, so the flag is not stored and cannot differ from the live cluster
        Boolean transitEncryption = ctx.resolveOptionalBoolean(props, "TransitEncryptionEnabled");
        if (transitEncryption != null && !"memcached".equalsIgnoreCase(cluster.getEngine())
                && transitEncryption != cluster.isEncryptedInTransit()) {
            changed.add("TransitEncryptionEnabled");
        }
        String topic = ctx.resolveOptional(props, "NotificationTopicArn");
        if (topic != null && !topic.equals(cluster.getNotificationTopicArn())) {
            changed.add("NotificationTopicArn");
        }
        // Memcached keeps no log delivery, so a template's list cannot differ from the live cluster
        List<LogDeliveryConfiguration> logDelivery = logDeliveryConfigurations(props, ctx);
        if (logDelivery != null && !"memcached".equalsIgnoreCase(cluster.getEngine())
                && !sameDestinations(logDelivery, cluster.getLogDeliveryConfigurations())) {
            changed.add("LogDeliveryConfigurations");
        }
        List<String> zones = ctx.resolveStringList(props, "PreferredAvailabilityZones");
        if (!zones.isEmpty() && !sameZones(zones, cluster)) {
            changed.add("PreferredAvailabilityZones");
        }
        if (!changed.isEmpty()) {
            LOG.warnv("ElastiCache cache cluster {0}: in-place modification is not supported, changes to {1} "
                    + "are ignored", id, String.join(", ", changed));
        }
    }

    /** The zones as the cluster has its nodes in them: AWS does not care in which order a template lists them. */
    private static boolean sameZones(List<String> zones, CacheCluster cluster) {
        List<String> live = cluster.getNodeAvailabilityZones().isEmpty()
                ? Collections.nCopies(Math.max(1, cluster.getNumCacheNodes()),
                        Objects.requireNonNullElse(cluster.getPreferredAvailabilityZone(), ""))
                : cluster.getNodeAvailabilityZones();
        return zones.stream().sorted().toList().equals(live.stream().sorted().toList());
    }

    private CacheCluster createCluster(String id, String engine, Integer port, JsonNode props,
                                       ProvisionContext ctx) {
        warnUnsupportedProperties("cache cluster", id, props, UNSUPPORTED_CLUSTER_PROPERTIES);
        List<String> securityGroupIds = ctx.resolveStringList(props, VPC_SECURITY_GROUP_IDS);
        ElastiCacheService.CreateCacheClusterRequest request = new ElastiCacheService.CreateCacheClusterRequest(
                id,
                engine,
                ctx.resolveOptional(props, "EngineVersion"),
                ctx.resolveOptional(props, "CacheNodeType"),
                optionalInt(ctx.resolveOptional(props, "NumCacheNodes")),
                port,
                AuthMode.NO_AUTH,
                null,
                named(props, "CacheParameterGroupName", ElastiCacheResourceType.PARAMETER_GROUP, ctx),
                named(props, "CacheSubnetGroupName", ElastiCacheResourceType.SUBNET_GROUP, ctx),
                optionalInt(ctx.resolveOptional(props, "SnapshotRetentionLimit")),
                ctx.resolveOptional(props, "SnapshotWindow"),
                ctx.resolveOptional(props, "PreferredMaintenanceWindow"),
                ctx.resolveOptional(props, "PreferredAvailabilityZone"),
                securityGroupIds.isEmpty() ? null : securityGroupIds,
                ctx.resolveOptional(props, "NetworkType"),
                ctx.resolveOptional(props, "IpDiscovery"),
                null,
                ctx.region(),
                ctx.resolveTags(props, "Tags"),
                ctx.resolveOptionalBoolean(props, "AutoMinorVersionUpgrade"),
                ctx.resolveOptionalBoolean(props, "TransitEncryptionEnabled"),
                ctx.resolveOptional(props, "NotificationTopicArn"),
                logDeliveryConfigurations(props, ctx),
                ctx.resolveOptional(props, "AZMode"),
                ctx.resolveStringList(props, "PreferredAvailabilityZones"),
                named(props, "SnapshotName", ElastiCacheResourceType.SNAPSHOT, ctx),
                ctx.resolveStringList(props, "SnapshotArns"));
        return "memcached".equalsIgnoreCase(engine)
                ? memcachedService.createCacheCluster(request)
                : elastiCacheService.createCacheCluster(request);
    }

    private void putEndpointAttributes(StackResource r, CacheCluster cluster) {
        r.getAttributes().remove("RedisEndpoint.Address");
        r.getAttributes().remove("RedisEndpoint.Port");
        r.getAttributes().remove("ConfigurationEndpoint.Address");
        r.getAttributes().remove("ConfigurationEndpoint.Port");
        Endpoint endpoint = cluster.getConfigurationEndpoint();
        if (endpoint == null) {
            return;
        }
        // CloudFormation exposes a memcached cluster through ConfigurationEndpoint and a
        // redis or valkey one through RedisEndpoint.
        String prefix = "memcached".equalsIgnoreCase(cluster.getEngine())
                ? "ConfigurationEndpoint" : "RedisEndpoint";
        r.getAttributes().put(prefix + ".Address", endpoint.address());
        r.getAttributes().put(prefix + ".Port", String.valueOf(endpoint.port()));
    }

    private String named(JsonNode props, String property, ElastiCacheResourceType type, ProvisionContext ctx) {
        return StoredNames.elastiCache(elastiCacheService, type, ctx.resolveOptional(props, property), ctx.engine());
    }

    private CacheCluster findCluster(String clusterId) {
        if (clusterId == null || clusterId.isBlank()) {
            return null;
        }
        List<CacheCluster> found = elastiCacheService.findCacheClusters(clusterId);
        if (!found.isEmpty()) {
            return found.getFirst();
        }
        return CfnLookups.findOrNull("cache cluster", clusterId,
                () -> memcachedService.getCacheCluster(clusterId), "CacheClusterNotFound");
    }

    private void provisionReplicationGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String description = ctx.resolveOptional(props, "ReplicationGroupDescription");
        if (description == null || description.isBlank()) {
            throw new AwsException("ValidationException", "ReplicationGroupDescription is required", 400);
        }
        String explicitId = named(props, "ReplicationGroupId", ElastiCacheResourceType.REPLICATION_GROUP, ctx);
        if (explicitId != null && explicitId.length() > REPLICATION_GROUP_ID_MAX_LENGTH) {
            throw new AwsException("ValidationException",
                    "ReplicationGroupId exceeds maximum length of " + REPLICATION_GROUP_ID_MAX_LENGTH, 400);
        }

        ReplicationGroup prior = ctx.isUpdate() ? findReplicationGroup(ctx.priorPhysicalId()) : null;
        // As for a cache cluster: a create-only change replaces the group, which needs a new id.
        boolean createOnlyChanged = prior != null && replaces(REPLICATION_GROUP, props, ctx, prior.getNumNodeGroups());
        if (createOnlyChanged && explicitId != null && explicitId.equals(ctx.priorPhysicalId())) {
            throw new AwsException("InvalidParameterValue", "Updating a create-only property of replication group "
                    + explicitId + " requires a new ReplicationGroupId", 400);
        }
        String id = createOnlyChanged && explicitId == null
                ? ctx.generatePhysicalName(r.getLogicalId(), REPLICATION_GROUP_ID_MAX_LENGTH, true)
                : ctx.stablePhysicalName(explicitId, r.getLogicalId(), REPLICATION_GROUP_ID_MAX_LENGTH, true);

        ReplicationGroup group;
        if (ctx.reusesPriorEntity(id)) {
            group = prior != null ? prior : findReplicationGroup(id);
            if (group == null) {
                LOG.warnv("ElastiCache replication group {0} was deleted outside the stack, recreating it", id);
                ctx.requireCreate(r, props);
                group = createReplicationGroup(id, description, props, ctx);
            } else {
                warnIgnoredReplicationGroupChanges(id, group, description, props, ctx);
                group = updateReplicationGroup(r, group, props, ctx);
            }
        } else {
            requireDisplacedSnapshot(r, ctx);
            ctx.requireCreate(r, props, prior != null);
            group = createReplicationGroup(id, description, props, ctx);
        }

        r.setPhysicalId(id);
        putReplicationGroupEndpointAttributes(r, group);
    }

    /** The token of the template, null where it has none or a blank one. */
    private static String authToken(JsonNode props, ProvisionContext ctx) {
        String token = ctx.resolveOptional(props, "AuthToken");
        return token == null || token.isBlank() ? null : token;
    }

    /**
     * Applies what ModifyReplicationGroup changes in place, and NumCacheClusters by a replica count where cluster mode
     * is disabled. What the update leaves is not written again, as it may have been changed outside the stack since,
     * and one the template drops goes back to what a created group has. What puts it all back is kept on the resource,
     * for a failed update.
     */
    private ReplicationGroup updateReplicationGroup(StackResource r, ReplicationGroup group, JsonNode props,
                                                    ProvisionContext ctx) {
        ReplicationGroupChange change = replicationGroupChange(group, props, ctx);
        ReplicationGroupChange undo = change.undo(group);
        requireChange(r, change, group.getNumCacheClusters(), ctx::requireUpdateCall);
        requireChange(r, undo, change.numCacheClusters(), ctx::undoneBy);
        if (!change.isEmpty()) {
            r.getAttributes().put(REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(undo));
        }
        // The service checks the whole request before it changes the group, so one it refuses needs no undo.
        ReplicationGroup modified = modify(change, change.rotation(), group);
        ReplicationGroup[] updated = {modified};
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoReplicationGroupChange(r), () -> {
            updated[0] = changeReplicas(change, modified);
            MovedTags.move(r, props, ctx, modified.getArn(), this::tagCalls);
        });
        return updated[0];
    }

    private static ReplicationGroupChange replicationGroupChange(ReplicationGroup group, JsonNode props,
                                                                 ProvisionContext ctx) {
        JsonNode written = ctx.written(REPLICATION_GROUP, props);
        Set<String> dropped = ctx.changes(REPLICATION_GROUP, props).dropped();
        Boolean encrypts = changed(group.isEncryptedInTransit(), dropped.contains("TransitEncryptionEnabled")
                ? Boolean.FALSE : ctx.resolveOptionalBoolean(written, "TransitEncryptionEnabled"));
        String mode = dropped.contains("TransitEncryptionMode")
                ? group.isEncryptedInTransit() ? "required" : null
                : ctx.resolveOptional(written, "TransitEncryptionMode");
        String window = dropped.contains("PreferredMaintenanceWindow") ? BackupWindows.DEFAULT_MAINTENANCE_WINDOW
                : ctx.resolveOptionalWritten(written, "PreferredMaintenanceWindow");
        // An empty topic written into the template takes the topic off.
        String topic = dropped.contains("NotificationTopicArn") ? ""
                : ctx.resolveOptionalWritten(written, "NotificationTopicArn");
        ReplicationGroupSettings settings = new ReplicationGroupSettings(null, null,
                changed(group.getSnapshotRetentionLimit(), dropped.contains("SnapshotRetentionLimit")
                        ? Integer.valueOf(0) : ctx.resolveOptionalInt(written, "SnapshotRetentionLimit")),
                changed(group.getSnapshotWindow(), dropped.contains("SnapshotWindow")
                        ? ReplicationGroupSettings.DEFAULT_SNAPSHOT_WINDOW
                        : ctx.resolveOptional(written, "SnapshotWindow")),
                changed(transitEncryptionMode(group), mode), encrypts,
                changed(group.isAutoMinorVersionUpgrade(), dropped.contains("AutoMinorVersionUpgrade") ? Boolean.TRUE
                        : ctx.resolveOptionalBoolean(written, "AutoMinorVersionUpgrade")),
                changed(group.getPreferredMaintenanceWindow(), window == null ? null : BackupWindows.lowerCase(window)),
                changed(Objects.requireNonNullElse(group.getNotificationTopicArn(), ""), topic),
                changed(group.getIpDiscovery(), dropped.contains("IpDiscovery") ? "ipv4"
                        : ctx.resolveOptionalWritten(written, "IpDiscovery")),
                null);
        List<LogDeliveryConfiguration> logDelivery = dropped.contains("LogDeliveryConfigurations") ? List.of()
                : logDeliveryConfigurations(written, ctx);
        if (logDelivery != null && sameDestinations(logDelivery, group.getLogDeliveryConfigurations())) {
            logDelivery = null;
        }
        List<String> securityGroupIds = changed(group.getSecurityGroupIds(),
                written.hasNonNull("SecurityGroupIds") || dropped.contains("SecurityGroupIds")
                        ? ctx.resolveStringList(written, "SecurityGroupIds") : null);
        List<String> held = List.copyOf(group.getUserGroupIds());
        // The service stores user group ids in lowercase.
        List<String> userGroupIds = written.hasNonNull(USER_GROUP_IDS) || dropped.contains(USER_GROUP_IDS)
                ? ctx.resolveStringList(written, USER_GROUP_IDS).stream().map(id -> id.toLowerCase(Locale.ROOT))
                        .toList()
                : held;
        Integer clusters = group.isClusterEnabled() ? null
                : changed(group.getNumCacheClusters(), ctx.resolveOptionalInt(written, NUM_CACHE_CLUSTERS));
        String token = changed(group.getAuthToken(), authToken(written, ctx));
        return new ReplicationGroupChange(group.getReplicationGroupId(), without(userGroupIds, held),
                without(held, userGroupIds), settings, securityGroupIds, logDelivery, clusters,
                token == null ? null : new AuthTokens(token, group.getAuthToken()));
    }

    /** The {@code wanted} value, or null where the template gives none or the group has it. */
    private static <T> T changed(T held, T wanted) {
        return Objects.equals(held, wanted) ? null : wanted;
    }

    private static List<String> without(List<String> ids, List<String> others) {
        return ids.stream().filter(id -> !others.contains(id)).distinct().toList();
    }

    /** The mode in effect: AWS applies {@code required} to an encrypted group that names none. */
    private static String transitEncryptionMode(ReplicationGroup group) {
        return switch (group.transitEncryption()) {
            case NONE -> null;
            case PREFERRED -> "preferred";
            case REQUIRED -> "required";
        };
    }

    private ReplicationGroup modify(ReplicationGroupChange change, AuthTokenUpdate token, ReplicationGroup group) {
        return !change.modifies() ? group : elastiCacheService.modifyReplicationGroup(change.groupId(),
                change.userGroupIdsToAdd().isEmpty() ? null : change.userGroupIdsToAdd(),
                change.userGroupIdsToRemove().isEmpty() ? null : change.userGroupIdsToRemove(), false, token,
                change.settings(), change.securityGroupIds(), change.logDeliveryConfigurations());
    }

    private ReplicationGroup changeReplicas(ReplicationGroupChange change, ReplicationGroup group) {
        Integer clusters = change.numCacheClusters();
        return clusters == null || clusters == group.getNumCacheClusters() ? group
                : elastiCacheService.changeReplicaCount(change.groupId(), clusters - 1, true,
                        clusters > group.getNumCacheClusters());
    }

    /** Puts back what the update of a replication group replaced; false when it recorded nothing. */
    private boolean undoReplicationGroupChange(StackResource resource) {
        String recorded = resource.getAttributes().get(REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR);
        if (recorded == null) {
            return false;
        }
        ReplicationGroupChange undo = MAPPER.readValue(recorded, ReplicationGroupChange.class);
        if (undo.authTokens() != null) {
            elastiCacheService.restoreAuthTokens(undo.groupId(), undo.authTokens().newest(),
                    undo.authTokens().before());
        }
        changeReplicas(undo, modify(undo, AuthTokenUpdate.NONE,
                elastiCacheService.getReplicationGroup(undo.groupId())));
        resource.getAttributes().remove(REPLICATION_GROUP_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /** How a request that a change makes is asked for. */
    private interface Requirement {
        void of(StackResource resource, String operation, JsonNode request);
    }

    /** Asks for the requests of {@code change} to a group that has {@code numCacheClusters} nodes. */
    private static void requireChange(StackResource r, ReplicationGroupChange change, Integer numCacheClusters,
                                      Requirement required) {
        if (change.modifies()) {
            required.of(r, MODIFY_REPLICATION_GROUP, change.request());
        }
        if (change.numCacheClusters() != null) {
            boolean increase = change.numCacheClusters() > numCacheClusters;
            required.of(r, increase ? "elasticache:IncreaseReplicaCount" : "elasticache:DecreaseReplicaCount",
                    MAPPER.createObjectNode().put("ReplicationGroupId", change.groupId())
                            .put("NewReplicaCount", change.numCacheClusters() - 1).put("ApplyImmediately", true));
        }
    }

    /**
     * The CloudFormation LogDeliveryConfigurations list as the service takes it, each entry still unsettled;
     * null when the template does not carry one, as when a condition drops it.
     */
    private static List<LogDeliveryConfiguration> logDeliveryConfigurations(JsonNode props, ProvisionContext ctx) {
        if (!props.hasNonNull("LogDeliveryConfigurations")) {
            return null;
        }
        JsonNode entries = ctx.engine().resolveNode(props.get("LogDeliveryConfigurations"));
        if (entries == null || !entries.isArray()) {
            return null;
        }
        List<LogDeliveryConfiguration> configurations = new ArrayList<>();
        for (JsonNode entry : entries) {
            JsonNode details = entry.path("DestinationDetails");
            configurations.add(new LogDeliveryConfiguration(
                    text(entry, "LogType"),
                    text(entry, "DestinationType"),
                    text(details.path("CloudWatchLogsDetails"), "LogGroup"),
                    text(details.path("KinesisFirehoseDetails"), "DeliveryStream"),
                    text(entry, "LogFormat"),
                    "active", null));
        }
        return configurations;
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? JsonNodes.asText(node.get(field)) : null;
    }

    /** A configuration as it was asked for, so a settled error status is judged afresh when it is applied. */
    private static LogDeliveryConfiguration requested(LogDeliveryConfiguration configuration) {
        return new LogDeliveryConfiguration(configuration.logType(), configuration.destinationType(),
                configuration.logGroup(), configuration.deliveryStream(), configuration.logFormat(), "active", null);
    }

    private static boolean sameDestinations(List<LogDeliveryConfiguration> wanted,
                                            List<LogDeliveryConfiguration> stored) {
        Set<LogDeliveryConfiguration> storedAsRequested = new HashSet<>();
        stored.forEach(c -> storedAsRequested.add(requested(c)));
        Set<LogDeliveryConfiguration> wantedAsRequested = new HashSet<>();
        wanted.forEach(c -> wantedAsRequested.add(requested(c)));
        return storedAsRequested.equals(wantedAsRequested);
    }

    private static void warnIgnoredReplicationGroupChanges(String id, ReplicationGroup group, String description,
                                                           JsonNode props, ProvisionContext ctx) {
        List<String> changed = new ArrayList<>();
        if (!description.equals(group.getDescription())) {
            changed.add("ReplicationGroupDescription");
        }
        String nodeType = ctx.resolveOptional(props, "CacheNodeType");
        if (nodeType != null && !nodeType.equals(group.getCacheNodeType())) {
            changed.add("CacheNodeType");
        }
        String version = ctx.resolveOptional(props, "EngineVersion");
        if (version != null && !version.equals(group.getEngineVersion())) {
            changed.add("EngineVersion");
        }
        if (ctx.priorProperties() != null) {
            boolean keepsToken = group.getAuthToken() != null && authToken(props, ctx) == null;
            ctx.valueChanges(REPLICATION_GROUP, props).stream()
                    .filter(name -> !APPLIED_REPLICATION_GROUP_PROPERTIES.contains(name)
                            || keepsToken && "AuthToken".equals(name))
                    .filter(name -> !props.hasNonNull(name) || !COMPARED_REPLICATION_GROUP_PROPERTIES.contains(name)
                            && (group.isClusterEnabled() || !NUM_CACHE_CLUSTERS.equals(name)))
                    .forEach(changed::add);
        }
        if (!changed.isEmpty()) {
            LOG.warnv("ElastiCache replication group {0}: in-place modification is not supported, changes to {1} "
                    + "are ignored", id, String.join(", ", changed));
        }
    }

    private ReplicationGroup createReplicationGroup(String id, String description, JsonNode props,
                                                    ProvisionContext ctx) {
        warnUnsupportedProperties("replication group", id, props, UNSUPPORTED_REPLICATION_GROUP_PROPERTIES);
        String key = ctx.resolveOptional(props, "KmsKeyId");
        keyAccess.require("CreateReplicationGroup", operationCaller.caller(ctx.region()), key,
                ElastiCacheResourceType.REPLICATION_GROUP, id, ctx.region());
        String authToken = authToken(props, ctx);
        List<String> userGroupIds = ctx.resolveStringList(props, "UserGroupIds");
        List<String> securityGroupIds = ctx.resolveStringList(props, "SecurityGroupIds");
        ReplicationGroupSettings settings = new ReplicationGroupSettings(
                ctx.resolveOptionalBoolean(props, "AtRestEncryptionEnabled"),
                key,
                ctx.resolveOptionalInt(props, "SnapshotRetentionLimit"),
                ctx.resolveOptional(props, "SnapshotWindow"),
                ctx.resolveOptional(props, "TransitEncryptionMode"),
                ctx.resolveOptionalBoolean(props, "TransitEncryptionEnabled"),
                ctx.resolveOptionalBoolean(props, "AutoMinorVersionUpgrade"),
                ctx.resolveOptionalWritten(props, "PreferredMaintenanceWindow"),
                ctx.resolveOptionalWritten(props, "NotificationTopicArn"),
                ctx.resolveOptionalWritten(props, "IpDiscovery"),
                ctx.resolveOptionalWritten(props, "NetworkType"));
        List<LogDeliveryConfiguration> logDelivery = logDeliveryConfigurations(props, ctx);
        ElastiCacheService.CreateReplicationGroupRequest request = new ElastiCacheService.CreateReplicationGroupRequest(
                id,
                description,
                authToken != null ? AuthMode.PASSWORD : AuthMode.NO_AUTH,
                authToken,
                ctx.region(),
                ctx.resolveOptional(props, "Engine"),
                ctx.resolveOptional(props, "EngineVersion"),
                ctx.resolveOptional(props, "CacheNodeType"),
                named(props, "CacheParameterGroupName", ElastiCacheResourceType.PARAMETER_GROUP, ctx),
                named(props, "CacheSubnetGroupName", ElastiCacheResourceType.SUBNET_GROUP, ctx),
                ctx.resolveOptional(props, "ClusterMode"),
                ctx.resolveOptionalInt(props, "NumNodeGroups"),
                ctx.resolveOptionalInt(props, "ReplicasPerNodeGroup"),
                ctx.resolveOptionalInt(props, "NumCacheClusters"),
                ctx.resolveOptionalBoolean(props, "AutomaticFailoverEnabled"),
                ctx.resolveOptionalBoolean(props, "MultiAZEnabled"),
                ctx.resolveOptionalInt(props, "Port"),
                settings,
                ctx.resolveTags(props, "Tags"),
                userGroupIds.isEmpty() ? null : userGroupIds,
                securityGroupIds.isEmpty() ? null : securityGroupIds,
                logDelivery == null ? List.of() : logDelivery,
                ctx.resolveOptionalBoolean(props, "DataTieringEnabled"),
                ctx.resolveStringList(props, "PreferredCacheClusterAZs"),
                nodeGroupConfiguration(props, ctx));
        String snapshotName = named(props, "SnapshotName", ElastiCacheResourceType.SNAPSHOT, ctx);
        if (snapshotName != null && !snapshotName.isBlank()) {
            return elastiCacheService.createReplicationGroupFromSnapshot(request, snapshotName);
        }
        List<String> snapshotArns = ctx.resolveStringList(props, "SnapshotArns");
        return snapshotArns.isEmpty()
                ? elastiCacheService.createReplicationGroup(request)
                : elastiCacheService.createReplicationGroupFromSnapshotArns(request, snapshotArns);
    }

    /**
     * The CloudFormation NodeGroupConfiguration list as the service takes it, each entry still unsettled;
     * empty when the template does not carry one, as when a condition drops it. A ReplicaCount that is not
     * a number reaches the service as -1, which its range check refuses.
     */
    private static List<ElastiCacheService.NodeGroupConfiguration> nodeGroupConfiguration(JsonNode props,
                                                                                         ProvisionContext ctx) {
        if (!props.hasNonNull("NodeGroupConfiguration")) {
            return List.of();
        }
        JsonNode entries = ctx.engine().resolveNode(props.get("NodeGroupConfiguration"));
        if (entries == null || !entries.isArray()) {
            return List.of();
        }
        List<ElastiCacheService.NodeGroupConfiguration> nodeGroups = new ArrayList<>();
        for (JsonNode entry : entries) {
            List<String> replicaZones = new ArrayList<>();
            for (JsonNode zone : entry.path("ReplicaAvailabilityZones")) {
                replicaZones.add(JsonNodes.asText(zone));
            }
            nodeGroups.add(new ElastiCacheService.NodeGroupConfiguration(
                    text(entry, "NodeGroupId"),
                    text(entry, "Slots"),
                    entry.hasNonNull("ReplicaCount") ? JsonNodes.asInt(entry.get("ReplicaCount"), -1) : null,
                    text(entry, "PrimaryAvailabilityZone"),
                    replicaZones));
        }
        return nodeGroups;
    }

    /**
     * Sets the endpoint attributes AWS exposes for the group's mode: a cluster-mode group answers on its
     * ConfigurationEndPoint, any other on its primary and reader endpoints and one read endpoint per node.
     */
    private void putReplicationGroupEndpointAttributes(StackResource r, ReplicationGroup group) {
        REPLICATION_GROUP_ENDPOINT_ATTRIBUTES.forEach(r.getAttributes()::remove);
        Endpoint endpoint = group.getConfigurationEndpoint();
        if (endpoint == null) {
            return;
        }
        String port = String.valueOf(endpoint.port());
        if (group.isClusterEnabled()) {
            r.getAttributes().put("ConfigurationEndPoint.Address", endpoint.address());
            r.getAttributes().put("ConfigurationEndPoint.Port", port);
            return;
        }
        r.getAttributes().put("PrimaryEndPoint.Address", endpoint.address());
        r.getAttributes().put("PrimaryEndPoint.Port", port);
        r.getAttributes().put("ReaderEndPoint.Address", endpoint.address());
        r.getAttributes().put("ReaderEndPoint.Port", port);
        List<String> addresses = new ArrayList<>();
        List<String> ports = new ArrayList<>();
        for (ElastiCacheService.MemberCacheCluster member : elastiCacheService.memberCacheClusters(group)) {
            addresses.add(endpoint.address());
            ports.add(String.valueOf(member.port()));
        }
        r.getAttributes().put("ReadEndPoint.Addresses", String.join(",", addresses));
        r.getAttributes().put("ReadEndPoint.Ports", String.join(",", ports));
        try {
            r.getAttributes().put("ReadEndPoint.Addresses.List", MAPPER.writeValueAsString(addresses));
            r.getAttributes().put("ReadEndPoint.Ports.List", MAPPER.writeValueAsString(ports));
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private ReplicationGroup findReplicationGroup(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            return null;
        }
        return CfnLookups.findOrNull("replication group", groupId,
                () -> elastiCacheService.getReplicationGroup(groupId), "ReplicationGroupNotFoundFault");
    }

    private void provisionSubnetGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String description = ctx.resolveOptional(props, "Description");
        if (description == null || description.isBlank()) {
            throw new AwsException("ValidationException", "Description is required", 400);
        }
        String explicitName = named(props, "CacheSubnetGroupName", ElastiCacheResourceType.SUBNET_GROUP, ctx);
        if (explicitName != null && explicitName.length() > SUBNET_GROUP_NAME_MAX_LENGTH) {
            throw new AwsException("ValidationException",
                    "CacheSubnetGroupName exceeds maximum length of " + SUBNET_GROUP_NAME_MAX_LENGTH, 400);
        }
        NamedChange change = ctx.changes(SUBNET_GROUP, props, explicitName, r.getLogicalId(),
                SUBNET_GROUP_NAME_MAX_LENGTH, true, UnaryOperator.identity());
        String id = change.name();
        List<String> subnetIds = ctx.resolveStringList(props, "SubnetIds");

        CacheSubnetGroup group;
        if (ctx.isUpdate() && !change.replaces()) {
            List<CacheSubnetGroup> existing = elastiCacheService.describeCacheSubnetGroups(id);
            if (!existing.isEmpty() && !ctx.changesTagsAlone(r)) {
                CacheSubnetGroup prior = existing.getFirst();
                SubnetGroupSnapshot snapshot = new SubnetGroupSnapshot(
                        prior.getName(),
                        prior.getDescription(),
                        new ArrayList<>(prior.getSubnetAvailabilityZones().keySet()));
                r.getAttributes().put(SUBNET_GROUP_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(snapshot));
            }
            // What the update leaves is not written again: it may have been changed outside the stack since.
            group = elastiCacheService.modifyCacheSubnetGroup(id,
                    ctx.leaves(SUBNET_GROUP, props, "Description") ? null : description,
                    ctx.leaves(SUBNET_GROUP, props, "SubnetIds") ? null : subnetIds);
            MovedTags.move(r, props, ctx, AwsArnUtils.Arn.of("elasticache", ctx.region(), ctx.accountId(),
                    ElastiCacheResourceType.SUBNET_GROUP.prefix() + id).toString(), this::tagCalls);
        } else {
            group = elastiCacheService.createCacheSubnetGroup(id, description, subnetIds,
                    ctx.resolveTags(props, "Tags"));
        }
        r.setPhysicalId(group.getName());
    }

    private void provisionUser(StackResource r, JsonNode props, ProvisionContext ctx) {
        String userId = named(props, "UserId", ElastiCacheResourceType.USER, ctx);
        String userName = ctx.resolveOptional(props, "UserName");
        String engine = ctx.resolveOptional(props, "Engine");
        if (userId == null || userId.isBlank() || userName == null || userName.isBlank()
                || engine == null || engine.isBlank()) {
            throw new AwsException("ValidationException", "UserId, UserName and Engine are required", 400);
        }
        String accessString = ctx.resolveOptional(props, "AccessString");
        UserAuthentication auth = resolveAuthentication(props, ctx);

        // UserName is create-only; the engine refuses its change under the same UserId.
        NamedChange change = ctx.changes(USER, props, userId, r.getLogicalId(), 0, false,
                UnaryOperator.identity());
        userId = change.name();
        ElastiCacheUser user;
        if (ctx.isUpdate() && !change.replaces()) {
            ElastiCacheUser existing = elastiCacheService.getUser(userId);
            // The stored user is checked too, for an update where the engine had no prior values to compare.
            if (!userName.equals(existing.getUserName())) {
                throw CfnExceptions.customNamedReplacement(userId);
            }
            UserSnapshot snapshot = new UserSnapshot(
                    existing.getUserId(),
                    existing.getAuthMode(),
                    existing.getPasswords(),
                    existing.getAccessString(),
                    existing.getEngine());
            if (!ctx.changesTagsAlone(r)) {
                r.getAttributes().put(USER_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(snapshot));
            }
            // What the update leaves is not written again: it may have been changed outside the stack since.
            boolean authenticates = auth != null
                    && !ctx.leaves(USER, props, "AuthenticationMode", "Passwords", "NoPasswordRequired");
            user = elastiCacheService.modifyUser(userId,
                    authenticates ? auth.mode() : null,
                    authenticates ? auth.passwords() : null,
                    ctx.leaves(USER, props, "AccessString") ? null : accessString, null,
                    ctx.leaves(USER, props, "Engine") ? null : engine);
            MovedTags.move(r, props, ctx, user.getArn(), this::tagCalls);
        } else {
            AuthMode mode = auth != null ? auth.mode() : AuthMode.NO_AUTH;
            user = elastiCacheService.createUser(userId, userName, mode,
                    auth != null ? auth.passwords() : List.of(), accessString, engine,
                    ctx.resolveTags(props, "Tags"));
        }
        r.setPhysicalId(user.getUserId());
        r.getAttributes().put("Arn", user.getArn());
        r.getAttributes().put("Status", user.getStatus());
    }

    private void provisionUserGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String groupId = ctx.resolveOptional(props, "UserGroupId");
        String engine = ctx.resolveOptional(props, "Engine");
        if (groupId == null || groupId.isBlank() || engine == null || engine.isBlank()) {
            throw new AwsException("ValidationException", "UserGroupId and Engine are required", 400);
        }
        if (!props.hasNonNull("UserIds")) {
            throw new AwsException("ValidationException", "UserIds is required", 400);
        }
        // The service stores the id in lowercase, so the prior physical id only matches in that form.
        groupId = groupId.toLowerCase(Locale.ROOT);
        List<String> userIds = ctx.resolveStringList(props, "UserIds").stream()
                .map(id -> StoredNames.elastiCache(elastiCacheService, ElastiCacheResourceType.USER,
                        id, ctx.engine())).toList();

        // The service stores the id in lowercase, so the prior physical id only matches in that form.
        NamedChange change = ctx.changes(USER_GROUP, props, groupId, r.getLogicalId(), 0, true,
                s -> s.toLowerCase(Locale.ROOT));
        groupId = change.name();
        ElastiCacheUserGroup group;
        if (ctx.isUpdate() && !change.replaces()) {
            ElastiCacheUserGroup existing = elastiCacheService.getUserGroup(groupId);
            UserGroupSnapshot snapshot = new UserGroupSnapshot(
                    existing.getUserGroupId(),
                    existing.getEngine(),
                    new ArrayList<>(existing.getUserIds()));
            if (!ctx.changesTagsAlone(r)) {
                r.getAttributes().put(USER_GROUP_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(snapshot));
            }
            // What the update leaves keeps the value the group has: it may have been changed outside the stack since.
            group = elastiCacheService.setUserGroupMembers(groupId,
                    ctx.leaves(USER_GROUP, props, "UserIds") ? List.copyOf(existing.getUserIds()) : userIds,
                    ctx.leaves(USER_GROUP, props, "Engine") ? existing.getEngine() : engine);
            MovedTags.move(r, props, ctx, group.getArn(), this::tagCalls);
        } else {
            group = elastiCacheService.createUserGroup(groupId, engine, userIds, ctx.region(),
                    ctx.resolveTags(props, "Tags"));
        }
        r.setPhysicalId(group.getUserGroupId());
        r.getAttributes().put("Arn", group.getArn());
        r.getAttributes().put("Status", group.getStatus());
    }

    private UserAuthentication resolveAuthentication(JsonNode props, ProvisionContext ctx) {
        JsonNode mode = props.has("AuthenticationMode")
                ? ctx.engine().resolveNode(props.get("AuthenticationMode")) : null;
        String type = mode != null && mode.hasNonNull("Type") ? JsonNodes.asText(mode.get("Type")) : null;
        List<String> passwords = mode != null && mode.has("Passwords")
                ? ctx.engine().resolveStringList(mode.get("Passwords")) : List.of();
        if (passwords.isEmpty()) {
            passwords = ctx.resolveStringList(props, "Passwords");
        }
        String noPasswordFlag = ctx.resolveOptional(props, "NoPasswordRequired");
        // parseBoolean reads every unrecognised value as false, which would hide a malformed template.
        if (noPasswordFlag != null && !noPasswordFlag.isBlank()
                && !"true".equalsIgnoreCase(noPasswordFlag) && !"false".equalsIgnoreCase(noPasswordFlag)) {
            throw new AwsException("ValidationException",
                    "NoPasswordRequired must be true or false, got: " + noPasswordFlag, 400);
        }
        boolean noPasswordRequired = Boolean.parseBoolean(noPasswordFlag);
        return UserAuthentication.resolve(type, passwords, noPasswordRequired);
    }

    /**
     * Deletes the resource of the stack. {@code DeletionPolicy: Snapshot}: a replication group or cache cluster is
     * deleted only once its snapshot exists, and a snapshot that cannot be taken fails the delete and keeps it.
     */
    @Override
    public void delete(StackResource resource, String region) {
        if (CfnFinalSnapshots.owed(resource)) {
            takeFinalSnapshot(resource.getResourceType(), resource.getPhysicalId());
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        CfnFinalSnapshots.Numbered snapshot = CfnFinalSnapshots.owed(resource)
                ? finalSnapshot(resource.getResourceType(), resource.getPhysicalId()) : null;
        return snapshot == null ? Map.of() : Map.of(CREATE_SNAPSHOT,
                snapshotRequest(resource.getResourceType(), resource.getPhysicalId(), snapshot));
    }

    /**
     * Asks, before an update makes the new cache, for what the cleanup after it does to the one it replaces under
     * {@code UpdateReplacePolicy: Snapshot}: the delete, and the snapshot taken before it. A role that may not should
     * fail the update before anything is made, not there.
     */
    private void requireDisplacedSnapshot(StackResource r, ProvisionContext ctx) {
        if (!ctx.isUpdate() || !SNAPSHOT_POLICY.equals(ctx.updateReplacePolicy())) {
            return;
        }
        ctx.requireDelete(r);
        CfnFinalSnapshots.Numbered snapshot = finalSnapshot(r.getResourceType(), ctx.priorPhysicalId());
        if (snapshot != null) {
            ctx.requireUpdateCall(r, CREATE_SNAPSHOT,
                    snapshotRequest(r.getResourceType(), ctx.priorPhysicalId(), snapshot));
        }
    }

    private static ObjectNode snapshotRequest(String resourceType, String id, CfnFinalSnapshots.Numbered snapshot) {
        return MAPPER.createObjectNode()
                .put(REPLICATION_GROUP.equals(resourceType) ? "ReplicationGroupId" : "CacheClusterId", id)
                .put("SnapshotName", snapshot.id());
    }

    private void takeFinalSnapshot(String resourceType, String id) {
        CfnFinalSnapshots.Numbered snapshot = finalSnapshot(resourceType, id);
        if (snapshot != null) {
            boolean group = REPLICATION_GROUP.equals(resourceType);
            snapshot.take(group ? "ElastiCache replication group" : "ElastiCache cache cluster", id,
                    name -> elastiCacheService.createSnapshot(name, group ? id : null, group ? null : id),
                    elastiCacheService::deleteSnapshot);
        }
    }

    /**
     * The snapshot a cache about to be deleted gets, or null when it gets none: another type, a cache already gone, or
     * one being deleted whose snapshot is taken. It is named after the cache and the time it was created, which tells
     * it from another of the same name.
     */
    private CfnFinalSnapshots.Numbered finalSnapshot(String resourceType, String id) {
        return switch (resourceType) {
            case REPLICATION_GROUP -> {
                ReplicationGroup group = findReplicationGroup(id);
                yield group == null ? null : finalSnapshot(id, group.getCreatedAt(),
                        group.getStatus() == ReplicationGroupStatus.DELETING,
                        elastiCacheService.describeSnapshots(null, id, null, null));
            }
            case CACHE_CLUSTER -> {
                CacheCluster cluster = findCluster(id);
                yield cluster == null ? null : finalSnapshot(id, cluster.getCacheClusterCreateTime(),
                        cluster.getCacheClusterStatus() == CacheClusterStatus.DELETING,
                        elastiCacheService.describeSnapshots(null, null, id, null));
            }
            default -> null;
        };
    }

    private static CfnFinalSnapshots.Numbered finalSnapshot(String id, Instant created, boolean deleting,
                                                            List<ElastiCacheSnapshot> taken) {
        return CfnFinalSnapshots.Numbered.next(id + "-" + (created == null ? "final" : created.toEpochMilli()),
                deleting, taken.stream().map(ElastiCacheSnapshot::getSnapshotName));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (resourceType == null || physicalId == null) {
            return;
        }
        switch (resourceType) {
            case CACHE_CLUSTER -> CfnDeletes.safeDelete("ElastiCache cache cluster", physicalId, () -> {
                if (elastiCacheService.findCacheClusters(physicalId).isEmpty()) {
                    memcachedService.deleteCacheCluster(physicalId);
                } else {
                    elastiCacheService.deleteCacheCluster(physicalId);
                }
            }, "CacheClusterNotFound");
            case REPLICATION_GROUP -> CfnDeletes.safeDelete("ElastiCache replication group", physicalId,
                    () -> elastiCacheService.deleteReplicationGroup(physicalId), "ReplicationGroupNotFoundFault");
            case SUBNET_GROUP -> CfnDeletes.safeDelete("ElastiCache subnet group", physicalId,
                    () -> elastiCacheService.deleteCacheSubnetGroup(physicalId), "CacheSubnetGroupNotFoundFault");
            case USER_GROUP -> CfnDeletes.safeDelete("ElastiCache user group", physicalId,
                    () -> elastiCacheService.deleteUserGroup(physicalId), "UserGroupNotFound");
            case USER -> CfnDeletes.safeDelete("ElastiCache user", physicalId,
                    () -> elastiCacheService.deleteUser(physicalId), "UserNotFound");
            default -> {
            }
        }
    }

    private static Integer optionalInt(String raw) {
        return raw == null || raw.isBlank() ? null : Integer.valueOf(raw);
    }

    /** The security groups an update gives a cache cluster, or the undo of one puts back. */
    @RegisterForReflection
    private record ClusterSecurityGroups(String clusterId, List<String> securityGroupIds) {

        /** The ModifyCacheCluster request that gives them. */
        ObjectNode request() {
            ObjectNode request = MAPPER.createObjectNode().put("CacheClusterId", clusterId);
            request.set("SecurityGroupIds", MAPPER.valueToTree(securityGroupIds));
            return request;
        }
    }

    /**
     * What an update changes of a replication group, or the undo of one puts back. A null member and an empty list of
     * user groups change nothing.
     */
    @RegisterForReflection
    private record ReplicationGroupChange(String groupId, List<String> userGroupIdsToAdd,
                                          List<String> userGroupIdsToRemove, ReplicationGroupSettings settings,
                                          List<String> securityGroupIds,
                                          List<LogDeliveryConfiguration> logDeliveryConfigurations,
                                          Integer numCacheClusters, AuthTokens authTokens) {

        boolean modifies() {
            return !userGroupIdsToAdd.isEmpty() || !userGroupIdsToRemove.isEmpty() || securityGroupIds != null
                    || logDeliveryConfigurations != null || authTokens != null
                    || !ReplicationGroupSettings.unchanged().equals(settings);
        }

        /** "ROTATE - default, if no update strategy is provided", and the resource type has none. */
        AuthTokenUpdate rotation() {
            return authTokens == null ? AuthTokenUpdate.NONE : AuthTokenUpdate.of(authTokens.newest(), null);
        }

        @JsonIgnore
        boolean isEmpty() {
            return !modifies() && numCacheClusters == null;
        }

        /**
         * What puts back what {@code group} has of all this. Encryption in transit that the change turns on stays, in
         * the mode {@code preferred} that it needs for that, as the service cannot turn it off.
         */
        ReplicationGroupChange undo(ReplicationGroup group) {
            ReplicationGroupSettings held = new ReplicationGroupSettings(null, null,
                    settings.snapshotRetentionLimit() == null ? null : group.getSnapshotRetentionLimit(),
                    settings.snapshotWindow() == null ? null : group.getSnapshotWindow(),
                    settings.transitEncryptionMode() == null ? null
                            : ElastiCacheCfnProvisioner.transitEncryptionMode(group),
                    null,
                    settings.autoMinorVersionUpgrade() == null ? null : group.isAutoMinorVersionUpgrade(),
                    settings.preferredMaintenanceWindow() == null ? null : group.getPreferredMaintenanceWindow(),
                    settings.notificationTopicArn() == null ? null
                            : Objects.requireNonNullElse(group.getNotificationTopicArn(), ""),
                    settings.ipDiscovery() == null ? null : group.getIpDiscovery(), null);
            return new ReplicationGroupChange(groupId, userGroupIdsToRemove, userGroupIdsToAdd, held,
                    securityGroupIds == null ? null : List.copyOf(group.getSecurityGroupIds()),
                    logDeliveryConfigurations == null ? null : group.getLogDeliveryConfigurations().stream()
                            .map(ElastiCacheCfnProvisioner::requested).toList(),
                    numCacheClusters == null ? null : group.getNumCacheClusters(),
                    authTokens == null ? null
                            : new AuthTokens(group.getAuthToken(), group.getPreviousAuthToken()));
        }

        /** The members of the ModifyReplicationGroup request that a policy may read. */
        ObjectNode request() {
            ObjectNode request = MAPPER.createObjectNode().put("ReplicationGroupId", groupId);
            request.set("UserGroupIdsToAdd", MAPPER.valueToTree(userGroupIdsToAdd));
            request.set("UserGroupIdsToRemove", MAPPER.valueToTree(userGroupIdsToRemove));
            MAPPER.<ObjectNode>valueToTree(settings).properties().stream().filter(field -> !field.getValue().isNull())
                    .forEach(field -> request.set(field.getKey().substring(0, 1).toUpperCase(Locale.ROOT)
                            + field.getKey().substring(1), field.getValue()));
            if (securityGroupIds != null) {
                request.set("SecurityGroupIds", MAPPER.valueToTree(securityGroupIds));
            }
            // A policy reads whether the request has a token, elasticache:AuthTokenEnabled.
            if (authTokens != null && authTokens.newest() != null) {
                request.put("AuthToken", "****");
            }
            return request;
        }
    }

    /** The AUTH tokens that a group takes: the {@code newest} and the one {@code before} it, null where it has none. */
    @RegisterForReflection
    private record AuthTokens(String newest, String before) {}

    @RegisterForReflection
    private record SubnetGroupSnapshot(String name, String description, List<String> subnetIds) {}

    @RegisterForReflection
    private record UserSnapshot(String userId, AuthMode authMode, List<String> passwords,
                                String accessString, String engine) {}

    @RegisterForReflection
    private record UserGroupSnapshot(String userGroupId, String engine, List<String> userIds) {}
}
