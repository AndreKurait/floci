package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.ClosedDevices;
import io.floci.aws.services.ec2.net.VpcRoutes;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Builds only rules for an endpoint's private nftables table. Docker's tables are untouched. */
public final class SecurityGroupNftCompiler {

    /** The ECS task metadata and credentials endpoint, exempt only on its own listener. */
    static final String ECS_TASK_METADATA_ADDRESS = "169.254.170.2";
    private static final String ECS_TASK_REWRITE = "meta l4proto tcp ct direction original ct status dnat"
            + " ct original ip daddr " + ECS_TASK_METADATA_ADDRESS + " ct original proto-dst 80";
    static final String EKS_POD_IDENTITY_ADDRESS = "169.254.170.23";
    /**
     * A connection to the EKS Pod Identity address that a NAT rule rewrote, as an EKS node's forward sends it to Floci's
     * credentials endpoint: matched by its original destination, which the rewrite leaves in the connection, and only
     * once rewritten. In a security-group namespace only Floci can write a NAT rule, and the node's forward is its one
     * rule that rewrites this address.
     */
    private static final String POD_IDENTITY_REWRITE = "ct status dnat ct original ip daddr " + EKS_POD_IDENTITY_ADDRESS
            + " ct original proto-dst 80 meta l4proto tcp";
    /**
     * The link-local ranges, and the IPv6 range of EC2's own link-level services, that no network routes and no
     * namespace forwards a packet from or to, IPv4's first.
     */
    private static final List<String> UNROUTED = List.of("169.254.0.0/16", "fe80::/10", "fd00:ec2::/32");

    private SecurityGroupNftCompiler() {}

    /**
     * A protected interface. {@code ipv6InDns} says that DNS gives its Docker IPv6 address to clients in every VPC, as
     * it does for a node of an internet-facing dual-stack load balancer. {@code ipv6InVpc} says that the namespace has
     * IPv6 on its VPC interface: a guest that sends from its own address there, or such a node that serves these guests.
     */
    public record Endpoint(String accountId, String region, String vpcId, String eniId,
                           String logicalAddress, List<String> logicalIpv6Addresses,
                           String transportAddress, String transportIpv6Address,
                           Set<String> groupIds, List<SecurityGroup> groups,
                           List<ControlConnection> controlConnections, boolean instanceMetadataAllowed,
                           Set<String> additionalTransportAddresses, List<ControlListener> controlListeners,
                           Map<String, ControlConnection> nativePeerDependencies, boolean ipv6InDns,
                           boolean ipv6InVpc) {

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, List<String> logicalIpv6Addresses,
                        String transportAddress, String transportIpv6Address,
                        Set<String> groupIds, List<SecurityGroup> groups,
                        List<ControlConnection> controlConnections, boolean instanceMetadataAllowed,
                        Set<String> additionalTransportAddresses, List<ControlListener> controlListeners,
                        Map<String, ControlConnection> nativePeerDependencies, boolean ipv6InDns) {
            this(accountId, region, vpcId, eniId, logicalAddress, logicalIpv6Addresses, transportAddress,
                    transportIpv6Address, groupIds, groups, controlConnections, instanceMetadataAllowed,
                    additionalTransportAddresses, controlListeners, nativePeerDependencies, ipv6InDns, false);
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, List<String> logicalIpv6Addresses,
                        String transportAddress, String transportIpv6Address,
                        Set<String> groupIds, List<SecurityGroup> groups,
                        List<ControlConnection> controlConnections, boolean instanceMetadataAllowed,
                        Set<String> additionalTransportAddresses, List<ControlListener> controlListeners,
                        Map<String, ControlConnection> nativePeerDependencies) {
            this(accountId, region, vpcId, eniId, logicalAddress, logicalIpv6Addresses, transportAddress,
                    transportIpv6Address, groupIds, groups, controlConnections, instanceMetadataAllowed,
                    additionalTransportAddresses, controlListeners, nativePeerDependencies, false);
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, List<String> logicalIpv6Addresses,
                        String transportAddress, String transportIpv6Address,
                        Set<String> groupIds, List<SecurityGroup> groups,
                        List<ControlConnection> controlConnections, boolean instanceMetadataAllowed,
                        Set<String> additionalTransportAddresses) {
            this(accountId, region, vpcId, eniId, logicalAddress, logicalIpv6Addresses, transportAddress,
                    transportIpv6Address, groupIds, groups, controlConnections, instanceMetadataAllowed,
                    additionalTransportAddresses, List.of());
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, String transportAddress, Set<String> groupIds,
                        List<SecurityGroup> groups, List<ControlConnection> controlConnections,
                        boolean instanceMetadataAllowed, Set<String> additionalTransportAddresses,
                        List<ControlListener> controlListeners) {
            this(accountId, region, vpcId, eniId, logicalAddress, List.of(), transportAddress, null, groupIds,
                    groups, controlConnections, instanceMetadataAllowed, additionalTransportAddresses, controlListeners);
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, List<String> logicalIpv6Addresses,
                        String transportAddress, String transportIpv6Address,
                        Set<String> groupIds, List<SecurityGroup> groups) {
            this(accountId, region, vpcId, eniId, logicalAddress, logicalIpv6Addresses, transportAddress,
                    transportIpv6Address, groupIds, groups, List.of(), true, Set.of());
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, String transportAddress, Set<String> groupIds,
                        List<SecurityGroup> groups, List<ControlConnection> controlConnections,
                        boolean instanceMetadataAllowed, Set<String> additionalTransportAddresses) {
            this(accountId, region, vpcId, eniId, logicalAddress, List.of(), transportAddress, null, groupIds,
                    groups, controlConnections, instanceMetadataAllowed, additionalTransportAddresses);
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, String transportAddress, Set<String> groupIds,
                        List<SecurityGroup> groups) {
            this(accountId, region, vpcId, eniId, logicalAddress, List.of(), transportAddress, null, groupIds,
                    groups);
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, List<String> logicalIpv6Addresses,
                        String transportAddress, String transportIpv6Address,
                        Set<String> groupIds, List<SecurityGroup> groups,
                        List<ControlConnection> controlConnections, boolean instanceMetadataAllowed,
                        Set<String> additionalTransportAddresses, List<ControlListener> controlListeners) {
            this(accountId, region, vpcId, eniId, logicalAddress, logicalIpv6Addresses, transportAddress,
                    transportIpv6Address, groupIds, groups, controlConnections, instanceMetadataAllowed,
                    additionalTransportAddresses, controlListeners, Map.of());
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, String transportAddress, Set<String> groupIds,
                        List<SecurityGroup> groups, List<ControlConnection> controlConnections,
                        boolean instanceMetadataAllowed, Set<String> additionalTransportAddresses,
                        List<ControlListener> controlListeners, Map<String, ControlConnection> nativePeerDependencies) {
            this(accountId, region, vpcId, eniId, logicalAddress, List.of(), transportAddress, null, groupIds,
                    groups, controlConnections, instanceMetadataAllowed, additionalTransportAddresses,
                    controlListeners, nativePeerDependencies);
        }

        public Endpoint {
            logicalIpv6Addresses = logicalIpv6Addresses == null ? List.of() : List.copyOf(logicalIpv6Addresses);
            controlConnections = List.copyOf(controlConnections);
            controlListeners = List.copyOf(controlListeners);
            additionalTransportAddresses = Set.copyOf(additionalTransportAddresses);
            nativePeerDependencies = Map.copyOf(nativePeerDependencies);
            nativePeerDependencies.keySet().forEach(Ec2NativePeerDependencies::requireHostname);
            if ((!instanceMetadataAllowed && !nativePeerDependencies.isEmpty())
                    || !controlConnections.containsAll(nativePeerDependencies.values())) {
                throw new IllegalArgumentException("Native peer DNS requires its EC2 endpoint's exact control admission");
            }
            if (additionalTransportAddresses.stream().anyMatch(address -> !literal(address))) {
                throw new IllegalArgumentException("Transport addresses must be literal IP addresses");
            }
        }

        /** The same ENI identity with the policy the manager re-resolved. */
        public Endpoint withPolicy(Set<String> groupIds, List<SecurityGroup> groups) {
            return new Endpoint(accountId, region, vpcId, eniId, logicalAddress, logicalIpv6Addresses,
                    transportAddress, transportIpv6Address, groupIds, groups, controlConnections,
                    instanceMetadataAllowed, additionalTransportAddresses, controlListeners, nativePeerDependencies,
                    ipv6InDns, ipv6InVpc);
        }

        /** The same ENI and policy, holding {@code addresses} as its IPv6 addresses now. */
        public Endpoint withIpv6Addresses(List<String> addresses) {
            return new Endpoint(accountId, region, vpcId, eniId, logicalAddress, addresses, transportAddress,
                    transportIpv6Address, groupIds, groups, controlConnections,
                    instanceMetadataAllowed, additionalTransportAddresses, controlListeners, nativePeerDependencies,
                    ipv6InDns, ipv6InVpc);
        }

        /** Whether this is a guest with IPv6 and {@code node} a load balancer's node that serves these. */
        public boolean hasIpv6PathTo(Endpoint node) {
            return ipv6InVpc && !ipv6InDns && node.ipv6InVpc && node.ipv6InDns;
        }

        public boolean sameVpc(Endpoint other) {
            return accountId.equals(other.accountId) && region.equals(other.region) && vpcId.equals(other.vpcId);
        }

        SecurityGroupPolicy.Peer peer(String address) {
            return new SecurityGroupPolicy.Peer(address, accountId, vpcId, groupIds);
        }

        /**
         * The (logical, transport) pairs a peer's rules are written for. An IPv6 address pairs only with the IPv6
         * transport: emitted against the IPv4 one, a rule allowing a peer's IPv6 range would admit IPv4 traffic no
         * permission allows.
         */
        List<AddressIdentity> identities() {
            List<AddressIdentity> identities = new ArrayList<>();
            if (literal(logicalAddress) && literal(transportAddress)) {
                identities.add(new AddressIdentity(logicalAddress, transportAddress));
            }
            if (literal(transportIpv6Address)) {
                for (String address : logicalIpv6Addresses) {
                    if (literal(address)) {
                        identities.add(new AddressIdentity(address, transportIpv6Address));
                    }
                }
            }
            return identities;
        }

        List<AddressIdentity> identities(boolean includeAdditionalAddresses) {
            List<AddressIdentity> identities = identities();
            if (includeAdditionalAddresses && literal(logicalAddress)
                    && additionalTransportAddresses.contains(logicalAddress)) {
                // On its native VPC interface a guest sends from its own VPC addresses. Guest IPv6 puts the ENI's
                // IPv6 there too, so that address is its own transport, as its IPv4 VPC address already is. It never
                // pairs with the IPv4 Docker transport.
                for (String address : logicalIpv6Addresses) {
                    AddressIdentity own = new AddressIdentity(address, address);
                    if (literal(address) && !identities.contains(own)) {
                        identities.add(own);
                    }
                }
            }
            if (includeAdditionalAddresses) {
                for (String address : additionalTransportAddresses) {
                    if (address.equals(logicalAddress) || logicalIpv6Addresses.contains(address)) {
                        identities.add(new AddressIdentity(address, address));
                    } else if (address.contains(":")) {
                        for (String logicalIpv6Address : logicalIpv6Addresses) {
                            if (literal(logicalIpv6Address) && logicalIpv6Address.contains(":")) {
                                identities.add(new AddressIdentity(logicalIpv6Address, address));
                            }
                        }
                    } else if (literal(logicalAddress) && !logicalAddress.contains(":")) {
                        identities.add(new AddressIdentity(logicalAddress, address));
                    }
                }
            }
            return identities;
        }

        List<String> visibleTransports(Endpoint target, boolean isolatedAddressSpaces) {
            if (!isolatedAddressSpaces || sameVpc(target)) {
                return transports();
            }
            List<String> visible = new ArrayList<>(2);
            if (literal(transportAddress)) {
                visible.add(transportAddress);
            }
            if (literal(transportIpv6Address)) {
                visible.add(transportIpv6Address);
            }
            return visible;
        }

        /** Every Docker address the endpoint's traffic can carry, whether or not an identity uses it. */
        List<String> transports() {
            List<String> transports = new ArrayList<>(2);
            if (literal(transportAddress)) {
                transports.add(transportAddress);
            }
            if (literal(transportIpv6Address)) {
                transports.add(transportIpv6Address);
            }
            additionalTransportAddresses.stream().sorted().filter(address -> !transports.contains(address))
                    .forEach(transports::add);
            return transports;
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, String transportAddress, Set<String> groupIds,
                        List<SecurityGroup> groups, List<ControlConnection> controlConnections,
                        boolean instanceMetadataAllowed) {
            this(accountId, region, vpcId, eniId, logicalAddress, transportAddress, groupIds, groups,
                    controlConnections, instanceMetadataAllowed, Set.of());
        }

        public Endpoint(String accountId, String region, String vpcId, String eniId,
                        String logicalAddress, String transportAddress, Set<String> groupIds,
                        List<SecurityGroup> groups, Set<String> additionalTransportAddresses) {
            this(accountId, region, vpcId, eniId, logicalAddress, transportAddress, groupIds, groups,
                    List.of(), true, additionalTransportAddresses);
        }

        List<String> transportAddresses() {
            Set<String> addresses = new LinkedHashSet<>();
            if (literal(transportAddress)) {
                addresses.add(transportAddress);
            }
            additionalTransportAddresses.stream().sorted().forEach(addresses::add);
            return List.copyOf(addresses);
        }

        SecurityGroupPolicy.Peer peer() {
            return new SecurityGroupPolicy.Peer(logicalAddress, accountId, vpcId, groupIds);
        }
    }

    record AddressIdentity(String logical, String transport) {
    }

    /** A service-owned TCP endpoint, such as one execution environment's Lambda Runtime API. */
    public record ControlConnection(String address, int port) {
        public ControlConnection {
            if (!literal(address) || port < 1 || port > 65535) {
                throw new IllegalArgumentException("Control connections require a literal IP and one TCP port");
            }
        }
    }

    /** A service-owned listener reached only from its controller's literal address. */
    public record ControlListener(String controllerAddress, int port) {
        public ControlListener {
            if (!literal(controllerAddress) || port < 1 || port > 65535) {
                throw new IllegalArgumentException("Control listeners require a literal controller IP and one TCP port");
            }
        }
    }

    /**
     * The interfaces of an Interface endpoint for an AWS service in the target's VPC. The target's own namespace
     * translates what it sends them, so the endpoint's inbound rules are decided there, beside the target's outbound
     * ones.
     */
    public record ServiceEndpoint(List<String> addresses, Set<String> groupIds, List<SecurityGroup> groups,
                                  Map<String, List<String>> prefixLists) {}

    /**
     * Security groups of a load balancer whose health checks and forwarded requests Floci sends from
     * its own address. On AWS that traffic comes from load-balancer nodes in these groups.
     */
    public record EmulatorOrigin(String accountId, String region, String vpcId, Set<String> groupIds) {
        public EmulatorOrigin {
            groupIds = Set.copyOf(groupIds);
        }
    }

    /**
     * A hot-attached interface's device in a protected namespace. Its own security groups are enforced in
     * a chain pair of its own, which the namespace's base chains enter for that device only.
     */
    public record AttachedDevice(String device, String eniId) {
        private static final Pattern DEVICE = Pattern.compile("[A-Za-z0-9_.-]{1,15}");
        private static final Pattern ENI = Pattern.compile("eni-[0-9a-z]{1,40}");

        public AttachedDevice {
            if (device == null || !DEVICE.matcher(device).matches() || "lo".equals(device)) {
                throw new IllegalArgumentException("An attached device needs a plain interface name");
            }
            if (eniId == null || !ENI.matcher(eniId).matches()) {
                throw new IllegalArgumentException("An attached device needs its network interface id");
            }
        }

        String ingressChain() {
            return "attached_" + eniId.replace('-', '_') + "_ingress";
        }

        String egressChain() {
            return "attached_" + eniId.replace('-', '_') + "_egress";
        }

        String forwardIngressChain() {
            return "attached_" + eniId.replace('-', '_') + "_fwd_ingress";
        }

        String forwardEgressChain() {
            return "attached_" + eniId.replace('-', '_') + "_fwd_egress";
        }
    }

    public static String initialRuleset() {
        return "add table inet floci_sg\n"
                + "add chain inet floci_sg ingress { type filter hook input priority -10; policy drop; }\n"
                + "add chain inet floci_sg egress { type filter hook output priority -10; policy drop; }\n"
                + linkLocalForwardPolicy()
                + FORWARD_CHAINS;
    }

    /**
     * The forward hook's security-group chains, after {@link #linkLocalForwardPolicy}'s: a connection routed through
     * the namespace is forwarded only if the inbound rules of the interface it arrives on accept it in
     * {@code forward_in} and the outbound rules of the one it leaves by accept it in {@code forward_out}, as AWS
     * applies an instance's security groups to the traffic it forwards. An accept ends only its own base chain, so the
     * two checks need two. Both drop what they do not accept, so a namespace forwards nothing before its first policy,
     * or once it is quarantined.
     */
    static final String FORWARD_CHAINS =
            "add chain inet floci_sg forward_in { type filter hook forward priority -9; policy drop; }\n"
            + "add chain inet floci_sg forward_out { type filter hook forward priority -8; policy drop; }\n"
            + "add chain inet floci_sg fwd_ingress\n"
            + "add chain inet floci_sg fwd_egress\n";

    /**
     * What a quarantined namespace keeps: no rule in its input, output or forward chains, whose policies then drop
     * everything but what the link-local forward policy already drops. The forward chains are declared first, for a
     * namespace an earlier Floci set up without them.
     */
    public static String quarantineRuleset() {
        return "flush chain inet floci_sg ingress\n"
                + "flush chain inet floci_sg egress\n"
                + FORWARD_CHAINS
                + "flush chain inet floci_sg forward_in\n"
                + "flush chain inet floci_sg forward_out\n"
                + "flush chain inet floci_sg fwd_ingress\n"
                + "flush chain inet floci_sg fwd_egress\n";
    }

    /**
     * The namespace's forward hook: no packet from or to a link-local address is forwarded, whichever device it
     * arrives on or leaves by, as on AWS, where a link-local address never leaves its host. Without it, a packet
     * routed into the namespace for such an address would leave it again for the Docker network. The connection's
     * original destination is matched too, so a connection a NAT rule rewrote is dropped as well. Every other
     * forwarded packet is left as it is.
     *
     * <p>The one exception is Floci's own: on an EKS worker whose security groups are enforced, the node's forward
     * rewrites its pods' requests for the Pod Identity address to Floci's credentials endpoint in this namespace, and
     * those are forwarded ({@link #POD_IDENTITY_REWRITE}). Its connections, replies included, pass; one to that address
     * that no rule rewrote is still dropped, as is every other link-local destination.
     *
     * <p>It is the same for every interface of the namespace, so it is part of the initial ruleset, before any
     * workload runs, and of every primary policy, for a namespace an earlier Floci set up without it. It applies no
     * security group: any other packet routed through the namespace is forwarded as before.
     */
    static String linkLocalForwardPolicy() {
        StringBuilder rules = new StringBuilder(
                "add chain inet floci_sg forward { type filter hook forward priority -10; policy accept; }\n")
                .append("flush chain inet floci_sg forward\n")
                .append("add rule inet floci_sg forward ").append(POD_IDENTITY_REWRITE).append(" accept\n");
        for (String range : UNROUTED) {
            appendRule(rules, "forward", "saddr", range, "drop");
            appendRule(rules, "forward", "daddr", range, "drop");
            appendRule(rules, "forward", "ct original ", "daddr", range, "drop");
        }
        return rules.toString();
    }

    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                 Map<String, List<String>> prefixLists) {
        return compile(target, peers, prefixLists, List.of());
    }

    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                 Map<String, List<String>> prefixLists, List<String> vpcResolvers) {
        return compile(target, peers, prefixLists, vpcResolvers, false);
    }

    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                  Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                                  boolean isolatedAddressSpaces) {
        return compile(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, peer -> true);
    }

    /**
     * Compiles {@code target}'s policy, granting security-group accepts only to {@code admitted} peers.
     * A managed peer that is not admitted keeps its drop rules, so the result never accepts more
     * than the policy compiled with every peer admitted: it only withholds accepts toward peers.
     */
    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                  Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                                  boolean isolatedAddressSpaces, Predicate<Endpoint> admitted) {
        return compile(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, admitted,
                List.of(), List.of());
    }

    /**
     * As above, and an ingress rule that references a security group of an {@code emulatorOrigins}
     * load balancer in the target's VPC also accepts that traffic from {@code emulatorAddresses},
     * the addresses Floci sends it from. Only group references match, never CIDR rules.
     */
    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                  Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                                  boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                                  Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses) {
        return compile(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, admitted,
                emulatorOrigins, emulatorAddresses, Set.of());
    }

    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                  Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                                  boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                                  Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses,
                                  Set<String> routedPublicAddresses) {
        return compile(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, admitted, emulatorOrigins,
                emulatorAddresses, routedPublicAddresses, List.of());
    }

    /**
     * As above, for a namespace that also holds hot-attached devices. Each device's traffic enters only its
     * own chain pair and is dropped if that chain returns, so the primary interface's rules never see it.
     * With no attached device the ruleset is exactly the one above.
     */
    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                  Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                                  boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                                  Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses,
                                  Set<String> routedPublicAddresses, List<AttachedDevice> attachedDevices) {
        return compile(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, admitted, emulatorOrigins,
                emulatorAddresses, routedPublicAddresses, attachedDevices, ClosedDevices.NONE, List.of());
    }

    /**
     * As above, and nothing passes by the {@code closed} devices, established connections included. What the target
     * sends to {@code serviceEndpoints} passes when its outbound rules and the endpoint's inbound ones both admit it.
     */
    public static String compile(Endpoint target, Collection<Endpoint> peers,
                                  Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                                  boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                                  Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses,
                                  Set<String> routedPublicAddresses, List<AttachedDevice> attachedDevices,
                                  ClosedDevices closed, List<ServiceEndpoint> serviceEndpoints) {
        return compile(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, admitted, emulatorOrigins,
                emulatorAddresses, routedPublicAddresses, attachedDevices, closed, serviceEndpoints, false);
    }

    /**
     * What {@link #compile} decides: its policy without the rules of any managed peer that gets the same verdicts from
     * the range rules (see {@link #settledByRanges}). Two policies with equal decisions treat every packet alike, so a
     * namespace that holds one needs no write for the other, whichever peers came or went in between. A target that
     * accepts nothing in and everything out, as most functions and tasks do, decides the same whoever its peers are.
     */
    static String decisions(Endpoint target, Collection<Endpoint> peers,
                            Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                            boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                            Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses,
                            Set<String> routedPublicAddresses, List<AttachedDevice> attachedDevices) {
        return decisions(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, admitted, emulatorOrigins,
                emulatorAddresses, routedPublicAddresses, attachedDevices, ClosedDevices.NONE, List.of());
    }

    static String decisions(Endpoint target, Collection<Endpoint> peers,
                            Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                            boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                            Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses,
                            Set<String> routedPublicAddresses, List<AttachedDevice> attachedDevices,
                            ClosedDevices closed, List<ServiceEndpoint> serviceEndpoints) {
        return compile(target, peers, prefixLists, vpcResolvers, isolatedAddressSpaces, admitted, emulatorOrigins,
                emulatorAddresses, routedPublicAddresses, attachedDevices, closed, serviceEndpoints, true);
    }

    private static String compile(Endpoint target, Collection<Endpoint> peers,
                                  Map<String, List<String>> prefixLists, List<String> vpcResolvers,
                                  boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                                  Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses,
                                  Set<String> routedPublicAddresses, List<AttachedDevice> attachedDevices,
                                  ClosedDevices closed, List<ServiceEndpoint> serviceEndpoints,
                                  boolean decisionsOnly) {
        if (target == null || target.groups() == null || target.groups().isEmpty()) {
            throw new IllegalArgumentException("Protected endpoint needs at least one security group");
        }
        StringBuilder rules = new StringBuilder("flush chain inet floci_sg ingress\n")
                .append("flush chain inet floci_sg egress\n");
        List<AttachedDevice> devices = attachedDevices.stream()
                .sorted(Comparator.comparing(AttachedDevice::device)).toList();
        if (devices.stream().map(AttachedDevice::device).distinct().count() != devices.size()) {
            throw new IllegalArgumentException("Two attached interfaces cannot share one device");
        }
        appendClosed(rules, "ingress", "egress", closed, devices);
        for (AttachedDevice device : devices) {
            rules.append("add chain inet floci_sg ").append(device.ingressChain()).append('\n')
                    .append("add chain inet floci_sg ").append(device.egressChain()).append('\n')
                    .append("add rule inet floci_sg ingress iifname \"").append(device.device())
                    .append("\" jump ").append(device.ingressChain()).append('\n')
                    .append("add rule inet floci_sg ingress iifname \"").append(device.device()).append("\" drop\n")
                    .append("add rule inet floci_sg egress oifname \"").append(device.device())
                    .append("\" jump ").append(device.egressChain()).append('\n')
                    .append("add rule inet floci_sg egress oifname \"").append(device.device()).append("\" drop\n");
        }
        rules.append(linkLocalForwardPolicy());
        if (!target.instanceMetadataAllowed()) {
            // Lambda has no EC2 instance metadata, even after DNAT or a control-endpoint override.
            rules.append("add rule inet floci_sg egress ip daddr 169.254.169.254 drop\n")
                    .append("add rule inet floci_sg egress ip6 daddr fd00:ec2::254 drop\n")
                    .append("add rule inet floci_sg egress meta l4proto tcp"
                            + " ct original ip daddr 169.254.169.254 ct original proto-dst 80 drop\n")
                    .append("add rule inet floci_sg egress meta l4proto tcp"
                            + " ct original ip6 daddr fd00:ec2::254 ct original proto-dst 80 drop\n");
        }
        // What a load balancer hands on for a caller arrives there too, and is the caller's, not the namespace's own.
        rules.append("add rule inet floci_sg ingress iifname lo meta mark != ").append(CallerRelay.DECIDED)
                .append(" accept\n")
                .append("add rule inet floci_sg egress oifname lo accept\n")
                .append("add rule inet floci_sg ingress ct state established,related accept\n")
                .append("add rule inet floci_sg egress ct state established,related accept\n");

        // A running endpoint can gain public routing before its next policy refresh.
        // Keep the original-tuple policy installed before that routing enables DNAT.
        appendTranslatedApiPolicy(rules, target, prefixLists, serviceEndpoints);

        // Docker's embedded DNS listens on loopback but forwards from this namespace. Security
        // groups never filter the VPC resolver on AWS. Only DNS is exempt, because the resolver
        // address also serves Floci's API. DHCP and the link-local metadata endpoint are the
        // other local infrastructure exceptions.
        for (String server : vpcResolvers) {
            String family = server.contains(":") ? "ip6" : "ip";
            rules.append("add rule inet floci_sg egress ").append(family).append(" daddr ").append(server)
                    .append(" udp dport 53 accept\n")
                    .append("add rule inet floci_sg egress ").append(family).append(" daddr ").append(server)
                    .append(" tcp dport 53 accept\n");
        }
        for (ControlConnection connection : target.controlConnections()) {
            appendRule(rules, "egress", "daddr", connection.address(),
                    "tcp dport " + connection.port() + " accept");
        }
        for (ControlListener listener : target.controlListeners()) {
            appendRule(rules, "ingress", "saddr", listener.controllerAddress(),
                    "tcp dport " + listener.port() + " accept");
        }
        rules.append("add rule inet floci_sg egress udp sport 68 udp dport 67 accept\n")
                .append("add rule inet floci_sg ingress udp sport 67 udp dport 68 accept\n");
        // IPv6 neighbor discovery is the link layer's address resolution, as ARP is for IPv4. Conntrack
        // leaves it untracked, so without these an IPv6 address on the VPC interface never resolves a neighbor.
        rules.append("add rule inet floci_sg egress ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit,"
                        + " nd-neighbor-advert } accept\n")
                .append("add rule inet floci_sg ingress ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit,"
                        + " nd-neighbor-advert } accept\n");
        if (target.instanceMetadataAllowed()) {
            rules.append("add rule inet floci_sg egress ip daddr 169.254.169.254 accept\n")
                // OUTPUT DNAT runs before this filter. Exempt only traffic originally sent to
                // IMDS, not direct connections to the emulator's metadata or API ports.
                .append("add rule inet floci_sg egress meta l4proto tcp"
                        + " ct original ip daddr 169.254.169.254 ct original proto-dst 80 accept\n")
                    .append("add rule inet floci_sg ingress ip saddr 169.254.169.254 accept\n");
        }

        rules.append("add rule inet floci_sg egress ip daddr ").append(ECS_TASK_METADATA_ADDRESS)
                .append(" tcp dport 80 accept\n");
        // The same endpoint once the namespace has rewritten it to the credentials proxy's address on the Docker
        // network (an internal network drops link-local traffic on its bridge). Only the connection originally
        // sent to the endpoint's port 80 and rewritten by the namespace's own output hook passes.
        rules.append("add rule inet floci_sg egress ").append(ECS_TASK_REWRITE).append(" accept\n");
        // The EKS Pod Identity agent's address, which an EKS node forwards to Floci's credentials endpoint with
        // NAT: only a connection the node's forward rewrote. One an instance with no forward sends there is left
        // to its groups' egress rules.
        rules.append("add rule inet floci_sg egress ").append(POD_IDENTITY_REWRITE).append(" accept\n");

        List<Endpoint> managed = peers == null ? List.of() : peers.stream()
                .filter(peer -> !target.eniId().equals(peer.eniId()))
                .filter(peer -> !peer.transports().isEmpty())
                .toList();
        routedPublicAddresses = withIpv6Frontends(routedPublicAddresses, target, managed);
        Settled settled = decisionsOnly
                ? Settled.of(target, managed, prefixLists, isolatedAddressSpaces, admitted, routedPublicAddresses)
                : Settled.NONE;
        appendGroupRules(rules, "ingress", "egress", target, managed, prefixLists, isolatedAddressSpaces, admitted,
                emulatorOrigins, emulatorAddresses, routedPublicAddresses, settled);
        if (isolatedAddressSpaces) {
            // Native private addresses can repeat across VPCs. The resolver identifies a
            // namespace by its unique control address, including when a client binds its ENI.
            if (!literal(target.transportAddress()) || target.transportAddress().contains(":")) {
                throw new IllegalArgumentException("Isolated IPv4 VPCs require an IPv4 control transport");
            }
            rules.append("add table ip floci_vpc_dns\n")
                    .append("add chain ip floci_vpc_dns source { type nat hook postrouting priority srcnat; }\n")
                    .append("flush chain ip floci_vpc_dns source\n");
            for (String resolver : vpcResolvers) {
                if (literal(resolver) && !resolver.contains(":")) {
                    rules.append("add rule ip floci_vpc_dns source ip daddr ").append(resolver)
                            .append(" meta l4proto { tcp, udp } th dport 53 snat to ")
                            .append(target.transportAddress()).append('\n');
                }
            }
        }
        appendForwardPolicy(rules, target, managed, prefixLists, isolatedAddressSpaces, admitted, emulatorOrigins,
                emulatorAddresses, routedPublicAddresses, devices, closed, settled);
        return rules.toString();
    }

    /** {@code routed} and the IPv6 addresses at which another VPC's client with IPv6 finds the load balancers' nodes. */
    private static Set<String> withIpv6Frontends(Set<String> routed, Endpoint target, List<Endpoint> managed) {
        if (!target.ipv6InVpc()) {
            return routed;
        }
        Set<String> all = new HashSet<>(routed);
        managed.stream().filter(peer -> target.hasIpv6PathTo(peer) && !target.sameVpc(peer))
                .map(Endpoint::transportIpv6Address)
                .filter(SecurityGroupNftCompiler::literal).forEach(all::add);
        return all;
    }

    /** Before any other rule of the two chains: a connection opened while a device is closed would stay accepted. */
    private static void appendClosed(StringBuilder rules, String arriving, String leaving, ClosedDevices closed,
                                     List<AttachedDevice> attached) {
        List<String> named = attached.stream().map(AttachedDevice::device).toList();
        for (String match : closed.matches("iifname", named)) {
            rules.append("add rule inet floci_sg ").append(arriving).append(' ').append(match).append(" drop\n");
        }
        for (String match : closed.matches("oifname", named)) {
            rules.append("add rule inet floci_sg ").append(leaving).append(' ').append(match).append(" drop\n");
        }
    }

    /**
     * The devices Floci gives a security-group namespace that a forwarded connection can cross, each an interface
     * whose security groups apply to what crosses it: Docker's network attachments ({@code ethN}, a hot-attached
     * interface's among them), the IP-in-IP tunnels of its VPC routes ({@code flpN}), and the kernel's fallback
     * tunnels, {@code tunl0}, {@code sit0} and {@code ip6tnl0}, which a namespace has once their modules are
     * loaded. Any other device is the workload's own, such as the pod bridge of a node that runs its pods in
     * the namespace, which no security group filters on AWS either.
     */
    static final List<String> INTERFACE_DEVICES = List.of("eth*", VpcRoutes.TUNNEL_PREFIX + "*", "tunl0", "sit0",
            "ip6tnl0");

    /**
     * The policy for connections routed through the namespace ({@link #FORWARD_CHAINS}): established and related
     * traffic, then each attached interface's own chains for what arrives on or leaves by its device, and the primary
     * interface's for every other device of {@link #INTERFACE_DEVICES}. A connection from or to any other device
     * meets only the rules of the interface at its other end. Those hold the security groups' rules alone: the
     * namespace's own admissions, loopback, DHCP, the resolver, metadata and control connections among them, are for
     * its own traffic, never for a connection another machine routes through it.
     */
    private static void appendForwardPolicy(StringBuilder rules, Endpoint target, List<Endpoint> managed,
                                            Map<String, List<String>> prefixLists, boolean isolatedAddressSpaces,
                                            Predicate<Endpoint> admitted, Collection<EmulatorOrigin> emulatorOrigins,
                                            List<String> emulatorAddresses, Set<String> routedPublicAddresses,
                                            List<AttachedDevice> devices, ClosedDevices closed, Settled settled) {
        rules.append(FORWARD_CHAINS)
                .append("flush chain inet floci_sg forward_in\n")
                .append("flush chain inet floci_sg forward_out\n")
                .append("flush chain inet floci_sg fwd_ingress\n")
                .append("flush chain inet floci_sg fwd_egress\n");
        appendClosed(rules, "forward_in", "forward_out", closed, devices);
        rules.append("add rule inet floci_sg forward_in ct state established,related accept\n")
                .append("add rule inet floci_sg forward_out ct state established,related accept\n")
                // Floci's own rewrite of the Pod Identity address, which the forward chain accepts ahead of
                // its drops: an accept ends only its own base chain, so these two say it again. The address
                // never leaves its node on AWS, so no group's rule applies to it. Only a NAT rule makes the
                // match, so it relies on no workload in the namespace holding CAP_NET_ADMIN: see
                // ContainerLifecycleManager's refusal of a privileged security-group workload.
                .append("add rule inet floci_sg forward_in ").append(POD_IDENTITY_REWRITE).append(" accept\n")
                .append("add rule inet floci_sg forward_out ").append(POD_IDENTITY_REWRITE).append(" accept\n");
        for (AttachedDevice device : devices) {
            rules.append("add chain inet floci_sg ").append(device.forwardIngressChain()).append('\n')
                    .append("add chain inet floci_sg ").append(device.forwardEgressChain()).append('\n')
                    .append("add rule inet floci_sg forward_in iifname \"").append(device.device())
                    .append("\" jump ").append(device.forwardIngressChain()).append('\n')
                    .append("add rule inet floci_sg forward_in iifname \"").append(device.device()).append("\" drop\n")
                    .append("add rule inet floci_sg forward_out oifname \"").append(device.device())
                    .append("\" jump ").append(device.forwardEgressChain()).append('\n')
                    .append("add rule inet floci_sg forward_out oifname \"").append(device.device())
                    .append("\" drop\n");
        }
        for (String pattern : INTERFACE_DEVICES) {
            rules.append("add rule inet floci_sg forward_in iifname \"").append(pattern).append("\" jump fwd_ingress\n")
                    .append("add rule inet floci_sg forward_in iifname \"").append(pattern).append("\" drop\n")
                    .append("add rule inet floci_sg forward_out oifname \"").append(pattern)
                    .append("\" jump fwd_egress\n")
                    .append("add rule inet floci_sg forward_out oifname \"").append(pattern).append("\" drop\n");
        }
        // A device of the workload's own, as a pod bridge of a node that runs its pods here: what crosses it meets only
        // the interface at the other end.
        rules.append("add rule inet floci_sg forward_in accept\n")
                .append("add rule inet floci_sg forward_out accept\n");
        appendGroupRules(rules, "fwd_ingress", "fwd_egress", target, managed, prefixLists, isolatedAddressSpaces,
                admitted, emulatorOrigins, emulatorAddresses, routedPublicAddresses, settled);
    }

    /**
     * {@code target}'s security-group rules, its inbound ones in {@code ingressChain} and its outbound ones in
     * {@code egressChain}: managed peers' accepts and drops, then ranges and prefix lists. None of the namespace's own
     * admissions. The addresses in {@code settledPeers} get none of their own.
     */
    private static void appendGroupRules(StringBuilder rules, String ingressChain, String egressChain, Endpoint target,
                                         List<Endpoint> managed, Map<String, List<String>> prefixLists,
                                         boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                                         Collection<EmulatorOrigin> emulatorOrigins, List<String> emulatorAddresses,
                                         Set<String> routedPublicAddresses, Settled settledPeers) {
        for (boolean egress : new boolean[]{false, true}) {
            String chain = egress ? egressChain : ingressChain;
            String addressField = egress ? "daddr" : "saddr";
            Set<String> settled = egress ? settledPeers.egress() : settledPeers.ingress();
            if (egress && settledPeers == null) {
                // DNS gives this address to clients in a VPC, and no route leads there from one without IPv6 of its
                // own, whatever the groups allow. Refused at once, they go on to the IPv4 address; dropped, each
                // connect would wait for its timeout. A reset, since the kernel holds an ICMP error back for a second
                // while connect() is in progress.
                managed.stream().filter(peer -> peer.ipv6InDns() && !target.hasIpv6PathTo(peer))
                        .map(Endpoint::transportIpv6Address)
                        .filter(SecurityGroupNftCompiler::literal).forEach(address -> appendRule(rules, chain,
                                addressField, address, "meta l4proto tcp reject with tcp reset"));
            }
            for (SecurityGroup group : target.groups()) {
                List<IpPermission> permissions = egress
                        ? group.getIpPermissionsEgress() : group.getIpPermissions();
                if (permissions == null) {
                    continue;
                }
                for (IpPermission permission : permissions) {
                    String protocol = protocolExpression(permission);
                    if (protocol == null) {
                        continue;
                    }
                    for (Endpoint peer : managed) {
                        if (!admitted.test(peer)) {
                            continue;
                        }
                        for (AddressIdentity identity : peer.identities(!isolatedAddressSpaces || target.sameVpc(peer))) {
                            if (!settled.contains(identity.transport())
                                    && admits(target, group, permission, peer, identity, prefixLists,
                                            routedPublicAddresses)) {
                                appendRule(rules, chain, addressField, identity.transport(), protocol);
                            }
                        }
                    }
                    if (!egress && admitsEmulatorOrigin(target, group, permission, emulatorOrigins)) {
                        for (String address : emulatorAddresses) {
                            if (literal(address) && protocolFitsFamily(permission, address)) {
                                appendRule(rules, chain, addressField, address, protocol);
                            }
                        }
                    }
                }
            }
            // A managed peer must never fall through to a broad external CIDR rule
            // evaluated against its Docker bridge IP instead of its logical ENI address.
            for (Endpoint peer : managed) {
                List<String> visible = peer.visibleTransports(target, isolatedAddressSpaces);
                for (String address : visible) {
                    if (address.contains(":")) {
                        continue;
                    }
                    if (egress && admitted.test(peer) && routedPublicAddresses.contains(address)) {
                        // The native route policy controls its NAT/IGW path; evaluate public egress CIDRs below.
                        continue;
                    }
                    if (!settled.contains(address)) {
                        appendRule(rules, chain, addressField, address, "drop");
                    }
                }
            }
            for (SecurityGroup group : target.groups()) {
                List<IpPermission> permissions = egress
                        ? group.getIpPermissionsEgress() : group.getIpPermissions();
                if (permissions == null) {
                    continue;
                }
                for (IpPermission permission : permissions) {
                    String protocol = protocolExpression(permission);
                    if (protocol == null) {
                        continue;
                    }
                    for (String cidr : ranges(permission, prefixLists)) {
                        appendRule(rules, chain, addressField, cidr, protocol);
                    }
                }
            }
        }
    }

    /**
     * Whether {@code permission} admits the peer at {@code identity}'s logical address to its transport address. A peer
     * of another VPC whose transport address is one of {@code routedPublicAddresses} has that address for this VPC and no
     * other, in both directions, as its packets cross the internet gateways of both.
     */
    private static boolean admits(Endpoint target, SecurityGroup group, IpPermission permission, Endpoint peer,
                                  AddressIdentity identity, Map<String, List<String>> prefixLists,
                                  Set<String> routedPublicAddresses) {
        if (!protocolFitsFamily(permission, identity.transport())) {
            return false;
        }
        if (target.sameVpc(peer)) {
            return SecurityGroupPolicy.matchesPeer(group, permission, peer.peer(identity.logical()), prefixLists);
        }
        String address = routedPublicAddresses.contains(identity.transport())
                ? identity.transport() : identity.logical();
        return SecurityGroupPolicy.matchesPeerAddress(permission, peer.peer(address), prefixLists);
    }

    /** The address ranges {@code permission} names itself or by prefix list, of the families its protocol fits. */
    private static List<String> ranges(IpPermission permission, Map<String, List<String>> prefixLists) {
        Set<String> cidrs = new LinkedHashSet<>();
        if (permission.getIpRanges() != null) {
            permission.getIpRanges().forEach(range -> cidrs.add(range.getCidrIp()));
        }
        if (permission.getIpv6Ranges() != null) {
            permission.getIpv6Ranges().forEach(range -> cidrs.add(range.getCidrIpv6()));
        }
        if (permission.getPrefixListIds() != null && prefixLists != null) {
            permission.getPrefixListIds().forEach(ref ->
                    cidrs.addAll(prefixLists.getOrDefault(ref.getPrefixListId(), List.of())));
        }
        return cidrs.stream().filter(cidr -> SecurityGroupPolicy.validCidr(cidr) && protocolFitsFamily(permission, cidr))
                .toList();
    }

    /**
     * The managed peers' addresses that need no rules of their own in one direction: what the peers there are accepted
     * for, nothing for a peer not admitted yet, is exactly what the range rules accept for the address. A packet from or
     * to such an address gets the same verdict from the ranges, and from the drop after them, as from the peer's rules.
     */
    private static Set<String> settledByRanges(Endpoint target, boolean egress, List<Endpoint> managed,
                                               Map<String, List<String>> prefixLists, boolean isolatedAddressSpaces,
                                               Predicate<Endpoint> admitted, Set<String> routedPublicAddresses) {
        // By address, since the rules for one address decide together whichever peer they were written for.
        Map<String, Set<String>> accepted = new HashMap<>();
        for (Endpoint peer : managed) {
            peer.visibleTransports(target, isolatedAddressSpaces)
                    .forEach(address -> accepted.computeIfAbsent(address, ignored -> new HashSet<>()));
            for (AddressIdentity identity : peer.identities(!isolatedAddressSpaces || target.sameVpc(peer))) {
                accepted.computeIfAbsent(identity.transport(), ignored -> new HashSet<>());
            }
        }
        if (target.groups().stream().map(group -> egress ? group.getIpPermissionsEgress() : group.getIpPermissions())
                .allMatch(permissions -> permissions == null || permissions.isEmpty())) {
            return accepted.keySet();
        }
        Map<String, Set<String>> ranged = new HashMap<>();
        for (SecurityGroup group : target.groups()) {
            List<IpPermission> permissions = egress ? group.getIpPermissionsEgress() : group.getIpPermissions();
            for (IpPermission permission : permissions == null ? List.<IpPermission>of() : permissions) {
                String protocol = protocolExpression(permission);
                if (protocol == null) {
                    continue;
                }
                for (Endpoint peer : managed) {
                    if (admitted.test(peer)) {
                        for (AddressIdentity identity : peer.identities(!isolatedAddressSpaces || target.sameVpc(peer))) {
                            if (admits(target, group, permission, peer, identity, prefixLists,
                                    routedPublicAddresses)) {
                                accepted.get(identity.transport()).add(protocol);
                            }
                        }
                    }
                }
                for (String cidr : ranges(permission, prefixLists)) {
                    for (String address : accepted.keySet()) {
                        if (SecurityGroupPolicy.inCidr(address, cidr)) {
                            ranged.computeIfAbsent(address, ignored -> new HashSet<>()).add(protocol);
                        }
                    }
                }
            }
        }
        Set<String> settled = new HashSet<>();
        accepted.forEach((address, protocols) -> {
            if (verdict(protocols).equals(verdict(ranged.getOrDefault(address, Set.of())))) {
                settled.add(address);
            }
        });
        return settled;
    }

    /** {@link #settledByRanges} in each direction, once for the namespace's own chains and its forward ones. */
    private record Settled(Set<String> ingress, Set<String> egress) {
        static final Settled NONE = new Settled(Set.of(), Set.of());

        static Settled of(Endpoint target, List<Endpoint> managed, Map<String, List<String>> prefixLists,
                          boolean isolatedAddressSpaces, Predicate<Endpoint> admitted,
                          Set<String> routedPublicAddresses) {
            return new Settled(settledByRanges(target, false, managed, prefixLists, isolatedAddressSpaces, admitted,
                    routedPublicAddresses),
                    settledByRanges(target, true, managed, prefixLists, isolatedAddressSpaces, admitted,
                            routedPublicAddresses));
        }
    }

    /** What a set of protocol expressions accepts: everything as soon as one of them does. */
    private static Set<String> verdict(Set<String> protocols) {
        return protocols.contains("accept") ? Set.of("accept") : protocols;
    }

    /**
     * The policy of a hot-attached interface, for its own chain pair: its own security groups toward the
     * peers of its own VPC, exactly as {@link #compile} builds it for an interface that owns a namespace.
     * It never carries the namespace's control, resolver or metadata admissions, which stay on the
     * primary interface's device, and it is installed together with the primary policy that enters it.
     */
    public static String compileAttached(Endpoint attached, AttachedDevice device, Collection<Endpoint> peers,
                                         Map<String, List<String>> prefixLists, Predicate<Endpoint> admitted) {
        return compileAttached(attached, device, peers, prefixLists, admitted, false);
    }

    /** What {@link #compileAttached} decides, as {@link #decisions} is for a primary interface. */
    static String attachedDecisions(Endpoint attached, AttachedDevice device, Collection<Endpoint> peers,
                                    Map<String, List<String>> prefixLists, Predicate<Endpoint> admitted) {
        return compileAttached(attached, device, peers, prefixLists, admitted, true);
    }

    private static String compileAttached(Endpoint attached, AttachedDevice device, Collection<Endpoint> peers,
                                          Map<String, List<String>> prefixLists, Predicate<Endpoint> admitted,
                                          boolean decisionsOnly) {
        if (attached.instanceMetadataAllowed() || !attached.controlConnections().isEmpty()
                || !attached.controlListeners().isEmpty() || !attached.eniId().equals(device.eniId())) {
            throw new IllegalArgumentException("An attached interface's policy carries no namespace admissions");
        }
        String compiled = compile(attached, peers, prefixLists, List.of(), true, admitted, List.of(), List.of(),
                Set.of(), List.of(), ClosedDevices.NONE, List.of(), decisionsOnly);
        StringBuilder rules = new StringBuilder()
                .append("add chain inet floci_sg ").append(device.ingressChain()).append('\n')
                .append("add chain inet floci_sg ").append(device.egressChain()).append('\n')
                .append("add chain inet floci_sg ").append(device.forwardIngressChain()).append('\n')
                .append("add chain inet floci_sg ").append(device.forwardEgressChain()).append('\n');
        for (String line : compiled.split("\n")) {
            if (line.equals("add rule inet floci_sg egress ip daddr " + ECS_TASK_METADATA_ADDRESS
                    + " tcp dport 80 accept")) {
                continue;
            }
            if (line.startsWith("flush chain inet floci_sg ingress")
                    || line.startsWith("add rule inet floci_sg ingress ")) {
                rules.append(line.replaceFirst(" inet floci_sg ingress", " inet floci_sg " + device.ingressChain()));
            } else if (line.startsWith("flush chain inet floci_sg egress")
                    || line.startsWith("add rule inet floci_sg egress ")) {
                rules.append(line.replaceFirst(" inet floci_sg egress", " inet floci_sg " + device.egressChain()));
            } else if (line.equals("flush chain inet floci_sg fwd_ingress")
                    || line.startsWith("add rule inet floci_sg fwd_ingress ")) {
                rules.append(line.replaceFirst(" inet floci_sg fwd_ingress",
                        " inet floci_sg " + device.forwardIngressChain()));
            } else if (line.equals("flush chain inet floci_sg fwd_egress")
                    || line.startsWith("add rule inet floci_sg fwd_egress ")) {
                rules.append(line.replaceFirst(" inet floci_sg fwd_egress",
                        " inet floci_sg " + device.forwardEgressChain()));
            } else if (line.matches("(add table|add chain|flush chain|add rule) ip floci_vpc_dns\\b.*")
                    || line.matches("(add chain|flush chain|add rule) inet floci_sg forward\\b.*")
                    || line.matches("(add chain|flush chain|add rule) inet floci_sg"
                            + " (forward_in|forward_out|fwd_ingress|fwd_egress)\\b.*")) {
                // The namespace's resolver translation and forward hook belong to its primary interface.
                continue;
            } else {
                throw new IllegalStateException("Unexpected rule for an attached interface: " + line);
            }
            rules.append('\n');
        }
        return rules.toString();
    }

    private static void appendTranslatedApiPolicy(StringBuilder rules, Endpoint target,
                                                  Map<String, List<String>> prefixLists,
                                                  List<ServiceEndpoint> serviceEndpoints) {
        // By verdict, as a VPC can have many endpoints, each with an interface in every zone.
        Map<String, Set<String>> decided = new TreeMap<>();
        for (ServiceEndpoint endpoint : serviceEndpoints) {
            for (String address : endpoint.addresses()) {
                SecurityGroupPolicy.Peer destination = new SecurityGroupPolicy.Peer(address, target.accountId(),
                        target.vpcId(), endpoint.groupIds());
                for (int port : List.of(80, 443)) {
                    boolean allowed = SecurityGroupPolicy.allows(target.groups(), true, "tcp", port, -1, destination,
                            prefixLists) && SecurityGroupPolicy.allows(endpoint.groups(), false, "tcp", port, -1,
                            target.peer(), endpoint.prefixLists());
                    decided.computeIfAbsent(port + (allowed ? " counter accept" : " counter drop"),
                            ignored -> new TreeSet<>()).add(address);
                }
            }
        }
        decided.forEach((verdict, addresses) -> rules.append("add rule inet floci_sg egress meta l4proto tcp"
                + " ct direction original ct status dnat ct original ip daddr { ").append(String.join(", ", addresses))
                .append(" } ct original proto-dst ").append(verdict).append('\n'));
        // Gateway endpoint destinations are translated in the caller's namespace the same way.
        for (String address : List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS,
                EmulatorConfig.VpcRoutingConfig.GATEWAY_S3_ADDRESS,
                EmulatorConfig.VpcRoutingConfig.GATEWAY_DYNAMODB_ADDRESS)) {
            SecurityGroupPolicy.Peer destination = new SecurityGroupPolicy.Peer(address, null, null, Set.of());
            for (int port : List.of(80, 443)) {
                boolean allowed = SecurityGroupPolicy.allows(target.groups(), true, "tcp", port, -1,
                        destination, prefixLists);
                rules.append("add rule inet floci_sg egress meta l4proto tcp ct direction original ct status dnat")
                        .append(" ct original ip daddr ").append(address).append(" ct original proto-dst ").append(port)
                        .append(allowed ? " counter accept\n" : " counter drop\n");
            }
        }
    }

    private static boolean admitsEmulatorOrigin(Endpoint target, SecurityGroup group, IpPermission permission,
                                                Collection<EmulatorOrigin> origins) {
        if (origins == null || permission.getUserIdGroupPairs() == null
                || permission.getUserIdGroupPairs().isEmpty()) {
            return false;
        }
        for (EmulatorOrigin origin : origins) {
            if (target.accountId().equals(origin.accountId()) && target.region().equals(origin.region())
                    && target.vpcId().equals(origin.vpcId())
                    && SecurityGroupPolicy.matchesPeer(group, permission,
                            new SecurityGroupPolicy.Peer(null, origin.accountId(), origin.vpcId(),
                                    origin.groupIds()), Map.of())) {
                return true;
            }
        }
        return false;
    }

    private static void appendRule(StringBuilder rules, String chain, String addressField,
                                   String address, String expression) {
        appendRule(rules, chain, "", addressField, address, expression);
    }

    /**
     * One rule matching {@code address} in {@code addressField} of the packet's family, IPv6 for an address with a
     * colon and IPv4 otherwise, after {@code match} ({@code "ct original "} to match the connection's original
     * direction, empty for the packet's own).
     */
    private static void appendRule(StringBuilder rules, String chain, String match, String addressField,
                                   String address, String expression) {
        rules.append("add rule inet floci_sg ").append(chain).append(' ').append(match)
                .append(family(address)).append(' ')
                .append(addressField).append(' ').append(address).append(' ')
                .append(expression).append('\n');
    }

    /** The nftables family of {@code address}: {@code ip6} for an IPv6 address or block, {@code ip} otherwise. */
    private static String family(String address) {
        return address.indexOf(':') >= 0 ? "ip6" : "ip";
    }

    /**
     * Whether a permission's protocol can be written against {@code address}'s family: ICMP is IPv4's and ICMPv6 is
     * IPv6's, and nftables refuses an {@code icmp} header match beside an {@code ip6} address, and the reverse.
     */
    private static boolean protocolFitsFamily(IpPermission permission, String address) {
        String protocol = permission.getIpProtocol() == null ? "" : permission.getIpProtocol().toLowerCase(Locale.ROOT);
        boolean ipv6 = address.indexOf(':') >= 0;
        return switch (protocol) {
            case "icmp", "1" -> !ipv6;
            case "icmpv6", "58" -> ipv6;
            default -> true;
        };
    }

    private static String protocolExpression(IpPermission permission) {
        String protocol = permission.getIpProtocol();
        if (protocol == null) {
            return null;
        }
        if ("-1".equals(protocol)) {
            return "accept";
        }
        String normalized = switch (protocol.toLowerCase(Locale.ROOT)) {
            case "6" -> "tcp";
            case "17" -> "udp";
            case "1" -> "icmp";
            case "58" -> "icmpv6";
            default -> protocol.toLowerCase(Locale.ROOT);
        };
        if ("tcp".equals(normalized) || "udp".equals(normalized)) {
            Integer from = permission.getFromPort();
            Integer to = permission.getToPort();
            if (from == null || to == null || from < 0 || to > 65535 || to < from) {
                return null;
            }
            return normalized + " dport " + (from.equals(to) ? from : from + "-" + to) + " accept";
        }
        if ("icmp".equals(normalized) || "icmpv6".equals(normalized)) {
            // nftables header fields are separate expressions, so type and code each repeat
            // the protocol keyword: "icmp type 8 icmp code 0", never "icmp type 8 code 0".
            StringBuilder expression = new StringBuilder();
            Integer type = permission.getFromPort();
            Integer code = permission.getToPort();
            if (!isIcmpNumber(type) || !isIcmpNumber(code)) {
                return null;
            }
            if (type != null && type >= 0) {
                expression.append(normalized).append(" type ").append(type).append(' ');
            }
            if (code != null && code >= 0) {
                expression.append(normalized).append(" code ").append(code).append(' ');
            }
            if (expression.isEmpty()) {
                expression.append("meta l4proto ").append(normalized).append(' ');
            }
            return expression.append("accept").toString();
        }
        try {
            int number = Integer.parseInt(normalized);
            return number >= 0 && number <= 255 ? "meta l4proto " + number + " accept" : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Whether a type or code is one that a packet can have, or stands for every one. */
    private static boolean isIcmpNumber(Integer value) {
        return value == null || value >= -1 && value <= 255;
    }

    private static boolean literal(String address) {
        try {
            if (address == null) {
                return false;
            }
            if (SecurityGroupPolicy.ipv4(address, address.length()) >= 0) {
                return true;
            }
            if (address.contains("%") || !SecurityGroupPolicy.literalAddress(address)) {
                return false;
            }
            InetAddress.getByName(address);
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
