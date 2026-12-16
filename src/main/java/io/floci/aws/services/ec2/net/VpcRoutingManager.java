package io.floci.aws.services.ec2.net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.PublicApiProxySources;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.ContainerTeardown;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.NetworkNamespaceLease;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.PolicyApplyBatch;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Materializes native IPv4 NAT and internet routes between isolated, managed public endpoints. */
@ApplicationScoped
public class VpcRoutingManager implements ContainerTeardown, Resettable {
    private static final Logger LOG = Logger.getLogger(VpcRoutingManager.class);
    private static final String COMPONENT = "vpc-public-transport";
    private static final String NAT_SERVICE = "vpc-nat";
    /**
     * Version of the endpoint routing contract: Gateway and Interface endpoint destinations reach the public API
     * backend through the public API bridge when the backend is not on the client's transport.
     */
    public static final int VPC_ENDPOINT_ROUTING_CONTRACT = 1;

    private final EmulatorConfig config;
    private final Ec2Service ec2;
    private final VpcNetworkManager vpcs;
    private final DockerClient docker;
    private final ContainerBuilder containers;
    private final ContainerLifecycleManager lifecycle;
    private final ObjectMapper mapper;
    private final VpcAwsApiBridge awsApi;
    private final ContainerReachableEndpoint reachable;
    private final Map<String, Endpoint> endpoints = new LinkedHashMap<>();
    private final Map<String, PublicAddress> publicAddresses = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, NatRuntime> nats = new LinkedHashMap<>();
    private final Set<String> deletingNats = new HashSet<>();
    /** Includes exact namespaces whose owners have begun removal but Docker still reports as running. */
    private final Set<String> unavailableNamespaces = ConcurrentHashMap.newKeySet();
    private String publicNetwork;
    private boolean draining;

    @Inject
    public VpcRoutingManager(EmulatorConfig config, Ec2Service ec2, VpcNetworkManager vpcs,
                             DockerClient docker, ContainerBuilder containers,
                             ContainerLifecycleManager lifecycle, ObjectMapper mapper,
                             ContainerReachableEndpoint endpoint, PublicApiProxySources publicSources) {
        this.config = config;
        this.ec2 = ec2;
        this.vpcs = vpcs;
        this.docker = docker;
        this.containers = containers;
        this.lifecycle = lifecycle;
        this.mapper = mapper;
        this.awsApi = new VpcAwsApiBridge(config, docker, containers, lifecycle, mapper, endpoint, publicSources);
        this.reachable = endpoint;
    }

    VpcRoutingManager(EmulatorConfig config, Ec2Service ec2, VpcNetworkManager vpcs,
                      DockerClient docker, ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                      ObjectMapper mapper, ContainerReachableEndpoint endpoint) {
        this(config, ec2, vpcs, docker, containers, lifecycle, mapper, endpoint, new PublicApiProxySources());
    }

    /** Uses the given public API bridge, so tests can observe how endpoint destinations reach it. */
    VpcRoutingManager(EmulatorConfig config, Ec2Service ec2, VpcNetworkManager vpcs, DockerClient docker,
                      ContainerBuilder containers, ContainerLifecycleManager lifecycle, ObjectMapper mapper,
                      ContainerReachableEndpoint endpoint, VpcAwsApiBridge awsApi) {
        this.config = config;
        this.ec2 = ec2;
        this.vpcs = vpcs;
        this.docker = docker;
        this.containers = containers;
        this.lifecycle = lifecycle;
        this.mapper = mapper;
        this.awsApi = awsApi;
        this.reachable = endpoint;
    }

    VpcRoutingManager(EmulatorConfig config, Ec2Service ec2, VpcNetworkManager vpcs,
                      DockerClient docker, ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                      ObjectMapper mapper) {
        this(config, ec2, vpcs, docker, containers, lifecycle, mapper, null, new PublicApiProxySources());
    }

    public boolean enabled() {
        return config.network().vpcRouting().enabled();
    }

    /** Public destinations remain subject to the independently installed native route policy. */
    public synchronized Set<String> publicInstanceAddresses() {
        if (!enabled() || draining) {
            return Set.of();
        }
        return activeEndpoints().stream().map(endpoint -> endpoint.publicAddress)
                .filter(address -> address != null && address.transport() != null)
                .map(NativePublicAddress::address).collect(Collectors.toUnmodifiableSet());
    }

    public void validateConfiguration() {
        if (!vpcs.enabled() || !config.services().ec2().awsFaithfulPrivateIp()
                || !config.network().securityGroupEnforcement().enabled()) {
            throw new AwsException("UnsupportedOperation",
                    "VPC packet routing requires real VPC networks, native private IPs and security-group enforcement.",
                    400);
        }
    }

    public boolean hasInternetGateway(String region, String vpc) {
        return ec2.describeInternetGateways(region, List.of(), Map.of()).stream()
                .anyMatch(gateway -> gateway.getAttachments().stream().anyMatch(attachment ->
                        vpc.equals(attachment.getVpcId()) && "available".equals(attachment.getState())));
    }

    /** Called while the namespace still has its initial security-group deny policy. */
    public synchronized void register(SecurityGroupNftCompiler.Endpoint identity, String helper,
                                      List<String> resolvers) {
        if (!enabled()) {
            return;
        }
        requireActive();
        validateConfiguration();
        RequestScopes.runAs(identity.accountId(), identity.region(), () -> {
            NetworkInterface eni = ec2.describeNetworkInterfaces(identity.accountId(), identity.region(),
                    List.of(identity.eniId()), Map.of()).networkInterfaces().getFirst();
            if (!identity.vpcId().equals(eni.getVpcId())
                    || !identity.logicalAddress().equals(eni.getPrivateIpAddress())) {
                throw new IllegalStateException("Protected namespace does not match its native network interface");
            }
            String device = deviceFor(helper, identity.logicalAddress());
            Endpoint endpoint = new Endpoint(identity, eni.getSubnetId(), helper, device, List.copyOf(resolvers));
            String key = key(identity.accountId(), identity.region(), identity.eniId());
            Endpoint previous = endpoints.get(key);
            if (previous != null && previous.helper.equals(helper)) {
                if (!previous.identity.accountId().equals(identity.accountId())
                        || !previous.identity.region().equals(identity.region())
                        || !previous.identity.eniId().equals(identity.eniId())
                        || !previous.subnet.equals(eni.getSubnetId())
                        || !previous.identity.vpcId().equals(identity.vpcId())
                        || !previous.identity.logicalAddress().equals(identity.logicalAddress())
                        || !previous.identity.transportAddress().equals(identity.transportAddress())) {
                    throw new IllegalStateException("Retained VPC endpoint identity changed on the same namespace");
                }
                endpoint.publicAddress = previous.publicAddress;
                endpoint.gatewayDevice = previous.gatewayDevice;
            }
            endpoints.put(key, endpoint);
            run(helper, VpcRoutingCommands.endpointGuard());
            reconcile();
        });
    }

    /** Stops routing to an owner's captured helper before Docker removal can interrupt a policy command. */
    public synchronized void prepareNamespaceRemoval(String helper) {
        if (!enabled()) {
            return;
        }
        boolean owned = endpoints.values().stream().anyMatch(endpoint -> helper.equals(endpoint.helper))
                || publicAddresses.values().stream().anyMatch(address -> helper.equals(address.namespace.id()));
        if (owned) {
            // Retain the endpoint and its address until the owner confirms removal through unregister.
            unavailableNamespaces.add(helper);
            reconcile();
        }
    }

    /** The owning service removes the namespace before releasing its native interface. */
    public synchronized void unregister(String account, String region, String eni) {
        if (!enabled()) {
            return;
        }
        String key = key(account, region, eni);
        Endpoint endpoint = endpoints.get(key);
        PublicAddress address = publicAddresses.get(key);
        if (address != null) {
            address.namespace.requireUnused(docker);
            if (exists(address.namespace.id())) {
                throw new IllegalStateException("Public namespace must retire before its address is released");
            }
        }
        if (endpoint != null) {
            detachPublicInstance(endpoint);
        }
        endpoints.remove(key, endpoint);
        publicAddresses.remove(key, address);
        forgetUnownedNamespaces();
        reconcile();
        removeEmptyPublicNetwork();
    }

    public synchronized void unregister(String eni) {
        for (Endpoint endpoint : List.copyOf(endpoints.values())) {
            if (eni.equals(endpoint.identity.eniId())) {
                unregister(endpoint.identity.accountId(), endpoint.identity.region(), eni);
            }
        }
    }

    public synchronized void attachPublicInstance(SecurityGroupNftCompiler.Endpoint identity, String helper,
                                                  String publicIp) {
        if (!enabled()) {
            return;
        }
        requireActive();
        validateConfiguration();
        Endpoint endpoint = endpoints.get(key(identity.accountId(), identity.region(), identity.eniId()));
        if (endpoint == null || !helper.equals(endpoint.helper)
                || !identity.vpcId().equals(endpoint.identity.vpcId())
                || !identity.logicalAddress().equals(endpoint.identity.logicalAddress())) {
            throw new IllegalStateException("Public EC2 address has no matching protected interface");
        }
        if (publicIp == null || "127.0.0.1".equals(publicIp)) {
            detachPublicInstance(endpoint);
            reconcile();
            removeEmptyPublicNetwork();
            return;
        }
        if (publicIp.equals(identity.logicalAddress())) {
            throw new IllegalStateException("Public EC2 address must differ from its private address");
        }
        List<ContainerNetwork> matches = docker.inspectContainerCmd(helper).exec()
                .getNetworkSettings().getNetworks().values().stream()
                .filter(network -> publicIp.equals(network.getIpAddress())).toList();
        if (matches.size() != 1 || matches.getFirst().getNetworkID() == null
                || matches.getFirst().getNetworkID().isBlank()) {
            throw new IllegalStateException("Public EC2 address must identify one native Docker network");
        }
        if (endpoint.publicAddress != null) {
            if (!publicIp.equals(endpoint.publicAddress.address())) {
                throw new IllegalStateException("Public EC2 address conflicts with its protected interface");
            }
            if (endpoint.publicAddress.transport() != null) {
                reconcile();
                return;
            }
            detachPublicInstance(endpoint);
        }
        String nativeNetwork = matches.getFirst().getNetworkID();
        boolean internal = Boolean.TRUE.equals(docker.inspectNetworkCmd().withNetworkId(nativeNetwork)
                .exec().getInternal());
        // Use the same transport as NAT gateways; Docker control bridges cannot carry every routed source.
        String transportNetwork = publicNetwork();
        // Keep a native public source on its owning bridge to avoid that bridge's host MASQUERADE rule.
        // Internal bridges cannot carry the routed API destination, so retain their managed transport.
        String apiNetwork = internal ? transportNetwork : nativeNetwork;
        endpoint.publicAddress = new NativePublicAddress(VpcRouteSelection.ipv4(publicIp),
                transportNetwork, null, null, true, apiNetwork, null, null);
        try {
            if (docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks().values().stream()
                    .noneMatch(value -> transportNetwork.equals(value.getNetworkID()))) {
                docker.connectToNetworkCmd().withNetworkId(transportNetwork).withContainerId(helper).exec();
            }
            String transport = networkAddress(helper, transportNetwork);
            String publicDevice = deviceFor(helper, transport);
            String nativeDevice = deviceFor(helper, publicIp);
            endpoint.publicAddress = new NativePublicAddress(publicIp, transportNetwork, publicDevice,
                    transport, true, apiNetwork, internal ? publicDevice : nativeDevice, nativeDevice);
            reconcile();
        } catch (RuntimeException failure) {
            try {
                detachPublicInstance(endpoint);
                reconcile();
                removeEmptyPublicNetwork();
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private void detachPublicInstance(Endpoint endpoint) {
        NativePublicAddress address = endpoint.publicAddress;
        if (address != null && address.separateTransport() && exists(endpoint.helper)) {
            run(endpoint.helper, VpcRoutingCommands.endpointGuard());
            endpoint.applied = null;
            run(endpoint.helper, VpcRoutingCommands.publicInstanceSource(null, null, null));
            run(endpoint.helper, VpcRoutingCommands.nativePublicApi(null, null, null));
            boolean connected = docker.inspectContainerCmd(endpoint.helper).exec().getNetworkSettings()
                    .getNetworks().values().stream().anyMatch(value -> address.network().equals(value.getNetworkID()));
            if (connected) {
                docker.disconnectFromNetworkCmd().withNetworkId(address.network())
                        .withContainerId(endpoint.helper).exec();
            }
        }
        endpoint.publicAddress = null;
    }

    public synchronized String attachPublicFrontend(String account, String region, NetworkInterface eni,
                                                   String helper) {
        if (!enabled()) {
            throw new AwsException("UnsupportedOperation", "Public protected frontends require VPC packet routing.", 400);
        }
        requireActive();
        validateConfiguration();
        String key = key(account, region, eni.getNetworkInterfaceId());
        if (publicAddresses.containsKey(key)) {
            throw new IllegalStateException("This interface already owns a public address");
        }
        String publicIp = allocateFrontendAddress();
        NetworkNamespaceLease namespace = namespace(helper);
        PublicAddress address = new PublicAddress(publicIp, namespace);
        publicAddresses.put(key, address);
        String network = publicNetwork();
        docker.connectToNetworkCmd().withNetworkId(network).withContainerId(helper).exec();
        address.transport = networkAddress(helper, network);
        address.device = deviceFor(helper, address.transport);
        run(helper, VpcRoutingCommands.publicAddress(publicIp, eni.getPrivateIpAddress(), address.device));
        address.dnsTransport = address.transport;
        return publicIp;
    }

    public synchronized Optional<String> publicAddress(String account, String region, String eni) {
        PublicAddress address = publicAddresses.get(key(account, region, eni));
        return address == null ? Optional.empty() : Optional.of(address.address);
    }

    public Optional<String> publicFrontendTransport(String account, String region, String eni) {
        String key = key(account, region, eni);
        PublicAddress address = publicAddresses.get(key);
        if (address == null || address.dnsTransport == null || unavailableNamespaces.contains(address.namespace.id())
                || namespaceUnavailable(address.namespace.id())) {
            return Optional.empty();
        }
        // Retirement or replacement may have completed during the Docker liveness check.
        return publicAddresses.get(key) == address && !unavailableNamespaces.contains(address.namespace.id())
                ? Optional.ofNullable(address.dnsTransport) : Optional.empty();
    }

    public Optional<String> publicFrontendIpv6Transport(String account, String region, String eni, String helper) {
        String key = key(account, region, eni);
        PublicAddress address = publicAddresses.get(key);
        if (address == null || !helper.equals(address.namespace.id()) || unavailableNamespaces.contains(helper)) {
            return Optional.empty();
        }
        String ipv6 = address.externalIpv6;
        String ipv4 = address.externalTransport;
        if (ipv6 == null || ipv4 == null) {
            return Optional.empty();
        }
        try {
            InspectContainerResponse inspection = docker.inspectContainerCmd(helper).exec();
            boolean attached = Boolean.TRUE.equals(inspection.getState().getRunning()) && inspection.getNetworkSettings().getNetworks()
                    .values().stream().anyMatch(network -> ipv4.equals(network.getIpAddress())
                            && sameIpv6(ipv6, network.getGlobalIPv6Address()));
            return attached && publicAddresses.get(key) == address && !unavailableNamespaces.contains(helper)
                    && ipv6.equals(address.externalIpv6) ? Optional.of(ipv6) : Optional.empty();
        } catch (NotFoundException absent) {
            return Optional.empty();
        }
    }

    /** Publishes only an exact owner's listening ports; native subnet routes and security groups still apply. */
    public synchronized void publishFrontendListeners(String account, String region, String eni, String helper,
                                                       Set<Integer> ports) {
        publishFrontendListeners(account, region, eni, helper, ports, null);
    }

    /**
     * An external caller can share an existing internal Docker bridge with the protected helper.
     * Admit only that helper's observed control address, with the same native return-route checks.
     * The separate public transport still carries logical public addresses for VPC callers.
     */
    public synchronized void publishFrontendListeners(String account, String region, String eni, String helper,
                                                        Set<Integer> ports, String externalTransport) {
        publishFrontendListeners(account, region, eni, helper, ports, externalTransport, null);
    }

    public synchronized void publishFrontendListeners(String account, String region, String eni, String helper,
                                                       Set<Integer> ports, String externalTransport, String externalIpv6) {
        requireActive();
        String identity = key(account, region, eni);
        PublicAddress address = publicAddresses.get(identity);
        Endpoint endpoint = endpoints.get(identity);
        if (address == null || endpoint == null || !helper.equals(address.namespace.id())
                || !helper.equals(endpoint.helper) || unavailableNamespaces.contains(helper) || namespaceUnavailable(helper)) {
            throw new IllegalStateException("Public listeners have no matching protected frontend");
        }
        String externalDevice = null;
        if (externalTransport != null) {
            String literal = VpcRouteSelection.ipv4(externalTransport);
            if (!literal.equals(endpoint.identity.transportAddress())
                    || literal.equals(endpoint.identity.logicalAddress()) || literal.equals(address.address)
                    || literal.equals(address.transport)) {
                throw new IllegalArgumentException("External frontend must use its own observed control transport");
            }
            long matches = docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks().values()
                    .stream().filter(network -> literal.equals(network.getIpAddress())
                            && (externalIpv6 == null || sameIpv6(externalIpv6, network.getGlobalIPv6Address()))).count();
            if (matches != 1) {
                throw new IllegalStateException("External frontend transport does not identify one owned interface");
            }
            externalDevice = deviceFor(helper, literal);
        }
        if (externalIpv6 != null && (externalTransport == null
                || !sameIpv6(externalIpv6, endpoint.identity.transportIpv6Address()))) {
            throw new IllegalArgumentException("External IPv6 listener must use its registered helper transport");
        }
        address.listeners = VpcFrontendIngress.checkedPorts(ports);
        address.dnsTransport = null;
        address.externalTransport = externalTransport;
        address.externalDevice = externalDevice;
        address.externalIpv6 = externalIpv6;
        reconcile();
        address.dnsTransport = externalTransport == null ? address.transport : externalTransport;
    }

    private static boolean sameIpv6(String address, String observed) {
        return observed != null && !observed.isBlank()
                && InetAddress.ofLiteral(address) instanceof Inet6Address ip
                && ip.equals(InetAddress.ofLiteral(observed));
    }

    /** Create holds the native EIP and private address before attaching the runtime. */
    public synchronized void createNat(String account, String region, NatGateway gateway) {
        if (!enabled()) {
            return;
        }
        requireActive();
        validateConfiguration();
        String key = key(account, region, gateway.getNatGatewayId());
        if (deletingNats.contains(key)) {
            throw new IllegalStateException("NAT declaration is being deleted");
        }
        NatRuntime existing = nats.get(key);
        if (existing != null && existing.retiring) {
            throw new IllegalStateException("NAT packet runtime is retiring");
        }
        if (existing != null) {
            return;
        }
        if (!"public".equals(gateway.getConnectivityType()) || gateway.getNatGatewayAddresses().size() != 1) {
            throw new AwsException("UnsupportedOperation", "Packet routing supports single-address public NAT gateways.",
                    400);
        }
        String id = gateway.getNatGatewayId();
        try {
            gateway = RequestScopes.callAs(account, region,
                    () -> ec2.describeNatGateways(region, List.of(id), Map.of())).stream()
                    .filter(current -> id.equals(current.getNatGatewayId()))
                    .filter(current -> "pending".equals(current.getState()) || "available".equals(current.getState()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("NAT declaration is no longer active"));
        } catch (AwsException failure) {
            if (!"NatGatewayNotFound".equals(failure.getErrorCode())) {
                throw failure;
            }
            throw new IllegalStateException("NAT declaration no longer exists", failure);
        }
        if (!"public".equals(gateway.getConnectivityType()) || gateway.getNatGatewayAddresses().size() != 1) {
            throw new AwsException("UnsupportedOperation", "Packet routing supports single-address public NAT gateways.",
                    400);
        }
        NatGatewayAddress address = gateway.getNatGatewayAddresses().getFirst();
        String privateIp = VpcRouteSelection.ipv4(address.getPrivateIp());
        String publicIp = VpcRouteSelection.ipv4(address.getPublicIp());
        // Ec2Service already reserves this address through its native NAT declaration
        // and, for automatically assigned addresses, its VPC allocation lease.
        NatRuntime runtime = new NatRuntime(account, region, gateway.getVpcId(),
                gateway.getSubnetId(), privateIp, publicIp);
        nats.put(key, runtime);
        try {
            LocallyBuiltHelperImage.ensureBuilt(docker, containers,
                    config.network().securityGroupEnforcement().helperImage(), "floci/network-helper:local",
                    "/docker/network-helper.Dockerfile");
            String network = publicNetwork();
            ContainerSpec spec = containers.newContainer(config.network().securityGroupEnforcement().helperImage())
                    .withName(ContainerStorageHelper.resourceName(config, NAT_SERVICE, null,
                            gateway.getNatGatewayId() + "-" + UUID.randomUUID()))
                    .withDockerNetwork(Optional.of(network)).withCapAdd("NET_ADMIN")
                    .withNetworkSysctl("net.ipv4.ip_forward", "1")
                    .withNetworkSysctl("net.ipv4.conf.all.rp_filter", "0")
                    .withNetworkSysctl("net.ipv4.conf.default.rp_filter", "0")
                    .withEntrypoint(List.of("sh", "-c")).withCmd(List.of("exec sleep 2147483647"))
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                            NAT_SERVICE, gateway.getNatGatewayId(), account, region))
                    .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, owner()))
                    .build();
            runtime.namespace = namespace(lifecycle.createAndStart(spec).containerId());
            run(runtime.namespace.id(), VpcRoutingCommands.natGuard());
            if (vpcs.attach(account, region, gateway.getVpcId(), gateway.getSubnetId(),
                    runtime.namespace.id(), privateIp).isEmpty()) {
                throw new IllegalStateException("Cannot attach the NAT gateway at its native private address");
            }
            runtime.transport = networkAddress(runtime.namespace.id(), network);
            runtime.privateDevice = deviceFor(runtime.namespace.id(), privateIp);
            runtime.publicDevice = deviceFor(runtime.namespace.id(), runtime.transport);
        } catch (RuntimeException failure) {
            try {
                retireNat(runtime);
                nats.remove(key, runtime);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /** A failed retirement keeps the runtime record and the native allocation for a later retry. */
    public synchronized void prepareNatDeletion(String account, String region, String id) {
        deletingNats.add(key(account, region, id));
        NatRuntime runtime = nats.get(key(account, region, id));
        if (runtime != null) {
            runtime.retiring = true;
            retireNat(runtime);
        }
    }

    public synchronized void natDeleted(String account, String region, String id) {
        nats.remove(key(account, region, id));
        deletingNats.remove(key(account, region, id));
        forgetUnownedNamespaces();
        reconcile();
        removeEmptyPublicNetwork();
    }

    /** Also called for internet-gateway attachment and NAT lifecycle changes. */
    public synchronized void reconcile() {
        if (!enabled() || draining) {
            return;
        }
        long started = System.nanoTime();
        int attempts = 0;
        try {
            while (true) {
                try {
                    attempts++;
                    reconcilePresentNamespaces();
                    return;
                } catch (NotFoundException | ConflictException | InvalidPublicInterfaceException
                        | RoutingCommandException unavailable) {
                    boolean retired;
                    try {
                        retired = withdrawUnavailableNamespaces();
                    } catch (RuntimeException inspectionFailure) {
                        if (inspectionFailure != unavailable) {
                            unavailable.addSuppressed(inspectionFailure);
                        }
                        throw unavailable;
                    }
                    if (!retired) {
                        throw unavailable;
                    }
                }
            }
        } catch (RuntimeException failure) {
            for (Endpoint endpoint : activeEndpoints()) {
                endpoint.applied = null;
                quarantine(endpoint.helper, false, failure);
            }
            for (NatRuntime nat : nats.values()) {
                nat.applied = null;
                if (nat.namespace != null && !unavailableNamespaces.contains(nat.namespace.id())) {
                    quarantine(nat.namespace.id(), true, failure);
                }
            }
            throw failure;
        } finally {
            LOG.debugv("VPC routing reconciliation held its monitor for {0} ms across {1} attempt(s)",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), attempts);
        }
    }

    private void reconcilePresentNamespaces() {
        for (Endpoint endpoint : activeEndpoints()) {
            RequestScopes.runAs(endpoint.identity.accountId(), endpoint.identity.region(), () -> {
                Topology topology = topology(endpoint.identity.region());
                for (NatGateway gateway : topology.nats) {
                    if ("available".equals(gateway.getState()) && "public".equals(gateway.getConnectivityType())
                            && endpoint.identity.vpcId().equals(gateway.getVpcId())) {
                        createNat(endpoint.identity.accountId(), endpoint.identity.region(), gateway);
                    }
                }
            });
        }
        configureAwsApi();
        for (NatRuntime nat : activeNats()) {
            RequestScopes.runAs(nat.account, nat.region, () -> configureNat(nat, topology(nat.region)));
        }
        List<EndpointPolicy> policies = new ArrayList<>();
        Map<String, List<EndpointPolicy>> byHelper = new LinkedHashMap<>();
        for (Endpoint endpoint : activeEndpoints()) {
            EndpointPolicy policy = RequestScopes.callAs(endpoint.identity.accountId(), endpoint.identity.region(),
                    () -> planEndpoint(endpoint, topology(endpoint.identity.region())));
            if (policy != null) {
                policies.add(policy);
                byHelper.computeIfAbsent(endpoint.helper, ignored -> new ArrayList<>()).add(policy);
            }
        }
        for (EndpointPolicy policy : policies) {
            policy.endpoint().applied = null;
        }
        // Keep topology and identities fixed while independent helpers perform Docker I/O.
        PolicyApplyBatch.run(byHelper.values().stream().<Runnable>map(batch -> () -> {
            for (EndpointPolicy policy : batch) {
                Endpoint endpoint = policy.endpoint();
                // Retain the combined budget of the two former 20-second exec calls.
                long started = System.nanoTime();
                try {
                    run(endpoint.helper, VpcRoutingCommands.guardedEndpoint(endpoint.resolvers, policy.script()), 40);
                } catch (RuntimeException failure) {
                    LOG.warnv("VPC endpoint policy failed on helper {0}, ENI {1}, after {2} ms",
                            endpoint.helper, endpoint.identity.eniId(),
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    throw failure;
                }
            }
        }).toList(), routeWriteConcurrency());
        for (EndpointPolicy policy : policies) {
            policy.endpoint().applied = policy.script();
        }
    }

    /**
     * How many helpers receive their route script at once in one reconciliation. A pass rewrites every helper whose
     * script changed, and a new public address changes them all, so it shares the security-group pass's width.
     */
    int routeWriteConcurrency() {
        return config.network().securityGroupEnforcement().policyWriteConcurrency();
    }

    /** Docker-confirmed absent or stopped namespaces lose routes, but retain owner cleanup and reservations. */
    private boolean withdrawUnavailableNamespaces() {
        Set<String> helpers = new HashSet<>();
        endpoints.values().forEach(endpoint -> helpers.add(endpoint.helper));
        publicAddresses.values().forEach(address -> helpers.add(address.namespace.id()));
        nats.values().stream().filter(nat -> nat.namespace != null)
                .forEach(nat -> helpers.add(nat.namespace.id()));
        boolean changed = false;
        for (String helper : helpers) {
            if (!unavailableNamespaces.contains(helper) && namespaceUnavailable(helper)) {
                unavailableNamespaces.add(helper);
                changed = true;
                LOG.debugv("Withdrawing VPC routes for unavailable namespace {0}; retaining owner cleanup", helper);
            }
        }
        return changed;
    }

    private boolean namespaceUnavailable(String helper) {
        try {
            InspectContainerResponse inspection = docker.inspectContainerCmd(helper).exec();
            return Boolean.FALSE.equals(inspection.getState().getRunning());
        } catch (NotFoundException absent) {
            return true;
        }
    }

    private void forgetUnownedNamespaces() {
        unavailableNamespaces.removeIf(helper -> endpoints.values().stream()
                .noneMatch(value -> helper.equals(value.helper))
                && publicAddresses.values().stream().noneMatch(value -> helper.equals(value.namespace.id()))
                && nats.values().stream().noneMatch(value ->
                        value.namespace != null && helper.equals(value.namespace.id())));
    }

    private List<Endpoint> activeEndpoints() {
        return endpoints.values().stream().filter(endpoint -> !unavailableNamespaces.contains(endpoint.helper)).toList();
    }

    private List<NatRuntime> activeNats() {
        return nats.values().stream().filter(nat -> !nat.retiring && nat.namespace != null
                && !unavailableNamespaces.contains(nat.namespace.id())).toList();
    }

    private void configureNat(NatRuntime nat, Topology topology) {
        List<VpcRouteSelection.Entry> routes = routes(nat.region, nat.vpc, nat.subnet, topology);
        List<VpcRoutingCommands.Hop> destinations = new ArrayList<>();
        for (String apiAddress : awsApi.destinations()) {
            if (awsApi.transport() != null && internet(apiAddress, routes, nat.vpc, topology)) {
                destinations.add(new VpcRoutingCommands.Hop(apiAddress, awsApi.transport(), nat.publicDevice, false));
            }
        }
        for (PublicAddress address : publicAddresses.values()) {
            if (!unavailableNamespaces.contains(address.namespace.id())
                    && address.transport != null && internet(address.address, routes, nat.vpc, topology)) {
                destinations.add(new VpcRoutingCommands.Hop(address.address, address.transport,
                        nat.publicDevice, false));
            }
        }
        for (Endpoint endpoint : activeEndpoints()) {
            NativePublicAddress address = endpoint.publicAddress;
            if (address != null && address.transport() != null && publicNetwork.equals(address.network())
                    && internet(address.address(), routes, nat.vpc, topology)) {
                destinations.add(new VpcRoutingCommands.Hop(address.address(), address.transport(),
                        nat.publicDevice, false));
            }
        }
        String script = VpcRoutingCommands.nat(nat.publicIp, vpcCidr(nat.account, nat.region, nat.vpc), nat.privateDevice,
                nat.publicDevice, destinations);
        if (!script.equals(nat.applied)) {
            run(nat.namespace.id(), VpcRoutingCommands.natGuard());
            nat.applied = null;
            run(nat.namespace.id(), script);
            nat.applied = script;
        }
    }

    private EndpointPolicy planEndpoint(Endpoint endpoint, Topology topology) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        String account = identity.accountId();
        String region = identity.region();
        String vpc = identity.vpcId();
        List<VpcRouteSelection.Entry> routes = routes(region, vpc, endpoint.subnet, topology);
        PublicAddress own = publicAddresses.get(key(account, region, identity.eniId()));
        List<VpcRoutingCommands.Hop> hops = new ArrayList<>();
        List<String> denied = new ArrayList<>();
        for (PublicAddress destination : publicAddresses.values()) {
            if (unavailableNamespaces.contains(destination.namespace.id())) {
                denied.add(destination.address);
                continue;
            }
            if (destination.transport == null || destination == own) {
                continue;
            }
            int previous = hops.size();
            addDestination(endpoint, topology, routes, own, destination.address, destination.transport, hops);
            if (hops.size() == previous) {
                denied.add(destination.address);
            }
        }
        NativePublicAddress nativeAddress = endpoint.publicAddress;
        for (Endpoint peer : endpoints.values()) {
            NativePublicAddress destination = peer.publicAddress;
            if (peer == endpoint || destination == null) {
                continue;
            }
            if (unavailableNamespaces.contains(peer.helper)) {
                denied.add(destination.address());
                continue;
            }
            int previous = hops.size();
            if (destination.transport() != null) {
                addDestination(endpoint, topology, routes, own,
                        destination.address(), destination.transport(), hops);
            }
            if (hops.size() == previous && nativeAddress != null && destination.transport() != null
                    && nativeAddress.network().equals(destination.network())
                    && internet(destination.address(), routes, vpc, topology)) {
                hops.add(new VpcRoutingCommands.Hop(destination.address(), destination.transport(),
                        nativeAddress.device(), false));
            }
            if (hops.size() == previous) {
                denied.add(destination.address());
            }
        }
        List<VpcRoutingCommands.GatewayApi> gateway = List.of();
        if (awsApi.enabled()) {
            for (String apiAddress : awsApi.destinations()) {
                int previous = hops.size();
                if (awsApi.transport() != null && endpoint.publicAddress != null
                        && internet(apiAddress, routes, vpc, topology)) {
                    NativePublicAddress address = endpoint.publicAddress;
                    VpcAwsApiBridge.NetworkEndpoint api = awsApi.onNetwork(address.apiNetwork());
                    hops.add(new VpcRoutingCommands.Hop(apiAddress, api.address(), address.apiDevice(), false));
                } else if (awsApi.transport() != null) {
                    addDestination(endpoint, topology, routes, null, apiAddress, awsApi.transport(), hops);
                }
                if (hops.size() == previous) {
                    denied.add(apiAddress);
                }
            }
            gateway = gatewayApi(endpoint, topology);
            for (String service : VpcRouteSelection.GATEWAY_SERVICES) {
                String address = VpcRouteSelection.gatewayAddress(service);
                if (gateway.stream().noneMatch(route -> route.address().equals(address))) {
                    denied.add(address);
                }
            }
        }
        List<String> inbound = new ArrayList<>();
        String returnDevice = own != null ? own.device : nativeAddress == null ? null : nativeAddress.device();
        if (returnDevice != null) {
            for (NatRuntime nat : activeNats()) {
                if (nat.transport != null && internet(nat.publicIp, routes, vpc, topology)) {
                    hops.add(new VpcRoutingCommands.Hop(nat.publicIp, nat.transport, returnDevice, true));
                    inbound.add(nat.publicIp);
                }
            }
        }
        Cidr4 vpcCidr = vpcCidr(account, region, vpc);
        List<VpcRoutingCommands.LocalRoute> local = routes.stream().map(route -> new VpcRoutingCommands.LocalRoute(
                route.destination(), VpcRouteSelection.local(route.route()) && vpcCidr.contains(route.destination())))
                .toList();
        VpcRoutingCommands.NativeApi directApi = null;
        if (nativeAddress != null && awsApi.enabled()
                && internet(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS, routes, vpc, topology)) {
            directApi = nativePublicApi(endpoint);
        }
        List<VpcFrontendIngress> frontends = new ArrayList<>();
        if (own != null) {
            List<VpcFrontendIngress.Decision> decisions = VpcFrontendIngress.decisions(vpc, routes, topology.gateways);
            frontends.add(new VpcFrontendIngress(own.transport, own.device, own.listeners, decisions));
            if (own.externalTransport != null) {
                VpcFrontendIngress.Ipv6 ipv6 = own.externalIpv6 == null ? null : VpcFrontendIngress.Ipv6.fromRoutes(
                        own.externalIpv6, vpc, VpcRouteSelection.subnetRoutes(vpc, endpoint.subnet, topology.tables),
                        topology.gateways, prefix -> ec2.getManagedPrefixListEntries(region, prefix, null)
                                .stream().map(PrefixListEntry::getCidr).toList());
                frontends.add(new VpcFrontendIngress(own.externalTransport, own.externalDevice, own.listeners, decisions, ipv6));
            }
        }
        VpcPublicInstanceIngress instanceIngress = nativeAddress == null ? null : new VpcPublicInstanceIngress(
                nativeAddress.address(), identity.logicalAddress(), nativeAddress.nativeDevice(),
                VpcFrontendIngress.decisions(vpc, routes, topology.gateways));
        String script = VpcRoutingCommands.endpointWithFrontends(identity.logicalAddress(), endpoint.privateDevice,
                local, hops, denied, endpoint.resolvers, identity.controlConnections(),
                identity.instanceMetadataAllowed(), own == null ? null : own.device, inbound,
                identity.controlListeners(), directApi, frontends, instanceIngress, localIpv6Routes(region, vpc));
        if (endpoint.publicAddress != null && endpoint.publicAddress.separateTransport()) {
            NativePublicAddress address = endpoint.publicAddress;
            script += VpcRoutingCommands.publicInstanceSources(identity.logicalAddress(), address.address(),
                    hops.stream().filter(hop -> address.device().equals(hop.device())
                                    || address.apiDevice().equals(hop.device()))
                            .filter(hop -> !hop.replyOnly()).toList());
        }
        if (nativeAddress != null) {
            script += VpcRoutingCommands.nativePublicApi(identity.logicalAddress(), nativeAddress.address(), directApi);
        }
        if (endpoint.gatewayDevice != null) {
            script += VpcRoutingCommands.gatewayApi(identity.logicalAddress(), identity.transportAddress(),
                    endpoint.gatewayDevice, gateway);
        }
        return script.equals(endpoint.applied) ? null : new EndpointPolicy(endpoint, script);
    }

    /**
     * The Gateway endpoint services serving an ENI's subnet now. Read without the routing monitor,
     * because DNS asks per query; empty when routing is off or the topology cannot be read.
     */
    public Set<String> gatewayEndpointServices(String account, String region, String vpc, String eni) {
        if (!enabled() || !awsApi.enabled()) {
            return Set.of();
        }
        try {
            return RequestScopes.callAs(account, region, () -> {
                NetworkInterface current = ec2.describeNetworkInterfaces(account, region, List.of(eni), Map.of())
                        .networkInterfaces().getFirst();
                return vpc.equals(current.getVpcId()) ? VpcRouteSelection.gatewayServices(region, vpc,
                        current.getSubnetId(), ec2.describeRouteTables(region, List.of(), Map.of()),
                        ec2.describeVpcEndpoints(region, List.of(), Map.of())) : Set.<String>of();
            });
        } catch (RuntimeException failure) {
            LOG.debugv("Gateway endpoint services unavailable for {0}: {1}", eni, failure.getMessage());
            return Set.of();
        }
    }

    /**
     * The private DNS names of the Interface endpoints that serve every client in this VPC now. Read without the
     * routing monitor, because DNS asks per query; empty when routing is off or the topology cannot be read.
     */
    public Set<String> interfaceEndpointNames(String account, String region, String vpc) {
        if (!enabled() || !awsApi.enabled()) {
            return Set.of();
        }
        try {
            return RequestScopes.callAs(account, region, () -> VpcRouteSelection.interfaceEndpointNames(region, vpc,
                    ec2.describeVpcEndpoints(region, List.of(), Map.of())));
        } catch (RuntimeException failure) {
            LOG.debugv("Interface endpoint names unavailable for {0}: {1}", vpc, failure.getMessage());
            return Set.of();
        }
    }

    /**
     * A Gateway endpoint carries S3 and DynamoDB, and an Interface endpoint with private DNS its service, to the public
     * API backend without an internet route. The caller reaches that backend over its own Docker transport: directly
     * when the backend is a member of it, and otherwise through the public API bridge, which then joins that transport.
     */
    private List<VpcRoutingCommands.GatewayApi> gatewayApi(Endpoint endpoint, Topology topology) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        if (!servesGatewayEndpoints(endpoint, topology)) {
            return List.of();
        }
        Set<String> services = VpcRouteSelection.gatewayServices(identity.region(), identity.vpcId(),
                endpoint.subnet, topology.tables, topology.vpcEndpoints);
        GatewayBackends backends = gatewayBackends();
        if (!backends.onTransport(transportMembers(endpoint), identity.transportAddress())) {
            VpcAwsApiBridge.NetworkEndpoint bridge = endpoint.gatewayBridge;
            if (bridge == null) {
                LOG.warnv("Gateway endpoint serves subnet {0} but the public API backend is not on ENI {1}'s"
                        + " transport bridge; S3 and DynamoDB stay unrouted", endpoint.subnet, identity.eniId());
                return List.of();
            }
            backends = new GatewayBackends(bridge.address(), 80, bridge.address(), 443);
        }
        if (endpoint.gatewayDevice == null) {
            endpoint.gatewayDevice = deviceFor(endpoint.helper, identity.transportAddress());
        }
        GatewayBackends selected = backends;
        return services.stream().map(service -> new VpcRoutingCommands.GatewayApi(
                VpcRouteSelection.gatewayAddress(service), selected.httpAddress(), selected.httpPort(),
                selected.httpsAddress(), selected.httpsPort())).toList();
    }

    /** An endpoint destination serves this ENI's subnet, and the ENI has a distinct IPv4 transport. */
    private boolean servesGatewayEndpoints(Endpoint endpoint, Topology topology) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        String transport = identity.transportAddress();
        return transport != null && !transport.contains(":") && !transport.equals(identity.logicalAddress())
                && !VpcRouteSelection.gatewayServices(identity.region(), identity.vpcId(), endpoint.subnet,
                        topology.tables, topology.vpcEndpoints).isEmpty();
    }

    /** The public API backends an endpoint destination's ports 80 and 443 reach directly. */
    private record GatewayBackends(String httpAddress, int httpPort, String httpsAddress, int httpsPort) {
        boolean onTransport(TransportMembers members, String transport) {
            if (members == null) {
                return false;
            }
            for (String backend : new String[]{httpAddress, httpsAddress}) {
                if (backend == null || backend.equals(transport) || members.addresses().stream()
                        .noneMatch(value -> value != null && value.startsWith(backend + "/"))) {
                    return false;
                }
            }
            return true;
        }
    }

    private GatewayBackends gatewayBackends() {
        EmulatorConfig.VpcRoutingConfig routing = config.network().vpcRouting();
        String upstream = routing.publicAwsApiUpstreamHost().map(VpcRouteSelection::ipv4).orElse(null);
        String emulator = emulatorBackend();
        String httpAddress = upstream != null ? upstream : emulator;
        int httpPort = upstream != null ? routing.publicAwsApiUpstreamHttpPort()
                : reachable == null ? 0 : reachable.port();
        String httpsAddress = routing.publicAwsApiNativeHttps() ? emulator : httpAddress;
        int httpsPort = routing.publicAwsApiNativeHttps() ? config.tls().awsHttpsPort()
                : upstream != null ? routing.publicAwsApiUpstreamHttpsPort() : httpPort;
        return new GatewayBackends(httpAddress, httpPort, httpsAddress, httpsPort);
    }

    /** The Docker network carrying an ENI's transport address and the IPv4 addresses of its members. */
    private record TransportMembers(String network, List<String> addresses) {}

    private TransportMembers transportMembers(Endpoint endpoint) {
        String transport = endpoint.identity.transportAddress();
        List<ContainerNetwork> attachments = docker.inspectContainerCmd(endpoint.helper).exec()
                .getNetworkSettings().getNetworks().values().stream()
                .filter(network -> transport.equals(network.getIpAddress())).toList();
        if (attachments.size() != 1) {
            return null;
        }
        String network = attachments.getFirst().getNetworkID();
        Map<String, Network.ContainerNetworkConfig> members = docker.inspectNetworkCmd().withNetworkId(network).exec()
                .getContainers();
        return new TransportMembers(network, members == null ? List.of() : members.values().stream()
                .map(Network.ContainerNetworkConfig::getIpv4Address).toList());
    }

    /**
     * The transports of the ENIs an endpoint destination serves while the public API backend is not a member of
     * them: the public API bridge carries those ENIs' endpoint traffic.
     */
    private Map<Endpoint, String> bridgedEndpointTransports() {
        Map<Endpoint, String> bridged = new LinkedHashMap<>();
        GatewayBackends backends = gatewayBackends();
        for (Endpoint endpoint : activeEndpoints()) {
            SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
            RequestScopes.runAs(identity.accountId(), identity.region(), () -> {
                if (servesGatewayEndpoints(endpoint, topology(identity.region()))) {
                    TransportMembers members = transportMembers(endpoint);
                    if (members != null && !backends.onTransport(members, identity.transportAddress())) {
                        bridged.put(endpoint, members.network());
                    }
                }
            });
        }
        return bridged;
    }

    /** The emulator listener the public API bridge forwards to, when it is a literal IPv4 address. */
    private String emulatorBackend() {
        if (reachable == null) {
            return null;
        }
        try {
            return VpcRouteSelection.ipv4(URI.create(reachable.baseUrl(false)).getHost());
        } catch (IllegalArgumentException notLiteral) {
            return null;
        }
    }

    private VpcRoutingCommands.NativeApi nativePublicApi(Endpoint endpoint) {
        EmulatorConfig.VpcRoutingConfig routing = config.network().vpcRouting();
        String upstream = routing.publicAwsApiUpstreamHost().orElse(null);
        if (routing.publicAwsApiNativeHttps() || upstream == null) {
            return null;
        }
        String networkName = containers.resolveDockerNetwork(Optional.empty()).orElse(null);
        if (networkName == null) {
            return null;
        }
        String publicAddress = endpoint.publicAddress.address();
        List<ContainerNetwork> attachments = docker.inspectContainerCmd(endpoint.helper).exec()
                .getNetworkSettings().getNetworks().values().stream()
                .filter(network -> publicAddress.equals(network.getIpAddress())).toList();
        if (attachments.size() != 1) {
            throw new InvalidPublicInterfaceException();
        }
        Network network = docker.inspectNetworkCmd().withNetworkId(networkName).exec();
        if (!"bridge".equals(network.getDriver()) || !network.getId().equals(attachments.getFirst().getNetworkID())) {
            return null;
        }
        Map<String, Network.ContainerNetworkConfig> members = network.getContainers();
        if (members == null) {
            return null;
        }
        String address = VpcRouteSelection.ipv4(upstream);
        long matches = members.values().stream().map(Network.ContainerNetworkConfig::getIpv4Address)
                .filter(value -> value != null && value.startsWith(address + "/")).count();
        if (matches == 0) {
            return null;
        }
        if (matches != 1 || address.equals(publicAddress)) {
            throw new IllegalStateException("Native public API upstream must identify one distinct bridge endpoint");
        }
        return new VpcRoutingCommands.NativeApi(address, routing.publicAwsApiUpstreamHttpPort(),
                routing.publicAwsApiUpstreamHttpsPort(), deviceFor(endpoint.helper, publicAddress));
    }

    private void addDestination(Endpoint endpoint, Topology topology, List<VpcRouteSelection.Entry> routes,
                                PublicAddress own, String address, String transport,
                                List<VpcRoutingCommands.Hop> hops) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        Route route = VpcRouteSelection.to(address, routes).orElse(null);
        Optional<NatGateway> gateway = VpcRouteSelection.nat(route, identity.vpcId(), topology.nats);
        NatRuntime nat = gateway.map(value -> nats.get(key(identity.accountId(), identity.region(),
                value.getNatGatewayId()))).orElse(null);
        if (nat != null && !nat.retiring && nat.namespace != null
                && !unavailableNamespaces.contains(nat.namespace.id())
                && internet(address, routes(nat.region, nat.vpc, nat.subnet, topology), nat.vpc, topology)) {
            hops.add(new VpcRoutingCommands.Hop(address, nat.privateIp, endpoint.privateDevice, false));
        } else if (own != null && VpcRouteSelection.internet(route, identity.vpcId(), topology.gateways)) {
            hops.add(new VpcRoutingCommands.Hop(address, transport, own.device, false));
        }
    }

    private void configureAwsApi() {
        if (!awsApi.enabled()) {
            return;
        }
        Map<Endpoint, String> bridged = bridgedEndpointTransports();
        boolean required = !nats.isEmpty()
                || activeEndpoints().stream().anyMatch(endpoint -> endpoint.publicAddress != null);
        if (!required && bridged.isEmpty()) {
            retireAwsApi();
            return;
        }
        if (required) {
            awsApi.ensure(publicNetwork());
        } else {
            // Only endpoint destinations need the bridge: when it cannot start they stay dropped, as before.
            try {
                awsApi.ensure(publicNetwork());
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "The public API bridge could not start; endpoint destinations stay unrouted");
                retireAwsApi();
                return;
            }
        }
        vpcs.setAwsApiBridgeContainer(awsApi.containerId());
        List<VpcRoutingCommands.EndpointCaller> endpointCallers = new ArrayList<>();
        for (Endpoint endpoint : endpoints.values()) {
            String network = bridged.get(endpoint);
            endpoint.gatewayBridge = null;
            if (network == null) {
                continue;
            }
            try {
                VpcAwsApiBridge.NetworkEndpoint api = awsApi.onEndpointTransport(network);
                endpointCallers.add(new VpcRoutingCommands.EndpointCaller(
                        endpoint.identity.transportAddress(), api.address(), api.device()));
                endpoint.gatewayBridge = api;
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "The public API bridge could not join ENI {0}'s transport; its endpoint"
                        + " destinations stay unrouted", endpoint.identity.eniId());
            }
        }
        List<VpcRoutingCommands.Hop> apiCallers = publicApiCallers(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS);
        List<VpcRoutingCommands.Hop> albCallers = awsApi.publicAlbHttps()
                ? publicApiCallers(EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS) : List.of();
        awsApi.configure(apiCallers, albCallers, endpointCallers);
    }

    private void retireAwsApi() {
        endpoints.values().forEach(endpoint -> endpoint.gatewayBridge = null);
        awsApi.retire();
        vpcs.setAwsApiBridgeContainer(null);
    }

    private List<VpcRoutingCommands.Hop> publicApiCallers(String destination) {
        List<VpcRoutingCommands.Hop> callers = new ArrayList<>();
        for (NatRuntime nat : activeNats()) {
            if (nat.transport != null) {
                RequestScopes.runAs(nat.account, nat.region, () -> {
                    Topology topology = topology(nat.region);
                    if (internet(destination,
                            routes(nat.region, nat.vpc, nat.subnet, topology), nat.vpc, topology)) {
                        callers.add(new VpcRoutingCommands.Hop(nat.publicIp, nat.transport, awsApi.device(), true));
                    }
                });
            }
        }
        for (Endpoint endpoint : activeEndpoints()) {
            NativePublicAddress address = endpoint.publicAddress;
            if (address != null) {
                if (address.transport() == null) {
                    throw new IllegalStateException("Public EC2 transport attachment has not finished");
                }
                SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
                RequestScopes.runAs(identity.accountId(), identity.region(), () -> {
                    Topology topology = topology(identity.region());
                    if (internet(destination,
                            routes(identity.region(), identity.vpcId(), endpoint.subnet, topology),
                            identity.vpcId(), topology)) {
                        VpcAwsApiBridge.NetworkEndpoint api = awsApi.onNetwork(address.apiNetwork());
                        String returnGateway = address.apiNetwork().equals(address.network())
                                ? address.transport() : address.address();
                        callers.add(new VpcRoutingCommands.Hop(address.address(), returnGateway,
                                api.device(), true));
                    }
                });
            }
        }
        return callers;
    }

    private boolean hasPublicInstances() {
        return endpoints.values().stream().anyMatch(endpoint -> endpoint.publicAddress != null);
    }

    private List<VpcRouteSelection.Entry> routes(String region, String vpc, String subnet, Topology topology) {
        return VpcRouteSelection.entries(vpc, subnet, topology.tables, prefix ->
                ec2.getManagedPrefixListEntries(region, prefix, null).stream().map(PrefixListEntry::getCidr).toList());
    }

    private boolean internet(String destination, List<VpcRouteSelection.Entry> routes, String vpc, Topology topology) {
        return VpcRouteSelection.internet(VpcRouteSelection.to(destination, routes).orElse(null), vpc, topology.gateways);
    }

    private Topology topology(String region) {
        return new Topology(ec2.describeRouteTables(region, List.of(), Map.of()),
                ec2.describeNatGateways(region, List.of(), Map.of()),
                ec2.describeInternetGateways(region, List.of(), Map.of()),
                ec2.describeVpcEndpoints(region, List.of(), Map.of()));
    }

    /** The VPC's associated IPv6 CIDR blocks, which its local route covers; none for an IPv4-only VPC. */
    private List<String> localIpv6Routes(String region, String vpc) {
        if (!config.services().ec2().guestIpv6()) {
            return List.of();
        }
        return ec2.describeVpcs(region, List.of(vpc), Map.of()).stream()
                .flatMap(found -> found.getIpv6CidrBlockAssociationSet().stream())
                .filter(association -> "associated".equals(association.getIpv6CidrBlockState()))
                .map(association -> association.getIpv6CidrBlock())
                .filter(block -> block != null && block.contains(":"))
                .map(block -> CidrCanonicalizer.canonicalize(block).orElseThrow())
                .distinct().sorted().toList();
    }

    private Cidr4 vpcCidr(String account, String region, String vpc) {
        return VpcRouteSelection.cidr(vpcs.effectiveVpcCidr(account, region, vpc)
                .orElseThrow(() -> new IllegalStateException("Native VPC has no packet network")));
    }

    private String publicNetwork() {
        if (publicNetwork != null) {
            return publicNetwork;
        }
        String name = ContainerStorageHelper.resourceName(config, COMPONENT, null, "network");
        try {
            Network existing = docker.inspectNetworkCmd().withNetworkId(name).exec();
            if (!owner().equals(existing.getLabels().get(ContainerStorageHelper.OWNER_LABEL))
                    || !COMPONENT.equals(existing.getLabels().get(ContainerStorageHelper.COMPONENT_LABEL))
                    || Boolean.TRUE.equals(existing.getInternal())
                    || existing.getOptions() == null
                    || !"false".equals(existing.getOptions().get("com.docker.network.bridge.enable_ip_masquerade"))) {
                throw new IllegalStateException("Public transport name belongs to a different network");
            }
            publicNetwork = existing.getId();
        } catch (NotFoundException absent) {
            // Docker's internal bridge drops packets whose native public source or destination
            // is outside its transport subnet. Namespace filters and explicit routes own isolation.
            publicNetwork = docker.createNetworkCmd().withName(name).withInternal(false)
                    .withOptions(Map.of("com.docker.network.bridge.enable_ip_masquerade", "false"))
                    .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, owner(),
                            ContainerStorageHelper.COMPONENT_LABEL, COMPONENT))
                    .exec().getId();
        }
        return publicNetwork;
    }

    private String allocateFrontendAddress() {
        Set<String> allocated = publicAddresses.values().stream().map(address -> address.address)
                .collect(Collectors.toSet());
        for (int host = 1; host <= 254; host++) {
            String candidate = "198.51.100." + host;
            if (!allocated.contains(candidate)) {
                return candidate;
            }
        }
        throw new AwsException("TooManyLoadBalancers", "The managed public IPv4 address pool is exhausted.", 400);
    }

    private String networkAddress(String helper, String network) {
        return docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks().values().stream()
                .filter(value -> network.equals(value.getNetworkID())).map(ContainerNetwork::getIpAddress)
                .filter(value -> value != null && !value.isBlank()).findFirst()
                .orElseThrow(() -> new IllegalStateException("Public transport attachment has no address"));
    }

    private String deviceFor(String helper, String address) {
        String literal = VpcRouteSelection.ipv4(address);
        ContainerExec.Result result = ContainerExec.run(docker, helper, new String[]{"ip", "-j", "-4", "address"}, 10)
                .throwIfTimedOut(helper);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot inspect namespace addresses: " + result.summary());
        }
        try {
            List<String> matches = new ArrayList<>();
            for (JsonNode device : mapper.readTree(result.stdout())) {
                for (JsonNode value : device.path("addr_info")) {
                    if (literal.equals(value.path("local").asText())) {
                        matches.add(VpcRoutingCommands.device(device.path("ifname").asText()));
                    }
                }
            }
            if (matches.size() != 1) {
                throw new IllegalStateException("Native address is absent or ambiguous inside its namespace: " + literal);
            }
            return matches.getFirst();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot decode namespace addresses", failure);
        }
    }

    private NetworkNamespaceLease namespace(String helper) {
        InspectContainerResponse inspection = docker.inspectContainerCmd(helper).exec();
        return new NetworkNamespaceLease(helper, inspection.getName());
    }

    private void retireNat(NatRuntime runtime) {
        runtime.retiring = true;
        if (runtime.namespace != null) {
            if (running(runtime.namespace.id())) {
                run(runtime.namespace.id(), VpcRoutingCommands.natGuard());
            }
            runtime.applied = null;
            runtime.namespace.requireUnused(docker);
            lifecycle.removeIfExistsStrict(runtime.namespace.id());
        }
        // The native owner releases the address only after this retirement succeeds.
    }

    private boolean exists(String id) {
        try {
            docker.inspectContainerCmd(id).exec();
            return true;
        } catch (NotFoundException absent) {
            return false;
        }
    }

    private boolean running(String id) {
        try {
            return Boolean.TRUE.equals(docker.inspectContainerCmd(id).exec().getState().getRunning());
        } catch (NotFoundException absent) {
            return false;
        }
    }

    private void quarantine(String helper, boolean nat, RuntimeException failure) {
        try {
            run(helper, nat ? VpcRoutingCommands.natGuard() : VpcRoutingCommands.endpointGuard());
        } catch (RuntimeException guardFailure) {
            failure.addSuppressed(guardFailure);
            try {
                docker.stopContainerCmd(helper).withTimeout(0).exec();
            } catch (RuntimeException stopFailure) {
                failure.addSuppressed(stopFailure);
                LOG.errorv(stopFailure, "Could not quarantine VPC namespace {0}", helper);
            }
        }
    }

    private void run(String helper, String script) {
        run(helper, script, 20);
    }

    private void run(String helper, String script, int timeoutSeconds) {
        ContainerExec.Result result = ContainerExec.run(docker, helper, new String[]{"sh", "-c", script}, timeoutSeconds)
                .throwIfTimedOut(helper);
        if (result.exitCode() != 0) {
            throw new RoutingCommandException(result.summary());
        }
    }

    private void removeEmptyPublicNetwork() {
        if (publicNetwork == null || !nats.isEmpty() || !publicAddresses.isEmpty() || hasPublicInstances()
                || endpoints.values().stream().anyMatch(endpoint -> endpoint.gatewayBridge != null)) {
            return;
        }
        awsApi.retire();
        vpcs.setAwsApiBridgeContainer(null);
        try {
            Network network = docker.inspectNetworkCmd().withNetworkId(publicNetwork).exec();
            if (network.getContainers() != null && !network.getContainers().isEmpty()) {
                return;
            }
            docker.removeNetworkCmd(publicNetwork).exec();
            publicNetwork = null;
        } catch (NotFoundException absent) {
            publicNetwork = null;
        }
    }

    @PreDestroy
    void close() {
        stopManagedContainers();
    }

    /** Keep NAT and API bridges until workloads, including EC2 instances, release their interfaces. */
    @Override
    public int teardownOrder() {
        return 2;
    }

    @Override
    public synchronized void beginTeardown() {
        draining = true;
    }

    @Override
    public synchronized void stopManagedContainers() {
        beginTeardown();
        for (Map.Entry<String, NatRuntime> entry : List.copyOf(nats.entrySet())) {
            try {
                retireNat(entry.getValue());
                nats.remove(entry.getKey(), entry.getValue());
            } catch (RuntimeException failure) {
                LOG.errorv(failure, "NAT namespace remains reserved during shutdown: {0}", entry.getKey());
            }
        }
        try {
            awsApi.retire();
        } catch (RuntimeException failure) {
            LOG.errorv(failure, "Public AWS API bridge remains reserved during shutdown");
        }
        removeEmptyPublicNetwork();
    }

    @Override
    public synchronized void beforeReset() {
        beginTeardown();
    }

    @Override
    public synchronized void clear() {
        removeEmptyPublicNetwork();
        if (!endpoints.isEmpty() || !nats.isEmpty() || !publicAddresses.isEmpty() || publicNetwork != null) {
            throw new IllegalStateException("VPC packet resources have not finished retirement");
        }
        unavailableNamespaces.clear();
        deletingNats.clear();
    }

    @Override
    public synchronized void afterReset() {
        draining = false;
    }

    private void requireActive() {
        if (draining) {
            throw new IllegalStateException("VPC packet routing is shutting down or resetting");
        }
    }

    private String owner() {
        return ContainerStorageHelper.ownerIdentity(config);
    }

    private String key(String account, String region, String id) {
        return account + "/" + region + "/" + id;
    }

    private static final class InvalidPublicInterfaceException extends IllegalStateException {
        private InvalidPublicInterfaceException() {
            super("Native public API caller lost its unique public interface");
        }
    }

    private static final class RoutingCommandException extends IllegalStateException {
        private RoutingCommandException(String summary) {
            super("Cannot reconcile native VPC routing: " + summary);
        }
    }

    private record Topology(List<RouteTable> tables, List<NatGateway> nats, List<InternetGateway> gateways,
                            List<VpcEndpoint> vpcEndpoints) {}

    private record EndpointPolicy(Endpoint endpoint, String script) {}

    private record NativePublicAddress(String address, String network, String device, String transport,
                                       boolean separateTransport, String apiNetwork, String apiDevice,
                                       String nativeDevice) {}

    private static final class Endpoint {
        final SecurityGroupNftCompiler.Endpoint identity;
        final String subnet;
        final String helper;
        final String privateDevice;
        final List<String> resolvers;
        String applied;
        NativePublicAddress publicAddress;
        /** The transport device once a Gateway endpoint routed it; its rules are then always rewritten. */
        String gatewayDevice;
        /** The public API bridge on this ENI's transport, when it carries the ENI's endpoint destinations. */
        VpcAwsApiBridge.NetworkEndpoint gatewayBridge;

        Endpoint(SecurityGroupNftCompiler.Endpoint identity, String subnet, String helper,
                 String privateDevice, List<String> resolvers) {
            this.identity = identity;
            this.subnet = subnet;
            this.helper = helper;
            this.privateDevice = privateDevice;
            this.resolvers = resolvers;
        }
    }

    private static final class PublicAddress {
        final String address;
        final NetworkNamespaceLease namespace;
        String transport;
        String device;
        volatile String externalTransport;
        String externalDevice;
        volatile String dnsTransport;
        volatile String externalIpv6;
        Set<Integer> listeners = Set.of();

        PublicAddress(String address, NetworkNamespaceLease namespace) {
            this.address = address;
            this.namespace = namespace;
        }
    }

    private static final class NatRuntime {
        final String account;
        final String region;
        final String vpc;
        final String subnet;
        final String privateIp;
        final String publicIp;
        NetworkNamespaceLease namespace;
        String transport;
        String privateDevice;
        String publicDevice;
        String applied;
        boolean retiring;

        NatRuntime(String account, String region, String vpc, String subnet, String privateIp, String publicIp) {
            this.account = account;
            this.region = region;
            this.vpc = vpc;
            this.subnet = subnet;
            this.privateIp = privateIp;
            this.publicIp = publicIp;
        }
    }
}
