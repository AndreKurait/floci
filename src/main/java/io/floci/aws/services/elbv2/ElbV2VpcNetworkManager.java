package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.services.ec2.CallerRelay;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager.CallerTarget;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.net.HelperReplacements;
import io.floci.aws.services.ec2.net.InterfaceLaunches;
import io.floci.aws.services.ec2.net.StartTimes;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.ec2.net.VpcRoutingManager.StoppedHelper;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Owns the ALB's backend connections in its VPC, including its health-check traffic. */
@ApplicationScoped
public class ElbV2VpcNetworkManager implements ContainerTeardown, Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(ElbV2VpcNetworkManager.class);
    static final int PROXY_PORT = 1080;
    /** How often the nodes of a new load balancer are started before it has failed. */
    static final int START_ATTEMPTS = 5;
    static final String ENI_LABEL = "io.floci.elbv2.network-interface";
    static final String BALANCER_LABEL = "io.floci.elbv2.load-balancer";
    private final EmulatorConfig config;
    private final Ec2Service ec2;
    private final SecurityGroupFirewallManager firewall;
    private final ContainerLifecycleManager lifecycle;
    private final VpcNetworkManager vpcNetworks;
    private final ElbV2FrontendManager frontends;
    private final Map<String, String> probeVpcs = new ConcurrentHashMap<>();
    private final Map<String, List<Attachment>> attachments = new ConcurrentHashMap<>();
    /** By interface, the network process that was made for it last. */
    private final Map<String, Node> nodes = new ConcurrentHashMap<>();
    private final HelperReplacements replacements;
    private final AtomicInteger selection = new AtomicInteger();
    /**
     * Changes of load balancers hold the read lock and run side by side; the permit of a load balancer, always taken
     * first, keeps those of one apart. A shutdown and a reset hold the write lock: they wait for the changes that have
     * begun, and {@link #draining} refuses the starts that have not.
     */
    private final ReentrantReadWriteLock changes = new ReentrantReadWriteLock();
    /** One permit for each load balancer; {@link #start} hands it over to the thread that goes on after the call. */
    private final Map<LoadBalancer, Semaphore> permits = Collections.synchronizedMap(new WeakHashMap<>());
    /** Between two attempts to start the nodes of a new load balancer, times the attempts so far; a test shortens it. */
    Duration startPause = Duration.ofSeconds(1);
    private volatile boolean draining;
    private volatile boolean shuttingDown;

    public ElbV2VpcNetworkManager(EmulatorConfig config, Ec2Service ec2,
                                SecurityGroupFirewallManager firewall, ContainerLifecycleManager lifecycle,
                                VpcNetworkManager vpcNetworks) {
        this(config, ec2, firewall, lifecycle, vpcNetworks, null);
    }

    @Inject
    public ElbV2VpcNetworkManager(EmulatorConfig config, Ec2Service ec2,
                                 SecurityGroupFirewallManager firewall, ContainerLifecycleManager lifecycle,
                                 VpcNetworkManager vpcNetworks, ElbV2FrontendManager frontends) {
        this(config, ec2, firewall, lifecycle, vpcNetworks, frontends, new HelperReplacements());
    }

    ElbV2VpcNetworkManager(EmulatorConfig config, Ec2Service ec2, SecurityGroupFirewallManager firewall,
                           ContainerLifecycleManager lifecycle, VpcNetworkManager vpcNetworks,
                           ElbV2FrontendManager frontends, HelperReplacements replacements) {
        this.config = config;
        this.ec2 = ec2;
        this.firewall = firewall;
        this.lifecycle = lifecycle;
        this.vpcNetworks = vpcNetworks;
        this.frontends = frontends;
        // Unregistering a node's interface removes its helper, too.
        firewall.beforeHelperRemoval(this::withdrawIpv6);
        this.replacements = replacements;
        firewall.onHelperStop(this::stopped);
    }

    boolean enabled() {
        return firewall.enabled() && vpcNetworks.enabled() && !config.services().elbv2().mock();
    }

    static boolean needsBackendInterfaces(String type) {
        return "application".equals(type) || "network".equals(type);
    }

    static boolean networkFrontend(LoadBalancer balancer) {
        return balancer != null && "network".equals(balancer.getType());
    }

    /**
     * Whether the load balancer's nodes connect to {@code group}'s targets, with their addresses in its subnets, as a
     * Network Load Balancer's do for ip and instance targets: a target's security groups then see those addresses, as
     * on AWS.
     */
    static boolean nodesConnect(String loadBalancerArn, TargetGroup group) {
        return ("ip".equals(group.getTargetType()) || "instance".equals(group.getTargetType()))
                && AwsArnUtils.resourceIfArnFor(loadBalancerArn, "elasticloadbalancing")
                        .filter(resource -> resource.startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix()))
                        .isPresent();
    }

    static boolean publicNetworkFrontend(LoadBalancer balancer) {
        return networkFrontend(balancer) && "internet-facing".equals(balancer.getScheme());
    }

    /** Whether the client's namespace has its VPC's routes; one whose address is not known is taken to have them. */
    boolean hasVpcRoutes(String clientAddress) {
        return clientAddress == null || firewall.hasVpcRoutes(clientAddress);
    }

    public boolean frontendsEnabled() {
        return enabled() && frontends != null && frontends.enabled();
    }

    void publishFrontend(String arn, String balancer, int port, Object owner, Backend backend) {
        if (frontendsEnabled()) {
            frontends.publish(arn, balancer, port, owner, backend);
        }
    }

    boolean selectFrontend(String arn, String balancer, int port) {
        return frontendsEnabled() && frontends.select(arn, balancer, port);
    }

    String forgetFrontend(String arn) {
        return frontends == null ? null : frontends.forget(arn);
    }

    void reconcileFrontends(String balancer) {
        if (frontendsEnabled()) {
            frontends.reconcileBalancer(balancer);
        }
    }

    boolean usesSharedFrontend(String balancer) {
        return frontends != null && frontends.usesSharedListener(balancer);
    }

    void withdrawFrontend(String arn, Object owner) {
        if (frontends != null) {
            frontends.withdraw(arn, owner);
        }
    }

    /** The private address of each interface of the load balancer, which it has from its creation on. */
    List<String> privateAddresses(LoadBalancer balancer) {
        return interfaces(balancer).stream().map(NetworkInterface::getPrivateIpAddress).sorted().toList();
    }

    /** The subnets of the {@code zones} for which the load balancer still has an interface with their addresses. */
    Set<String> subnetsServed(LoadBalancer balancer, List<AvailabilityZone> zones) {
        List<NetworkInterface> interfaces = interfaces(balancer);
        return zones.stream().filter(zone -> interfaces.stream().anyMatch(eni -> serves(eni, zone)))
                .map(AvailabilityZone::getSubnetId).collect(Collectors.toSet());
    }

    private List<NetworkInterface> interfaces(LoadBalancer balancer) {
        List<String> interfaces = List.copyOf(balancer.getBackendNetworkInterfaceIds());
        if (!enabled() || interfaces.isEmpty()) {
            return List.of();
        }
        return ec2.describeNetworkInterfaces(AwsArnUtils.parse(balancer.getLoadBalancerArn()).accountId(),
                        balancer.getRegion(), List.of(), Map.of("network-interface-id", interfaces))
                .networkInterfaces();
    }

    List<String> frontendAddresses(LoadBalancer balancer, ClientVpc origin) {
        return frontendsEnabled() ? frontends.addresses(balancer, origin) : List.of();
    }

    List<String> frontendAddresses(LoadBalancer balancer, ClientVpc origin, String zoneName) {
        if (!frontendsEnabled()) {
            return List.of();
        }
        if (zoneName == null) {
            return frontends.addresses(balancer, origin);
        }
        return balancer.getAvailabilityZones().stream()
                .filter(zone -> zoneName.equalsIgnoreCase(zone.getZoneName()))
                .findFirst()
                .map(zone -> frontends.addresses(balancer, origin, zone.getSubnetId()))
                .orElse(List.of());
    }

    /** An internet-facing name has the same public answer inside a VPC as outside; whether the caller can reach IPv6 is up to its own routes. */
    List<String> externalIpv6Addresses(LoadBalancer balancer, ClientVpc origin) {
        return frontendsEnabled() && (origin == null || "internet-facing".equals(balancer.getScheme()))
                ? frontends.externalIpv6Addresses(balancer) : List.of();
    }

    private void retireFrontend(String eni) {
        retireFrontends(List.of(eni));
    }

    private void retireFrontends(List<String> enis) {
        List<String> running = new ArrayList<>();
        for (String eniId : enis) {
            Node node = nodes.remove(eniId);
            if (frontends != null && (shuttingDown || node != null && node.helper() == null)) {
                frontends.retireWithHelper(eniId);
            } else {
                running.add(eniId);
            }
        }
        if (frontends != null && !running.isEmpty()) {
            frontends.retire(running);
        }
    }

    /** Marks the coming teardown as the process shutdown, not a reset. */
    @Override
    public void beginShutdown() {
        shuttingDown = true;
    }

    /** Whether the load balancer has network processes of its own, which {@link #reconcile} and {@link #start} make. */
    boolean needsNetwork(LoadBalancer balancer) {
        return enabled() && needsBackendInterfaces(balancer.getType());
    }

    /**
     * Brings the network interfaces of a load balancer and their network processes to its subnets and security groups.
     * The owner persists ENI identities before starting their network processes. When that fails, helpers and ENIs stay
     * recorded for retry or deletion. There is no direct-network fallback.
     */
    void reconcile(LoadBalancer balancer, Runnable persist) {
        if (!needsNetwork(balancer)) {
            return;
        }
        long asked = System.nanoTime();
        Semaphore permit = permit(balancer);
        permit.acquireUninterruptibly();
        try {
            change(balancer, () -> {
                long waited = System.nanoTime() - asked;
                connect(balancer, plan(balancer, persist), persist, waited);
                return null;
            });
        } finally {
            permit.release();
        }
    }

    /**
     * {@link #reconcile} for a new load balancer, which returns once its network interfaces are there. Their network
     * processes are made afterwards, if the load balancer is still {@code wanted} then, and {@code ended} gets the
     * failure or null. Nobody repeats a call that has its answer, so what fails for the moment is tried again. Whoever
     * changes or releases the load balancer in the meantime waits for that.
     */
    void start(LoadBalancer balancer, Runnable persist, BooleanSupplier wanted, Consumer<RuntimeException> ended) {
        Semaphore permit = permit(balancer);
        permit.acquireUninterruptibly();
        Plan first;
        try {
            first = change(balancer, () -> plan(balancer, persist));
        } catch (RuntimeException failure) {
            permit.release();
            throw failure;
        }
        Thread.ofVirtual().name("load-balancer-creation-" + balancer.getLoadBalancerName()).start(() -> {
            RuntimeException failure;
            try {
                failure = attempt(balancer, () -> first, persist, wanted);
                for (int attempt = 1; failure != null && attempt < START_ATTEMPTS && paused(attempt); attempt++) {
                    LOG.infov("The nodes of load balancer {0} could not be started yet and are tried again: {1}",
                            balancer.getLoadBalancerArn(), failure.getMessage());
                    failure = attempt(balancer, () -> plan(balancer, persist), persist, wanted);
                }
            } finally {
                permit.release();
            }
            ended.accept(failure);
        });
    }

    /** Why the network processes of a load balancer that is still wanted could not be made, or null. */
    private RuntimeException attempt(LoadBalancer balancer, Supplier<Plan> plan, Runnable persist,
                                     BooleanSupplier wanted) {
        try {
            return change(balancer, () -> {
                if (wanted.getAsBoolean()) {
                    connect(balancer, plan.get(), persist, 0);
                }
                return null;
            });
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    /**
     * A network process that Floci made, and what for: an interface of {@code balancer}, or of an endpoint when that is
     * null. Without a {@code helper} Floci has stopped it.
     */
    private record Node(String helper, LoadBalancer balancer, Launch launch, String account, String region) {
        Node stopped() {
            return new Node(null, balancer, launch, account, region);
        }
    }

    /** Has another network process take the place of one that Floci stopped as it did not take its rules. */
    private boolean stopped(StoppedHelper stopped) {
        String eniId = stopped.interfaceId();
        if (frontends != null) {
            // Also of an interface that is leaving and has no node here any more, so that its next withdrawal succeeds.
            frontends.stopped(eniId, stopped.helper());
        }
        Node node = nodes.get(eniId);
        if (node == null || !stopped.helper().equals(node.helper())) {
            return false;
        }
        if (!nodes.replace(eniId, node, node.stopped())) {
            return true;
        }
        String arn = node.launch().balancer();
        // The load balancer goes on with the nodes of its other zones, and its next change makes this one, too.
        attachments.computeIfPresent(arn, (key, current) -> withTheirHelper(current.stream()));
        if (!draining) {
            replacements.stopped(eniId, "network interface " + eniId
                    + (node.balancer() == null ? " of an endpoint for " : " of ") + arn, stopped.helper(),
                    stopped.reason(), () -> replace(eniId));
        }
        return true;
    }

    /**
     * Those whose interface still has that helper. It is asked within the change of the list, so that a helper which is
     * stopped during a change of its load balancer is in no list afterwards, whichever of the two comes first.
     */
    private List<Attachment> withTheirHelper(Stream<Attachment> listed) {
        return listed.filter(attachment -> {
            Node node = nodes.get(attachment.eniId());
            return node == null || attachment.helperId().equals(node.helper());
        }).toList();
    }

    private boolean replace(String eniId) {
        Node node = nodes.get(eniId);
        if (draining || node == null || node.helper() != null) {
            return false;
        }
        if (node.balancer() == null) {
            return privateLinks.apart(() -> RequestScopes.callAs(node.account(), node.region(),
                    () -> replaceAlone(node)));
        }
        Semaphore permit = permit(node.balancer());
        permit.acquireUninterruptibly();
        try {
            return change(node.balancer(), () -> replaceAlone(node));
        } finally {
            permit.release();
        }
    }

    /** As a change that finds the interface without a network process, but touches no other one of its owner. */
    private boolean replaceAlone(Node node) {
        String eniId = node.launch().eniId();
        if (!node.equals(nodes.get(eniId))) {
            return false;
        }
        String arn = node.launch().balancer();
        try {
            NetworkInterface eni = ec2.describeNetworkInterfaces(node.region(), List.of(eniId), Map.of())
                    .networkInterfaces().getFirst();
            if (node.balancer() == null) {
                detachPrivateLinks(List.of(eniId));
                attachPrivateLinks(node.account(), node.region(), List.of(new Launch(arn, eni,
                        eni.getGroups().stream().map(GroupIdentifier::getGroupId).toList())));
                return true;
            }
            withdraw(arn, List.of(eniId), false, withdrawn -> { });
            Launch launch = new Launch(arn, eni, nodeGroups(node.balancer(), node.region(), eni, () -> { }),
                    ipv6InDns(node.balancer()));
            List<Attachment> started = connect(node.balancer(), node.account(), node.region(), List.of(launch));
            attachments.compute(arn, (key, current) -> withTheirHelper(Stream.concat(
                    current == null ? Stream.empty() : current.stream(), started.stream())));
            return true;
        } catch (RuntimeException failure) {
            nodes.putIfAbsent(eniId, node);
            throw failure;
        }
    }

    private boolean paused(int attempts) {
        try {
            Thread.sleep(startPause.multipliedBy(attempts));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private Semaphore permit(LoadBalancer balancer) {
        return permits.computeIfAbsent(balancer, ignored -> new Semaphore(1));
    }

    /** Runs a change of the load balancer that holds its permit, as the load balancer's account. */
    private <T> T change(LoadBalancer balancer, Supplier<T> change) {
        changes.readLock().lock();
        try {
            if (draining) {
                throw new IllegalStateException("ALB backend networking is shutting down or resetting");
            }
            return RequestScopes.callAs(AwsArnUtils.parse(balancer.getLoadBalancerArn()).accountId(),
                    balancer.getRegion(), change);
        } finally {
            changes.readLock().unlock();
        }
    }

    /**
     * What is left to do for a load balancer whose interfaces are there: those to start a network process for, after
     * clearing the earlier one of the {@code recovered} ones, those that have one, in the order of the zones, those
     * of subnets that the load balancer has left, and by interface the IPv6 addresses that its zone no longer has.
     */
    private record Plan(List<Launch> launches, List<String> recovered, List<String> zones,
                        Map<String, Attachment> ready, List<String> leaving, Map<String, List<String>> leftIpv6) {}

    /** Gives every zone of the load balancer its network interface, and those that run already their new policy. */
    private Plan plan(LoadBalancer balancer, Runnable persist) {
        String arn = balancer.getLoadBalancerArn();
        String account = AwsArnUtils.parse(arn).accountId();
        String region = balancer.getRegion();
        List<Attachment> previous = attachments.remove(arn);
        Map<String, Attachment> live = previous == null ? new LinkedHashMap<>() : previous.stream()
                .collect(Collectors.toMap(Attachment::eniId, value -> value));
        List<Launch> launches = new ArrayList<>();
        List<String> recovered = new ArrayList<>();
        List<String> zones = new ArrayList<>();
        Map<String, Attachment> ready = new LinkedHashMap<>();
        Map<String, List<String>> leftIpv6 = new LinkedHashMap<>();
        List<NetworkInterface> interfaces = new ArrayList<>();
        for (String eniId : List.copyOf(balancer.getBackendNetworkInterfaceIds())) {
            try {
                NetworkInterface eni = ec2.describeNetworkInterfaces(region, List.of(eniId), Map.of())
                        .networkInterfaces().getFirst();
                interfaces.add(eni);
            } catch (AwsException failure) {
                if (!"InvalidNetworkInterfaceID.NotFound".equals(failure.getErrorCode())) {
                    throw failure;
                }
                // A previous deletion can finish before its updated owner record is saved.
                withdraw(arn, List.of(eniId), false, withdrawn -> { });
                balancer.getBackendNetworkInterfaceIds().remove(eniId);
                persist.run();
            }
        }
        for (AvailabilityZone zone : balancer.getAvailabilityZones()) {
            NetworkInterface eni = interfaces.stream().filter(candidate -> hasPrivateAddress(candidate, zone))
                    .findFirst().orElse(null);
            boolean created = eni == null;
            if (created) {
                eni = createInterface(balancer, zone);
                balancer.getBackendNetworkInterfaceIds().add(eni.getNetworkInterfaceId());
                persist.run();
            } else {
                interfaces.remove(eni);
                eni = withIpv6Address(region, eni, zone, leftIpv6);
            }
            Attachment attachment = live.remove(eni.getNetworkInterfaceId());
            if (attachment != null && attachment.ipv4Only() && ipv6InDns(balancer)) {
                // Its clients find it over IPv6 now. A process started without can't get it, so another takes its place.
                attachment = null;
            }
            eni = withNodeIpv6(balancer, eni, zone, attachment != null, leftIpv6);
            ec2.holdNetworkInterfaceForService(region, eni.getNetworkInterfaceId());
            List<String> groups = nodeGroups(balancer, region, eni, persist);
            zones.add(eni.getNetworkInterfaceId());
            if (attachment == null) {
                launches.add(new Launch(arn, eni, groups, ipv6InDns(balancer)));
                // An interface this call created has no earlier helper to clear.
                if (!created) {
                    recovered.add(eni.getNetworkInterfaceId());
                }
            } else {
                attachment = servingIpv6(balancer, eni, attachment);
                SecurityGroupFirewallManager.Protection protection =
                        protection(account, region, new Launch(arn, eni, groups, ipv6InDns(balancer)), attachment);
                firewall.register(protection.endpoint(), protection.helperId(), protection.prefixLists());
                if (frontendsEnabled()) {
                    frontends.reconcile(List.of(eni.getNetworkInterfaceId()), balancer);
                }
                ready.put(eni.getNetworkInterfaceId(), attachment);
            }
        }
        return new Plan(launches, recovered, zones, ready,
                interfaces.stream().map(NetworkInterface::getNetworkInterfaceId).toList(), leftIpv6);
    }

    private static boolean serves(NetworkInterface eni, AvailabilityZone zone) {
        return hasPrivateAddress(eni, zone)
                && (zone.getIpv6Address() == null || eni.getIpv6Addresses().contains(zone.getIpv6Address()));
    }

    /** An interface cannot change its private address, so a zone that is given another one leaves its interface. */
    private static boolean hasPrivateAddress(NetworkInterface eni, AvailabilityZone zone) {
        return Objects.equals(zone.getSubnetId(), eni.getSubnetId())
                && (zone.getPrivateIpv4Address() == null
                        || zone.getPrivateIpv4Address().equals(eni.getPrivateIpAddress()));
    }

    /**
     * Gives an interface the static IPv6 address of its zone. Those it has besides stay until the change is done, so a
     * failure can go back to them.
     */
    private NetworkInterface withIpv6Address(String region, NetworkInterface eni, AvailabilityZone zone,
                                             Map<String, List<String>> left) {
        String address = zone.getIpv6Address();
        if (address == null || List.of(address).equals(eni.getIpv6Addresses())) {
            return eni;
        }
        String eniId = eni.getNetworkInterfaceId();
        List<String> others = eni.getIpv6Addresses().stream().filter(held -> !held.equals(address)).toList();
        if (!others.isEmpty()) {
            left.put(eniId, others);
        }
        if (eni.getIpv6Addresses().contains(address)) {
            return eni;
        }
        ec2.assignIpv6Addresses(region, eniId, List.of(address), null);
        return ec2.describeNetworkInterfaces(region, List.of(eniId), Map.of()).networkInterfaces().getFirst();
    }

    /**
     * On AWS a dual-stack load balancer's interface has an IPv6 address of its subnet. Security groups in the same VPC
     * judge the node by it, so a node that guests with IPv6 are to reach needs one. One that is not {@code running} yet
     * loses what it is not to have before the firewall knows it, as a change later is one more pass over all policies.
     */
    private NetworkInterface withNodeIpv6(LoadBalancer balancer, NetworkInterface eni, AvailabilityZone zone,
                                          boolean running, Map<String, List<String>> left) {
        boolean held = !eni.getIpv6Addresses().isEmpty();
        if (!guestsReachIpv6(balancer) || zone.getIpv6Address() != null || held == ipv6InDns(balancer)) {
            return eni;
        }
        String eniId = eni.getNetworkInterfaceId();
        if (held && running) {
            left.put(eniId, eni.getIpv6Addresses());
            return eni;
        }
        if (held) {
            ec2.unassignIpv6Addresses(balancer.getRegion(), eniId, eni.getIpv6Addresses());
            return ec2.describeNetworkInterfaces(balancer.getRegion(), List.of(eniId), Map.of())
                    .networkInterfaces().getFirst();
        }
        try {
            ec2.assignIpv6Addresses(balancer.getRegion(), eniId, List.of(), 1);
        } catch (AwsException failure) {
            LOG.warnv("Guests with IPv6 reach the node on {0} over IPv4 only: {1}", eniId, failure.getMessage());
            return eni;
        }
        return ec2.describeNetworkInterfaces(balancer.getRegion(), List.of(eniId), Map.of())
                .networkInterfaces().getFirst();
    }

    private NetworkInterface createInterface(LoadBalancer balancer, AvailabilityZone zone) {
        String description = "ELB " + AwsArnUtils.parse(balancer.getLoadBalancerArn()).resource()
                .substring(ElbResourceType.LOAD_BALANCER.prefix().length());
        if (zone.getIpv6Address() == null) {
            return ec2.createNetworkInterface(balancer.getRegion(), zone.getSubnetId(), description,
                    zone.getPrivateIpv4Address(), List.of(), balancer.getSecurityGroups(), List.of());
        }
        return ec2.createNetworkInterface(balancer.getRegion(), zone.getSubnetId(), description,
                zone.getPrivateIpv4Address(), List.of(), List.of(zone.getIpv6Address()), null,
                balancer.getSecurityGroups(), List.of());
    }

    private void connect(LoadBalancer balancer, Plan plan, Runnable persist, long waited) {
        String arn = balancer.getLoadBalancerArn();
        String account = AwsArnUtils.parse(arn).accountId();
        withdraw(arn, plan.recovered(), false, eniId -> { });
        if (!plan.launches().isEmpty()) {
            StartTimes.logged(arn, plan.launches().size(), waited,
                            () -> connect(balancer, account, balancer.getRegion(), plan.launches()))
                    .forEach(started -> plan.ready().put(started.eniId(), started));
        }
        releaseInterfaces(balancer, plan.leaving(), persist);
        if ("network".equals(balancer.getType()) && balancer.getVpcId() != null) {
            probeVpcs.put(arn, balancer.getVpcId());
        }
        attachments.compute(arn, (key, former) -> withTheirHelper(plan.zones().stream().map(plan.ready()::get)));
        plan.leftIpv6().forEach((eniId, addresses) ->
                ec2.unassignIpv6Addresses(balancer.getRegion(), eniId, addresses));
    }

    /**
     * Gives a node's interface the load balancer's security groups and returns their IDs. An Application Load Balancer
     * created without any takes its VPC's default group. A Network Load Balancer goes without and filters nothing.
     */
    private List<String> nodeGroups(LoadBalancer balancer, String region, NetworkInterface eni, Runnable persist) {
        if (balancer.getSecurityGroups().isEmpty()) {
            if (networkFrontend(balancer)) {
                ec2.removeNetworkInterfaceGroupsForService(region, eni.getNetworkInterfaceId());
                return List.of();
            }
            balancer.setSecurityGroups(new ArrayList<>(eni.getGroups().stream().map(GroupIdentifier::getGroupId).toList()));
            persist.run();
        }
        List<String> groups = List.copyOf(balancer.getSecurityGroups());
        ec2.setNetworkInterfaceGroupsForService(region, eni.getNetworkInterfaceId(), groups);
        return groups;
    }

    /** The rules of an interface without any security group. It holds none, so no rule of another group admits it by name. */
    private static SecurityGroup unfiltered(String account, String vpcId) {
        IpRange ipv4 = new IpRange();
        ipv4.setCidrIp("0.0.0.0/0");
        Ipv6Range ipv6 = new Ipv6Range();
        ipv6.setCidrIpv6("::/0");
        IpPermission everything = new IpPermission();
        everything.setIpProtocol("-1");
        everything.setIpRanges(List.of(ipv4));
        everything.setIpv6Ranges(List.of(ipv6));
        SecurityGroup none = new SecurityGroup();
        none.setOwnerId(account);
        none.setVpcId(vpcId);
        none.setIpPermissions(List.of(everything));
        none.setIpPermissionsEgress(List.of(everything));
        return none;
    }

    private boolean ipv6InDns(LoadBalancer balancer) {
        return frontendsEnabled() && "internet-facing".equals(balancer.getScheme())
                && "dualstack".equals(balancer.getIpAddressType());
    }

    /**
     * An interface to start a network process for, the load balancer it serves, the groups that protect it, and whether
     * the load balancer's name has its IPv6 address.
     */
    record Launch(String balancer, NetworkInterface eni, List<String> groups, boolean ipv6InDns) {
        Launch(String balancer, NetworkInterface eni, List<String> groups) {
            this(balancer, eni, groups, false);
        }

        String eniId() {
            return eni.getNetworkInterfaceId();
        }
    }

    /**
     * Starts the network processes of a load balancer's zones step by step, each step for all zones at once. The zones
     * join the security groups' policies and the routes behind one refresh of each, and no zone listens before that.
     * When one fails, none stays.
     */
    private List<Attachment> connect(LoadBalancer balancer, String account, String region, List<Launch> launches) {
        Map<String, String> helpers = new ConcurrentHashMap<>();
        try {
            List<Attachment> started = eachAtOnce(account, region, launches, launch -> {
                Attachment attachment = attach(account, region, "alb-", launch, helpers,
                        "ALB backend namespace could not attach to its VPC",
                        ipv4Only(balancer) ? NodeIpv6.NONE : guestsReachIpv6(balancer) ? NodeIpv6.GUESTS
                                : NodeIpv6.AS_ITS_NETWORK);
                nodes.put(launch.eniId(), new Node(attachment.helperId(), balancer, launch, account, region));
                if (frontendsEnabled()) {
                    frontends.prepare(balancer, launch.eni(), attachment);
                }
                return servingIpv6(balancer, launch.eni(), attachment);
            });
            protect(account, region, launches, started);
            List<Supplier<Attachment>> proxies = new ArrayList<>();
            for (int zone = 0; zone < started.size(); zone++) {
                Attachment attachment = started.get(zone);
                String source = launches.get(zone).eni().getPrivateIpAddress();
                proxies.add(() -> startProxy(attachment, source));
            }
            InterfaceLaunches.together(account, region, proxies);
            if (frontendsEnabled()) {
                frontends.reconcile(started.stream().map(Attachment::eniId).toList());
            }
            return started;
        } catch (RuntimeException failure) {
            discard(account, region, helpers, failure);
            throw failure;
        }
    }

    /** As on AWS, where only a dual-stack load balancer has IPv6 addresses. Without a type it is {@code ipv4}. */
    private static boolean ipv4Only(LoadBalancer balancer) {
        return balancer.getIpAddressType() == null || "ipv4".equals(balancer.getIpAddressType());
    }

    /** What IPv6 a node's network process has: none at all, by the VPC's network too, or what Docker gives it. */
    private enum NodeIpv6 { NONE, GUESTS, AS_ITS_NETWORK }

    /** Whether guests with IPv6 can reach a node that has IPv6 itself. */
    private boolean guestsReachIpv6(LoadBalancer balancer) {
        return config.services().ec2().guestIpv6() && frontendsEnabled()
                && "internet-facing".equals(balancer.getScheme());
    }

    /** Creates the helper of an interface, closed until its policy is registered, and attaches it to its subnet. */
    private Attachment attach(String account, String region, String prefix, Launch launch, Map<String, String> helpers,
                              String unattached, NodeIpv6 given) {
        NetworkInterface eni = launch.eni();
        boolean ipv6 = given == NodeIpv6.GUESTS;
        Optional<String> dockerNetwork = config.docker().network();
        Map<String, String> labels = Map.of(ENI_LABEL, launch.eniId(), BALANCER_LABEL, launch.balancer());
        String id = prefix + launch.eniId();
        SecurityGroupFirewallManager.Namespace namespace = switch (given) {
            case NONE -> firewall.createIpv4Namespace("elbv2", id, account, region, dockerNetwork, labels);
            case GUESTS -> firewall.createNamespace("elbv2", id, account, region, dockerNetwork, Map.of(), labels,
                    null, null, true);
            case AS_ITS_NETWORK -> firewall.createNamespace("elbv2", id, account, region, dockerNetwork, Map.of(),
                    labels);
        };
        helpers.put(launch.eniId(), namespace.helperId());
        String network = (ipv6
                ? vpcNetworks.attach(account, region, eni.getVpcId(), eni.getSubnetId(), namespace.helperId(),
                        eni.getPrivateIpAddress(), true)
                : vpcNetworks.attach(account, region, eni.getVpcId(), eni.getSubnetId(), namespace.helperId(),
                        eni.getPrivateIpAddress())).orElseThrow(() -> new IllegalStateException(unattached));
        return new Attachment(launch.eniId(), namespace.helperId(), namespace.transportAddress(),
                controllerAddress(namespace.transportAddress()), namespace.transportIpv6Address(),
                ipv6 ? network : null, false, given == NodeIpv6.NONE);
    }

    /** Lets guests with IPv6 reach the node while DNS gives them its IPv6 address, and takes that back otherwise. */
    private Attachment servingIpv6(LoadBalancer balancer, NetworkInterface eni, Attachment node) {
        String address = node.transportIpv6Address();
        if (node.guestNetwork() == null || address == null || address.isBlank()) {
            return node;
        }
        boolean serving = ipv6InDns(balancer) && !eni.getIpv6Addresses().isEmpty();
        if (serving && node.guestsReachIpv6()) {
            return node;
        }
        if (serving) {
            serving = ec2.serveIpv6Frontend(balancer.getRegion(), eni.getSubnetId(), node.guestNetwork(),
                    node.helperId(), eni.getPrivateIpAddress(), address);
        } else {
            ec2.withdrawIpv6Frontend(node.helperId());
        }
        return new Attachment(node.eniId(), node.helperId(), node.transportAddress(), node.controllerAddress(), address,
                node.guestNetwork(), serving, false);
    }

    /** Its address may go to another container then, which no guest may reach. */
    private void removeHelper(String helper) {
        withdrawIpv6(helper);
        lifecycle.removeIfExistsStrict(helper);
    }

    private void withdrawIpv6(String helper) {
        if (config.services().ec2().guestIpv6()) {
            ec2.withdrawIpv6Frontend(helper);
        }
    }

    private void protect(String account, String region, List<Launch> launches, List<Attachment> started) {
        List<SecurityGroupFirewallManager.Protection> protections = new ArrayList<>();
        for (int index = 0; index < launches.size(); index++) {
            protections.add(protection(account, region, launches.get(index), started.get(index)));
        }
        firewall.registerAll(protections);
    }

    private static <T> List<Attachment> eachAtOnce(String account, String region, List<T> batch,
                                                   Function<T, Attachment> work) {
        return InterfaceLaunches.together(account, region,
                batch.stream().<Supplier<Attachment>>map(member -> () -> work.apply(member)).toList());
    }

    private Attachment startProxy(Attachment attachment, String source) {
        String helper = attachment.helperId();
        String contents = proxyConfiguration(attachment.controllerAddress(), attachment.transportAddress(), source);
        ContainerExec.Result configured = ContainerExec.run(lifecycle.getDockerClient(), helper,
                new String[]{"sh", "-c", "umask 077; printf '%s' \"$1\" > /tmp/floci-alb-sockd.conf",
                        "floci-alb-proxy", contents}, 10).throwIfTimedOut(helper);
        requireSuccess(configured, "write ALB proxy configuration");
        // sockd closes every file its limit allows when it starts. Where Docker sets no limit, that takes minutes.
        requireSuccess(ContainerExec.run(lifecycle.getDockerClient(), helper,
                new String[]{"sh", "-c", "ulimit -n 65536; exec sockd -D -f /tmp/floci-alb-sockd.conf"}, 10)
                .throwIfTimedOut(helper), "start ALB backend proxy");
        requireSuccess(ContainerExec.run(lifecycle.getDockerClient(), helper,
                new String[]{"sh", "-c",
                        "for i in $(seq 1 50); do ss -ltnH 'sport = :1080' | grep -q . && exit 0;"
                                + " sleep 0.1; done; exit 1"}, 6)
                .throwIfTimedOut(helper), "wait for ALB backend proxy");
        return attachment;
    }

    /** Leaves nothing of the interfaces a failed call started, by interface and helper. */
    private void discard(String account, String region, Map<String, String> helpers, RuntimeException failure) {
        List<String> enis = List.copyOf(helpers.keySet());
        boolean withdrawn = withdrawTogether(enis);
        for (String eniId : enis) {
            try {
                if (!withdrawn) {
                    retireFrontend(eniId);
                    firewall.unregister(eniId);
                }
                removeHelper(helpers.get(eniId));
                releaseRoute(account, region, eniId);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    /**
     * Withdraws interfaces that leave together, behind one refresh of their peers' policies and one of the routes.
     * False leaves all of it to the caller, one by one: the batch failed, and what fails again is the caller's error.
     */
    private boolean withdrawTogether(List<String> enis) {
        return withdrawTogether(enis, false);
    }

    private boolean withdrawTogether(List<String> enis, boolean forGood) {
        if (enis.size() < 2) {
            return false;
        }
        try {
            retireFrontends(enis);
            if (forGood) {
                firewall.unregisterForGood(enis);
            } else {
                firewall.unregisterAll(enis);
            }
            return true;
        } catch (RuntimeException failure) {
            LOG.debugv(failure, "Could not withdraw interfaces {0} together, taking them one by one", enis);
            return false;
        }
    }

    /**
     * Withdraws the load balancer's interfaces and leaves nothing of them but the interfaces themselves. With
     * {@code forGood} they are deleted next, and nobody waits until every other namespace has forgotten addresses that
     * it refuses already.
     */
    private void withdraw(String arn, List<String> enis, boolean forGood, Consumer<String> withdrawn) {
        if (withdrawTogether(enis, forGood)) {
            releaseRest(arn, enis, forGood);
            enis.forEach(withdrawn);
            return;
        }
        for (String eniId : enis) {
            retireFrontend(eniId);
            if (forGood) {
                firewall.unregisterForGood(List.of(eniId));
            } else {
                firewall.unregister(eniId);
            }
            releaseRest(arn, List.of(eniId), forGood);
            withdrawn.accept(eniId);
        }
    }

    /** What the firewall did not know, such as after a restart of Floci: helpers, routes and public addresses. */
    private void releaseRest(String arn, List<String> enis, boolean forGood) {
        enis.forEach(eniId -> removeSavedHelpers(arn, eniId));
        if (frontends != null) {
            AwsArnUtils.Arn owner = AwsArnUtils.parse(arn);
            // One call for all, as each can wait for a pass over the routes of every namespace.
            if (forGood) {
                frontends.releaseRoutesForGood(owner.accountId(), owner.region(), enis);
            } else {
                frontends.releaseRoutes(owner.accountId(), owner.region(), enis);
            }
        }
    }

    private void releaseRoute(String account, String region, String eniId) {
        if (frontends != null) {
            frontends.releaseRoute(account, region, eniId);
        }
    }

    private List<SecurityGroup> securityGroups(String region, List<String> groupIds) {
        List<SecurityGroup> groups = ec2.describeSecurityGroups(region, groupIds, List.of(), Map.of());
        if (!Set.copyOf(groupIds).equals(groups.stream().map(SecurityGroup::getGroupId).collect(Collectors.toSet()))) {
            throw new IllegalStateException("An ALB security group disappeared");
        }
        return groups;
    }

    /** The interface's policy: its security groups' rules, or with none everything. */
    private SecurityGroupFirewallManager.Protection protection(String account, String region, Launch launch,
                                                               Attachment attachment) {
        NetworkInterface eni = launch.eni();
        List<String> groupIds = launch.groups();
        List<SecurityGroup> groups = groupIds.isEmpty() ? List.of(unfiltered(account, eni.getVpcId()))
                : securityGroups(region, groupIds);
        return new SecurityGroupFirewallManager.Protection(new SecurityGroupNftCompiler.Endpoint(account, region,
                eni.getVpcId(), eni.getNetworkInterfaceId(), eni.getPrivateIpAddress(), eni.getIpv6Addresses(),
                attachment.transportAddress(), attachment.transportIpv6Address(),
                Set.copyOf(groupIds), groups, frontendsEnabled() ? List.of(
                        new SecurityGroupNftCompiler.ControlConnection(attachment.controllerAddress(),
                                config.tls().httpsPort())) : List.of(), false, Set.of(eni.getPrivateIpAddress()),
                List.of(new SecurityGroupNftCompiler.ControlListener(attachment.controllerAddress(), PROXY_PORT)),
                Map.of(), launch.ipv6InDns(), attachment.guestsReachIpv6()),
                attachment.helperId(), ec2.policyPrefixLists(account, region, groups));
    }

    private final PrivateLinkFrontends privateLinks = new PrivateLinkFrontends(this);

    public void reconcilePrivateLink(String account, VpcEndpoint endpoint,
                                     Ec2PrivateLinkService services) {
        privateLinks.reconcile(account, endpoint, ec2, services);
    }

    Optional<DnsAnswer> privateLinkDns(String name, String zone,
                                    int type, ClientVpc owner) {
        return privateLinks.resolveAliasTargetInVpc(name, zone, type, owner);
    }

    /** Starts the interfaces of one endpoint, step by step as {@link #connect} does a load balancer's zones. */
    void attachPrivateLinks(String account, String region, List<Launch> launches) {
        if (launches.stream().anyMatch(launch -> launch.groups().isEmpty())) {
            throw new IllegalStateException("A PrivateLink interface needs a security group");
        }
        Map<String, String> helpers = new ConcurrentHashMap<>();
        try {
            List<Attachment> started = eachAtOnce(account, region, launches, launch -> {
                // Match the exact endpoint, provider and resource namespace when recovering after a killed parent.
                removeSavedHelpers(launch.balancer(), launch.eniId());
                Attachment attachment = attach(account, region, "vpce-", launch, helpers,
                        "PrivateLink interface failed to attach to its consumer subnet",
                        NodeIpv6.AS_ITS_NETWORK);
                nodes.put(launch.eniId(), new Node(attachment.helperId(), null, launch, account, region));
                frontends.preparePrivateLink(account, region, launch.eni().getVpcId(), launch.balancer(), launch.eni(),
                        attachment);
                return attachment;
            });
            protect(account, region, launches, started);
            frontends.reconcile(started.stream().map(Attachment::eniId).toList());
        } catch (RuntimeException failure) {
            discard(account, region, helpers, failure);
            throw failure;
        }
    }

    void detachPrivateLinks(List<String> enis) {
        if (!withdrawTogether(enis)) {
            for (String eniId : enis) {
                retireFrontend(eniId);
                firewall.unregister(eniId);
            }
        }
    }

    void release(LoadBalancer balancer, Runnable persist) {
        Semaphore permit = permit(balancer);
        permit.acquireUninterruptibly();
        changes.readLock().lock();
        try {
            probeVpcs.remove(balancer.getLoadBalancerArn());
            attachments.remove(balancer.getLoadBalancerArn());
            String account = AwsArnUtils.parse(balancer.getLoadBalancerArn()).accountId();
            RequestScopes.callAs(account, balancer.getRegion(), () -> {
                releaseInterfaces(balancer, List.copyOf(balancer.getBackendNetworkInterfaceIds()), persist);
                return null;
            });
        } finally {
            changes.readLock().unlock();
            permit.release();
        }
    }

    private void releaseInterfaces(LoadBalancer balancer, List<String> enis, Runnable persist) {
        withdraw(balancer.getLoadBalancerArn(), enis, true, eniId -> {
            ec2.releaseNetworkInterfaceFromService(balancer.getRegion(), eniId);
            try {
                ec2.deleteNetworkInterface(balancer.getRegion(), eniId);
            } catch (AwsException failure) {
                if (!"InvalidNetworkInterfaceID.NotFound".equals(failure.getErrorCode())) {
                    throw failure;
                }
            }
            balancer.getBackendNetworkInterfaceIds().remove(eniId);
            persist.run();
        });
    }

    private void removeSavedHelpers(String arn, String eniId) {
        for (Container helper : helpers(Map.of(BALANCER_LABEL, arn, ENI_LABEL, eniId))) {
            removeHelper(helper.getId());
        }
    }

    /** Retire runtime helpers while preserving the stored load balancers and their ENIs for restart. */
    @Override
    public void stopManagedContainers() {
        draining = true;
        changes.writeLock().lock();
        try {
            retireHelpers(Map.of());
        } finally {
            nodes.clear();
            changes.writeLock().unlock();
        }
    }

    /**
     * Retires the network processes of the account's load balancers and interface endpoints. No request can change
     * those any more, so this runs beside the changes of other accounts.
     */
    @Override
    public void purgeAccount(String accountId) {
        privateLinks.purgeAccount(accountId);
        changes.readLock().lock();
        try {
            retireHelpers(Map.of(ContainerStorageHelper.ACCOUNT_LABEL, accountId));
        } finally {
            changes.readLock().unlock();
        }
        Predicate<String> owned = arn -> accountId.equals(AwsArnUtils.accountOrDefault(arn, null));
        probeVpcs.keySet().removeIf(owned);
        attachments.keySet().removeIf(owned);
        nodes.values().removeIf(node -> accountId.equals(node.account()));
    }

    private static Map<String, String> helperLabels(Map<String, String> labels) {
        Map<String, String> helper = new HashMap<>(labels);
        helper.put(ContainerStorageHelper.SERVICE_LABEL, "elbv2");
        helper.put(ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true");
        return helper;
    }

    /** This Floci's helpers that carry {@code labels}. */
    private List<Container> helpers(Map<String, String> labels) {
        return FlociOwnership.listContainers(config, lifecycle.getDockerClient(), helperLabels(labels));
    }

    /** Retires the helpers that carry {@code labels}, besides those that say they are this Floci's. */
    private void retireHelpers(Map<String, String> labels) {
        if (!enabled()) {
            return;
        }
        List<Container> helpers = helpers(labels).stream()
                .filter(helper -> FlociOwnership.owns(config, helper.getLabels())
                        && helper.getLabels().entrySet().containsAll(helperLabels(labels).entrySet())).toList();
        if (helpers.isEmpty()) {
            return;
        }
        RuntimeException failure = null;
        for (Container helper : helpers) {
            try {
                retireFrontend(retirementEni(helper));
            } catch (RuntimeException error) {
                if (failure == null) {
                    failure = new IllegalStateException("ALB frontend helpers remain pending retirement");
                }
                failure.addSuppressed(error);
            }
        }
        boolean batchRetired = false;
        try {
            firewall.unregisterAll(helpers.stream().map(ElbV2VpcNetworkManager::retirementEni).toList());
            batchRetired = true;
        } catch (RuntimeException error) {
            if (failure == null) {
                failure = new IllegalStateException("ALB backend helpers remain pending retirement");
            }
            failure.addSuppressed(error);
        }
        for (Container helper : helpers) {
            try {
                String eniId = retirementEni(helper);
                if (!batchRetired) {
                    try {
                        firewall.unregister(eniId);
                    } catch (RuntimeException error) {
                        try {
                            removeHelper(helper.getId());
                        } catch (RuntimeException cleanupFailure) {
                            error.addSuppressed(cleanupFailure);
                        }
                        throw error;
                    }
                }
                removeHelper(helper.getId());
                attachments.replaceAll((arn, current) -> current.stream()
                        .filter(attachment -> !helper.getId().equals(attachment.helperId())).toList());
                attachments.entrySet().removeIf(entry -> entry.getValue().isEmpty());
            } catch (RuntimeException error) {
                if (failure == null) {
                    failure = new IllegalStateException("ALB backend helpers remain pending retirement");
                }
                failure.addSuppressed(error);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static String retirementEni(Container helper) {
        Map<String, String> labels = helper.getLabels();
        String eniId = labels.get(ENI_LABEL);
        if (eniId == null || eniId.isBlank() || !labels.containsKey(BALANCER_LABEL)) {
            throw new IllegalStateException("ALB helper has no confirmed resource ownership");
        }
        return eniId;
    }

    @Override
    public int teardownOrder() {
        // Unregister ALB endpoints before the shared VPC routing teardown.
        return -10;
    }

    /** Returns once every change that has begun has ended. */
    @Override
    public void beforeReset() {
        draining = true;
        changes.writeLock().lock();
        changes.writeLock().unlock();
    }

    @Override
    public void clear() {
        changes.writeLock().lock();
        try {
            privateLinks.clear();
            stopManagedContainers();
            probeVpcs.clear();
            attachments.clear();
        } finally {
            changes.writeLock().unlock();
        }
    }

    @Override
    public void afterReset() {
        draining = false;
    }

    BackendProxy proxy(String loadBalancerArn) {
        if (!enabled() || loadBalancerArn == null
                || !AwsArnUtils.parse(loadBalancerArn).resource().startsWith(ElbResourceType.APPLICATION_LOAD_BALANCER.prefix())) {
            return BackendProxy.DIRECT;
        }
        return backendProxy(loadBalancerArn);
    }

    BackendProxy backendProxy(String loadBalancerArn) {
        List<Attachment> selected = attachments.get(loadBalancerArn);
        if (selected == null || selected.isEmpty()) {
            throw new IllegalStateException("ALB backend network is not ready");
        }
        Attachment attachment = selected.get(Math.floorMod(selection.getAndIncrement(), selected.size()));
        return new BackendProxy(attachment.transportAddress());
    }

    /** The SOCKS namespace dials from its allocated node ENI and enforces both endpoint policies. */
    BackendProxy healthProbeProxy(TargetGroup group, String origin) {
        AwsArnUtils.Arn node = AwsArnUtils.parse(origin);
        AwsArnUtils.Arn target = AwsArnUtils.parse(group.getTargetGroupArn());
        if (!node.partition().equals(target.partition())
                || !node.service().equals("elasticloadbalancing")
                || !target.service().equals("elasticloadbalancing")
                || !node.resource().startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix())
                || !target.resource().startsWith(ElbResourceType.TARGET_GROUP.prefix())
                || !node.accountId().equals(target.accountId()) || !node.region().equals(target.region())
                || group.getVpcId() == null || !group.getVpcId().equals(probeVpcs.get(origin))) {
            throw new IllegalStateException("Health probe and target group have different network owners");
        }
        return backendProxy(origin);
    }

    /**
     * The target at {@code address} for a connection that has to keep its caller's address: one that reached a node of
     * the Network Load Balancer itself at {@code dialled}, over IPv4. "Client IP preservation has no effect on inbound
     * traffic from AWS PrivateLink" (user guide of Network Load Balancers, Target group attributes).
     */
    Optional<CallerTarget> callerTarget(String loadBalancerArn, TargetGroup group, String caller, String dialled,
                                        String address, int port) {
        if (!frontendsEnabled() || !ElbV2DefaultAttributes.preservesClientAddress(group)
                || !VpcRoutes.isValidIpv4Address(caller) || !VpcRoutes.isValidIpv4Address(address)) {
            return Optional.empty();
        }
        return frontends.nodeAt(loadBalancerArn, dialled)
                .flatMap(node -> firewall.callerTarget(node, caller, address, port));
    }

    /** Starts the relay that opens such connections, where the target's namespace has none yet. */
    void startCallerRelay(SecurityGroupFirewallManager.Namespace target) {
        CallerRelay.start(lifecycle.getDockerClient(), target);
    }

    BackendProxy proxy(TargetGroup group) {
        return proxy(group.getLoadBalancerArns().stream().sorted().findFirst().orElse(null));
    }

    static String controllerAddress(String transportAddress) {
        try (DatagramSocket route = new DatagramSocket()) {
            route.connect(InetAddress.getByName(transportAddress), PROXY_PORT);
            return route.getLocalAddress().getHostAddress();
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot determine the ALB proxy control route", failure);
        }
    }

    static String proxyConfiguration(String controller, String transport, String source) {
        // Reuse the compiler's literal validation before placing any address in a daemon configuration.
        new SecurityGroupNftCompiler.ControlListener(controller, PROXY_PORT);
        new SecurityGroupNftCompiler.ControlListener(transport, PROXY_PORT);
        new SecurityGroupNftCompiler.ControlListener(source, PROXY_PORT);
        String controllerMask = controller.contains(":") ? "/128" : "/32";
        String transportMask = transport.contains(":") ? "/128" : "/32";
        return "logoutput: /tmp/floci-alb-sockd.log\ninternal: " + transport
                + " port = " + PROXY_PORT + "\nexternal: " + source
                + "\nclientmethod: none\nsocksmethod: none\nuser.privileged: root\nuser.unprivileged: nobody\n"
                // The proxy gives up on a target when the load balancer does (BackendProxy.CONNECT_TIMEOUT).
                + "timeout.connect: " + BackendProxy.CONNECT_TIMEOUT.toSeconds() + "\n"
                + "client pass {\n from: " + controller + controllerMask + " to: " + transport + transportMask
                + "\n log: error\n}\nsocks pass {\n from: " + controller + controllerMask
                + " to: 0.0.0.0/0\n command: connect\n log: error\n}\n";
    }

    private static void requireSuccess(ContainerExec.Result result, String action) {
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot " + action + ": " + result.summary());
        }
    }

    /**
     * {@code guestNetwork} is the VPC network by which guests with IPv6 can reach the node, null when none ever can. One
     * that is {@code ipv4Only} was started without IPv6 and can't get it.
     */
    record Attachment(String eniId, String helperId, String transportAddress, String controllerAddress,
                      String transportIpv6Address, String guestNetwork, boolean guestsReachIpv6, boolean ipv4Only) {
        Attachment(String eniId, String helperId, String transportAddress, String controllerAddress,
                   String transportIpv6Address, String guestNetwork, boolean guestsReachIpv6) {
            this(eniId, helperId, transportAddress, controllerAddress, transportIpv6Address, guestNetwork,
                    guestsReachIpv6, false);
        }

        Attachment(String eniId, String helperId, String transportAddress, String controllerAddress,
                   String transportIpv6Address) {
            this(eniId, helperId, transportAddress, controllerAddress, transportIpv6Address, null, false);
        }

        Attachment(String eniId, String helperId, String transportAddress, String controllerAddress) {
            this(eniId, helperId, transportAddress, controllerAddress, null);
        }
    }

    record BackendProxy(String host) {
        static final BackendProxy DIRECT = new BackendProxy(null);
        /**
         * How long a new target connection may take, as an ALB's own target connect timeout: about 10 s on AWS,
         * after which the client gets a 504 (measured in us-east-1). Pinned
         * rather than left to Vert.x's default for the SOCKS handshake.
         */
        static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

        Proxy javaProxy() {
            return host == null ? Proxy.NO_PROXY : new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(host, PROXY_PORT));
        }

        ProxyOptions vertxProxy() {
            return host == null ? null : new ProxyOptions().setType(ProxyType.SOCKS5).setHost(host).setPort(PROXY_PORT)
                    .setConnectTimeout(CONNECT_TIMEOUT);
        }
    }
}
