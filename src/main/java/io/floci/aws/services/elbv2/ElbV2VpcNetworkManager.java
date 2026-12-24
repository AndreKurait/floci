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
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.net.StartTimes;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.TargetGroup;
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
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
    /** As many zones as a Region offers at most, so a load balancer's or an endpoint's zones all start at once. */
    static final int CONNECT_CONCURRENCY = 8;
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
        this.config = config;
        this.ec2 = ec2;
        this.firewall = firewall;
        this.lifecycle = lifecycle;
        this.vpcNetworks = vpcNetworks;
        this.frontends = frontends;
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
     * Network Load Balancer's do for ip targets: a target's security groups then see those addresses, as on AWS.
     */
    static boolean nodesConnect(String loadBalancerArn, TargetGroup group) {
        return "ip".equals(group.getTargetType())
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

    List<String> externalIpv6Addresses(LoadBalancer balancer, ClientVpc origin) {
        return frontendsEnabled() && origin == null ? frontends.externalIpv6Addresses(balancer) : List.of();
    }

    private void retireFrontend(String eni) {
        retireFrontends(List.of(eni));
    }

    private void retireFrontends(List<String> enis) {
        if (frontends == null) {
            return;
        }
        if (shuttingDown) {
            enis.forEach(frontends::retireWithHelper);
        } else {
            frontends.retire(enis);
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
     * clearing the earlier one of the {@code recovered} ones, those that have one, in the order of the zones, and those
     * of subnets that the load balancer has left.
     */
    private record Plan(List<Launch> launches, List<String> recovered, List<String> zones,
                        Map<String, Attachment> ready, List<String> leaving) {}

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
        Map<String, NetworkInterface> interfaces = new LinkedHashMap<>();
        for (String eniId : List.copyOf(balancer.getBackendNetworkInterfaceIds())) {
            try {
                NetworkInterface eni = ec2.describeNetworkInterfaces(region, List.of(eniId), Map.of())
                        .networkInterfaces().getFirst();
                interfaces.put(eni.getSubnetId(), eni);
            } catch (AwsException failure) {
                if (!"InvalidNetworkInterfaceID.NotFound".equals(failure.getErrorCode())) {
                    throw failure;
                }
                // A previous deletion can finish before its updated owner record is saved.
                withdraw(arn, eniId, false);
                balancer.getBackendNetworkInterfaceIds().remove(eniId);
                persist.run();
            }
        }
        for (AvailabilityZone zone : balancer.getAvailabilityZones()) {
            NetworkInterface eni = interfaces.remove(zone.getSubnetId());
            boolean created = eni == null;
            if (created) {
                eni = ec2.createNetworkInterface(region, zone.getSubnetId(),
                        "ELB " + AwsArnUtils.parse(arn).resource().substring(ElbResourceType.LOAD_BALANCER.prefix().length()),
                        null, List.of(), balancer.getSecurityGroups(), List.of());
                balancer.getBackendNetworkInterfaceIds().add(eni.getNetworkInterfaceId());
                persist.run();
            }
            ec2.holdNetworkInterfaceForService(region, eni.getNetworkInterfaceId());
            List<String> groups = nodeGroups(balancer, region, eni, persist);
            Attachment attachment = live.remove(eni.getNetworkInterfaceId());
            zones.add(eni.getNetworkInterfaceId());
            if (attachment == null) {
                launches.add(new Launch(arn, eni, groups));
                // An interface this call created has no earlier helper to clear.
                if (!created) {
                    recovered.add(eni.getNetworkInterfaceId());
                }
            } else {
                SecurityGroupFirewallManager.Protection protection =
                        protection(account, region, new Launch(arn, eni, groups), attachment);
                firewall.register(protection.endpoint(), protection.helperId(), protection.prefixLists());
                if (frontendsEnabled()) {
                    frontends.reconcile(List.of(eni.getNetworkInterfaceId()), balancer);
                }
                ready.put(eni.getNetworkInterfaceId(), attachment);
            }
        }
        return new Plan(launches, recovered, zones, ready,
                interfaces.values().stream().map(NetworkInterface::getNetworkInterfaceId).toList());
    }

    private void connect(LoadBalancer balancer, Plan plan, Runnable persist, long waited) {
        String arn = balancer.getLoadBalancerArn();
        String account = AwsArnUtils.parse(arn).accountId();
        boolean withdrawn = withdrawTogether(plan.recovered());
        plan.recovered().forEach(eniId -> withdraw(arn, eniId, withdrawn));
        if (!plan.launches().isEmpty()) {
            StartTimes.logged(arn, plan.launches().size(), waited,
                            () -> connect(balancer, account, balancer.getRegion(), plan.launches()))
                    .forEach(started -> plan.ready().put(started.eniId(), started));
        }
        releaseInterfaces(balancer, plan.leaving(), persist);
        if ("network".equals(balancer.getType()) && balancer.getVpcId() != null) {
            probeVpcs.put(arn, balancer.getVpcId());
        }
        attachments.put(arn, plan.zones().stream().map(plan.ready()::get).toList());
    }

    /**
     * Runs {@code launches}, one for each interface of a load balancer or an endpoint, at once, though no more than
     * {@link #CONNECT_CONCURRENCY}, and returns their results in order. All end before a failure is thrown, so the
     * caller's cleanup races none of them.
     */
    static <T> List<T> together(String account, String region, List<Supplier<T>> launches) {
        if (launches.isEmpty()) {
            return List.of();
        }
        if (launches.size() == 1) {
            return List.of(launches.getFirst().get());
        }
        List<Future<T>> started = new ArrayList<>();
        List<StartTimes> times = new ArrayList<>();
        try (ExecutorService workers = Executors.newFixedThreadPool(Math.min(CONNECT_CONCURRENCY, launches.size()),
                Thread.ofVirtual().factory())) {
            for (Supplier<T> launch : launches) {
                Supplier<T> timed = StartTimes.beside(times, launch);
                started.add(workers.submit(() -> RequestScopes.callAs(account, region, timed)));
            }
        }
        StartTimes.longest(times);
        List<T> results = new ArrayList<>();
        RuntimeException failure = null;
        for (Future<T> launch : started) {
            try {
                results.add(launch.get());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while connecting network interfaces", interrupted);
            } catch (ExecutionException failed) {
                RuntimeException cause = failed.getCause() instanceof RuntimeException runtime ? runtime
                        : new IllegalStateException("Could not connect a network interface", failed.getCause());
                if (failure == null) {
                    failure = cause;
                } else if (failure != cause) {
                    failure.addSuppressed(cause);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return List.copyOf(results);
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

    /** An interface to start a network process for, the load balancer it serves and the groups that protect it. */
    record Launch(String balancer, NetworkInterface eni, List<String> groups) {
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
                        "ALB backend namespace could not attach to its VPC");
                if (frontendsEnabled()) {
                    frontends.prepare(balancer, launch.eni(), attachment);
                }
                return attachment;
            });
            protect(account, region, launches, started);
            List<Supplier<Attachment>> proxies = new ArrayList<>();
            for (int zone = 0; zone < started.size(); zone++) {
                Attachment attachment = started.get(zone);
                String source = launches.get(zone).eni().getPrivateIpAddress();
                proxies.add(() -> startProxy(attachment, source));
            }
            together(account, region, proxies);
            if (frontendsEnabled()) {
                frontends.reconcile(started.stream().map(Attachment::eniId).toList());
            }
            return started;
        } catch (RuntimeException failure) {
            discard(account, region, helpers, failure);
            throw failure;
        }
    }

    /** Creates the helper of an interface, closed until its policy is registered, and attaches it to its subnet. */
    private Attachment attach(String account, String region, String prefix, Launch launch, Map<String, String> helpers,
                              String unattached) {
        NetworkInterface eni = launch.eni();
        SecurityGroupFirewallManager.Namespace namespace = firewall.createNamespace("elbv2", prefix + launch.eniId(),
                account, region, config.docker().network(), Map.of(),
                Map.of(ENI_LABEL, launch.eniId(), BALANCER_LABEL, launch.balancer()));
        helpers.put(launch.eniId(), namespace.helperId());
        if (vpcNetworks.attach(account, region, eni.getVpcId(), eni.getSubnetId(), namespace.helperId(),
                eni.getPrivateIpAddress()).isEmpty()) {
            throw new IllegalStateException(unattached);
        }
        return new Attachment(launch.eniId(), namespace.helperId(), namespace.transportAddress(),
                controllerAddress(namespace.transportAddress()), namespace.transportIpv6Address());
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
        return together(account, region, batch.stream().<Supplier<Attachment>>map(member -> () -> work.apply(member))
                .toList());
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
                lifecycle.removeIfExistsStrict(helpers.get(eniId));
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
        if (enis.size() < 2) {
            return false;
        }
        try {
            retireFrontends(enis);
            firewall.unregisterAll(enis);
            return true;
        } catch (RuntimeException failure) {
            LOG.debugv(failure, "Could not withdraw interfaces {0} together, taking them one by one", enis);
            return false;
        }
    }

    private void withdraw(String arn, String eniId, boolean withdrawn) {
        if (!withdrawn) {
            retireFrontend(eniId);
            firewall.unregister(eniId);
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(arn);
        removeSavedHelpers(arn, eniId);
        releaseRoute(owner.accountId(), owner.region(), eniId);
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
        Map<String, List<String>> prefixLists = new LinkedHashMap<>();
        for (SecurityGroup group : groups) {
            Stream.concat(group.getIpPermissions().stream(), group.getIpPermissionsEgress().stream())
                    .flatMap(permission -> permission.getPrefixListIds().stream())
                    .map(reference -> reference.getPrefixListId()).distinct()
                    .forEach(id -> prefixLists.put(id, ec2.getManagedPrefixListEntries(region, id, null)
                            .stream().map(PrefixListEntry::getCidr).toList()));
        }
        return new SecurityGroupFirewallManager.Protection(new SecurityGroupNftCompiler.Endpoint(account, region,
                eni.getVpcId(), eni.getNetworkInterfaceId(), eni.getPrivateIpAddress(), eni.getIpv6Addresses(),
                attachment.transportAddress(), attachment.transportIpv6Address(),
                Set.copyOf(groupIds), groups, frontendsEnabled() ? List.of(
                        new SecurityGroupNftCompiler.ControlConnection(attachment.controllerAddress(),
                                config.tls().httpsPort())) : List.of(), false, Set.of(eni.getPrivateIpAddress()),
                List.of(new SecurityGroupNftCompiler.ControlListener(attachment.controllerAddress(), PROXY_PORT))),
                attachment.helperId(), prefixLists);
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
                        "PrivateLink interface failed to attach to its consumer subnet");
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
        boolean withdrawn = withdrawTogether(enis);
        for (String eniId : enis) {
            withdraw(balancer.getLoadBalancerArn(), eniId, withdrawn);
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
        }
    }

    private void removeSavedHelpers(String arn, String eniId) {
        Map<String, String> labels = Map.of(ContainerStorageHelper.OWNER_LABEL,
                ContainerStorageHelper.ownerIdentity(config), ContainerStorageHelper.SERVICE_LABEL, "elbv2",
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true", BALANCER_LABEL, arn, ENI_LABEL, eniId);
        for (Container helper : lifecycle.getDockerClient().listContainersCmd().withShowAll(true)
                .withLabelFilter(labels).exec()) {
            lifecycle.removeIfExistsStrict(helper.getId());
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
    }

    /** Retires the helpers that carry {@code labels}, besides those that say they are this Floci's. */
    private void retireHelpers(Map<String, String> labels) {
        if (!enabled()) {
            return;
        }
        Map<String, String> selection = new HashMap<>(labels);
        selection.putAll(Map.of(ContainerStorageHelper.OWNER_LABEL,
                ContainerStorageHelper.ownerIdentity(config), ContainerStorageHelper.SERVICE_LABEL, "elbv2",
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true"));
        List<Container> helpers = lifecycle.getDockerClient().listContainersCmd().withShowAll(true)
                .withLabelFilter(selection).exec().stream()
                .filter(helper -> helper.getLabels() != null
                        && helper.getLabels().entrySet().containsAll(selection.entrySet())).toList();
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
                            lifecycle.removeIfExistsStrict(helper.getId());
                        } catch (RuntimeException cleanupFailure) {
                            error.addSuppressed(cleanupFailure);
                        }
                        throw error;
                    }
                }
                lifecycle.removeIfExistsStrict(helper.getId());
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

    record Attachment(String eniId, String helperId, String transportAddress, String controllerAddress,
                      String transportIpv6Address) {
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
