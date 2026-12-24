package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2VpnConnectionService;
import io.floci.aws.services.ec2.Ec2VpnGatewayService;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Provisions {@code AWS::EC2::VPNConnectionRoute}, a static route of a VPN connection, and
 * {@code AWS::EC2::VPNGatewayRoutePropagation}, the route tables a virtual private gateway propagates routes to.
 *
 * <p>The physical id of a propagation is {@code <gateway>|<table>,<table>}, of which the stack shows the gateway. An
 * update turns on what the new id adds; what only the old one names is turned off once the stack update commits.
 */
@ApplicationScoped
public class Ec2VpnRoutingCfnProvisioner implements CfnResourceProvisioner {

    private static final String ROUTE = "AWS::EC2::VPNConnectionRoute";
    private static final String PROPAGATION = "AWS::EC2::VPNGatewayRoutePropagation";
    private static final String CONNECTION_GONE = "InvalidVpnConnectionID.NotFound";

    private final Ec2VpnConnectionService connections;
    private final Ec2VpnGatewayService gateways;
    private final CfnResourceAccess access;

    public Ec2VpnRoutingCfnProvisioner(Ec2VpnConnectionService connections, Ec2VpnGatewayService gateways,
                                       CfnResourceAccess access) {
        this.connections = connections;
        this.gateways = gateways;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ROUTE, PROPAGATION);
    }

    /** Each route table of a propagation is a request of its own, of which the type's table row cannot tell. */
    @Override
    public boolean requiresItsRequests(String resourceType) {
        return PROPAGATION.equals(resourceType);
    }

    @Override
    public String referenceValue(String physicalId) {
        return isPropagation(physicalId) ? gatewayOf(physicalId) : physicalId;
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode values = InPlaceCfnLifecycle.values(r, props, ctx);
        switch (r.getResourceType()) {
            case ROUTE -> provisionRoute(r, props, values, ctx);
            case PROPAGATION -> provisionPropagation(r, values, ctx);
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
    }

    private void provisionRoute(StackResource r, JsonNode props, JsonNode values, ProvisionContext ctx) {
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(ROUTE, props).requiresReplacement()) {
            return;
        }
        ctx.requireCreate(r, props);
        String destination = InPlaceCfnLifecycle.text(values, "DestinationCidrBlock");
        String connection = InPlaceCfnLifecycle.text(values, "VpnConnectionId");
        String id = destination + "|" + connection;
        if (connections.describe(ctx.region(), List.of(connection)).getFirst().staticRoutes().contains(destination)) {
            throw CfnExceptions.alreadyExists(ROUTE, id);
        }
        connections.createRoute(ctx.region(), connection, destination);
        r.setPhysicalId(id);
    }

    private void provisionPropagation(StackResource r, JsonNode values, ProvisionContext ctx) {
        String gateway = InPlaceCfnLifecycle.text(values, "VpnGatewayId");
        List<String> tables = InPlaceCfnLifecycle.texts(values, "RouteTableIds").stream().distinct().sorted().toList();
        String id = gateway + "|" + String.join(",", tables);
        List<String> added = beyond(id, ctx.priorPhysicalId());
        List<String> removed = beyond(ctx.priorPhysicalId(), id);
        added.forEach(table -> access.require("ec2:EnableVgwRoutePropagation", request(gateway, table),
                ctx.region()));
        removed.forEach(table -> requireDisable(gatewayOf(ctx.priorPhysicalId()), table, ctx.region()));
        List<String> enabled = new ArrayList<>();
        try {
            for (String table : added) {
                gateways.enableRoutePropagation(ctx.region(), table, gateway);
                enabled.add(table);
            }
        } catch (RuntimeException refused) {
            enabled.forEach(table -> gateways.disableRoutePropagation(ctx.region(), table, gateway));
            throw refused;
        }
        r.setPhysicalId(id);
        r.getAttributes().put("Id", gateway);
    }

    private void requireDisable(String gateway, String table, String region) {
        access.require("ec2:DisableVgwRoutePropagation", request(gateway, table), region);
    }

    private static ObjectNode request(String gateway, String table) {
        return InPlaceCfnLifecycle.MAPPER.createObjectNode().put("GatewayId", gateway).put("RouteTableId", table);
    }

    /** The route tables {@code id} names that {@code other}, of the same gateway, does not. */
    private static List<String> beyond(String id, String other) {
        if (!isPropagation(id)) {
            return List.of();
        }
        List<String> named = isPropagation(other) && gatewayOf(other).equals(gatewayOf(id))
                ? tablesOf(other) : List.of();
        return tablesOf(id).stream().filter(table -> !named.contains(table)).toList();
    }

    private static boolean isPropagation(String physicalId) {
        return physicalId != null && physicalId.startsWith("vgw-") && physicalId.contains("|");
    }

    private static String gatewayOf(String physicalId) {
        return physicalId.substring(0, physicalId.indexOf('|'));
    }

    private static List<String> tablesOf(String physicalId) {
        return Stream.of(physicalId.substring(physicalId.indexOf('|') + 1).split(",")).toList();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteBeside(null, resourceType, physicalId, region);
    }

    /** Deletes what {@code physicalId} names, but for what {@code standing}, the resource's own id, names too. */
    private void deleteBeside(String standing, String resourceType, String physicalId, String region) {
        if (PROPAGATION.equals(resourceType)) {
            List<String> tables = beyond(physicalId, standing);
            tables.forEach(table -> requireDisable(gatewayOf(physicalId), table, region));
            for (String table : tables) {
                CfnDeletes.safeDelete("route propagation", physicalId,
                        () -> gateways.disableRoutePropagation(region, table, gatewayOf(physicalId)),
                        "InvalidVpnGatewayID.NotFound", "InvalidRouteTableID.NotFound");
            }
            return;
        }
        int separator = physicalId.indexOf('|');
        CfnDeletes.safeDelete("VPN connection route", physicalId, () -> connections.deleteRoute(region,
                        physicalId.substring(separator + 1), physicalId.substring(0, separator)),
                CONNECTION_GONE, "InvalidVpnConnection.InvalidState");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, (type, physicalId, region) ->
                deleteBeside(resource.getPhysicalId(), type, physicalId, region));
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, (type, physicalId, region) ->
                deleteBeside(resource.getPhysicalId(), type, physicalId, region));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }
}
