package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2GatewayRouteTables;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VpnGatewayService;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the association of a route table with an internet or virtual private gateway. Another route table moves the
 * association, as ReplaceRouteTableAssociation does, which gives it another id and so the resource another {@code Ref};
 * a failed update moves it back.
 */
@ApplicationScoped
public class Ec2GatewayRouteTableCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::GatewayRouteTableAssociation";
    /** Where the failed update has to move the association back to. */
    private static final String MOVED_FROM_ATTR = "__FlociEc2GatewayRouteTableMovedFrom";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;
    private final Ec2GatewayRouteTables gateways;

    @Inject
    public Ec2GatewayRouteTableCfnProvisioner(Ec2Service ec2, Ec2VpnGatewayService vpnGateways) {
        this.ec2 = ec2;
        this.gateways = new Ec2GatewayRouteTables(ec2, vpnGateways);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String routeTableId = ctx.resolveOptionalWritten(props, "RouteTableId");
        String gatewayId = ctx.resolveOptionalWritten(props, "GatewayId");
        if (routeTableId == null || gatewayId == null) {
            throw new AwsException("ValidationError", TYPE + " requires RouteTableId and GatewayId", 400);
        }
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
            r.getAttributes().remove(MOVED_FROM_ATTR);
        }
        Map<String, String> before = Map.copyOf(r.getAttributes());
        RouteTableAssociation held = ctx.isUpdate() ? association(ctx.region(), ctx.priorPhysicalId()) : null;
        if (held == null || !gatewayId.equals(held.getGatewayId())) {
            ctx.requireCreate(r, props, held != null);
            name(r, gateways.associate(ctx.region(), routeTableId, gatewayId, false));
            ReplacementCleanup.record(r, ctx, before);
        } else if (!routeTableId.equals(held.getRouteTableId())) {
            name(r, ec2.replaceRouteTableAssociation(ctx.region(), held.getRouteTableAssociationId(), routeTableId,
                    false));
            r.getAttributes().put(MOVED_FROM_ATTR, MAPPER.createObjectNode().put("region", ctx.region())
                    .put("routeTableId", held.getRouteTableId()).toString());
            ctx.undoneBy(r, "ec2:ReplaceRouteTableAssociation", MAPPER.createObjectNode()
                    .put("AssociationId", r.getPhysicalId()).put("RouteTableId", held.getRouteTableId()));
        }
    }

    private static void name(StackResource r, RouteTableAssociation association) {
        r.setPhysicalId(association.getRouteTableAssociationId());
        r.getAttributes().put("AssociationId", association.getRouteTableAssociationId());
    }

    private RouteTableAssociation association(String region, String id) {
        return ec2.describeRouteTables(region, List.of(),
                        Map.of("association.route-table-association-id", List.of(id))).stream()
                .map(RouteTable::getAssociations).flatMap(List::stream)
                .filter(association -> id.equals(association.getRouteTableAssociationId())).findFirst().orElse(null);
    }

    /** An association that is gone, with its gateway's attachment for one, is left alone by the service. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ec2.disassociateRouteTable(region, physicalId);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(MOVED_FROM_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(MOVED_FROM_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode from = CfnRollback.updateSnapshot(resource, MOVED_FROM_ATTR);
        if (from == null) {
            ReplacementCleanup.rollback(resource, this::delete);
            return true;
        }
        name(resource, ec2.replaceRouteTableAssociation(CfnRollback.snapshotText(from, "region"),
                resource.getPhysicalId(), CfnRollback.snapshotText(from, "routeTableId"), false));
        resource.getAttributes().remove(MOVED_FROM_ATTR);
        return true;
    }
}
