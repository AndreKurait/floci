package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsRecord;
import io.floci.aws.core.common.dns.DnsRecordSource;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Resolves a load balancer's DNS name. With addresses in the VPC on, an Application or Network Load Balancer's name
 * resolves to the addresses of its nodes, as "the DNS name of the Network Load Balancer resolves to these addresses",
 * and a node's own name, {@code <zone>.<name>}, to that node's, as the user guides' {@code az.name-id.elb...} names
 * do; a public hosted zone's alias record pointing at the load balancer resolves to its nodes too, unless its name is
 * under an emulator suffix, where the alias gets the emulator's answer. Otherwise an ALB alias resolves to the emulator
 * address serving its listeners.
 */
@ApplicationScoped
public class ElbV2DnsRecordSource implements DnsRecordSource {
    private final ElbV2Service service;
    private final EmbeddedDnsServer dns;
    private final EmulatorConfig config;
    private final ElbV2VpcNetworkManager networks;
    private final ElbV2LoadBalancerAddresses addresses;

    public ElbV2DnsRecordSource(ElbV2Service service) {
        this(service, null, null);
    }

    public ElbV2DnsRecordSource(ElbV2Service service, EmbeddedDnsServer dns) {
        this(service, dns, null);
    }

    public ElbV2DnsRecordSource(ElbV2Service service, EmbeddedDnsServer dns, EmulatorConfig config) {
        this(service, dns, config, null);
    }

    public ElbV2DnsRecordSource(ElbV2Service service, ElbV2LoadBalancerAddresses addresses) {
        this(service, null, null, null, addresses);
    }

    public ElbV2DnsRecordSource(ElbV2Service service, EmbeddedDnsServer dns, EmulatorConfig config,
                              ElbV2VpcNetworkManager networks) {
        this(service, dns, config, networks, null);
    }

    @Inject
    public ElbV2DnsRecordSource(ElbV2Service service, EmbeddedDnsServer dns, EmulatorConfig config,
                              ElbV2VpcNetworkManager networks, ElbV2LoadBalancerAddresses addresses) {
        this.service = service;
        this.dns = dns;
        this.config = config;
        this.networks = networks;
        this.addresses = addresses;
    }

    @Override
    public Optional<DnsAnswer> resolveIpv4(String name) {
        return resolve(name, 1, null);
    }

    @Override
    public Optional<DnsAnswer> resolve(String name, int type, ClientVpc origin, String clientAddress) {
        return resolve(name, type, routedOrigin(origin, clientAddress));
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type, String listenerAddress, ClientVpc origin,
                                                    String clientAddress) {
        return resolveAuthoritative(name, type, listenerAddress, routedOrigin(origin, clientAddress));
    }

    /**
     * The VPC of a client that the VPC's routes lead to a load balancer's nodes. One without them, such as a bridge
     * mode ECS task, reaches no address in the VPC and is answered as a client outside any VPC is.
     */
    private ClientVpc routedOrigin(ClientVpc origin, String clientAddress) {
        return origin == null || networks == null || networks.hasVpcRoutes(clientAddress) ? origin : null;
    }

    @Override
    public Optional<DnsAnswer> resolve(String name, int type, ClientVpc origin) {
        if (networks != null) {
            Optional<DnsAnswer> endpoint = networks.privateLinkDns(name, null, type, origin);
            if (endpoint.isPresent()) {
                return endpoint;
            }
        }
        Optional<DnsAnswer> privateName = privateNameAnswer(name, type);
        if (privateName.isPresent()) {
            return privateName;
        }

        if (networks == null || !networks.frontendsEnabled()) {
            return resolveNode(name, type, origin, this::serverAddress);
        }
        List<LoadBalancer> matches = service.findByDnsName(name);
        if (matches.isEmpty()) {
            return resolveNode(name, type, origin, this::serverAddress);
        }
        if (matches.size() != 1) {
            return Optional.of(DnsAnswer.refused());
        }
        Optional<DnsAnswer> frontend = frontendNameAnswer(matches.getFirst(), type, origin, this::serverAddress);
        return frontend.isPresent() ? frontend : resolveNode(name, type, origin, this::serverAddress);
    }

    /**
     * What a load balancer's name answers with one of the {@code private-name-labels} in front: its private addresses, to
     * every client, before its nodes serve too. Without addresses in its VPC it has none.
     */
    private Optional<DnsAnswer> privateNameAnswer(String name, int type) {
        if (name == null || config == null) {
            return Optional.empty();
        }
        for (String label : config.services().elbv2().privateNameLabels().orElse(List.of())) {
            String prefix = label + ".";
            List<LoadBalancer> matches = name.regionMatches(true, 0, prefix, 0, prefix.length())
                    ? service.findByDnsName(name.substring(prefix.length())) : List.of();
            if (matches.size() == 1) {
                LoadBalancer target = matches.getFirst();
                return Optional.of(nodeAnswer(inVpc(target) ? addresses.addresses(target, null)
                        : networks == null ? List.of() : networks.privateAddresses(target), type));
            }
        }
        return Optional.empty();
    }

    /**
     * What a load balancer's own name answers from its frontends. An internal network load balancer's answers only a
     * client in its VPC, with the private addresses AWS gives it, and with none until its frontends serve every
     * listener: Floci's address does not apply its security groups. Everyone else keeps getting Floci's address.
     */
    private Optional<DnsAnswer> frontendNameAnswer(LoadBalancer target, int type, ClientVpc origin,
                                                   Supplier<Optional<String>> listenerAddress) {
        if ("application".equals(target.getType())) {
            return Optional.of(frontendAnswer(target, type, origin, listenerAddress));
        }
        if (type != 1 || inVpc(target) || !internalNetworkFrontend(target, origin)) {
            return Optional.empty();
        }
        return Optional.of(ownedFrontendAnswer(target, type, origin));
    }

    /** Whether the load balancer has nodes of its own from {@code addresses-in-vpc}, which its names answer first. */
    private boolean inVpc(LoadBalancer target) {
        return addresses != null && addresses.inVpc(target);
    }

    private static boolean internalNetworkFrontend(LoadBalancer target, ClientVpc origin) {
        return origin != null && ElbV2VpcNetworkManager.networkFrontend(target)
                && !ElbV2VpcNetworkManager.publicNetworkFrontend(target)
                && origin.equals(new ClientVpc(AwsArnUtils.parse(target.getLoadBalancerArn()).accountId(),
                        target.getRegion(), target.getVpcId()));
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type, ClientVpc origin) {
        Optional<DnsAnswer> frontend = resolve(name, type, origin);
        return frontend.isPresent() ? frontend : awsFormAnswer(name, type, this::serverAddress);
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
        return resolveAuthoritative(name, type, (ClientVpc) null);
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type, String listenerAddress) {
        return resolveAuthoritative(name, type, listenerAddress, null);
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type, String listenerAddress, ClientVpc origin) {
        if (networks != null) {
            Optional<DnsAnswer> endpoint = networks.privateLinkDns(name, null, type, origin);
            if (endpoint.isPresent()) {
                return endpoint;
            }
        }
        Optional<DnsAnswer> privateName = privateNameAnswer(name, type);
        if (privateName.isPresent()) {
            return privateName;
        }
        Supplier<Optional<String>> address = () -> Optional.ofNullable(listenerAddress).filter(value -> !value.isBlank());
        if (networks != null && networks.frontendsEnabled()) {
            List<LoadBalancer> matches = service.findByDnsName(name);
            if (matches.size() > 1) {
                return Optional.of(DnsAnswer.refused());
            }
            Optional<DnsAnswer> frontend = matches.isEmpty() ? Optional.empty()
                    : frontendNameAnswer(matches.getFirst(), type, origin, address);
            if (frontend.isPresent()) {
                return frontend;
            }
        }
        Optional<DnsAnswer> node = resolveNode(name, type, origin, address);
        return node.isPresent() ? node : awsFormAnswer(name, type, address);
    }

    private DnsAnswer frontendAnswer(LoadBalancer target, int type, ClientVpc origin) {
        return frontendAnswer(target, type, origin, this::serverAddress);
    }

    private DnsAnswer frontendAnswer(LoadBalancer target, int type, ClientVpc origin,
                                     Supplier<Optional<String>> listenerAddress) {
        if (type == 1 && networks.usesSharedFrontend(target.getLoadBalancerArn())) {
            return sharedAnswer(target, origin, listenerAddress);
        }
        return ownedFrontendAnswer(target, type, origin);
    }

    private DnsAnswer ownedFrontendAnswer(LoadBalancer target, int type, ClientVpc origin) {
        if (type == 28 && "dualstack".equals(target.getIpAddressType())) {
            List<DnsRecord> addresses = networks.externalIpv6Addresses(target, origin).stream()
                    .<DnsRecord>map(address -> new DnsRecord.Address(28, address)).toList();
            return addresses.isEmpty() ? DnsAnswer.noData() : DnsAnswer.typedRecords(addresses, 60);
        }
        List<String> addresses = type == 1 ? networks.frontendAddresses(target, origin) : List.of();
        return addresses.isEmpty() ? DnsAnswer.noData() : DnsAnswer.records(addresses, 60);
    }

    /**
     * A load balancer's own AWS-form DNS name ({@code floci.services.elbv2.dns-name-strategy=aws}), or the
     * name with {@code dualstack.} in front, answers with the address the {@code floci} form resolves to:
     * Floci's own. It is answered ahead of AWS endpoint spoofing, which would otherwise send it to the
     * public AWS API address, and ahead of upstream DNS, which does not know it. The {@code floci} form
     * stays with the emulator suffix, so it is not answered here. A load balancer frontend's own addresses
     * ({@link #resolve}) take precedence.
     */
    private Optional<DnsAnswer> awsFormAnswer(String name, int type, Supplier<Optional<String>> listenerAddress) {
        if (!service.awsDnsNames()) {
            return Optional.empty();
        }
        List<LoadBalancer> matches = service.findByDnsName(name);
        if (matches.isEmpty()) {
            // AWS answers NXDOMAIN for a name in its load balancer zones that no load balancer has. Answering here
            // also stops a resolver that forwards these zones to Floci from getting the name forwarded back.
            return inElbZone(name) ? Optional.of(DnsAnswer.nxDomain()) : Optional.empty();
        }
        if (matches.size() != 1) {
            return Optional.of(DnsAnswer.refused());
        }
        if (type != 1) {
            return Optional.of(DnsAnswer.noData());
        }
        return Optional.of(listenerAddress.get()
                .map(address -> DnsAnswer.records(List.of(address), DnsAnswer.DEFAULT_TTL_SECONDS))
                .orElseGet(DnsAnswer::noData));
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type) {
        return resolveAliasTargetInVpc(name, hostedZoneId, type, null);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, String listenerAddress) {
        return resolveAliasTarget(name, hostedZoneId, type, listenerAddress, null);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTargetInVpc(String name, String hostedZoneId, int type, ClientVpc origin) {
        if (networks != null) {
            Optional<DnsAnswer> endpoint = networks.privateLinkDns(name, hostedZoneId, type, origin);
            if (endpoint.isPresent()) {
                return endpoint;
            }
        }

        return resolveOwnedAlias(name, hostedZoneId, type,
                () -> dns == null ? Optional.empty() : dns.getServerIp(), origin, false);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type,
                                                 String listenerAddress, ClientVpc origin) {
        return resolveOwnedAlias(name, hostedZoneId, type,
                () -> Optional.ofNullable(listenerAddress).filter(value -> !value.isBlank()), origin, false);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, ClientVpc origin) {
        return resolveAliasTargetInVpc(name, hostedZoneId, type, origin);
    }

    @Override
    public Optional<DnsAnswer> resolveDeclaredPublicAliasTarget(String name, String hostedZoneId, int type,
                                                                ClientVpc origin) {
        return resolveOwnedAlias(name, hostedZoneId, type, this::serverAddress, origin, true);
    }

    @Override
    public Optional<DnsAnswer> resolveDeclaredPublicAliasTarget(String name, String hostedZoneId, int type,
                                                                String listenerAddress, ClientVpc origin) {
        return resolveOwnedAlias(name, hostedZoneId, type,
                () -> Optional.ofNullable(listenerAddress).filter(value -> !value.isBlank()), origin, true);
    }

    private Optional<DnsAnswer> resolveOwnedAlias(String name, String hostedZoneId, int type,
                                                  Supplier<Optional<String>> listenerAddress, ClientVpc origin, boolean declaredPublicPeer) {
        List<LoadBalancer> matches = service.findByDnsName(name);
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        if (matches.size() != 1) {
            return Optional.of(DnsAnswer.refused());
        }
        LoadBalancer target = matches.getFirst();
        boolean inVpc = inVpc(target);
        boolean guardedNetwork = !inVpc && networks != null && networks.frontendsEnabled()
                && (ElbV2VpcNetworkManager.publicNetworkFrontend(target) || internalNetworkFrontend(target, origin));
        if ((!inVpc && !guardedNetwork && !"application".equals(target.getType())) || hostedZoneId == null
                || !hostedZoneId.equals(target.getCanonicalHostedZoneId()) || (type != 1 && type != 28)) {
            return Optional.of(DnsAnswer.refused());
        }
        if (guardedNetwork) {
            if (networks.usesSharedFrontend(target.getLoadBalancerArn())) {
                return Optional.of(DnsAnswer.noData());
            }
            return Optional.of(ownedFrontendAnswer(target, type, origin));
        }
        if (type == 28) {
            return Optional.of(networks != null && networks.frontendsEnabled()
                    ? frontendAnswer(target, type, origin, listenerAddress) : DnsAnswer.noData());
        }
        if (networks != null && networks.frontendsEnabled() && "application".equals(target.getType())) {
            if (declaredPublicPeer) {
                ClientVpc owner = new ClientVpc(AwsArnUtils.parse(target.getLoadBalancerArn()).accountId(),
                        target.getRegion(), target.getVpcId());
                if (!networks.frontendAddresses(target, owner).isEmpty()) {
                    return Optional.of(sharedAnswer(target, origin, listenerAddress));
                }
            }
            return Optional.of(frontendAnswer(target, type, origin, listenerAddress));
        }
        if (inVpc) {
            return Optional.of(nodeAnswer(addresses.addresses(target, null), type));
        }
        return Optional.of(sharedAnswer(target, origin, listenerAddress));
    }

    private Optional<String> serverAddress() {
        return dns == null ? Optional.empty() : dns.getServerIp();
    }

    private DnsAnswer sharedAnswer(LoadBalancer target, ClientVpc origin) {
        return sharedAnswer(target, origin, this::serverAddress);
    }

    private DnsAnswer sharedAnswer(LoadBalancer target, ClientVpc origin,
                                   Supplier<Optional<String>> listenerAddress) {
        boolean publicHttps = config != null && "internet-facing".equals(target.getScheme())
                && config.network().vpcRouting().enabled()
                && config.network().vpcRouting().publicAwsApi()
                && config.tls().enabled() && config.tls().httpsPort() == 443;
        Optional<String> selectedAddress = listenerAddress.get();
        if (publicHttps && origin != null && dns != null && config.network().vpcRouting().publicAwsApiNativeHttps()) {
            selectedAddress = dns.publicApiAddress(origin);
        } else if (publicHttps && origin != null && dns != null
                && config.network().vpcRouting().publicAwsApiUpstreamHost().isPresent()
                && servesNativeHttpPorts(target)) {
            selectedAddress = dns.publicAlbHttpsAddress(origin);
        }
        return selectedAddress
                .map(address -> DnsAnswer.records(List.of(address), 60))
                .orElseGet(DnsAnswer::noData);
    }

    private boolean servesNativeHttpPorts(LoadBalancer loadBalancer) {
        List<Listener> listeners = service.findListenersForLoadBalancer(loadBalancer.getLoadBalancerArn());
        if (listeners.isEmpty()) {
            return false;
        }
        for (Listener listener : listeners) {
            boolean http = "HTTP".equals(listener.getProtocol()) && Integer.valueOf(80).equals(listener.getPort());
            boolean https = "HTTPS".equals(listener.getProtocol()) && Integer.valueOf(443).equals(listener.getPort());
            if (!http && !https) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether {@code name} is in one of the zones AWS-form load balancer names live in: {@code <region>.elb.<suffix>}
     * (Application and Classic Load Balancers) or {@code elb.<region>.<suffix>} (Network and Gateway Load Balancers),
     * for a known region and its partition's DNS suffix, with at least one label in front.
     */
    static boolean inElbZone(String name) {
        if (name == null) {
            return false;
        }
        String host = name.toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        for (int at = host.indexOf(".elb."); at > 0; at = host.indexOf(".elb.", at + 1)) {
            String before = host.substring(0, at);
            String after = host.substring(at + ".elb.".length());
            int dot = before.lastIndexOf('.');
            if (dot > 0) {
                String region = before.substring(dot + 1);
                if (RegionResolver.isKnownRegion(region) && after.equals(AwsRegions.dnsSuffixFor(region))) {
                    return true;
                }
            }
            int next = after.indexOf('.');
            if (next > 0) {
                String region = after.substring(0, next);
                if (RegionResolver.isKnownRegion(region)
                        && after.substring(next + 1).equals(AwsRegions.dnsSuffixFor(region))) {
                    return true;
                }
            }
        }
        return false;
    }

    private Optional<DnsAnswer> resolveNode(String name, int type, ClientVpc origin,
                                            Supplier<Optional<String>> listenerAddress) {
        boolean frontends = networks != null && networks.frontendsEnabled();
        if (name == null || !name.toLowerCase(Locale.ROOT).contains(".elb.")
                || !frontends && (addresses == null || !addresses.enabled())) {
            return Optional.empty();
        }
        String host = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        String zoneName = null;
        List<LoadBalancer> matches = service.findByDnsName(host);
        int dot = host.indexOf('.');
        if (matches.isEmpty() && dot > 0) {
            String zone = host.substring(0, dot);
            zoneName = zone;
            matches = service.findByDnsName(host.substring(dot + 1)).stream()
                    .filter(lb -> lb.getAvailabilityZones().stream()
                            .anyMatch(candidate -> zone.equalsIgnoreCase(candidate.getZoneName())))
                    .toList();
        }
        if (matches.size() != 1) {
            return Optional.empty();
        }
        LoadBalancer target = matches.getFirst();
        if (frontends && "application".equals(target.getType())) {
            if (zoneName == null || networks.usesSharedFrontend(target.getLoadBalancerArn())) {
                return Optional.of(frontendAnswer(target, type, origin, listenerAddress));
            }
            return Optional.of(nodeAnswer(networks.frontendAddresses(target, origin, zoneName), type));
        }
        if (inVpc(target)) {
            return Optional.of(nodeAnswer(addresses.addresses(target, zoneName), type));
        }
        return frontends && internalNetworkFrontend(target, origin)
                ? Optional.of(nodeAnswer(networks.frontendAddresses(target, origin, zoneName), type)) : Optional.empty();
    }


    // The nodes' addresses are IPv4 only, and a name whose nodes are not served has none.
    private static DnsAnswer nodeAnswer(List<String> nodeAddresses, int type) {
        return type != 1 || nodeAddresses.isEmpty() ? DnsAnswer.noData()
                : DnsAnswer.records(nodeAddresses, ElbV2LoadBalancerAddresses.TTL_SECONDS);
    }
}
