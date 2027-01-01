package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.TransitGatewayRoute;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions what a transit gateway route table holds: {@code AWS::EC2::TransitGatewayRoute},
 * {@code AWS::EC2::TransitGatewayRouteTableAssociation} and {@code AWS::EC2::TransitGatewayRouteTablePropagation}.
 *
 * <p>Each is known by its table and what it holds there, joined by {@code |}. Every change replaces it on AWS, which
 * deletes a route or an association before it makes the next one: a route that keeps its table and destination is
 * therefore pointed elsewhere, and an attachment that moves to another table leaves the earlier one first.
 */
@ApplicationScoped
public class Ec2TransitGatewayRouteCfnProvisioner implements CfnResourceProvisioner {

    private static final String ROUTE = "AWS::EC2::TransitGatewayRoute";
    private static final String ASSOCIATION = "AWS::EC2::TransitGatewayRouteTableAssociation";
    private static final String PROPAGATION = "AWS::EC2::TransitGatewayRouteTablePropagation";
    private static final String SNAPSHOT_ATTR = "__FlociEc2TransitGatewayRouteUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    public Ec2TransitGatewayRouteCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ROUTE, ASSOCIATION, PROPAGATION);
    }

    /** The two parts of the primary identifier CloudFormation gives these types. */
    private record Entry(String routeTableId, String member) {

        static Entry of(String physicalId) {
            int separator = physicalId.indexOf('|');
            return new Entry(physicalId.substring(0, separator), physicalId.substring(separator + 1));
        }

        String physicalId() {
            return routeTableId + "|" + member;
        }
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        Entry prior = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                ? Entry.of(ctx.priorPhysicalId()) : null;
        switch (r.getResourceType()) {
            case ROUTE -> route(r, props, ctx, prior);
            case ASSOCIATION -> associate(r, new Entry(ctx.resolveOptional(props, "TransitGatewayRouteTableId"),
                    ctx.resolveOptional(props, "TransitGatewayAttachmentId")), ctx, prior);
            case PROPAGATION -> {
                Entry next = new Entry(ctx.resolveOptional(props, "TransitGatewayRouteTableId"),
                        ctx.resolveOptional(props, "TransitGatewayAttachmentId"));
                if (!next.equals(prior)) {
                    ec2.enableTransitGatewayRouteTablePropagation(ctx.region(), next.routeTableId(), next.member());
                    r.setPhysicalId(next.physicalId());
                }
            }
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
    }

    private void route(StackResource r, JsonNode props, ProvisionContext ctx, Entry prior) {
        String region = ctx.region();
        Entry named = new Entry(ctx.resolveOptional(props, "TransitGatewayRouteTableId"),
                ctx.resolveOptional(props, "DestinationCidrBlock"));
        // The table holds a destination as it was written, so the same IPv6 block in another text is the route it has.
        Entry next = prior != null && prior.routeTableId().equals(named.routeTableId())
                && prior.member().equals(CidrCanonicalizer.keepingIpv6Text(prior.member(), named.member()))
                ? prior : named;
        String attachmentId = ctx.resolveOptional(props, "TransitGatewayAttachmentId");
        boolean blackhole = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "Blackhole"));
        if (!next.equals(prior)) {
            ec2.createTransitGatewayRoute(region, next.routeTableId(), next.member(), attachmentId, blackhole);
            r.setPhysicalId(next.physicalId());
            return;
        }
        TransitGatewayRoute held = heldRoute(region, next);
        // Read before the write, which changes the route it was read from.
        String target = held == null ? null : held.getTransitGatewayAttachmentId();
        if (held == null ? !ctx.writes(ROUTE, props) : Objects.equals(target, blackhole ? null : attachmentId)) {
            return;
        }
        ec2.replaceTransitGatewayRoute(region, next.routeTableId(), next.member(), attachmentId, blackhole);
        if (held != null) {
            r.getAttributes().put(SNAPSHOT_ATTR, MAPPER.createObjectNode().put("region", region)
                    .put("entry", next.physicalId()).put("target", target).toString());
        }
    }

    private TransitGatewayRoute heldRoute(String region, Entry entry) {
        return ec2.searchTransitGatewayRoutes(region, entry.routeTableId(), Map.of("type", List.of("static"))).stream()
                .filter(route -> entry.member().equals(route.getDestinationCidrBlock())).findFirst().orElse(null);
    }

    /** An attachment has one route table, so between two of them it has none, and nothing it sends is routed. */
    private void associate(StackResource r, Entry next, ProvisionContext ctx, Entry prior) {
        if (next.equals(prior)) {
            return;
        }
        String region = ctx.region();
        if (prior != null && prior.member().equals(next.member()) && !ec2.associationsOf(region, prior.routeTableId(),
                Map.of("transit-gateway-attachment-id", List.of(prior.member()))).isEmpty()) {
            disassociate(region, prior);
            r.getAttributes().put(SNAPSHOT_ATTR, MAPPER.createObjectNode().put("region", region)
                    .put("entry", prior.physicalId()).toString());
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r),
                () -> ec2.associateTransitGatewayRouteTable(region, next.routeTableId(), next.member()));
        r.setPhysicalId(next.physicalId());
    }

    private void undo(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        Entry entry = Entry.of(CfnRollback.snapshotText(before, "entry"));
        if (ROUTE.equals(r.getResourceType())) {
            String target = CfnRollback.snapshotText(before, "target");
            ec2.replaceTransitGatewayRoute(region, entry.routeTableId(), entry.member(), target, target == null);
        } else {
            ec2.associateTransitGatewayRouteTable(region, entry.routeTableId(), entry.member());
        }
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        Entry entry = Entry.of(physicalId);
        switch (resourceType) {
            case ROUTE -> CfnDeletes.safeDelete("transit gateway route", physicalId,
                    () -> ec2.deleteTransitGatewayRoute(region, entry.routeTableId(), entry.member()),
                    "InvalidRoute.NotFound", "InvalidRouteTableID.NotFound");
            case ASSOCIATION -> disassociate(region, entry);
            default -> CfnDeletes.safeDelete("transit gateway route table propagation", physicalId,
                    () -> ec2.disableTransitGatewayRouteTablePropagation(region, entry.routeTableId(), entry.member()),
                    "InvalidparameterValue", "InvalidRouteTableID.NotFound",
                    "InvalidTransitGatewayAttachmentID.NotFound");
        }
    }

    private void disassociate(String region, Entry entry) {
        CfnDeletes.safeDelete("transit gateway route table association", entry.physicalId(),
                () -> ec2.disassociateTransitGatewayRouteTable(region, entry.routeTableId(), entry.member()),
                "InvalidparameterValue", "InvalidRouteTableID.NotFound", "InvalidTransitGatewayAttachmentID.NotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        undo(resource);
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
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
