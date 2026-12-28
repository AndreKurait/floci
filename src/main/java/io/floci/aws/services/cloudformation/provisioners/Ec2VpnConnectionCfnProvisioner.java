package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VpnConnectionService;
import io.floci.aws.services.ec2.VpnTunnelOptions;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnTunnel;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::EC2::VPNConnection}. A change of its gateways, tunnel options and tags is made where the
 * connection is. The pre-shared keys it had are held in memory for a rollback, never in the stack.
 */
@ApplicationScoped
public class Ec2VpnConnectionCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::EC2::VPNConnection";
    private static final String KEY = "preSharedKey";
    private static final List<String> UNSUPPORTED_TUNNEL_OPTIONS = List.of("TunnelInsideIpv6Cidr",
            "Phase1AdditionalKeyExchanges", "Phase2AdditionalKeyExchanges");

    private final Ec2VpnConnectionService connections;
    private final Ec2Service ec2;

    public Ec2VpnConnectionCfnProvisioner(Ec2VpnConnectionService connections, Ec2Service ec2) {
        this.connections = connections;
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        requireSupported(values);
        List<VpnTunnelOptions> tunnels = tunnels(values);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            create(r, values, tunnels, tags, ctx);
        } else {
            // What the update leaves is not written again: it may have been changed outside the stack since.
            JsonNode written = ctx.written(TYPE, props, values);
            update(r, written, tunnels(written), tags, ctx);
        }
        r.getAttributes().put("VpnConnectionId", r.getPhysicalId());
        settle(r, tags, digest);
    }

    private static void requireSupported(JsonNode values) {
        ObjectNode options = take(values, "TransitGatewayId", "VpnConcentratorId",
                "TransportTransitGatewayAttachmentId", "LocalIpv6NetworkCidr", "RemoteIpv6NetworkCidr",
                "EnableAcceleration", "TunnelInsideIpVersion", "OutsideIpAddressType", "TunnelBandwidth",
                "PreSharedKeyStorage");
        Ec2VpnConnectionService.requireSupported(name -> text(options, name));
    }

    private static List<VpnTunnelOptions> tunnels(JsonNode values) {
        List<VpnTunnelOptions> tunnels = new ArrayList<>();
        for (JsonNode tunnel : values.path("VpnTunnelOptionsSpecifications")) {
            for (String unsupported : UNSUPPORTED_TUNNEL_OPTIONS) {
                if (tunnel.hasNonNull(unsupported)) {
                    throw new AwsException("ValidationError",
                            "A VPN tunnel with " + unsupported + " is not supported.", 400);
                }
            }
            JsonNode logging = tunnel.path("LogOptions").path("CloudwatchLogOptions");
            tunnels.add(VpnTunnelOptions.read(name -> text(tunnel, name), name -> tunnel.path(name + "s").valueStream()
                    .map(chosen -> JsonNodes.asText(chosen.path("Value"))).toList(), name -> text(logging, name)));
        }
        return tunnels;
    }

    /** CreateVpnConnection answers a request like an earlier one with that connection, which is not this stack's. */
    private void create(StackResource r, JsonNode values, List<VpnTunnelOptions> tunnels, Map<String, String> tags,
                        ProvisionContext ctx) {
        List<Tag> newTags = Ec2Tags.validatedTags(tags);
        List<String> before = connections.describe(ctx.region(), List.of()).stream()
                .map(VpnConnection::vpnConnectionId).toList();
        String id = connections.create(ctx.region(), new Ec2VpnConnectionService.CreateRequest(text(values, "Type"),
                text(values, "CustomerGatewayId"), text(values, "VpnGatewayId"),
                Boolean.TRUE.equals(flag(values, "StaticRoutesOnly")), text(values, "LocalIpv4NetworkCidr"),
                text(values, "RemoteIpv4NetworkCidr"), tunnels), newTags).vpnConnectionId();
        if (before.contains(id)) {
            throw CfnExceptions.alreadyExists(TYPE, id);
        }
        r.setPhysicalId(id);
    }

    /** A gateway or a tunnel option the template no longer names is left as it is, as no AWS page says otherwise. */
    private void update(StackResource r, JsonNode values, List<VpnTunnelOptions> tunnels, Map<String, String> tags,
                        ProvisionContext ctx) {
        String region = ctx.region();
        String id = r.getPhysicalId();
        VpnConnection now = connection(id, region);
        String customer = changed(text(values, "CustomerGatewayId"), now.customerGatewayId());
        String gateway = changed(text(values, "VpnGatewayId"), now.vpnGatewayId());
        ObjectNode moved = named(id);
        if (customer != null) {
            moved.put("CustomerGatewayId", customer);
        }
        if (gateway != null) {
            moved.put("VpnGatewayId", gateway);
        }
        if (moved.size() > 1) {
            ctx.requireUpdateCall(r, "ec2:ModifyVpnConnection", moved);
        }
        Map<String, VpnTunnelOptions> changedTunnels = new LinkedHashMap<>();
        for (int index = 0; index < Math.min(tunnels.size(), now.tunnels().size()); index++) {
            VpnTunnel tunnel = now.tunnels().get(index);
            if (tunnels.get(index).changes(tunnel)) {
                changedTunnels.put(tunnel.outsideIpAddress(), tunnels.get(index));
                ctx.requireCall(r, "ec2:ModifyVpnTunnelOptions",
                        named(id).put("VpnTunnelOutsideIpAddress", tunnel.outsideIpAddress()));
            }
        }
        change(r, id, tags, ctx, () -> {
            if (moved.size() > 1) {
                connections.modify(region, id, customer, gateway);
            }
            changedTunnels.forEach((address, options) -> connections.modifyTunnel(region, id, address, options));
        });
    }

    private static String changed(String wanted, String now) {
        return Objects.equals(wanted, now) ? null : wanted;
    }

    private static ObjectNode named(String id) {
        return MAPPER.createObjectNode().put("VpnConnectionId", id);
    }

    private VpnConnection connection(String id, String region) {
        return connections.describe(region, List.of(id)).getFirst();
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Ec2Tags.current(ec2, region, id);
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        ec2.createTags(region, List.of(id), Ec2Tags.validatedTags(tags));
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        ec2.deleteTags(region, List.of(id), keys.stream().map(key -> new Tag(key, null)).toList());
    }

    @Override
    Object held(String resourceType, String id, String region) {
        VpnConnection now = connection(id, region);
        Map<String, String> keys = new LinkedHashMap<>();
        now.tunnels().forEach(tunnel -> keys.put(tunnel.outsideIpAddress(), tunnel.preSharedKey()));
        ObjectNode held = MAPPER.createObjectNode();
        held.set("passwords", HeldPasswords.hold(keys));
        ObjectNode connection = MAPPER.valueToTree(now);
        connection.path("tunnels").forEach(tunnel -> ((ObjectNode) tunnel).remove(KEY));
        held.set("connection", connection);
        return held;
    }

    @Override
    void release(JsonNode held) {
        HeldPasswords.release(held.path("passwords"));
    }

    @Override
    void restore(String resourceType, String id, JsonNode held, String region) {
        Map<String, String> keys = HeldPasswords.of(held.path("passwords"), address -> connection(id, region)
                .tunnels().stream().filter(tunnel -> tunnel.outsideIpAddress().equals(address))
                .map(VpnTunnel::preSharedKey).findFirst().orElse(null), id);
        ObjectNode connection = structure(held, "connection");
        connection.path("tunnels").forEach(tunnel ->
                ((ObjectNode) tunnel).put(KEY, keys.get(text(tunnel, "outsideIpAddress"))));
        connections.restore(region, MAPPER.treeToValue(connection, VpnConnection.class));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("VPN connection", physicalId, () -> connections.delete(region, physicalId),
                "InvalidVpnConnectionID.NotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
