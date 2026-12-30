package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53.Route53ResourceType;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.DelegationSet;
import io.floci.aws.services.route53.model.QueryLoggingConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions {@code AWS::Route53::DelegationSet} and {@code AWS::Route53::QueryLoggingConfig}, whose physical ID is
 * the ARN. A hosted zone has room for one logging configuration, so a replacement deletes the earlier one first, as the
 * schema's {@code delete_then_create} says, and a rollback puts it back.
 */
@ApplicationScoped
public class Route53DelegationCfnProvisioner implements CfnResourceProvisioner {

    private static final String DELEGATION_SET = "AWS::Route53::DelegationSet";
    private static final String QUERY_LOGGING = "AWS::Route53::QueryLoggingConfig";
    private static final String SNAPSHOT_ATTR = "__FlociQueryLoggingUpdateSnapshot";

    private final Route53Service route53;
    private final RegionResolver regionResolver;

    @Inject
    public Route53DelegationCfnProvisioner(Route53Service route53, RegionResolver regionResolver) {
        this.route53 = route53;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DELEGATION_SET, QUERY_LOGGING);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(DELEGATION_SET, Set.of("NameServers"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (update && !ctx.changes(r.getResourceType(), props).requiresReplacement()) {
            return;
        }
        ctx.requireCreate(r, props);
        switch (r.getResourceType()) {
            case DELEGATION_SET -> {
                DelegationSet made = route53.createReusableDelegationSet(UUID.randomUUID().toString(), null);
                publish(r, Route53ResourceType.DELEGATION_SET, made.id());
                r.getAttributes().put("CallerReference", made.callerReference());
                r.getAttributes().put("NameServers", String.join(",", made.nameServers()));
            }
            case QUERY_LOGGING -> queryLogging(r, InPlaceCfnLifecycle.values(r, props, ctx), update, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
    }

    private void publish(StackResource r, Route53ResourceType kind, String id) {
        String arn = regionResolver.buildGlobalArn("route53", "", kind.resource(id));
        r.setPhysicalId(arn);
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("Id", id);
    }

    private void queryLogging(StackResource r, JsonNode values, boolean update, ProvisionContext ctx) {
        Map<String, String> before = new HashMap<>(r.getAttributes());
        String zone = InPlaceCfnLifecycle.text(values, "HostedZoneId");
        String logGroup = InPlaceCfnLifecycle.text(values, "CloudWatchLogsLogGroupArn");
        if (update && !"Retain".equals(r.getUpdateReplacePolicy())) {
            ctx.requireDelete(r);
            r.getAttributes().put(SNAPSHOT_ATTR, InPlaceCfnLifecycle.MAPPER.writeValueAsString(
                    route53.getQueryLoggingConfig(idOf(ctx.priorPhysicalId()))));
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> putBack(r), () -> {
            if (r.getAttributes().containsKey(SNAPSHOT_ATTR)) {
                delete(QUERY_LOGGING, ctx.priorPhysicalId(), ctx.region());
            }
            InPlaceCfnLifecycle.create(QUERY_LOGGING, zone, "QueryLoggingConfigAlreadyExists",
                    () -> publish(r, Route53ResourceType.QUERY_LOGGING_CONFIG,
                            route53.createQueryLoggingConfig(zone, logGroup).getId()));
        });
        ReplacementCleanup.record(r, ctx, before, update);
    }

    private void putBack(StackResource r) {
        JsonNode removed = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (removed != null) {
            route53.restoreQueryLoggingConfig(InPlaceCfnLifecycle.MAPPER.convertValue(removed,
                    QueryLoggingConfig.class));
            r.getAttributes().remove(SNAPSHOT_ATTR);
        }
    }

    private static String idOf(String arn) {
        return AwsArnUtils.afterLastSlash(arn);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (DELEGATION_SET.equals(resourceType)) {
            CfnDeletes.safeDelete(resourceType, physicalId,
                    () -> route53.deleteReusableDelegationSet(idOf(physicalId)), "NoSuchDelegationSet");
        } else {
            CfnDeletes.safeDelete(resourceType, physicalId,
                    () -> route53.deleteQueryLoggingConfig(idOf(physicalId)), "NoSuchQueryLoggingConfig");
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode removed = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        ReplacementCleanup.rollback(resource, this::delete);
        if (removed != null) {
            resource.getAttributes().put(SNAPSHOT_ATTR, removed.toString());
            putBack(resource);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
