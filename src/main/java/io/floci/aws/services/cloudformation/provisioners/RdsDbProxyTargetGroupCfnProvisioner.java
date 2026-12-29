package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbProxyTarget;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Provisions {@code AWS::RDS::DBProxyTargetGroup}: the {@code default} group each proxy is made with, so a create
 * configures it and a delete empties it again. {@code Ref} is its ARN. The group belongs to its proxy, so naming
 * another proxy moves the resource to that one's group.
 */
@ApplicationScoped
public class RdsDbProxyTargetGroupCfnProvisioner extends RdsCfnLifecycle implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::RDS::DBProxyTargetGroup";
    private static final String REGISTER = "rds:RegisterDBProxyTargets";
    private static final String DEREGISTER = "rds:DeregisterDBProxyTargets";
    private static final String GROUP_NAME = "default";
    private static final int DEFAULT_BORROW_TIMEOUT = 120;

    private final RdsService rds;

    @Inject
    public RdsDbProxyTargetGroupCfnProvisioner(RdsService rds) {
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
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String region = ctx.region();
        String proxyName = ctx.resolveOptional(props, "DBProxyName");
        if (!GROUP_NAME.equals(ctx.resolveOptional(props, "TargetGroupName"))) {
            throw new AwsException("InvalidParameterValue",
                    "AWS::RDS::DBProxyTargetGroup TargetGroupName must be default.", 400);
        }
        List<String> clusters = ctx.resolveStringList(props, "DBClusterIdentifiers").stream()
                .map(cluster -> StoredNames.rds(rds, "DBClusterIdentifier", cluster, ctx.engine())).toList();
        List<String> instances = ctx.resolveStringList(props, "DBInstanceIdentifiers").stream()
                .map(instance -> StoredNames.rds(rds, "DBInstanceIdentifier", instance, ctx.engine())).toList();
        JsonNode pool = props.path("ConnectionPoolConfigurationInfo");
        Integer maxConnections = ctx.resolveOptionalInt(pool, "MaxConnectionsPercent");
        Integer maxIdle = ctx.resolveOptionalInt(pool, "MaxIdleConnectionsPercent");
        Integer borrowTimeout = ctx.resolveOptionalInt(pool, "ConnectionBorrowTimeout");
        String initQuery = ctx.resolveOptional(pool, "InitQuery");
        List<String> pinningFilters = ctx.resolveStringList(pool, "SessionPinningFilters");
        if (maxIdle != null && maxConnections == null) {
            throw new AwsException("InvalidParameterValue",
                    "MaxConnectionsPercent is required when MaxIdleConnectionsPercent is specified.", 400);
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean stub = isStub(r, ctx);
        DbProxyTargetGroup before = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement() ? null
                : rds.getDbProxyTargetGroupByArn(ctx.priorPhysicalId(), region);

        // The proxy's name can also move where the change cannot see it, through a dynamic reference.
        boolean keeps = before != null && Objects.equals(before.getDbProxyName(), proxyName);
        // The targets and the pool have actions of their own, so those the update leaves are the ones the group has.
        boolean leavesTargets = keeps && ctx.leaves(TYPE, props, "DBClusterIdentifiers", "DBInstanceIdentifiers");
        boolean leavesPool = keeps && ctx.leavesAllBut(TYPE, props, "DBClusterIdentifiers", "DBInstanceIdentifiers",
                "Tags");
        if (keeps && !leavesTargets) {
            List<String> heldClusters = targets(before, "TRACKED_CLUSTER");
            List<String> heldInstances = targets(before, "RDS_INSTANCE");
            requireTargets(r, proxyName, without(clusters, heldClusters), without(instances, heldInstances),
                    REGISTER, DEREGISTER, ctx);
            requireTargets(r, proxyName, without(heldClusters, clusters), without(heldInstances, instances),
                    DEREGISTER, REGISTER, ctx);
        }
        Runnable reconcile = () -> {
            List<String> wantedClusters = leavesTargets ? targets(before, "TRACKED_CLUSTER") : clusters;
            List<String> wantedInstances = leavesTargets ? targets(before, "RDS_INSTANCE") : instances;
            int connections = maxConnections != null ? maxConnections
                    : "SQLSERVER".equals(rds.getDbProxy(proxyName, region).getEngineFamily()) ? 10 : 100;
            DbProxyTargetGroup group = leavesPool
                    ? rds.reconcileDbProxyTargetGroup(proxyName, GROUP_NAME, wantedClusters, wantedInstances,
                            before.getMaxConnectionsPercent(), before.getMaxIdleConnectionsPercent(),
                            before.getConnectionBorrowTimeout(), before.getInitQuery(),
                            before.getSessionPinningFilters(), region)
                    : rds.reconcileDbProxyTargetGroup(proxyName, GROUP_NAME, wantedClusters, wantedInstances,
                            connections, maxIdle != null ? maxIdle : connections / 2,
                            borrowTimeout != null ? borrowTimeout : DEFAULT_BORROW_TIMEOUT, initQuery,
                            pinningFilters, region);
            r.setPhysicalId(group.getTargetGroupArn());
            r.getAttributes().put("TargetGroupArn", group.getTargetGroupArn());
            r.getAttributes().put("DBProxyName", group.getDbProxyName());
        };
        if (keeps) {
            updateInPlace(r, ctx, proxyName, before.getTargetGroupArn(), new HashMap<>(before.getTags()), tags,
                    reconcile);
        } else {
            create(r, ctx, stub, () -> {
                reconcile.run();
                // The proxy's create made the group, so its tags are set in a call of their own.
                CfnRollback.guarded(r, ctx, true, () -> delete(TYPE, r.getPhysicalId(), region), () -> { }, () -> {
                    if (!tags.isEmpty()) {
                        rds.replaceTags(r.getPhysicalId(), tags, List.of());
                    }
                });
            });
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    /** Requires the request that registers these targets or deregisters them, where there are any. */
    private static void requireTargets(StackResource r, String proxy, List<String> clusters, List<String> instances,
                                       String operation, String undo, ProvisionContext ctx) {
        if (clusters.isEmpty() && instances.isEmpty()) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("DBProxyName", proxy).put("TargetGroupName", GROUP_NAME);
        if (!clusters.isEmpty()) {
            request.set("DBClusterIdentifiers", MAPPER.valueToTree(clusters));
        }
        if (!instances.isEmpty()) {
            request.set("DBInstanceIdentifiers", MAPPER.valueToTree(instances));
        }
        ctx.requireMove(r, operation, undo, request);
    }

    private static List<String> without(List<String> targets, List<String> others) {
        return targets.stream().filter(target -> !others.contains(target)).toList();
    }

    private static List<String> targets(DbProxyTargetGroup group, String type) {
        return group.getTargets().stream().filter(target -> type.equals(target.getType()))
                .map(DbProxyTarget::getRdsResourceId).toList();
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        DbProxyTargetGroup held = rds.describeDbProxyTargetGroups(name, GROUP_NAME, region).iterator()
                .next();
        snapshot.put("maxConnections", held.getMaxConnectionsPercent())
                .put("maxIdle", held.getMaxIdleConnectionsPercent())
                .put("borrowTimeout", held.getConnectionBorrowTimeout()).put("initQuery", held.getInitQuery());
        snapshot.set("targets", MAPPER.valueToTree(held.getTargets()));
        snapshot.set("pinningFilters", MAPPER.valueToTree(held.getSessionPinningFilters()));
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        return rds.reconcileDbProxyTargetGroup(name, GROUP_NAME, targets(snapshot, "TRACKED_CLUSTER"),
                targets(snapshot, "RDS_INSTANCE"), snapshot.path("maxConnections").intValue(),
                snapshot.path("maxIdle").intValue(), snapshot.path("borrowTimeout").intValue(),
                CfnRollback.snapshotText(snapshot, "initQuery"), texts(snapshot.path("pinningFilters")), region)
                .getTargetGroupArn();
    }

    private static List<String> targets(JsonNode snapshot, String targetType) {
        return snapshot.path("targets").valueStream().map(target -> MAPPER.convertValue(target, DbProxyTarget.class))
                .filter(target -> targetType.equals(target.getType())).map(DbProxyTarget::getRdsResourceId).toList();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("DB proxy target group", physicalId,
                () -> rds.clearDbProxyTargetGroupByArn(physicalId, region), "DBProxyTargetGroupNotFoundFault");
    }
}
