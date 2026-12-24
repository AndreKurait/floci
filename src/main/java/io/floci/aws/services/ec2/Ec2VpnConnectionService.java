package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnTunnel;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;

/**
 * Site-to-Site VPN connections between a customer gateway and a virtual private gateway. Floci keeps what a
 * connection is configured with and builds no tunnel, so both tunnels are {@code DOWN} and no route is propagated:
 * AWS propagates the static routes of a connection while its status is UP. A deleted connection stays describable in
 * the {@code deleted} state, without its tags, tunnels and routes.
 */
@ApplicationScoped
public class Ec2VpnConnectionService implements Ec2TaggableResourceProvider {

    static final String ANY_IPV4 = "0.0.0.0/0";
    private static final String ID_PREFIX = "vpn-";
    private static final int TUNNELS = 2;
    private static final String KEY_CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz123456789._";
    private static final int KEY_LENGTH = 32;

    private final StorageBackend<String, VpnConnection> connections;
    private final Ec2Service ec2;
    private final Ec2VpnGatewayService vpnGateways;
    private final Ec2CustomerGatewayService customerGateways;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public Ec2VpnConnectionService(StorageFactory storageFactory, Ec2Service ec2, Ec2VpnGatewayService vpnGateways,
                                   Ec2CustomerGatewayService customerGateways) {
        this(storageFactory.create("ec2", "ec2-vpn-connections.json",
                new TypeReference<Map<String, VpnConnection>>() {}), ec2, vpnGateways, customerGateways);
    }

    Ec2VpnConnectionService(StorageBackend<String, VpnConnection> connections, Ec2Service ec2,
                            Ec2VpnGatewayService vpnGateways, Ec2CustomerGatewayService customerGateways) {
        this.connections = connections;
        this.ec2 = ec2;
        this.vpnGateways = vpnGateways;
        this.customerGateways = customerGateways;
    }

    /** What CreateVpnConnection takes; an option not given is null. {@code tunnels} has at most one entry a tunnel. */
    public record CreateRequest(String type, String customerGatewayId, String vpnGatewayId, boolean staticRoutesOnly,
                                String localIpv4NetworkCidr, String remoteIpv4NetworkCidr,
                                List<VpnTunnelOptions> tunnels) {
    }

    /**
     * Refuses the options that need what Floci does not have: a transit gateway or Cloud WAN at the AWS end of the
     * connection, which are also the only targets for IPv6 inside the tunnels, acceleration, large bandwidth and
     * private addresses, and pre-shared keys kept in Secrets Manager.
     *
     * @param option the value of an option by its name in the API
     */
    public static void requireSupported(UnaryOperator<String> option) {
        for (String name : List.of("TransitGatewayId", "VpnConcentratorId", "TransportTransitGatewayAttachmentId",
                "LocalIpv6NetworkCidr", "RemoteIpv6NetworkCidr")) {
            requireDefault(name, option.apply(name), "");
        }
        requireDefault("EnableAcceleration", option.apply("EnableAcceleration"), "false");
        requireDefault("TunnelInsideIpVersion", option.apply("TunnelInsideIpVersion"), "ipv4");
        requireDefault("OutsideIpAddressType", option.apply("OutsideIpAddressType"), "PublicIpv4");
        requireDefault("TunnelBandwidth", option.apply("TunnelBandwidth"), "standard");
        requireDefault("PreSharedKeyStorage", option.apply("PreSharedKeyStorage"), "Standard");
    }

    private static void requireDefault(String name, String value, String supported) {
        if (value != null && !value.isBlank() && !value.equalsIgnoreCase(supported)) {
            throw new AwsException("UnsupportedOperation",
                    "A VPN connection with " + name + " " + value + " is not supported.", 400);
        }
    }

    /**
     * Creates a connection, or returns the one an identical request created: AWS documents the call as idempotent.
     */
    public VpnConnection create(String region, CreateRequest request, List<Tag> tags) {
        Ec2VpnGatewayService.requireIpsec(request.type());
        if (request.tunnels().size() > TUNNELS) {
            throw invalid("A VPN connection has " + TUNNELS + " tunnels.");
        }
        String localCidr = cidr("LocalIpv4NetworkCidr", request.localIpv4NetworkCidr(), ANY_IPV4);
        String remoteCidr = cidr("RemoteIpv4NetworkCidr", request.remoteIpv4NetworkCidr(), ANY_IPV4);
        VpnConnection wanted = new VpnConnection(ID_PREFIX + randomHex(17), VpnConnection.AVAILABLE,
                request.customerGatewayId(), request.vpnGatewayId(), request.staticRoutesOnly(), localCidr, remoteCidr,
                List.of(), List.of(), Instant.now());
        VpnConnection answer = ec2.supplyWithSubnetReferencesHeld(region, () -> {
            requireEnds(region, request.customerGatewayId(), request.vpnGatewayId());
            VpnConnection identical = live(region).filter(held -> answers(held, wanted, request.tunnels()))
                    .findFirst().orElse(null);
            if (identical != null) {
                return identical;
            }
            VpnConnection created = wanted.withTunnels(newTunnels(region, request));
            requireFreeInsideCidrs(region, created);
            connections.put(key(region, created.vpnConnectionId()), created);
            return created;
        });
        if (answer.vpnConnectionId().equals(wanted.vpnConnectionId())) {
            Ec2VpnGatewayService.tagOrForget(ec2, region, answer.vpnConnectionId(), tags,
                    () -> connections.delete(key(region, answer.vpnConnectionId())));
        }
        return answer;
    }

    /** All connections of the Region, deleted ones included, or the named ones; an unknown id fails the call. */
    public List<VpnConnection> describe(String region, List<String> ids) {
        return ids.isEmpty() ? all(region).toList()
                : ids.stream().distinct().map(id -> require(region, id)).toList();
    }

    /** Moves the connection to another customer gateway or virtual private gateway; null leaves that end as it is. */
    public VpnConnection modify(String region, String id, String customerGatewayId, String vpnGatewayId) {
        return change(region, id, held -> {
            VpnConnection moved = held.between(customerGatewayId == null ? held.customerGatewayId() : customerGatewayId,
                    vpnGatewayId == null ? held.vpnGatewayId() : vpnGatewayId);
            requireEnds(region, moved.customerGatewayId(), moved.vpnGatewayId());
            return moved;
        });
    }

    /** Changes the options given; null leaves one as it is. */
    public VpnConnection modifyOptions(String region, String id, String localCidr, String remoteCidr) {
        return change(region, id, held -> held.withOptions(
                cidr("LocalIpv4NetworkCidr", localCidr, held.localIpv4NetworkCidr()),
                cidr("RemoteIpv4NetworkCidr", remoteCidr, held.remoteIpv4NetworkCidr())));
    }

    /** Changes the options given of the tunnel with the outside address. */
    public VpnConnection modifyTunnel(String region, String id, String outsideIpAddress, VpnTunnelOptions options) {
        return change(region, id, held -> {
            if (held.tunnels().stream().noneMatch(tunnel -> tunnel.outsideIpAddress().equals(outsideIpAddress))) {
                throw invalid("The VPN connection " + id + " has no tunnel with the outside IP address "
                        + outsideIpAddress + ".");
            }
            return held.withTunnels(held.tunnels().stream().map(tunnel ->
                    tunnel.outsideIpAddress().equals(outsideIpAddress) ? options.appliedTo(tunnel) : tunnel).toList());
        });
    }

    /** Puts back what a change replaced. */
    public void restore(String region, VpnConnection before) {
        change(region, before.vpnConnectionId(), held -> before.withStaticRoutes(held.staticRoutes()));
    }

    /** Adds a static route, which only a connection with static routes takes. */
    public void createRoute(String region, String id, String destinationCidrBlock) {
        String destination = cidr("DestinationCidrBlock", destinationCidrBlock, null);
        change(region, id, held -> {
            if (!held.staticRoutesOnly()) {
                throw new AwsException("InvalidVpnConnection.InvalidType",
                        "The VPN connection " + id + " does not support static routes.", 400);
            }
            List<String> routes = new ArrayList<>(held.staticRoutes());
            if (!routes.contains(destination)) {
                routes.add(destination);
            }
            return held.withStaticRoutes(routes);
        });
    }

    public void deleteRoute(String region, String id, String destinationCidrBlock) {
        String destination = cidr("DestinationCidrBlock", destinationCidrBlock, null);
        change(region, id, held -> held.withStaticRoutes(
                held.staticRoutes().stream().filter(route -> !route.equals(destination)).toList()));
    }

    /** Marks the connection deleted and drops its keys, routes and tags. Deleting it again succeeds. */
    public void delete(String region, String id) {
        ec2.runWithSubnetReferencesHeld(region, () -> {
            VpnConnection held = require(region, id);
            if (!held.isDeleted()) {
                ec2.removeTags(region, id);
                connections.put(key(region, id), held.asDeleted());
            }
        });
    }

    /** Whether a connection not deleted uses the virtual private gateway or the customer gateway. */
    boolean uses(String region, String gatewayId) {
        return live(region).anyMatch(held -> gatewayId.equals(held.vpnGatewayId())
                || gatewayId.equals(held.customerGatewayId()));
    }

    @Override
    public String resourceIdPrefix() {
        return "vpn";
    }

    @Override
    public void requireResource(String region, String resourceId) {
        if (require(region, resourceId).isDeleted()) {
            throw notFound(resourceId);
        }
    }

    private VpnConnection change(String region, String id, UnaryOperator<VpnConnection> change) {
        return ec2.supplyWithSubnetReferencesHeld(region, () -> {
            VpnConnection held = require(region, id);
            if (held.isDeleted()) {
                throw new AwsException("InvalidVpnConnection.InvalidState",
                        "The VPN connection " + id + " is not in the available state.", 400);
            }
            VpnConnection changed = change.apply(held);
            requireFreeInsideCidrs(region, changed);
            connections.put(key(region, id), changed);
            return changed;
        });
    }

    private void requireEnds(String region, String customerGatewayId, String vpnGatewayId) {
        CustomerGateway customer = customerGateways.describe(region, List.of(customerGatewayId)).getFirst();
        if (customer.isDeleted()) {
            throw new AwsException("InvalidCustomerGatewayState",
                    "The customerGateway '" + customerGatewayId + "' is not in the available state", 400);
        }
        if (vpnGatewayId != null) {
            vpnGateways.requireAvailable(region, vpnGatewayId);
        }
    }

    private static boolean answers(VpnConnection held, VpnConnection wanted, List<VpnTunnelOptions> tunnels) {
        for (int index = 0; index < tunnels.size(); index++) {
            if (tunnels.get(index).changes(held.tunnels().get(index))) {
                return false;
            }
        }
        return held.customerGatewayId().equals(wanted.customerGatewayId())
                && Objects.equals(held.vpnGatewayId(), wanted.vpnGatewayId())
                && held.staticRoutesOnly() == wanted.staticRoutesOnly()
                && held.localIpv4NetworkCidr().equals(wanted.localIpv4NetworkCidr())
                && held.remoteIpv4NetworkCidr().equals(wanted.remoteIpv4NetworkCidr());
    }

    /** Outside addresses are from 192.0.2.0/24, a block kept for documentation: nothing answers there. */
    private List<VpnTunnel> newTunnels(String region, CreateRequest request) {
        List<String> occupied = new ArrayList<>(VpnTunnelOptions.RESERVED_INSIDE_CIDRS);
        beside(region, null, request.vpnGatewayId()).forEach(occupied::add);
        request.tunnels().stream().map(VpnTunnelOptions::insideCidr).filter(Objects::nonNull).forEach(occupied::add);
        int address = 1 + random.nextInt(253);
        List<VpnTunnel> made = new ArrayList<>();
        for (int index = 0; index < TUNNELS; index++) {
            VpnTunnelOptions options = index < request.tunnels().size() ? request.tunnels().get(index)
                    : VpnTunnelOptions.NONE;
            String insideCidr = options.insideCidr();
            if (insideCidr == null) {
                insideCidr = Ipv4Cidrs.firstFreeBlock(List.of(VpnTunnelOptions.INSIDE_RANGE), occupied, 30);
                occupied.add(insideCidr);
            }
            made.add(options.appliedTo(new VpnTunnel("192.0.2." + (address + index), insideCidr, newKey(),
                    Map.of(), Map.of(), Map.of())));
        }
        return made;
    }

    private void requireFreeInsideCidrs(String region, VpnConnection connection) {
        List<String> taken = new ArrayList<>(
                beside(region, connection.vpnConnectionId(), connection.vpnGatewayId()).toList());
        for (VpnTunnel tunnel : connection.tunnels()) {
            if (taken.stream().anyMatch(cidr -> Ipv4Cidrs.overlaps(cidr, tunnel.insideCidr()))) {
                throw invalid("The inside CIDR " + tunnel.insideCidr() + " is already in use by a tunnel of "
                        + "the same virtual private gateway.");
            }
            taken.add(tunnel.insideCidr());
        }
    }

    /** The inside CIDRs of the other connections of the same virtual private gateway. */
    private Stream<String> beside(String region, String id, String vpnGatewayId) {
        return live(region).filter(other -> vpnGatewayId != null && vpnGatewayId.equals(other.vpnGatewayId())
                        && !other.vpnConnectionId().equals(id))
                .flatMap(other -> other.tunnels().stream()).map(VpnTunnel::insideCidr);
    }

    private String newKey() {
        StringBuilder key = new StringBuilder();
        while (key.length() < KEY_LENGTH) {
            key.append(KEY_CHARACTERS.charAt(random.nextInt(KEY_CHARACTERS.length())));
        }
        return key.toString();
    }

    private static String cidr(String name, String given, String otherwise) {
        if (otherwise != null && (given == null || given.isBlank())) {
            return otherwise;
        }
        if (given == null || !Ipv4Cidrs.isIpv4(given)) {
            throw invalid("Value (" + given + ") for parameter " + name + " is invalid. "
                    + "This is not a valid CIDR block.");
        }
        return CidrCanonicalizer.canonicalize(given).orElse(given);
    }

    private Stream<VpnConnection> live(String region) {
        return all(region).filter(held -> !held.isDeleted());
    }

    private Stream<VpnConnection> all(String region) {
        return connections.scan(storeKey -> storeKey.startsWith(key(region, ""))).stream()
                .sorted(Comparator.comparing(VpnConnection::vpnConnectionId));
    }

    private VpnConnection require(String region, String id) {
        return connections.get(key(region, id)).orElseThrow(() -> notFound(id));
    }

    private static AwsException notFound(String id) {
        return new AwsException("InvalidVpnConnectionID.NotFound",
                "The vpnConnection ID '" + id + "' does not exist", 400);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }
}
