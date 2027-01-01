package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.PublicApiProxySources;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.NetworkNamespaceLease;
import io.floci.aws.core.common.docker.RelayLogs;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.HelperProcess;
import io.floci.aws.services.ec2.PolicyApplyBatch;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Materializes native IPv4 NAT and internet routes between isolated, managed public endpoints. */
@ApplicationScoped
public class VpcRoutingManager implements ContainerTeardown, Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(VpcRoutingManager.class);
    private static final String COMPONENT = "vpc-public-transport";
    private static final String NAT_SERVICE = "vpc-nat";
    /** How many NAT gateways' namespaces are made at once, over all calls. */
    static final int NAT_STARTS = 8;
    /** How long the pass for the namespaces that run lets the ones that come go first. */
    private static final long ARRIVAL_NANOS = TimeUnit.SECONDS.toNanos(2);
    /** After how many attempts a pass that still fails is reported as an error; it is tried on all the same. */
    private static final int REPORTED_ATTEMPT = 5;
    /** How many attempts lie between two later reports: about an hour. */
    private static final int REPORT_EVERY = 120;
    /** The most pauses between two attempts of a pass. */
    private static final int LONGEST_PAUSE = 30;

    private final EmulatorConfig config;
    private final Ec2Service ec2;
    private final VpcNetworkManager vpcs;
    private final DockerClient docker;
    private final HelperScripts scripts;
    private final ContainerBuilder containers;
    private final ContainerLifecycleManager lifecycle;
    private final ObjectMapper mapper;
    private final VpcAwsApiBridge awsApi;
    private final ContainerReachableEndpoint reachable;
    /** Changed and walked with the monitor held; safe for a single lookup without it. */
    private final Map<String, Endpoint> endpoints = Collections.synchronizedMap(new LinkedHashMap<>());
    /** New namespaces whose guard is installed, waiting for the next pass to route them all at once. */
    private final Queue<Arrival> arrivals = new ConcurrentLinkedQueue<>();
    /** What {@link #publicInstanceAddresses} answers. */
    private volatile Set<String> publicInstances = Set.of();
    private final Map<String, PublicAddress> publicAddresses = Collections.synchronizedMap(new LinkedHashMap<>());
    /** Gateways a pass may route to. Changed and walked with the monitor held; safe for a single lookup without it. */
    private final Map<String, NatRuntime> nats = Collections.synchronizedMap(new LinkedHashMap<>());
    /** Gateways whose namespace is being made without the monitor. No pass routes to one until it is in {@link #nats}. */
    private final Map<String, NatStart> natStarts = new HashMap<>();
    /** Never held by a thread that waits for the monitor, so a pass may wait for it. */
    private final Semaphore natStartPermits = new Semaphore(NAT_STARTS);
    private final Set<String> deletingNats = ConcurrentHashMap.newKeySet();
    /** Counts the calls of {@link #reconcile}. */
    private final AtomicLong passRequests = new AtomicLong();
    /** The last of those calls that was made before a pass which has succeeded began. Used with the monitor held. */
    private long coveredRequest;
    /** The helpers that did not take the routes the pass that runs now wrote. */
    private final Set<String> failedWrites = ConcurrentHashMap.newKeySet();
    /** Includes exact namespaces whose owners have begun removal but Docker still reports as running. */
    private final Set<String> unavailableNamespaces = ConcurrentHashMap.newKeySet();
    /** Those of them that a pass has withdrawn from every other namespace since their owners began removal. */
    private final Set<String> withdrawnNamespaces = ConcurrentHashMap.newKeySet();
    /** By helper, for each namespace that has any. */
    private final Map<String, ClosedDevices> closedDevices = new ConcurrentHashMap<>();
    /** TEST-NET-2, from which every public frontend address comes. */
    private static final Cidr4 FRONTEND_ADDRESSES = VpcRouteSelection.cidr("198.51.100.0/24");
    private static final List<String> TRANSPORT_SUBNETS = List.of("198.18.0.0/16", "198.19.0.0/16");
    /** Changed with the monitor held. It stays while a gateway is in {@link #natStarts} or {@link #nats}. */
    private volatile String publicNetwork;
    private volatile boolean draining;
    /** Whether the process is shutting down, not resetting ({@link #beginShutdown}). */
    private volatile boolean shuttingDown;
    /** Whether the pass in progress ends when a shutdown begins, guarded by this monitor. */
    private boolean endsAtShutdown;
    /** Whether the last pass that was due ran to its end. Used with the monitor held. */
    private boolean lastPassFinished = true;
    /** Whether a pass has failed since the last one that wrote every namespace; what it was to write may be missing. */
    private volatile boolean passFailed;
    /** The namespaces that come: each while it registers or gets its public address. */
    private final InProgress coming = new InProgress();
    /** Whether {@link #routeOthers} has a pass waiting. Cleared when the pass begins to read. */
    private final AtomicBoolean othersQueued = new AtomicBoolean();
    /** Ends the pause of a failed pass when another is asked for: what changed may let it succeed. */
    private final Semaphore othersAsked = new Semaphore(0);
    /** How long a namespace has to take its routes. */
    int routeSeconds = 40;
    /** The pause after the first attempt that failed; each later one is longer by the same time. */
    Duration retryPause = Duration.ofSeconds(1);
    /** Whether {@link #routeOthers} made the pass that runs now, and so repeats it. Used with the monitor held. */
    private boolean repeating;
    /** How often that pass has failed since all namespaces had their routes. Used with the monitor held. */
    private int failedAttempts;
    /** The helpers that are closed alone, as they did not take their routes. */
    private final Set<String> closedAlone = ConcurrentHashMap.newKeySet();
    /** Of NAT gateways; the other helpers have owners elsewhere. */
    HelperReplacements replacements = new HelperReplacements();
    /** What becomes of a helper of another owner that a pass has stopped. */
    private volatile Consumer<StoppedHelper> stops = stopped -> { };
    /** The subnets and destinations of their routes that a warning has named. */
    private final Set<String> warnedRoutes = ConcurrentHashMap.newKeySet();
    /** Whether a pass has closed all namespaces since then. Used with the monitor held. */
    private boolean closedByAPass;
    /** Runs that pass. Unit tests put a queue in its place. */
    Executor others = task -> Thread.ofVirtual().name("vpc-routes").start(task);
    /** Instances whose helper is joining the transport network, which therefore stays. Used with the monitor held. */
    private int joiningInstances;
    /** The changes that wait for a pass. One thread takes all of them up, and one pass writes them. */
    private final Queue<Change> changes = new ConcurrentLinkedQueue<>();
    /** Whether that thread waits for the monitor. Cleared when it begins to read. */
    private final AtomicBoolean changesQueued = new AtomicBoolean();
    @Inject
    RelayLogs relayLogs;

    @Inject
    public VpcRoutingManager(EmulatorConfig config, Ec2Service ec2, VpcNetworkManager vpcs,
                             DockerClient docker, ContainerBuilder containers,
                             ContainerLifecycleManager lifecycle, ObjectMapper mapper,
                             ContainerReachableEndpoint endpoint, PublicApiProxySources publicSources) {
        this.config = config;
        this.ec2 = ec2;
        this.vpcs = vpcs;
        this.docker = docker;
        this.scripts = new HelperScripts(docker);
        this.containers = containers;
        this.lifecycle = lifecycle;
        this.mapper = mapper;
        this.awsApi = new VpcAwsApiBridge(config, docker, containers, lifecycle, mapper, endpoint, publicSources);
        this.reachable = endpoint;
        this.awsApi.relayLogs(() -> relayLogs);
    }

    VpcRoutingManager(EmulatorConfig config, Ec2Service ec2, VpcNetworkManager vpcs,
                      DockerClient docker, ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                      ObjectMapper mapper, ContainerReachableEndpoint endpoint) {
        this(config, ec2, vpcs, docker, containers, lifecycle, mapper, endpoint, new PublicApiProxySources());
    }

    VpcRoutingManager(EmulatorConfig config, Ec2Service ec2, VpcNetworkManager vpcs,
                      DockerClient docker, ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                      ObjectMapper mapper) {
        this(config, ec2, vpcs, docker, containers, lifecycle, mapper, null, new PublicApiProxySources());
    }

    public boolean enabled() {
        return config.network().vpcRouting().enabled();
    }

    /** A helper that Floci stopped as it did not take its rules, and one of its network interfaces. */
    public record StoppedHelper(String helper, String interfaceId, String reason) {}

    /** {@code action} is called with the monitor held for each helper that was registered here and is stopped. */
    public void onHelperStop(Consumer<StoppedHelper> action) {
        stops = action;
    }

    /**
     * Public destinations remain subject to the independently installed native route policy. Read without the
     * monitor, which a pass holds across its Docker I/O: whatever changes them publishes the new set before it returns.
     */
    public Set<String> publicInstanceAddresses() {
        return publicInstances;
    }

    /** Whether one of the interfaces belongs to an instance with a public address of its own. Read without the monitor. */
    public boolean anyPublicInstance(List<String> enis) {
        synchronized (endpoints) {
            return endpoints.values().stream().anyMatch(endpoint -> endpoint.publicAddress != null
                    && enis.contains(endpoint.identity.eniId()));
        }
    }

    /** Called with the monitor held, after any change to the endpoints, their public addresses or their availability. */
    private void publishPublicInstances() {
        publicInstances = !enabled() || draining ? Set.of()
                : activeEndpoints().stream().map(endpoint -> endpoint.publicAddress)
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

    /**
     * Whether no protected namespace is in the VPC, so that its gateways and routes serve nobody yet. Read without the
     * monitor, once a change to them is stored: a namespace that this misses reads them later, in its own pass, and
     * finds the change.
     */
    public boolean isIdle(String vpc) {
        // The arrivals first, as a namespace moves from there to the endpoints. The pass that moves it also routes it.
        if (arrivals.stream().anyMatch(arrival -> vpc.equals(arrival.endpoint().identity.vpcId()))) {
            return false;
        }
        synchronized (endpoints) {
            return endpoints.values().stream().noneMatch(endpoint -> endpoint.isIn(vpc));
        }
    }

    /** A protected namespace to route: the endpoint it serves and its helper. */
    public record Namespace(SecurityGroupNftCompiler.Endpoint identity, String helper) {}

    /**
     * {@link #register} for new namespaces that start together, such as a load balancer's zones: their devices are
     * found side by side and one pass writes all their routes, together with those of whatever else has arrived. None is
     * routed when the guard of one fails.
     */
    public void registerAll(List<Namespace> batch, List<String> resolvers) {
        if (!enabled() || batch.isEmpty()) {
            return;
        }
        requireRunning();
        validateConfiguration();
        coming.during(() -> registerTogether(batch, resolvers));
    }

    private void registerTogether(List<Namespace> batch, List<String> resolvers) {
        Map<Namespace, String> subnets = new LinkedHashMap<>();
        batch.forEach(member -> subnets.put(member, nativeSubnet(member.identity())));
        requireActive();
        if (batch.stream().anyMatch(member -> holds(key(member.identity()), member.helper()))) {
            throw new IllegalStateException("A protected namespace is routed already");
        }
        long guarding = System.nanoTime();
        Map<Namespace, Endpoint> guarded = new ConcurrentHashMap<>();
        PolicyApplyBatch.run(batch.stream().<Runnable>map(member -> () -> guarded.put(member, new Endpoint(
                member.identity(), subnets.get(member), member.helper(),
                guardedDevice(member.helper(), member.identity().logicalAddress()), List.copyOf(resolvers)))).toList(),
                routeWriteConcurrency());
        StartTimes.since(StartTimes.Step.ROUTES, guarding);
        for (Namespace member : batch) {
            SecurityGroupNftCompiler.Endpoint identity = member.identity();
            RequestScopes.runAs(identity.accountId(), identity.region(), () -> makeNats(identity.accountId(),
                    identity.region(), identity.vpcId(), Set.of(subnets.get(member))));
        }
        List<Arrival> arriving = batch.stream()
                .map(member -> new Arrival(key(member.identity()), guarded.get(member))).toList();
        arrivals.addAll(arriving);
        long asked = System.nanoTime();
        synchronized (this) {
            StartTimes.since(StartTimes.Step.WAITING, asked);
            admitArrivals();
            if (draining) {
                arriving.forEach(arrival -> endpoints.remove(arrival.key(), arrival.endpoint()));
            }
            requireActive();
            // A pass that began while the batch waited for the monitor has routed it already.
            if (guarded.values().stream().anyMatch(endpoint -> endpoint.applied == null)) {
                routeArrivals(guarded.values());
            }
            if (guarded.values().stream().anyMatch(endpoint -> endpoint.applied == null)) {
                requireRunning();
            }
        }
    }

    /** The subnet of the native interface {@code identity} names, which must be the one it describes. */
    private String nativeSubnet(SecurityGroupNftCompiler.Endpoint identity) {
        return RequestScopes.callAs(identity.accountId(), identity.region(), () -> subnetOf(identity,
                ec2.describeNetworkInterfaces(identity.accountId(), identity.region(), List.of(identity.eniId()),
                        Map.of()).networkInterfaces().getFirst()));
    }

    private static String subnetOf(SecurityGroupNftCompiler.Endpoint identity, NetworkInterface eni) {
        if (!identity.vpcId().equals(eni.getVpcId())
                || !identity.logicalAddress().equals(eni.getPrivateIpAddress())) {
            throw new IllegalStateException("Protected namespace does not match its native network interface");
        }
        return eni.getSubnetId();
    }

    /**
     * Called before the namespace's workload starts. Returns once its routes are installed: a burst of new namespaces
     * finds its devices side by side, and one pass then writes all their routes.
     */
    public void register(SecurityGroupNftCompiler.Endpoint identity, String helper, List<String> resolvers) {
        if (!enabled()) {
            return;
        }
        requireRunning();
        validateConfiguration();
        coming.during(() -> registerOne(identity, helper, resolvers));
    }

    private void registerOne(SecurityGroupNftCompiler.Endpoint identity, String helper, List<String> resolvers) {
        String subnet = nativeSubnet(identity);
        RequestScopes.runAs(identity.accountId(), identity.region(), () -> {
            String key = key(identity);
            requireActive();
            if (holds(key, helper)) {
                synchronized (this) {
                    requireActive();
                    if (holds(key, helper)) {
                        registerRetained(key, endpoints.get(key), identity, subnet, resolvers);
                        return;
                    }
                }
            }
            // Nothing else names a new namespace yet, so guarding it and finding its device need no monitor, and do not
            // wait for a pass in progress.
            Endpoint endpoint = new Endpoint(identity, subnet, helper,
                    guardedDevice(helper, identity.logicalAddress()), List.copyOf(resolvers));
            // Before a pass can take the namespace up, so that the routes it gets include its gateways.
            makeNats(identity.accountId(), identity.region(), identity.vpcId(), Set.of(subnet));
            arrivals.add(new Arrival(key, endpoint));
            synchronized (this) {
                admitArrivals();
                if (draining) {
                    endpoints.remove(key, endpoint);
                }
                requireActive();
                if (endpoint.applied == null) {
                    routeArrivals(List.of(endpoint));
                }
                if (endpoint.applied == null) {
                    requireRunning();
                }
            }
        });
    }

    private boolean holds(String key, String helper) {
        Endpoint endpoint = endpoints.get(key);
        return endpoint != null && endpoint.helper.equals(helper);
    }

    /** A namespace that may already run its workload: guarded again and routed again with the monitor held. */
    private void registerRetained(String key, Endpoint previous, SecurityGroupNftCompiler.Endpoint identity,
                                  String subnet, List<String> resolvers) {
        if (!previous.identity.accountId().equals(identity.accountId())
                || !previous.identity.region().equals(identity.region())
                || !previous.identity.eniId().equals(identity.eniId())
                || !previous.subnet.equals(subnet)
                || !previous.identity.vpcId().equals(identity.vpcId())
                || !previous.identity.logicalAddress().equals(identity.logicalAddress())
                || !previous.identity.transportAddress().equals(identity.transportAddress())) {
            throw new IllegalStateException("Retained VPC endpoint identity changed on the same namespace");
        }
        // The guard can succeed even if interface discovery subsequently fails.
        previous.applied = null;
        Endpoint endpoint = new Endpoint(identity, subnet, previous.helper,
                guardedDevice(previous.helper, identity.logicalAddress()), List.copyOf(resolvers));
        endpoint.publicAddress = previous.publicAddress;
        endpoint.gatewayDevice = previous.gatewayDevice;
        endpoint.transportNetwork = previous.transportNetwork;
        endpoint.attached.putAll(previous.attached);
        endpoints.put(key, endpoint);
        reconcileFor(endpoint);
    }

    /**
     * Routes what leaves by the device of an interface of another VPC, attached to the running instance whose primary
     * interface is {@code primary}: the route table of the attached interface's own subnet decides there. The same
     * write closes {@code closed} in place of the devices closed before, as {@link #closeDevices} does.
     */
    public synchronized void attachInterface(SecurityGroupNftCompiler.Endpoint primary,
                                             SecurityGroupNftCompiler.Endpoint attached, String device,
                                             ClosedDevices closed) {
        if (!enabled()) {
            return;
        }
        requireActive();
        Endpoint endpoint = endpoints.get(key(primary));
        if (endpoint == null) {
            throw new IllegalStateException("Interface " + primary.eniId() + " has no routed namespace");
        }
        String subnet = RequestScopes.callAs(attached.accountId(), attached.region(), () -> subnetOf(attached,
                ec2.attachedInterfaceAsStored(attached.accountId(), attached.region(), attached.eniId())));
        AttachedInterface previous = endpoint.attached.put(attached.eniId(),
                new AttachedInterface(attached, subnet, device));
        ClosedDevices closedBefore = recordClosed(endpoint.helper, closed);
        try {
            reconcileFor(endpoint);
        } catch (RuntimeException failure) {
            recordClosed(endpoint.helper, closedBefore);
            if (previous == null) {
                endpoint.attached.remove(attached.eniId());
            } else {
                endpoint.attached.put(attached.eniId(), previous);
            }
            throw failure;
        }
    }

    /**
     * Withdraws {@link #attachInterface}'s routes and closes {@code closed} in the same write; a namespace that left
     * took them with it, and one that is closed for refusing its routes lets nothing out by them.
     */
    public synchronized void detachInterface(SecurityGroupNftCompiler.Endpoint primary, String attachedEni,
                                             ClosedDevices closed) {
        Endpoint endpoint = endpoints.get(key(primary));
        if (endpoint == null) {
            return;
        }
        ClosedDevices closedBefore = recordClosed(endpoint.helper, closed);
        if (endpoint.attached.remove(attachedEni) != null || !closed.equals(closedBefore)) {
            try {
                reconcile();
            } catch (ClosedNamespaceException alone) {
                LOG.debugv("Interface {0} left while a namespace is closed: {1}", attachedEni, alone.getMessage());
            }
        }
    }

    private ClosedDevices recordClosed(String helper, ClosedDevices closed) {
        ClosedDevices previous = closed.equals(ClosedDevices.NONE)
                ? closedDevices.remove(helper) : closedDevices.put(helper, closed);
        return previous == null ? ClosedDevices.NONE : previous;
    }

    /**
     * Lets nothing out by {@code closed}, whose devices replace the ones given before. A namespace that is not
     * registered yet has them closed from its first routes on.
     */
    public void closeDevices(String helper, ClosedDevices closed) {
        if (!enabled()) {
            return;
        }
        recordClosed(helper, closed);
        Endpoint endpoint;
        synchronized (endpoints) {
            endpoint = endpoints.values().stream().filter(one -> one.helper.equals(helper)).findFirst().orElse(null);
        }
        if (endpoint == null) {
            return;
        }
        synchronized (this) {
            requireActive();
            reconcileFor(endpoint);
        }
    }

    /** Installs the namespace's deny-first route policy and finds the device that holds {@code address}. */
    private String guardedDevice(String helper, String address) {
        return deviceFor(addresses(helper, scripts.close(helper,
                VpcRoutingCommands.guardedEndpoint("ip -j -4 address"), 30)), address);
    }

    /** Called with the monitor held. */
    private void admitArrivals() {
        for (Arrival arrival = arrivals.poll(); arrival != null; arrival = arrivals.poll()) {
            endpoints.put(arrival.key(), arrival.endpoint());
        }
    }

    /**
     * Stops routing to an owner's captured helper before Docker removal can interrupt a policy command.
     *
     * @return whether no pass writes to the helper from now on. One that is not routed here may still arrive.
     */
    public boolean prepareNamespaceRemoval(String helper) {
        return prepareNamespaceRemovals(Set.of(helper)).contains(helper);
    }

    /** {@link #prepareNamespaceRemoval} for helpers that leave together, in one pass; those that none writes to. */
    public Set<String> prepareNamespaceRemovals(Set<String> helpers) {
        if (!enabled()) {
            return helpers;
        }
        Withdrawal withdrawal = new Withdrawal(helpers);
        share(withdrawal);
        return withdrawal.owned;
    }

    /** The owning service removes the namespace before releasing its native interface. */
    public void unregister(String account, String region, String eni) {
        if (enabled()) {
            List<String> key = List.of(key(account, region, eni));
            share(new Departure(() -> key));
        }
    }

    /**
     * Gives up in one pass what {@link #unregisterAll(List)} has left of an owner's interfaces, such as the address of
     * one that was never routed. Waits for no pass when that is nothing, unless one has failed: it may have been the
     * one that was to take their routes away.
     */
    public void unregisterRest(String account, String region, List<String> enis) {
        List<String> keys = enis.stream().map(eni -> key(account, region, eni)).toList();
        if (needsDeparture(keys)) {
            share(new Departure(() -> keys));
        }
    }

    private boolean needsDeparture(List<String> keys) {
        return enabled() && (passFailed || keys.stream()
                .anyMatch(key -> endpoints.containsKey(key) || publicAddresses.containsKey(key)));
    }

    /** {@link #unregister(String, String, String)} for interfaces whose namespaces left together, in one pass. */
    public void unregisterAll(List<String> enis) {
        unregisterAll(enis, eni -> true);
    }

    /**
     * {@link #unregisterAll(List)} for those that {@code left} accepts. It is asked with the monitor held, so its owner
     * need not hold a lock of its own: an interface that gets a new namespace meanwhile keeps its routes.
     */
    public void unregisterAll(List<String> enis, Predicate<String> left) {
        if (enabled() && !keysOf(enis, left).isEmpty()) {
            share(new Departure(() -> keysOf(enis, left)));
        }
    }

    /**
     * {@link #unregisterAll(List, Predicate)} for interfaces that their owner deletes and never routes again. It does
     * not wait for the pass that takes their addresses out of the other namespaces once their own have left and every
     * other one refuses them. Until that pass their addresses stay taken, so that no new interface gets one that is
     * still refused.
     */
    public void unregisterForGood(List<String> enis, Predicate<String> left) {
        if (enabled() && !keysOf(enis, left).isEmpty()) {
            leaveForGood(new Departure(() -> keysOf(enis, left)));
        }
    }

    /** {@link #unregisterRest} for interfaces that their owner deletes, as {@link #unregisterForGood} does. */
    public void unregisterRestForGood(String account, String region, List<String> enis) {
        List<String> keys = enis.stream().map(eni -> key(account, region, eni)).toList();
        if (needsDeparture(keys)) {
            leaveForGood(new Departure(() -> keys));
        }
    }

    private void leaveForGood(Departure departure) {
        if (!departure.isRefusedEverywhere()) {
            share(departure);
            return;
        }
        departure.ended.thenRun(() -> {
            if (departure.failure != null && departure.failure == departure.refused) {
                LOG.warnv(departure.failure, "An interface that has left keeps its public address");
            } else if (departure.failure != null) {
                // The pass is repeated, and the next one that succeeds writes what this one was to write.
                LOG.warnv("The routes to interfaces that have left could not be taken away yet: {0}",
                        departure.failure.getMessage());
            }
        });
        changes.add(departure);
        takeUpChangesSoon();
    }

    private List<String> keysOf(List<String> enis, Predicate<String> left) {
        synchronized (endpoints) {
            return endpoints.entrySet().stream().filter(entry -> {
                String eni = entry.getValue().identity.eniId();
                return enis.contains(eni) && left.test(eni);
            }).map(Map.Entry::getKey).toList();
        }
    }

    /** Refuses unless the address's namespace is gone for good: nothing can join one that Docker does not know. */
    private void requireLeft(PublicAddress address) {
        if (exists(address.namespace.id())) {
            throw new IllegalStateException("Public namespace must retire before its address is released");
        }
        address.namespace.requireUnused(docker);
    }

    /** Gives up an interface's routes and public address; false when it has neither. */
    private boolean release(String key, Set<PublicAddress> gone) {
        Endpoint endpoint = endpoints.get(key);
        PublicAddress address = publicAddresses.get(key);
        if (address != null && !gone.contains(address)) {
            requireLeft(address);
        }
        if (endpoint != null) {
            detachPublicInstance(endpoint);
        }
        endpoints.remove(key, endpoint);
        if (endpoint != null) {
            closedDevices.remove(endpoint.helper);
        }
        publicAddresses.remove(key, address);
        return endpoint != null || address != null;
    }

    /** Whether the last pass finished and nothing it routed to has changed since, so another would write nothing. */
    private boolean settled() {
        return lastPassFinished && activeEndpoints().stream().allMatch(endpoint -> endpoint.applied != null)
                && nats.values().stream().allMatch(nat -> nat.applied != null && !nat.retiring);
    }

    public synchronized void attachPublicInstance(SecurityGroupNftCompiler.Endpoint identity, String helper,
                                                  String publicIp) {
        if (!enabled()) {
            return;
        }
        requireActive();
        validateConfiguration();
        Endpoint endpoint = endpoints.get(key(identity));
        requirePublicInstance(endpoint, identity, helper, publicIp);
        if (publicIp == null || "127.0.0.1".equals(publicIp)) {
            detachPublicInstance(endpoint);
            reconcileFor(endpoint);
            removeEmptyPublicNetwork();
            return;
        }
        String nativeNetwork = publicNetworkOf(helper, publicIp);
        if (endpoint.publicAddress != null) {
            if (!publicIp.equals(endpoint.publicAddress.address())) {
                throw new IllegalStateException("Public EC2 address conflicts with its protected interface");
            }
            if (endpoint.publicAddress.transport() != null) {
                reconcileFor(endpoint);
                return;
            }
            detachPublicInstance(endpoint);
        }
        endpoint.publicAddress = newPublicAddress(endpoint, publicIp, nativeNetwork);
        try {
            joinTransport(helper, endpoint.publicAddress.network());
            endpoint.publicAddress = withInterfaces(helper, endpoint.publicAddress);
            publishPublicInstances();
            reconcileFor(endpoint);
        } catch (RuntimeException failure) {
            withdrawPublicAddress(endpoint, failure);
            throw failure;
        }
    }

    /**
     * {@link #attachPublicInstance} for an instance whose guest has not started. Returns once its own namespace routes
     * by the address. The others have no way to it until then, and learn it in a pass that nobody waits for.
     */
    public void attachStartingInstance(SecurityGroupNftCompiler.Endpoint identity, String helper, String publicIp) {
        if (!enabled()) {
            return;
        }
        coming.during(() -> {
            Endpoint endpoint;
            NativePublicAddress address;
            synchronized (this) {
                endpoint = endpoints.get(key(identity));
                if (endpoint == null || endpoint.publicAddress != null || publicIp == null
                        || "127.0.0.1".equals(publicIp)) {
                    attachPublicInstance(identity, helper, publicIp);
                    return;
                }
                requireActive();
                validateConfiguration();
                requirePublicInstance(endpoint, identity, helper, publicIp);
                address = newPublicAddress(endpoint, publicIp, publicNetworkOf(helper, publicIp));
                joiningInstances++;
            }
            NativePublicAddress joined = address;
            RuntimeException refused = null;
            try {
                // Docker joins one network after the other, so no other namespace waits for this one's turn.
                joinTransport(helper, address.network());
                joined = withInterfaces(helper, address);
            } catch (RuntimeException failure) {
                refused = failure;
            }
            synchronized (this) {
                joiningInstances--;
                endpoint.publicAddress = joined;
                try {
                    if (refused != null) {
                        throw refused;
                    }
                    requireActive();
                    if (endpoints.get(key(identity)) != endpoint) {
                        throw new IllegalStateException("Interface " + identity.eniId()
                                + " was retired while its public address was attached");
                    }
                    publishPublicInstances();
                    endpoint.applied = null;
                    routeArrivals(List.of(endpoint));
                    if (endpoint.applied == null) {
                        requireRunning();
                    }
                } catch (RuntimeException failure) {
                    withdrawPublicAddress(endpoint, failure);
                    throw failure;
                }
            }
        });
    }

    private void requirePublicInstance(Endpoint endpoint, SecurityGroupNftCompiler.Endpoint identity, String helper,
                                       String publicIp) {
        if (endpoint == null || !helper.equals(endpoint.helper)
                || !identity.vpcId().equals(endpoint.identity.vpcId())
                || !identity.logicalAddress().equals(endpoint.identity.logicalAddress())) {
            throw new IllegalStateException("Public EC2 address has no matching protected interface");
        }
        if (identity.logicalAddress().equals(publicIp)) {
            throw new IllegalStateException("Public EC2 address must differ from its private address");
        }
    }

    /** The Docker network that gave the helper this address, which is the instance's public one. */
    private String publicNetworkOf(String helper, String publicIp) {
        List<ContainerNetwork> matches = docker.inspectContainerCmd(helper).exec()
                .getNetworkSettings().getNetworks().values().stream()
                .filter(network -> publicIp.equals(network.getIpAddress())).toList();
        if (matches.size() != 1 || matches.getFirst().getNetworkID() == null
                || matches.getFirst().getNetworkID().isBlank()) {
            throw new IllegalStateException("Public EC2 address must identify one native Docker network");
        }
        return matches.getFirst().getNetworkID();
    }

    /** An address whose interface on the transport network is not there yet. Called with the monitor held. */
    private NativePublicAddress newPublicAddress(Endpoint endpoint, String publicIp, String nativeNetwork) {
        boolean internal = Boolean.TRUE.equals(docker.inspectNetworkCmd().withNetworkId(nativeNetwork)
                .exec().getInternal());
        // Use the same transport as NAT gateways; Docker control bridges cannot carry every routed source.
        String transportNetwork = publicNetwork();
        rejectTransportOverlap(transportNetwork, endpoint.identity);
        // Keep a native public source on its owning bridge to avoid that bridge's host MASQUERADE rule.
        // Internal bridges cannot carry the routed API destination, so retain their managed transport.
        String apiNetwork = internal ? transportNetwork : nativeNetwork;
        return new NativePublicAddress(VpcRouteSelection.ipv4(publicIp),
                transportNetwork, null, null, true, apiNetwork, null, null, nativeNetwork, List.of());
    }

    private void joinTransport(String helper, String transportNetwork) {
        if (docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks().values().stream()
                .noneMatch(value -> transportNetwork.equals(value.getNetworkID()))) {
            docker.connectToNetworkCmd().withNetworkId(transportNetwork).withContainerId(helper).exec();
        }
    }

    /** Called with the monitor held, after {@code failure}, which keeps what fails here too. */
    private void withdrawPublicAddress(Endpoint endpoint, RuntimeException failure) {
        try {
            detachPublicInstance(endpoint);
            reconcile();
            removeEmptyPublicNetwork();
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private NativePublicAddress withInterfaces(String helper, NativePublicAddress address) {
        return withInterfaces(helper, address, docker.inspectContainerCmd(helper).exec());
    }

    /** Asks the namespace which interfaces hold the public and the transport address that {@code inspection} shows. */
    private NativePublicAddress withInterfaces(String helper, NativePublicAddress address,
                                               InspectContainerResponse inspection) {
        String transport = networkAddress(inspection, address.network());
        JsonNode devices = addresses(helper);
        String device = deviceFor(devices, transport);
        String nativeDevice = deviceFor(devices, address.address());
        return new NativePublicAddress(address.address(), address.network(), device, transport,
                address.separateTransport(), address.apiNetwork(),
                address.apiNetwork().equals(address.network()) ? device : nativeDevice, nativeDevice,
                address.addressNetwork(), attachments(inspection.getNetworkSettings().getNetworks().values(), address));
    }

    /**
     * Docker's ids of the attachments that hold the public and the transport address. An attachment gets a new id each
     * time the container starts and each time it joins the network, and its interface may then have another name.
     */
    private static List<String> attachments(Collection<ContainerNetwork> networks, NativePublicAddress address) {
        return networks.stream()
                .filter(network -> address.network().equals(network.getNetworkID())
                        || address.addressNetwork().equals(network.getNetworkID()))
                .map(network -> String.valueOf(network.getEndpointId())).sorted().toList();
    }

    private void detachPublicInstance(Endpoint endpoint) {
        NativePublicAddress address = endpoint.publicAddress;
        if (address != null && address.separateTransport() && exists(endpoint.helper)) {
            close(endpoint.helper, VpcRoutingCommands.endpointGuard());
            endpoint.applied = null;
            run(endpoint.helper, VpcRoutingCommands.nft(VpcRoutingCommands.publicInstanceSource(null, null, null)
                    + VpcRoutingCommands.nativePublicApi(null, null, null)));
            boolean connected = docker.inspectContainerCmd(endpoint.helper).exec().getNetworkSettings()
                    .getNetworks().values().stream().anyMatch(value -> address.network().equals(value.getNetworkID()));
            if (connected) {
                docker.disconnectFromNetworkCmd().withNetworkId(address.network())
                        .withContainerId(endpoint.helper).exec();
            }
        }
        endpoint.publicAddress = null;
        publishPublicInstances();
    }

    /**
     * Gives the helper of a public frontend an address and an interface on the public transport network. The interface
     * is made without the monitor, so the zones of a load balancer make theirs at once; until it is complete no
     * namespace, not even its own, is routed to it.
     */
    public String attachPublicFrontend(String account, String region, NetworkInterface eni, String helper) {
        if (!enabled()) {
            throw new AwsException("UnsupportedOperation", "Public protected frontends require VPC packet routing.", 400);
        }
        requireActive();
        validateConfiguration();
        NetworkNamespaceLease namespace = namespace(helper);
        PublicAddress address;
        String network;
        long asked = System.nanoTime();
        synchronized (this) {
            StartTimes.since(StartTimes.Step.WAITING, asked);
            requireActive();
            String key = key(account, region, eni.getNetworkInterfaceId());
            if (publicAddresses.containsKey(key)) {
                throw new IllegalStateException("This interface already owns a public address");
            }
            address = new PublicAddress(allocateFrontendAddress(), namespace);
            publicAddresses.put(key, address);
            network = publicNetwork();
        }
        docker.connectToNetworkCmd().withNetworkId(network).withContainerId(helper).exec();
        String transport = networkAddress(helper, network);
        String device = deviceFor(helper, transport);
        close(helper, VpcRoutingCommands.guardedEndpoint(
                VpcRoutingCommands.publicAddress(address.address, eni.getPrivateIpAddress(), device)));
        long asking = System.nanoTime();
        synchronized (this) {
            StartTimes.since(StartTimes.Step.WAITING, asking);
            requireActive();
            address.device = device;
            address.transport = transport;
            address.dnsTransport = transport;
            // Every namespace's routes name it from the next pass on.
            lastPassFinished = false;
        }
        return address.address;
    }

    /** Without the monitor, which a pass over many namespaces holds for seconds: Floci's DNS answers with it. */
    public Optional<String> publicAddress(String account, String region, String eni) {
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
    public void publishFrontendListeners(String account, String region, String eni, String helper,
                                         Set<Integer> ports) {
        publishFrontendListeners(account, region, eni, helper, ports, null);
    }

    /**
     * An external caller can share an existing internal Docker bridge with the protected helper.
     * Admit only that helper's observed control address, with the same native return-route checks.
     * The separate public transport still carries logical public addresses for VPC callers.
     */
    public void publishFrontendListeners(String account, String region, String eni, String helper,
                                         Set<Integer> ports, String externalTransport) {
        publishFrontendListeners(account, region, eni, helper, ports, externalTransport, null);
    }

    public void publishFrontendListeners(String account, String region, String eni, String helper,
                                         Set<Integer> ports, String externalTransport, String externalIpv6) {
        publishFrontendListeners(List.of(new FrontendListeners(account, region, eni, helper, ports, externalTransport,
                externalIpv6)));
    }

    /** The listening ports one frontend publishes, and the control transport it is also reached at, or null. */
    public record FrontendListeners(String account, String region, String eni, String helper, Set<Integer> ports,
                                    String externalTransport, String externalIpv6) {
        public FrontendListeners {
            ports = VpcFrontendIngress.checkedPorts(ports);
        }
    }

    /**
     * Publishes for frontends that change together, in one pass, or in none when they publish all of it already. Calls
     * that wait for a pass in progress {@link #share} the next one.
     */
    public void publishFrontendListeners(List<FrontendListeners> batch) {
        share(new Publication(batch));
    }

    /** A change of what the passes write. Used with the monitor held, but for its construction. */
    private abstract static class Change {
        /** Completed once it is written, or once {@link #failure} says why not. */
        final CompletableFuture<Void> ended = new CompletableFuture<>();
        /** Why a part of it could not be made. The rest of it is written all the same. */
        RuntimeException refused;
        RuntimeException failure;
        /** How long the passes took that were made for it. */
        long passNanos;

        /** Makes it, for the next pass to write; false when that has nothing to write for it. */
        abstract boolean make();

        /** The helpers whose own namespaces it changes. It has failed when one of them refused its routes. */
        abstract Set<String> helpers();

        /** Called once a pass has written it, or when none had to. */
        void written() {
        }
    }

    /** What leaves needs no routes any more, so a shutdown may end its pass or leave it out. */
    private abstract static class Leaving extends Change {
    }

    /**
     * Makes the change and returns once a pass has written it. Changes that wait for a pass in progress share the next
     * one: a pass writes to every namespace, so what starts or leaves together would otherwise wait for a pass of each
     * of the others. Nobody waits for the monitor to learn that a change is written: Java gives it to whichever thread
     * it likes, and the change of one that is passed over was written long ago.
     */
    private void share(Change own) {
        changes.add(own);
        if (Thread.holdsLock(this)) {
            makeWaitingChanges();
        } else {
            long asked = System.nanoTime();
            takeUpChangesSoon();
            own.ended.join();
            // That thread counts nothing for this start.
            StartTimes.spent(StartTimes.Step.ROUTES, own.passNanos);
            StartTimes.since(StartTimes.Step.WAITING, asked + own.passNanos);
        }
        if (own.failure != null) {
            throw own.failure;
        }
    }

    private void takeUpChangesSoon() {
        if (changesQueued.compareAndSet(false, true)) {
            Thread.ofVirtual().name("vpc-route-changes").start(this::takeUpChanges);
        }
    }

    private synchronized void takeUpChanges() {
        // What is asked for from here on gets another thread.
        changesQueued.set(false);
        makeWaitingChanges();
    }

    /** Called with the monitor held. Each change has its own failure, and none of them another's. */
    private void makeWaitingChanges() {
        List<Change> taken = new ArrayList<>();
        for (Change next = changes.poll(); next != null; next = changes.poll()) {
            taken.add(next);
        }
        try {
            makeAll(taken);
        } catch (Error error) {
            // Nobody else hears of it, and none of those that it leaves unwritten may pass for done.
            LOG.errorv(error, "Could not finish {0} changes of the VPCs'' routes", taken.size());
            taken.stream().filter(one -> !one.ended.isDone()).forEach(one ->
                    fail(one, new IllegalStateException("The change of the VPC's routes was not finished", error)));
        }
    }

    private void makeAll(List<Change> taken) {
        List<Change> made = new ArrayList<>();
        for (Change next : taken) {
            try {
                if (next.make()) {
                    // No longer settled, so that one that changes nothing itself does not end before their pass.
                    lastPassFinished = false;
                    made.add(next);
                } else {
                    end(next);
                }
            } catch (RuntimeException failure) {
                fail(next, failure);
            }
        }
        boolean onlyLeaving = made.stream().allMatch(Leaving.class::isInstance);
        boolean written = false;
        // Every other namespace has what that pass wrote, and nothing leads into or out of a closed one.
        ClosedNamespaceException closed = null;
        for (Change one : made) {
            long started = System.nanoTime();
            try {
                if (!written) {
                    // The first one's pass stands for all, unless it fails: then the next one's tries again.
                    try {
                        if (onlyLeaving) {
                            reconcileUnlessStopping();
                        } else {
                            reconcile();
                        }
                    } catch (ClosedNamespaceException alone) {
                        closed = alone;
                    }
                    written = true;
                    one.passNanos = System.nanoTime() - started;
                }
                if (closed != null && closed.isAnyOf(one.helpers())) {
                    throw closed;
                }
                end(one);
            } catch (RuntimeException failure) {
                if (one.refused != null && one.refused != failure) {
                    failure.addSuppressed(one.refused);
                }
                fail(one, failure);
            }
        }
    }

    private static void end(Change change) {
        change.written();
        if (change.refused != null) {
            throw change.refused;
        }
        change.ended.complete(null);
    }

    private static void fail(Change change, RuntimeException failure) {
        change.failure = failure;
        change.ended.complete(null);
    }

    /** The listeners of frontends that change together. */
    private final class Publication extends Change {
        private final List<FrontendListeners> batch;
        private final Map<FrontendListeners, PublicAddress> addresses = new LinkedHashMap<>();
        /** The external interface of each address that does not publish all of it already. */
        private final Map<PublicAddress, External> externals = new HashMap<>();

        /** Called without the monitor: Docker takes its time to answer, for one namespace after another. */
        Publication(List<FrontendListeners> batch) {
            this.batch = List.copyOf(batch);
            requireActive();
            for (FrontendListeners listeners : this.batch) {
                PublicAddress address = publishingAddress(listeners);
                if (!address.publishes(listeners)) {
                    if (namespaceUnavailable(listeners.helper())) {
                        throw new IllegalStateException("Public listeners have no matching protected frontend");
                    }
                    externals.put(address, external(listeners, address));
                }
            }
        }

        @Override
        boolean make() {
            requireActive();
            batch.forEach(listeners -> addresses.put(listeners, publishingAddress(listeners)));
            if (settled()
                    && addresses.entrySet().stream().allMatch(entry -> entry.getValue().publishes(entry.getKey()))) {
                return false;
            }
            // One that publishes all of it already goes on serving while the pass writes the others.
            addresses.entrySet().removeIf(entry -> entry.getValue().publishes(entry.getKey()));
            // Every frontend is checked before any of them changes.
            if (!externals.keySet().containsAll(addresses.values())) {
                throw new IllegalStateException("Public listeners changed while they were published");
            }
            addresses.forEach((listeners, address) -> {
                address.dnsTransport = null;
                address.listeners = listeners.ports();
                address.externalTransport = listeners.externalTransport();
                address.externalDevice = externals.get(address).device();
                address.externalIpv6 = listeners.externalIpv6();
                address.externalIpv6Range = externals.get(address).ipv6Range();
            });
            return true;
        }

        @Override
        Set<String> helpers() {
            return batch.stream().map(FrontendListeners::helper).collect(Collectors.toSet());
        }

        @Override
        void written() {
            addresses.values().forEach(address -> address.dnsTransport =
                    address.externalTransport == null ? address.transport : address.externalTransport);
        }
    }

    /** Namespaces whose removal begins: no pass writes to them from now on, and the others lose their routes there. */
    private final class Withdrawal extends Leaving {
        private final Set<String> helpers;
        /** Those of them that were routed here. */
        private Set<String> owned = Set.of();

        Withdrawal(Set<String> helpers) {
            this.helpers = Set.copyOf(helpers);
        }

        @Override
        boolean make() {
            // Its start may be cancelled while it waits here, and the next pass would take it up.
            admitArrivals();
            // Retain the endpoints and their addresses until the owner confirms removal through unregister.
            owned = Stream.concat(endpoints.values().stream().map(endpoint -> endpoint.helper),
                            publicAddresses.values().stream().map(address -> address.namespace.id()))
                    .filter(helpers::contains).collect(Collectors.toSet());
            return unavailableNamespaces.addAll(owned) || !owned.isEmpty() && !settled();
        }

        @Override
        Set<String> helpers() {
            return helpers;
        }

        @Override
        void written() {
            // A pass that a shutdown or a reset left out, and one that closed a namespace, has not written them all.
            if (lastPassFinished) {
                withdrawnNamespaces.addAll(owned);
            }
        }
    }

    /** Interfaces whose namespaces have left: they give up their routes and public addresses. */
    private final class Departure extends Leaving {
        /** Asked again with the monitor held: an interface may have a new namespace by then. */
        private final Supplier<List<String>> keys;
        /** Those whose namespace Docker no longer has. */
        private final Set<PublicAddress> gone = new HashSet<>();
        /** The namespaces they had here. */
        private final Set<String> helpers = new HashSet<>();

        /** Called without the monitor: Docker takes its time to answer, and a namespace that has left stays away. */
        Departure(Supplier<List<String>> keys) {
            this.keys = keys;
            for (String key : keys.get()) {
                PublicAddress address = publicAddresses.get(key);
                if (address != null && hasLeft(address)) {
                    gone.add(address);
                }
            }
        }

        /**
         * Whether nothing can reach the interfaces any more, and nothing serves at their addresses. One without a
         * record here is not known to be refused, and an instance's own public address concerns its peers' policies,
         * too. Called without the monitor.
         */
        boolean isRefusedEverywhere() {
            List<String> leaving = keys.get();
            return !leaving.isEmpty() && leaving.stream().allMatch(key -> {
                Endpoint endpoint = endpoints.get(key);
                PublicAddress address = publicAddresses.get(key);
                return (endpoint != null || address != null)
                        && (address == null || gone.contains(address)
                                && withdrawnNamespaces.contains(address.namespace.id()))
                        && (endpoint == null || endpoint.publicAddress == null
                                && withdrawnNamespaces.contains(endpoint.helper) && !exists(endpoint.helper));
            });
        }

        /** What is not gone yet is asked for again when it is released, which then says why it stays. */
        private boolean hasLeft(PublicAddress address) {
            try {
                requireLeft(address);
                return true;
            } catch (RuntimeException stays) {
                return false;
            }
        }

        @Override
        boolean make() {
            List<String> leaving = keys.get();
            if (leaving.isEmpty()) {
                return false;
            }
            boolean released = false;
            for (String key : leaving) {
                Endpoint endpoint = endpoints.get(key);
                if (endpoint != null) {
                    helpers.add(endpoint.helper);
                }
                try {
                    released |= release(key, gone);
                } catch (RuntimeException failure) {
                    if (refused == null) {
                        refused = failure;
                    } else {
                        refused.addSuppressed(failure);
                    }
                }
            }
            if (refused != null && !released) {
                throw refused;
            }
            forgetUnownedNamespaces();
            // An interface that was never routed here, or already left, changes no route.
            return released || !settled();
        }

        @Override
        Set<String> helpers() {
            return helpers;
        }

        @Override
        void written() {
            removeEmptyPublicNetwork();
        }
    }

    private PublicAddress publishingAddress(FrontendListeners listeners) {
        String helper = listeners.helper();
        String identity = key(listeners.account(), listeners.region(), listeners.eni());
        PublicAddress address = publicAddresses.get(identity);
        Endpoint endpoint = endpoints.get(identity);
        if (address == null || address.transport == null || endpoint == null || !helper.equals(address.namespace.id())
                || !helper.equals(endpoint.helper) || unavailableNamespaces.contains(helper)) {
            throw new IllegalStateException("Public listeners have no matching protected frontend");
        }
        return address;
    }

    /** The interface of the frontend's external transport, which must be its own; of nulls when it has none. */
    private External external(FrontendListeners listeners, PublicAddress address) {
        String helper = listeners.helper();
        String externalTransport = listeners.externalTransport();
        String externalIpv6 = listeners.externalIpv6();
        Endpoint endpoint = endpoints.get(key(listeners.account(), listeners.region(), listeners.eni()));
        External external = External.NONE;
        if (externalTransport != null) {
            String literal = VpcRouteSelection.ipv4(externalTransport);
            if (!literal.equals(endpoint.identity.transportAddress())
                    || literal.equals(endpoint.identity.logicalAddress()) || literal.equals(address.address)
                    || literal.equals(address.transport)) {
                throw new IllegalArgumentException("External frontend must use its own observed control transport");
            }
            List<ContainerNetwork> matches = docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks()
                    .values().stream().filter(network -> literal.equals(network.getIpAddress())
                            && (externalIpv6 == null || sameIpv6(externalIpv6, network.getGlobalIPv6Address()))).toList();
            if (matches.size() != 1) {
                throw new IllegalStateException("External frontend transport does not identify one owned interface");
            }
            Integer prefix = externalIpv6 == null ? null : matches.getFirst().getGlobalIPv6PrefixLen();
            external = new External(deviceFor(helper, literal), prefix == null || prefix <= 0 ? null
                    : CidrCanonicalizer.canonicalize(externalIpv6 + "/" + prefix).orElseThrow());
        }
        if (externalIpv6 != null && (externalTransport == null
                || !sameIpv6(externalIpv6, endpoint.identity.transportIpv6Address()))) {
            throw new IllegalArgumentException("External IPv6 listener must use its registered helper transport");
        }
        return external;
    }

    private static boolean sameIpv6(String address, String observed) {
        return observed != null && !observed.isBlank()
                && InetAddress.ofLiteral(address) instanceof Inet6Address ip
                && ip.equals(InetAddress.ofLiteral(observed));
    }

    /**
     * Create holds the native EIP and private address before attaching the runtime. Returns once the gateway's
     * namespace is ready for a pass to route to. Making it takes seconds of Docker work that concerns no other
     * namespace, so the monitor is held only to admit the gateway and to hand it to the passes.
     */
    public void createNat(String account, String region, NatGateway gateway) {
        if (!enabled()) {
            return;
        }
        String key = key(account, region, gateway.getNatGatewayId());
        while (true) {
            NatStart start;
            boolean mine = false;
            synchronized (this) {
                requireActive();
                validateConfiguration();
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
                start = natStarts.get(key);
                if (start == null) {
                    start = new NatStart(declaredNat(account, region, gateway));
                    natStarts.put(key, start);
                    mine = true;
                }
            }
            if (mine) {
                runNatStart(key, gateway.getNatGatewayId(), start);
                return;
            }
            // Another call's start: once it has ended, the gateway is there or this call makes it.
            start.ended.join();
        }
    }

    /**
     * Called for a new network interface: its namespace will need the gateways that its subnet's routes lead to, so
     * they are made beside it. The caller does not wait. The namespace does when it registers, and makes a gateway
     * again whose attempt here has failed.
     */
    public void makeNatsAhead(String account, String region, String vpc, String subnet) {
        if (!enabled() || draining) {
            return;
        }
        Thread.ofVirtual().name("vpc-nat-start-" + subnet).start(() -> {
            try {
                RequestScopes.runAs(account, region, () -> makeNats(account, region, vpc, Set.of(subnet)));
            } catch (RuntimeException failure) {
                if (!draining) {
                    LOG.warnv(failure, "Could not prepare the NAT gateway of subnet {0} yet; its workload tries again",
                            subnet);
                }
            }
        });
    }

    /**
     * Makes the gateways that the routes of these VPCs' namespaces have come to lead to, before the pass that writes
     * the routes. A pass makes a missing gateway too, but holds the monitor meanwhile. {@code null} stands for every VPC.
     */
    public void makeRoutedNats(Collection<String> vpcs) {
        if (!enabled()) {
            return;
        }
        boolean every = vpcs.stream().anyMatch(Objects::isNull);
        Map<List<String>, Set<String>> subnets = new LinkedHashMap<>();
        synchronized (endpoints) {
            endpoints.values().stream()
                    .filter(endpoint -> every || vpcs.contains(endpoint.identity.vpcId()))
                    .forEach(endpoint -> subnets.computeIfAbsent(List.of(endpoint.identity.accountId(),
                            endpoint.identity.region(), endpoint.identity.vpcId()), ignored -> new LinkedHashSet<>())
                            .add(endpoint.subnet));
        }
        subnets.forEach((vpc, used) -> RequestScopes.runAs(vpc.get(0), vpc.get(1),
                () -> makeNats(vpc.get(0), vpc.get(1), vpc.get(2), used)));
    }

    /** The runtime of the gateway as it is declared now, not as the caller last saw it. */
    private NatRuntime declaredNat(String account, String region, NatGateway gateway) {
        if (!"public".equals(gateway.getConnectivityType()) || gateway.regional()
                || gateway.getNatGatewayAddresses().size() != 1) {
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
        if (!"public".equals(gateway.getConnectivityType()) || gateway.regional()
                || gateway.getNatGatewayAddresses().size() != 1) {
            throw new AwsException("UnsupportedOperation", "Packet routing supports single-address public NAT gateways.",
                    400);
        }
        NatGatewayAddress address = gateway.getNatGatewayAddresses().getFirst();
        // Ec2Service already reserves this address through its native NAT declaration
        // and, for automatically assigned addresses, its VPC allocation lease.
        return new NatRuntime(account, region, gateway.getVpcId(), gateway.getSubnetId(),
                VpcRouteSelection.ipv4(address.getPrivateIp()), VpcRouteSelection.ipv4(address.getPublicIp()));
    }

    /**
     * Makes an admitted gateway's namespace and hands it to the passes. A failure removes what was made; a namespace
     * that can't be removed is kept, retiring, for its deletion to retry.
     */
    private void runNatStart(String key, String id, NatStart start) {
        NatRuntime runtime = start.runtime;
        boolean removed = false;
        try {
            startNat(id, runtime);
        } catch (Throwable failure) {
            try {
                retireNat(runtime);
                removed = true;
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        } finally {
            synchronized (this) {
                if (!removed) {
                    nats.put(key, runtime);
                }
                natStarts.remove(key);
            }
            start.ended.complete(null);
        }
    }

    private void startNat(String id, NatRuntime runtime) {
        String image = config.network().securityGroupEnforcement().helperImage();
        LocallyBuiltHelperImage.ensureBuilt(docker, containers, image, "floci/network-helper:local",
                "/docker/network-helper.Dockerfile");
        String network = publicNetwork;
        if (network == null) {
            synchronized (this) {
                network = publicNetwork();
            }
        }
        natStartPermits.acquireUninterruptibly();
        try {
            // Either may have begun while this start waited for its turn.
            requireActive();
            if (runtime.retiring) {
                throw new IllegalStateException("NAT declaration is being deleted");
            }
            removeLeftoverNats(runtime.account, runtime.region, id);
            ContainerSpec spec = containers.newContainer(image)
                    .withName(ContainerStorageHelper.resourceName(config, NAT_SERVICE, null, id + "-" + UUID.randomUUID()))
                    .withDockerNetwork(Optional.of(network)).withCapAdd("NET_ADMIN")
                    .withNetworkSysctl("net.ipv4.ip_forward", "1")
                    .withNetworkSysctl("net.ipv4.conf.all.rp_filter", "0")
                    .withNetworkSysctl("net.ipv4.conf.default.rp_filter", "0")
                    .withIdleProcess()
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                            NAT_SERVICE, id, runtime.account, runtime.region))
                    .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, owner()))
                    .build();
            // Held from the moment it exists, so that every later failure removes it.
            String helper = lifecycle.createAndStart(spec).containerId();
            runtime.namespace = new NetworkNamespaceLease(helper, spec.name());
            close(helper, VpcRoutingCommands.natGuard());
            if (vpcs.attach(runtime.account, runtime.region, runtime.vpc, runtime.subnet, helper,
                    runtime.privateIp).isEmpty()) {
                throw new IllegalStateException("Cannot attach the NAT gateway at its native private address");
            }
            runtime.transport = networkAddress(helper, network);
            JsonNode devices = addresses(helper);
            runtime.privateDevice = deviceFor(devices, runtime.privateIp);
            runtime.publicDevice = deviceFor(devices, runtime.transport);
        } finally {
            natStartPermits.release();
        }
    }

    /**
     * Makes the gateways that routes of these subnets lead to and that have no runtime, side by side and without the
     * monitor. A VPC often has one gateway for each zone and workloads in one of them: the others stay without a
     * runtime, and so do those of a restart, until a namespace is in a subnet that uses them. Returns once each is
     * ready, also one that another call is making.
     */
    private void makeNats(String account, String region, String vpc, Set<String> subnets) {
        List<NatGateway> missing = ec2.natGatewaysAsStored(region).stream()
                .filter(gateway -> lacksRuntime(account, region, vpc, gateway)).toList();
        if (missing.isEmpty()) {
            return;
        }
        Set<String> routed = routedNats(vpc, subnets, ec2.describeRouteTables(region, List.of(), Map.of()));
        PolicyApplyBatch.run(missing.stream().filter(gateway -> routed.contains(gateway.getNatGatewayId()))
                .<Runnable>map(gateway -> () -> RequestScopes.runAs(account, region,
                        () -> restoreNat(account, region, vpc, gateway)))
                .toList(), NAT_STARTS);
    }

    /** The IDs of the gateways that a route of one of these subnets leads to. */
    private static Set<String> routedNats(String vpc, Set<String> subnets, List<RouteTable> tables) {
        return subnets.stream().flatMap(subnet -> VpcRouteSelection.subnetRoutes(vpc, subnet, tables).stream())
                .map(Route::getNatGatewayId).filter(Objects::nonNull).collect(Collectors.toSet());
    }

    private void restoreNat(String account, String region, String vpc, NatGateway gateway) {
        try {
            createNat(account, region, gateway);
        } catch (RuntimeException failure) {
            if (ec2.natGatewaysAsStored(region).stream()
                    .filter(current -> gateway.getNatGatewayId().equals(current.getNatGatewayId()))
                    .anyMatch(current -> lacksRuntime(account, region, vpc, current))) {
                throw failure;
            }
            LOG.debugv("NAT gateway {0} was deleted before its runtime was ready: {1}", gateway.getNatGatewayId(),
                    failure.getMessage());
        }
    }

    /** Whether a namespace of the VPC needs a runtime made for this gateway; one that is being deleted gets none. */
    private boolean lacksRuntime(String account, String region, String vpc, NatGateway gateway) {
        if (!"available".equals(gateway.getState()) || !"public".equals(gateway.getConnectivityType())
                || !vpc.equals(gateway.getVpcId())) {
            return false;
        }
        String key = key(account, region, gateway.getNatGatewayId());
        NatRuntime runtime = nats.get(key);
        return (runtime == null || runtime.retiring) && !deletingNats.contains(key);
    }

    /**
     * A failed retirement keeps the runtime record and the native allocation for a later retry. A gateway that is still
     * being made is retired once that ends, so its container is gone before its addresses are released.
     */
    public void prepareNatDeletion(String account, String region, String id) {
        String key = key(account, region, id);
        NatStart start;
        synchronized (this) {
            deletingNats.add(key);
            start = natStarts.get(key);
            if (start != null) {
                start.runtime.retiring = true;
            }
        }
        if (start != null) {
            start.ended.join();
        }
        NatRuntime runtime;
        synchronized (this) {
            runtime = nats.get(key);
            if (runtime != null) {
                // No pass writes to it from here on, so its namespace goes without the monitor.
                runtime.retiring = true;
            }
        }
        if (runtime != null) {
            retireNat(runtime);
        } else if (enabled() && vpcs.enabled()) {
            try {
                removeLeftoverNats(account, region, id);
            } catch (RuntimeException failure) {
                // The gateway stays declared, so the next namespace that is routed to it must be able to make it.
                deletingNats.remove(key);
                throw failure;
            }
        }
    }

    public void natDeleted(String account, String region, String id) {
        String key = key(account, region, id);
        share(new Change() {
            @Override
            boolean make() {
                nats.remove(key);
                deletingNats.remove(key);
                forgetUnownedNamespaces();
                return true;
            }

            @Override
            Set<String> helpers() {
                return Set.of();
            }

            @Override
            void written() {
                removeEmptyPublicNetwork();
            }
        });
    }

    /**
     * {@link #reconcile} for a namespace that came or went, called with the monitor held. A shutdown releases the
     * namespaces one after another and gives no address out again, so it starts no such pass, and one in progress ends
     * at its next helper: each namespace then holds its previous routes, its new ones or its guard.
     */
    private void reconcileUnlessStopping() {
        unlessStopping(this::reconcile);
    }

    /** Called with the monitor held. */
    private void unlessStopping(Runnable pass) {
        if (shuttingDown) {
            lastPassFinished = false;
            publishPublicInstances();
            return;
        }
        endsAtShutdown = true;
        try {
            pass.run();
        } finally {
            endsAtShutdown = false;
        }
    }

    /**
     * Routes the namespaces that have no routes, which is what a namespace that comes waits for. What it changes for
     * the others, such as a public address they have no way to yet, {@link #routeOthers} brings them; only their way
     * back to a gateway that comes is there at once. A namespace that refused its routes and is closed fails the call only
     * if it is one of {@code own}. Called with the monitor held.
     */
    private void routeArrivals(Collection<Endpoint> own) {
        try {
            routeArrivals();
        } catch (ClosedNamespaceException closed) {
            if (own.stream().anyMatch(endpoint -> endpoint.applied == null)) {
                throw closed;
            }
        }
    }

    void routeArrivals() {
        unlessStopping(() -> runPass(true));
    }

    /**
     * Queues the pass that gives the namespaces with routes those that they lack. It begins once no namespace is on its
     * way, or after a short while, so that one does for a burst and nothing that starts waits for it. A pass that
     * fails closes namespaces, and the call it failed for may be the last, so it is tried until all have their routes.
     */
    private void routeOthers() {
        if (!queueOthers()) {
            othersAsked.release();
        }
    }

    /**
     * Has a pass that failed repeated, unless it is a repeat itself. One that waits already goes on waiting, as the
     * namespace has just refused its routes; only what a pass for arrivals leaves to the others does not wait.
     */
    private void repeat(boolean arrivalsOnly) {
        if (repeating) {
            return;
        }
        if (arrivalsOnly) {
            routeOthers();
        } else {
            queueOthers();
        }
    }

    /** @return false when a pass is queued or pauses already */
    private boolean queueOthers() {
        if (!othersQueued.compareAndSet(false, true)) {
            return false;
        }
        try {
            others.execute(() -> {
                while (!draining && !shuttingDown) {
                    coming.awaitNone(ARRIVAL_NANOS);
                    // What changes from here on is another pass's.
                    othersQueued.set(false);
                    try {
                        synchronized (this) {
                            if (!settled()) {
                                repeating = true;
                                try {
                                    reconcileUnlessStopping();
                                } finally {
                                    repeating = false;
                                }
                            } else {
                                allRouted();
                            }
                        }
                        return;
                    } catch (RuntimeException failure) {
                        int attempt = failedAttempt(failure);
                        othersAsked.drainPermits();
                        if (!othersQueued.compareAndSet(false, true)) {
                            // One that was asked for meanwhile goes on instead.
                            return;
                        }
                        // Read after the permits are gone, so that the end of Floci or a reset is never slept through.
                        if (!draining && !shuttingDown) {
                            pause(retryPause.multipliedBy(Math.min(attempt, LONGEST_PAUSE)));
                        }
                    }
                }
                othersQueued.set(false);
            });
            return true;
        } catch (RuntimeException refused) {
            othersQueued.set(false);
            throw refused;
        }
    }

    /** Reports the first failures of a repeated pass and then few, as it may fail for as long as Floci runs. */
    private synchronized int failedAttempt(RuntimeException failure) {
        failedAttempts++;
        if (failedAttempts == REPORTED_ATTEMPT || failedAttempts % REPORT_EVERY == 0) {
            LOG.errorv(failure, "VPC namespaces stay closed after {0} attempts to route them; Floci keeps trying",
                    failedAttempts);
        } else {
            LOG.logv(failureLevel(true), "A VPC routing pass failed and is repeated: {0}", failure.getMessage());
        }
        return failedAttempts;
    }

    /** Called with the monitor held, or by a thread that its owner waits for. */
    private Logger.Level failureLevel(boolean repeated) {
        return repeated && failedAttempts >= REPORTED_ATTEMPT ? Logger.Level.DEBUG : Logger.Level.WARN;
    }

    /** Called with the monitor held when no namespace lacks its routes. */
    private void allRouted() {
        failedAttempts = 0;
        closedAlone.clear();
        if (closedByAPass) {
            closedByAPass = false;
            LOG.info("The VPC namespaces that a failed pass closed have their routes again");
        }
    }

    private void pause(Duration most) {
        try {
            othersAsked.tryAcquire(most.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Also called for internet-gateway attachment and NAT lifecycle changes. Calls that wait for a pass in progress
     * share the next one, which starts after each of them made its change.
     */
    public void reconcile() {
        long request = passRequests.incrementAndGet();
        synchronized (this) {
            if (coveredRequest < request) {
                runPass(false);
            }
        }
    }

    /** {@link #reconcile} for {@code own}: another namespace that is closed for refusing its routes does not fail it. */
    private void reconcileFor(Endpoint own) {
        try {
            reconcile();
        } catch (ClosedNamespaceException closed) {
            if (own.applied == null) {
                throw closed;
            }
        }
    }

    /**
     * Called with the monitor held. With {@code arrivalsOnly} it writes the namespaces and gateways that have no
     * routes, and what answers a gateway that comes, and leaves the other changed ones to {@link #routeOthers}.
     */
    private void runPass(boolean arrivalsOnly) {
        if (!enabled() || draining) {
            return;
        }
        long covers = passRequests.get();
        boolean ends = endsAtShutdown;
        BooleanSupplier overtaken = () -> ends && shuttingDown;
        Set<String> unfinished = ConcurrentHashMap.newKeySet();
        Map<String, RuntimeException> closed = new ConcurrentHashMap<>();
        long started = System.nanoTime();
        int attempts = 0;
        admitArrivals();
        boolean finishedBefore = lastPassFinished;
        lastPassFinished = false;
        try {
            while (true) {
                failedWrites.clear();
                closed.clear();
                try {
                    attempts++;
                    boolean complete = reconcilePresentNamespaces(arrivalsOnly, overtaken, unfinished, closed);
                    if (!closed.isEmpty()) {
                        throw new ClosedNamespaceException(closed, vpcsOf(closed.keySet()));
                    }
                    if (!complete) {
                        routeOthers();
                    } else if (arrivalsOnly) {
                        // It has not looked at the others' interfaces, so it stands for no pass that was asked for.
                        lastPassFinished = finishedBefore;
                    } else {
                        coveredRequest = covers;
                        lastPassFinished = true;
                        passFailed = false;
                        allRouted();
                    }
                    return;
                } catch (NotFoundException | ConflictException | InvalidPublicInterfaceException
                        | RoutingCommandException | UnavailableNamespaceException unavailable) {
                    boolean retired;
                    try {
                        retired = withdrewStoppedNamespace();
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
        } catch (ClosedNamespaceException alone) {
            // The others have the routes of this pass, so nothing that it withdrew is open anywhere.
            coveredRequest = 0;
            repeat(arrivalsOnly);
            throw alone;
        } catch (RuntimeException failure) {
            passFailed = true;
            // Every call still waiting then runs a pass, which restores what is quarantined here and writes what a
            // shutdown leaves out.
            coveredRequest = 0;
            Map<String, RuntimeException> open = new LinkedHashMap<>();
            if (overtaken.getAsBoolean()) {
                LOG.debugv(failure, "The shutdown ended a VPC routing pass");
                unfinished.removeAll(unavailableNamespaces);
                unfinished.forEach(helper -> quarantine(helper, false, open));
                reportOpen(open);
                return;
            }
            closedByAPass = true;
            LOG.logv(failureLevel(repeating), "Closing {0} VPC namespaces until their routes can be written: {1}",
                    activeEndpoints().stream().filter(endpoint -> !arrivalsOnly || endpoint.applied == null).count(),
                    failure.getMessage());
            for (Endpoint endpoint : activeEndpoints()) {
                // A pass for arrivals has written to no other, which keeps the routes it has.
                if (!arrivalsOnly || endpoint.applied == null) {
                    endpoint.applied = null;
                    quarantine(endpoint.helper, false, open);
                }
            }
            for (NatRuntime nat : nats.values()) {
                if (arrivalsOnly && nat.applied != null) {
                    continue;
                }
                nat.applied = null;
                if (nat.namespace != null && !unavailableNamespaces.contains(nat.namespace.id())) {
                    quarantine(nat.namespace.id(), true, open);
                }
            }
            reportOpen(open);
            repeat(arrivalsOnly);
            throw failure;
        } finally {
            publishPublicInstances();
            StartTimes.since(StartTimes.Step.ROUTES, started);
            LOG.debugv("VPC routing reconciliation held its monitor for {0} ms across {1} attempt(s)",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), attempts);
        }
    }

    /**
     * {@code unfinished} keeps the helpers whose last write failed: they may hold part of a policy. {@code closed} gets
     * those that refused theirs and are closed, while all others have theirs.
     *
     * @return whether every namespace and gateway has its routes now, which a pass for arrivals may leave open
     */
    private boolean reconcilePresentNamespaces(boolean arrivalsOnly, BooleanSupplier overtaken,
                                               Set<String> unfinished, Map<String, RuntimeException> closed) {
        PassReads reads = new PassReads();
        List<Endpoint> looked = arrivalsOnly
                ? activeEndpoints().stream().filter(endpoint -> endpoint.applied == null).toList() : activeEndpoints();
        validateNativePublicInterfaces(looked);
        for (Endpoint endpoint : looked) {
            String account = endpoint.identity.accountId();
            String region = endpoint.identity.region();
            RequestScopes.runAs(account, region, () -> {
                Topology topology = reads.topology(account, region);
                Set<String> routed = routedNats(endpoint.identity.vpcId(), Set.of(endpoint.subnet), topology.tables);
                for (NatGateway gateway : topology.nats) {
                    // A start in progress needs this monitor to end; the call that waits for it runs the next pass.
                    if (routed.contains(gateway.getNatGatewayId())
                            && lacksRuntime(account, region, endpoint.identity.vpcId(), gateway)
                            && !natStarts.containsKey(key(account, region, gateway.getNatGatewayId()))) {
                        restoreNat(account, region, endpoint.identity.vpcId(), gateway);
                    }
                }
            });
        }
        configureAwsApi(reads);
        List<NatRuntime> unanswered = activeNats().stream().filter(nat -> !nat.answered).toList();
        boolean complete = configureNats(arrivalsOnly, reads, closed);
        List<EndpointPolicy> policies = new ArrayList<>();
        List<EndpointPolicy> answering = new ArrayList<>();
        for (EndpointPolicy policy : planned(activeEndpoints(), reads)) {
            if (!arrivalsOnly || policy.endpoint().applied == null) {
                policies.add(policy);
            } else if (!unanswered.isEmpty() && hasPublicAddress(policy.endpoint())) {
                answering.add(policy);
            } else {
                complete = false;
            }
        }
        write(policies, overtaken, unfinished, closed);
        if (!answerGateways(answering, overtaken)) {
            return false;
        }
        unanswered.forEach(nat -> nat.answered = true);
        return complete;
    }

    private boolean hasPublicAddress(Endpoint endpoint) {
        return endpoint.publicAddress != null || publicAddresses.containsKey(key(endpoint.identity));
    }

    /**
     * Gives the namespaces with a public address their way back to a gateway that comes. The workload that it comes for
     * waits for that, as an available gateway on AWS gets every answer. What fails here does not fail the workload.
     *
     * @return whether all have it now, which else {@link #routeOthers} brings about
     */
    private boolean answerGateways(List<EndpointPolicy> answering, BooleanSupplier overtaken) {
        Set<String> unfinished = ConcurrentHashMap.newKeySet();
        Map<String, RuntimeException> closed = new ConcurrentHashMap<>();
        try {
            write(answering, overtaken, unfinished, closed);
            return closed.isEmpty();
        } catch (RuntimeException failure) {
            LOG.debugv(failure, "A later pass gives the public addresses their way back to a new NAT gateway");
            Map<String, RuntimeException> open = new LinkedHashMap<>();
            for (String helper : unfinished) {
                if (namespaceUnavailable(helper)) {
                    unavailableNamespaces.add(helper);
                } else {
                    quarantine(helper, false, open);
                }
            }
            reportOpen(open);
            return false;
        }
    }

    /**
     * Writes the policies. A namespace that refuses its own or does not take it in time is closed at once and goes into
     * {@code closed}, and the others get theirs all the same: one whose turn had not come would keep what this pass
     * withdraws. After any other failure no further one is written; the namespaces that have all of theirs count as
     * routed all the same.
     */
    private void write(List<EndpointPolicy> policies, BooleanSupplier overtaken, Set<String> unfinished,
                       Map<String, RuntimeException> closed) {
        Map<String, List<EndpointPolicy>> byHelper = new LinkedHashMap<>();
        for (EndpointPolicy policy : policies) {
            byHelper.computeIfAbsent(policy.endpoint().helper, ignored -> new ArrayList<>()).add(policy);
            policy.endpoint().applied = null;
        }
        // Keep topology and identities fixed while independent helpers perform Docker I/O.
        PolicyApplyBatch.run(byHelper.values().stream().<Runnable>map(batch -> () -> {
            for (EndpointPolicy policy : batch) {
                if (overtaken.getAsBoolean()) {
                    throw new IllegalStateException("The shutdown overtook a VPC routing pass");
                }
                Endpoint endpoint = policy.endpoint();
                // Retain the combined budget of the two former 20-second exec calls.
                long started = System.nanoTime();
                unfinished.add(endpoint.helper);
                try {
                    writeRoutes(endpoint.helper, policy.script());
                } catch (RuntimeException failure) {
                    closeAlone(endpoint.helper, "ENI " + endpoint.identity.eniId(), false, started, failure);
                    unfinished.remove(endpoint.helper);
                    closed.put(endpoint.helper, failure);
                    return;
                }
                unfinished.remove(endpoint.helper);
            }
            batch.forEach(policy -> policy.endpoint().applied = policy.script());
        }).toList(), routeWriteConcurrency());
        reportRouted(byHelper.keySet(), closed);
    }

    /**
     * Closes the namespace of {@code owner}, which did not take its routes, and leaves the others alone.
     *
     * @throws RuntimeException {@code failure} if it may be open, or the one for a namespace that has stopped
     */
    private void closeAlone(String helper, String owner, boolean nat, long started, RuntimeException failure) {
        Logger.Level level = closedAlone.contains(helper) ? Logger.Level.DEBUG : Logger.Level.WARN;
        LOG.logv(level, "VPC routes failed on helper {0}, {1}, after {2} ms: {3}", helper, owner,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), failure.getMessage());
        boolean late = failure instanceof UnendedCommandException;
        // A helper that has just ended fails its command too. One that is late may still hold what it had.
        if (!undisturbed() || !late && !(failure instanceof RoutingCommandException
                && HelperProcess.runsCommands(docker, helper))) {
            throw failure;
        }
        Map<String, RuntimeException> open = new LinkedHashMap<>();
        if (!quarantine(helper, nat, open, true)) {
            throw late && open.isEmpty() ? new UnavailableNamespaceException() : failure;
        }
        failedWrites.remove(helper);
        closedAlone.add(helper);
        LOG.logv(level, "Closed VPC namespace {0} of {1} until it takes its routes; the others keep theirs: {2}",
                helper, owner, failure.getMessage());
    }

    private void reportRouted(Collection<String> helpers, Map<String, RuntimeException> closed) {
        for (String helper : helpers) {
            if (!closed.containsKey(helper) && closedAlone.remove(helper)) {
                LOG.infov("VPC namespace {0}, which had not taken its routes, has them now", helper);
            }
        }
    }

    /**
     * The routes of {@code active} that were not written yet. A plan changes nothing but what it learns about its own
     * endpoint, such as the device behind a gateway endpoint's first route, so they are made side by side.
     */
    private List<EndpointPolicy> planned(List<Endpoint> active, PassReads reads) {
        EndpointPolicy[] plans = new EndpointPolicy[active.size()];
        PolicyApplyBatch.run(IntStream.range(0, plans.length).<Runnable>mapToObj(index -> () -> {
            Endpoint endpoint = active.get(index);
            plans[index] = RequestScopes.callAs(endpoint.identity.accountId(), endpoint.identity.region(),
                    () -> planEndpoint(endpoint, reads));
        }).toList(), Runtime.getRuntime().availableProcessors());
        return Arrays.stream(plans).filter(Objects::nonNull).toList();
    }

    /**
     * Asks for all of them in one call that Docker answers from its records. An inspection waits for its container
     * instead, and one that joins or leaves a network is locked until its turn among all others comes: the pass, and
     * every namespace that waits for it, would wait with it.
     */
    private void validateNativePublicInterfaces(List<Endpoint> looked) {
        List<Endpoint> instances = looked.stream().filter(endpoint -> endpoint.publicAddress != null).toList();
        if (instances.isEmpty()) {
            return;
        }
        Map<String, Collection<ContainerNetwork>> running = new HashMap<>();
        for (Container container : docker.listContainersCmd()
                .withIdFilter(instances.stream().map(endpoint -> endpoint.helper).distinct().toList()).exec()) {
            running.put(container.getId(), container.getNetworkSettings().getNetworks().values());
        }
        instances.forEach(endpoint -> validateNativePublicInterface(endpoint, running.get(endpoint.helper)));
    }

    /** {@code networks} are those of the namespace, null when it does not run. */
    private void validateNativePublicInterface(Endpoint endpoint, Collection<ContainerNetwork> networks) {
        NativePublicAddress address = endpoint.publicAddress;
        if (networks == null) {
            throw new UnavailableNamespaceException();
        }
        long matches = networks.stream()
                .filter(network -> address.address().equals(network.getIpAddress())
                        && address.addressNetwork().equals(network.getNetworkID()))
                .count();
        if (matches != 1) {
            throw new InvalidPublicInterfaceException();
        }
        if (address.transport() != null && !address.attachments().equals(attachments(networks, address))) {
            // The namespace or the interface is a new one: what was written before is gone, and names may have changed.
            endpoint.applied = null;
            endpoint.gatewayDevice = null;
            endpoint.privateDevice = deviceFor(endpoint.helper, endpoint.identity.logicalAddress());
            endpoint.publicAddress = withInterfaces(endpoint.helper, address);
        }
    }

    /**
     * How many helpers receive their route script at once in one reconciliation. A pass rewrites every helper whose
     * script changed, and a new public address changes them all, so it shares the security-group pass's width.
     */
    int routeWriteConcurrency() {
        return config.network().securityGroupEnforcement().policyWriteConcurrency();
    }

    /**
     * Whether a namespace is gone after a pass failed. Docker breaks off a command in a container that dies before it
     * lists the container as stopped. So a helper that took no routes and runs no command either is closed by itself
     * first, which stops it if it cannot be written: else the pass would close every other namespace too. One that runs
     * commands has refused its routes, and one that leaves the question open may have.
     */
    private boolean withdrewStoppedNamespace() {
        if (undisturbed() && !HelperProcess.mayHaveEnded(docker, failedWrites)) {
            return false;
        }
        Map<String, RuntimeException> open = new LinkedHashMap<>();
        for (String helper : failedWrites) {
            if (!undisturbed()) {
                return withdrawUnavailableNamespaces();
            }
            List<NatRuntime> closing = nats.values().stream()
                    .filter(nat -> nat.namespace != null && helper.equals(nat.namespace.id())).toList();
            closing.forEach(nat -> nat.applied = null);
            quarantine(helper, !closing.isEmpty(), open, true);
        }
        reportOpen(open);
        // One that took its guard runs, and so may one that could not be stopped.
        return withdrawUnavailableNamespaces() && unavailableNamespaces.containsAll(failedWrites);
    }

    /** Whether a command that fails says something about its helper: in a shutdown or an interrupted thread all fail. */
    private boolean undisturbed() {
        return !shuttingDown && !Thread.currentThread().isInterrupted();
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
            return namespaceStopped(docker.inspectContainerCmd(helper).exec());
        } catch (NotFoundException absent) {
            return true;
        }
    }

    private static boolean namespaceStopped(InspectContainerResponse inspection) {
        return inspection.getState() != null && Boolean.FALSE.equals(inspection.getState().getRunning());
    }

    private void forgetUnownedNamespaces() {
        unavailableNamespaces.removeIf(helper -> endpoints.values().stream()
                .noneMatch(value -> helper.equals(value.helper))
                && publicAddresses.values().stream().noneMatch(value -> helper.equals(value.namespace.id()))
                && nats.values().stream().noneMatch(value ->
                        value.namespace != null && helper.equals(value.namespace.id())));
        withdrawnNamespaces.retainAll(unavailableNamespaces);
    }

    private List<Endpoint> activeEndpoints() {
        return endpoints.values().stream().filter(endpoint -> !unavailableNamespaces.contains(endpoint.helper)).toList();
    }

    private List<NatRuntime> activeNats() {
        return nats.values().stream().filter(nat -> !nat.retiring && nat.namespace != null
                && !unavailableNamespaces.contains(nat.namespace.id())).toList();
    }

    /**
     * Plans every gateway first, then writes the changed ones side by side: each owns its namespace, and one that does
     * not take its routes is closed alone, as {@link #write} closes a namespace. With {@code arrivalsOnly} it writes
     * those without routes and returns whether that is all.
     */
    private boolean configureNats(boolean arrivalsOnly, PassReads reads, Map<String, RuntimeException> closed) {
        Map<NatRuntime, String> changed = new LinkedHashMap<>();
        boolean complete = true;
        for (NatRuntime nat : activeNats()) {
            String script = RequestScopes.callAs(nat.account, nat.region,
                    () -> planNat(nat, reads.topology(nat.account, nat.region)));
            if (!script.equals(nat.applied) && arrivalsOnly && nat.applied != null) {
                complete = false;
            } else if (!script.equals(nat.applied)) {
                changed.put(nat, script);
            }
        }
        changed.keySet().forEach(nat -> nat.applied = null);
        PolicyApplyBatch.run(changed.entrySet().stream().<Runnable>map(write -> () -> {
            NatRuntime nat = write.getKey();
            String helper = nat.namespace.id();
            long started = System.nanoTime();
            try {
                writeRoutes(helper, write.getValue());
            } catch (RuntimeException failure) {
                closeAlone(helper, "the NAT gateway at " + nat.privateIp, true, started, failure);
                closed.put(helper, failure);
            }
        }).toList(), routeWriteConcurrency());
        changed.forEach((nat, script) -> nat.applied = closed.containsKey(nat.namespace.id()) ? null : script);
        reportRouted(changed.keySet().stream().map(nat -> nat.namespace.id()).toList(), closed);
        return complete;
    }

    private String planNat(NatRuntime nat, Topology topology) {
        List<VpcRouteSelection.Entry> routes = routes(nat.vpc, nat.subnet, topology);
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
        return VpcRoutingCommands.nat(nat.publicIp, vpcCidr(nat.account, nat.region, nat.vpc), nat.privateDevice,
                nat.publicDevice, destinations);
    }

    /**
     * The NAT gateway that the namespace reaches every frontend through, if there is one: it then has one route to all
     * their addresses, and one that comes or goes changes nothing in it. The gateway has a route and a rule for each
     * and refuses all others, those of closed namespaces too. {@code null} where a frontend's address may lead
     * elsewhere, or the gateway does not have its own routes: each address then has its own route or refusal here.
     */
    private NatRuntime gatewayToFrontends(Endpoint endpoint, Topology topology) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        String vpc = identity.vpcId();
        if (endpoint.publicAddress != null || publicAddresses.containsKey(key(identity))
                || unreadable(vpc, endpoint.subnet, topology)) {
            return null;
        }
        Route route = VpcRouteSelection.onlyWayOut(FRONTEND_ADDRESSES, vpc, endpoint.subnet, topology.tables)
                .orElse(null);
        NatRuntime nat = VpcRouteSelection.nat(route, vpc, topology.nats).map(gateway -> nats.get(
                key(identity.accountId(), identity.region(), gateway.getNatGatewayId()))).orElse(null);
        if (nat == null || nat.retiring || nat.applied == null || nat.namespace == null || nat.transport == null
                || unavailableNamespaces.contains(nat.namespace.id()) || unreadable(nat.vpc, nat.subnet, topology)) {
            return null;
        }
        Route onward = VpcRouteSelection.onlyWayOut(FRONTEND_ADDRESSES, nat.vpc, nat.subnet, topology.tables)
                .orElse(null);
        return VpcRouteSelection.internet(onward, nat.vpc, topology.gateways) ? nat : null;
    }

    private EndpointPolicy planEndpoint(Endpoint endpoint, PassReads reads) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        String account = identity.accountId();
        String region = identity.region();
        String vpc = identity.vpcId();
        Topology topology = reads.topology(account, region);
        List<VpcRouteSelection.Entry> routes = routes(vpc, endpoint.subnet, topology);
        PublicAddress own = publicAddresses.get(key(account, region, identity.eniId()));
        if (own != null && own.transport == null) {
            // Its interface is still being made.
            own = null;
        }
        List<VpcRoutingCommands.Hop> hops = new ArrayList<>();
        List<String> denied = new ArrayList<>();
        NativePublicAddress nativeAddress = endpoint.publicAddress;
        NatRuntime toFrontends = gatewayToFrontends(endpoint, topology);
        if (toFrontends != null) {
            hops.add(new VpcRoutingCommands.Hop(FRONTEND_ADDRESSES.toString(), toFrontends.privateIp,
                    endpoint.privateDevice, false));
        }
        for (PublicAddress destination : toFrontends == null ? publicAddresses.values() : List.<PublicAddress>of()) {
            if (unavailableNamespaces.contains(destination.namespace.id())) {
                denied.add(destination.address);
                continue;
            }
            if (destination.transport == null || destination == own) {
                continue;
            }
            int previous = hops.size();
            addDestination(endpoint, topology, routes, own, destination.address, destination.transport, hops);
            if (hops.size() == previous && nativeAddress != null && nativeAddress.network().equals(publicNetwork)
                    && internet(destination.address, routes, vpc, topology)) {
                hops.add(new VpcRoutingCommands.Hop(destination.address, destination.transport,
                        nativeAddress.device(), false));
            }
            if (hops.size() == previous) {
                denied.add(destination.address);
            }
        }
        List<String> inbound = new ArrayList<>();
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
            } else if (own != null) {
                inbound.add(destination.address());
            }
        }
        List<VpcRoutingCommands.GatewayApi> gateway = List.of();
        if (awsApi.enabled()) {
            for (String apiAddress : awsApi.destinations()) {
                int previous = hops.size();
                if (awsApi.transport() != null && endpoint.publicAddress != null
                        && internet(apiAddress, routes, vpc, topology)) {
                    NativePublicAddress address = endpoint.publicAddress;
                    VpcAwsApiBridge.NetworkEndpoint api = reads.awsApi(address.apiNetwork());
                    hops.add(new VpcRoutingCommands.Hop(apiAddress, api.address(), address.apiDevice(), false));
                } else if (awsApi.transport() != null) {
                    addDestination(endpoint, topology, routes, null, apiAddress, awsApi.transport(), hops);
                }
                if (hops.size() == previous) {
                    denied.add(apiAddress);
                }
            }
            gateway = gatewayApi(endpoint, topology, reads);
            for (String service : VpcRouteSelection.GATEWAY_SERVICES) {
                String address = VpcRouteSelection.gatewayAddress(service);
                if (gateway.stream().noneMatch(route -> route.addresses().contains(address))) {
                    denied.add(address);
                }
            }
        }
        String returnDevice = own != null ? own.device : nativeAddress == null ? null : nativeAddress.device();
        if (returnDevice != null) {
            for (NatRuntime nat : activeNats()) {
                if (nat.transport != null && internet(nat.publicIp, routes, vpc, topology)) {
                    hops.add(new VpcRoutingCommands.Hop(nat.publicIp, nat.transport, returnDevice, true));
                    inbound.add(nat.publicIp);
                }
            }
        }
        List<VpcRoutingCommands.LocalRoute> local = localRoutes(routes, vpcCidr(account, region, vpc));
        VpcRoutingCommands.NativeApi directApi = null;
        if (nativeAddress != null && awsApi.enabled()
                && internet(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS, routes, vpc, topology)) {
            directApi = nativePublicApi(nativeAddress, reads);
        }
        List<VpcFrontendIngress> frontends = new ArrayList<>();
        if (own != null) {
            List<VpcFrontendIngress.Decision> decisions = VpcFrontendIngress.decisions(vpc, routes, topology.gateways);
            frontends.add(new VpcFrontendIngress(own.transport, own.device, own.listeners, decisions));
            if (own.externalTransport != null) {
                VpcFrontendIngress.Ipv6 ipv6 = own.externalIpv6 == null ? null : VpcFrontendIngress.Ipv6.fromRoutes(
                        own.externalIpv6, vpc, ipv6Routes(vpc, endpoint.subnet, topology),
                        topology.gateways, identity.ipv6InVpc() ? endpoint.privateDevice : null);
                frontends.add(new VpcFrontendIngress(own.externalTransport, own.externalDevice, own.listeners, decisions, ipv6));
            }
        }
        List<String> publicIngressDevices = nativeAddress == null ? List.of()
                : List.of(nativeAddress.device(), nativeAddress.nativeDevice());
        VpcPublicInstanceIngress instanceIngress = nativeAddress == null ? null : new VpcPublicInstanceIngress(
                nativeAddress.address(), identity.logicalAddress(), publicIngressDevices,
                VpcFrontendIngress.decisions(vpc, routes, topology.gateways));
        Map<String, String> translatedRoutes = Map.of();
        StringBuilder translations = new StringBuilder(VpcRoutingCommands.vpcSource(identity.logicalAddress(),
                identity.transportAddress(), endpoint.privateDevice));
        if (endpoint.publicAddress != null && endpoint.publicAddress.separateTransport()) {
            NativePublicAddress address = endpoint.publicAddress;
            translations.append(VpcRoutingCommands.publicInstanceSources(identity.logicalAddress(), address.address(),
                    publicIngressDevices, hops.stream().filter(hop -> address.device().equals(hop.device())
                            || address.apiDevice().equals(hop.device())).toList()));
        }
        if (nativeAddress != null) {
            translations.append(VpcRoutingCommands.nativePublicApi(identity.logicalAddress(), nativeAddress.address(),
                    directApi));
        }
        if (endpoint.gatewayDevice != null) {
            translatedRoutes = VpcRoutingCommands.gatewayRoutes(identity.logicalAddress(), endpoint.gatewayDevice, gateway);
            translations.append(VpcRoutingCommands.gatewayApi(identity.logicalAddress(), identity.transportAddress(),
                    endpoint.gatewayDevice, gateway));
        }
        String script = VpcRoutingCommands.endpointWithFrontends(identity.logicalAddress(), endpoint.privateDevice,
                local, hops, denied, endpoint.resolvers, identity.controlConnections(),
                identity.instanceMetadataAllowed(), own == null ? null : own.device, inbound,
                identity.controlListeners(), directApi, frontends, instanceIngress,
                ipv6Destinations(endpoint, topology, reads), attachedInterfaces(endpoint, reads),
                closedDevices.getOrDefault(endpoint.helper, ClosedDevices.NONE), translatedRoutes,
                translations.toString(), guestIpv6(endpoint, topology, reads));
        return script.equals(endpoint.applied) ? null : new EndpointPolicy(endpoint, script);
    }

    /**
     * What the namespace may send IPv6 to: its VPC's blocks, and from a guest with IPv6 the nodes of dual-stack load
     * balancers. On AWS such a node has an address of its subnet's block. A guest in the same VPC needs no gateway to
     * it: "If the VPC has both IPv4 and IPV6 addresses, there is a local route for IPv4 and a local route for IPv6"
     * (https://docs.aws.amazon.com/vpc/latest/userguide/RouteTables.html). One in another VPC needs its subnet's route
     * to an internet gateway.
     */
    private List<String> ipv6Destinations(Endpoint endpoint, Topology topology, PassReads reads) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        String region = identity.region();
        String vpc = identity.vpcId();
        if (unreadable(vpc, endpoint.subnet, topology)) {
            return List.of();
        }
        List<String> local = reads.ipv6Blocks(identity.accountId(), region, vpc).local();
        if (!identity.ipv6InVpc()) {
            return local;
        }
        return Stream.concat(local.stream(), ipv6Nodes(endpoint, topology).stream().sorted()).toList();
    }

    private List<String> ipv6Nodes(Endpoint endpoint, Topology topology) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        String vpc = identity.vpcId();
        Map<String, Route> routes = ipv6Routes(vpc, endpoint.subnet, topology);
        List<String> nodes = new ArrayList<>();
        publicAddresses.forEach((key, node) -> {
            String address = node.externalIpv6;
            Endpoint owner = endpoints.get(key);
            if (address != null && owner != null && identity.hasIpv6PathTo(owner.identity) && !unavailableNamespaces.contains(node.namespace.id())
                    && (identity.sameVpc(owner.identity) || VpcFrontendIngress.Ipv6.reaches(address, vpc, routes,
                            topology.gateways, topology.egressOnly))) {
                nodes.add(address + "/128");
            }
        });
        return nodes;
    }

    /**
     * Null for a namespace without IPv6 in its VPC, and for a load balancer's node, which has its listeners' rules. A
     * guest that goes on without IPv6 after a restart may still hold its address, and the router carries its block for
     * the VPC's other guests: it gets no way beyond its VPC.
     */
    private VpcGuestIpv6Routes guestIpv6(Endpoint endpoint, Topology topology, PassReads reads) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        if (identity.ipv6InDns() || !identity.ipv6InVpc() && !mayStillHoldIpv6(identity)) {
            return null;
        }
        String region = identity.region();
        String vpc = identity.vpcId();
        Ipv6Blocks blocks = reads.ipv6Blocks(identity.accountId(), region, vpc);
        if (!identity.ipv6InVpc()) {
            return new VpcGuestIpv6Routes(endpoint.privateDevice, blocks.local(), List.of(), List.of(), List.of(),
                    Map.of());
        }
        List<String> within = ipv6Nodes(endpoint, topology);
        List<String> own = new ArrayList<>();
        Set<String> shared = reads.sharedIpv6Blocks();
        List<String> closed = new ArrayList<>(shared);
        publicAddresses.forEach((key, node) -> {
            if (node.externalIpv6 == null) {
                return;
            }
            String address = node.externalIpv6 + "/128";
            Endpoint owner = endpoints.get(key);
            // The rest of Docker's range, for the nodes out of reach and those to come. Any other range is closed already.
            if (VpcIpv6Blocks.globalUnicast(node.externalIpv6)) {
                closed.add(node.externalIpv6Range == null ? address : node.externalIpv6Range);
            }
            if (within.contains(address) && owner != null && identity.sameVpc(owner.identity)) {
                own.add(address);
            }
        });
        return new VpcGuestIpv6Routes(endpoint.privateDevice, blocks.local(),
                blocks.internet().stream().filter(block -> !shared.contains(block)).toList(),
                own.stream().sorted().toList(), closed.stream().distinct().sorted().toList(),
                VpcGuestIpv6Routes.ways(vpc, ipv6Routes(vpc, endpoint.subnet, topology), topology.gateways,
                        topology.egressOnly));
    }

    /** An EC2 guest, as the instance metadata is for these alone, whose interface has IPv6 addresses. */
    private boolean mayStillHoldIpv6(SecurityGroupNftCompiler.Endpoint identity) {
        return config.services().ec2().guestIpv6() && identity.instanceMetadataAllowed()
                && !identity.logicalIpv6Addresses().isEmpty();
    }

    /** The routes in the order given, each allowed only where it keeps its destination in the VPC. */
    private static List<VpcRoutingCommands.LocalRoute> localRoutes(List<VpcRouteSelection.Entry> routes, Cidr4 vpcCidr) {
        return routes.stream().map(route -> new VpcRoutingCommands.LocalRoute(route.destination(),
                VpcRouteSelection.local(route.route()) && vpcCidr.contains(route.destination()))).toList();
    }

    /** The attached interfaces' devices, which carry IPv4 alone, each with the routes of its own subnet. */
    private List<VpcRoutingCommands.AttachedInterface> attachedInterfaces(Endpoint endpoint, PassReads reads) {
        return endpoint.attached.values().stream().sorted(Comparator.comparing(AttachedInterface::device)).map(each -> {
            SecurityGroupNftCompiler.Endpoint identity = each.identity();
            String account = identity.accountId();
            String region = identity.region();
            return RequestScopes.callAs(account, region, () -> new VpcRoutingCommands.AttachedInterface(each.device(),
                    localRoutes(routes(identity.vpcId(), each.subnet(), reads.topology(account, region)),
                            vpcCidr(account, region, identity.vpcId()))));
        }).toList();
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
     * The addresses of the Interface endpoints that serve every client in this VPC now, by private DNS name. Read
     * without the routing monitor, because DNS asks per query; empty when routing is off or the topology cannot be
     * read.
     */
    public Map<String, List<String>> interfaceEndpoints(String account, String region, String vpc) {
        if (!enabled() || !awsApi.enabled()) {
            return Map.of();
        }
        try {
            Map<String, List<String>> addresses = new LinkedHashMap<>();
            RequestScopes.callAs(account, region, () -> VpcRouteSelection.interfaceEndpoints(region, vpc,
                    ec2.describeVpcEndpoints(region, List.of(), Map.of())))
                    .forEach((name, endpoint) -> addresses.put(name, VpcRouteSelection.addresses(endpoint)));
            return addresses;
        } catch (RuntimeException failure) {
            LOG.debugv("Interface endpoints unavailable for {0}: {1}", vpc, failure.getMessage());
            return Map.of();
        }
    }

    /**
     * A VPC endpoint carries the calls to its service to the public API backend without an internet route. The
     * caller reaches that backend over its own Docker transport, so the backend must be a member of it.
     */
    private List<VpcRoutingCommands.GatewayApi> gatewayApi(Endpoint endpoint, Topology topology, PassReads reads) {
        SecurityGroupNftCompiler.Endpoint identity = endpoint.identity;
        if (unreadable(identity.vpcId(), endpoint.subnet, topology)) {
            return List.of();
        }
        Set<String> services = VpcRouteSelection.gatewayServices(identity.region(), identity.vpcId(),
                endpoint.subnet, topology.tables, topology.vpcEndpoints);
        List<List<String>> destinations = new ArrayList<>(services.stream().sorted()
                .map(service -> List.of(VpcRouteSelection.gatewayAddress(service))).toList());
        List<String> interfaces = VpcRouteSelection.interfaceEndpoints(identity.region(), identity.vpcId(),
                topology.vpcEndpoints).values().stream()
                .flatMap(each -> VpcRouteSelection.addresses(each).stream()).distinct().sorted().toList();
        if (!interfaces.isEmpty()) {
            destinations.add(interfaces);
        }
        String transport = identity.transportAddress();
        if (destinations.isEmpty() || transport == null || transport.contains(":")
                || transport.equals(identity.logicalAddress())) {
            return List.of();
        }
        EmulatorConfig.VpcRoutingConfig routing = config.network().vpcRouting();
        String upstream = routing.publicAwsApiUpstreamHost().map(VpcRouteSelection::ipv4).orElse(null);
        String emulator = emulatorBackend();
        String httpAddress = upstream != null ? upstream : emulator;
        int httpPort = upstream != null ? routing.publicAwsApiUpstreamHttpPort()
                : reachable == null ? 0 : reachable.port();
        String httpsAddress = routing.publicAwsApiNativeHttps() ? emulator : httpAddress;
        int httpsPort = routing.publicAwsApiNativeHttps() ? config.tls().httpsPort()
                : upstream != null ? routing.publicAwsApiUpstreamHttpsPort() : httpPort;
        if (endpoint.transportNetwork == null) {
            List<ContainerNetwork> attachments = docker.inspectContainerCmd(endpoint.helper).exec()
                    .getNetworkSettings().getNetworks().values().stream()
                    .filter(network -> transport.equals(network.getIpAddress())).toList();
            endpoint.transportNetwork = attachments.size() != 1 ? null : attachments.getFirst().getNetworkID();
        }
        Map<String, Network.ContainerNetworkConfig> members = endpoint.transportNetwork == null ? null
                : reads.members(endpoint.transportNetwork);
        if (members == null) {
            endpoint.transportNetwork = null;
        }
        for (String backend : new String[]{httpAddress, httpsAddress}) {
            if (backend == null || backend.equals(transport) || members == null || members.values().stream()
                    .map(Network.ContainerNetworkConfig::getIpv4Address)
                    .noneMatch(value -> value != null && value.startsWith(backend + "/"))) {
                LOG.warnv("A VPC endpoint serves subnet {0} but the public API backend is not on ENI {1}''s"
                        + " transport bridge; its services stay unrouted", endpoint.subnet, identity.eniId());
                return List.of();
            }
        }
        if (endpoint.gatewayDevice == null) {
            endpoint.gatewayDevice = deviceFor(endpoint.helper, transport);
        }
        return destinations.stream().map(addresses -> new VpcRoutingCommands.GatewayApi(
                addresses, httpAddress, httpPort, httpsAddress, httpsPort)).toList();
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

    private VpcRoutingCommands.NativeApi nativePublicApi(NativePublicAddress own, PassReads reads) {
        EmulatorConfig.VpcRoutingConfig routing = config.network().vpcRouting();
        String upstream = routing.publicAwsApiUpstreamHost().orElse(null);
        if (routing.publicAwsApiNativeHttps() || upstream == null) {
            return null;
        }
        String networkName = containers.resolveDockerNetwork(Optional.empty()).orElse(null);
        if (networkName == null) {
            return null;
        }
        Network network = reads.network(networkName);
        if (!"bridge".equals(network.getDriver()) || !network.getId().equals(own.addressNetwork())) {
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
        if (matches != 1 || address.equals(own.address())) {
            throw new IllegalStateException("Native public API upstream must identify one distinct bridge endpoint");
        }
        return new VpcRoutingCommands.NativeApi(address, routing.publicAwsApiUpstreamHttpPort(),
                routing.publicAwsApiUpstreamHttpsPort(), own.nativeDevice());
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
                && internet(address, routes(nat.vpc, nat.subnet, topology), nat.vpc, topology)) {
            hops.add(new VpcRoutingCommands.Hop(address, nat.privateIp, endpoint.privateDevice, false));
        } else if (own != null && VpcRouteSelection.internet(route, identity.vpcId(), topology.gateways)) {
            hops.add(new VpcRoutingCommands.Hop(address, transport, own.device, false));
        }
    }

    private void configureAwsApi(PassReads reads) {
        if (!awsApi.enabled()) {
            return;
        }
        if (nats.isEmpty() && activeEndpoints().stream().noneMatch(endpoint -> endpoint.publicAddress != null)) {
            awsApi.retire();
            return;
        }
        awsApi.ensure(publicNetwork());
        List<VpcRoutingCommands.Hop> apiCallers =
                publicApiCallers(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS, reads);
        List<VpcRoutingCommands.Hop> albCallers = awsApi.publicAlbHttps()
                ? publicApiCallers(EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS, reads) : List.of();
        awsApi.configure(apiCallers, albCallers);
    }

    private List<VpcRoutingCommands.Hop> publicApiCallers(String destination, PassReads reads) {
        List<VpcRoutingCommands.Hop> callers = new ArrayList<>();
        for (NatRuntime nat : activeNats()) {
            if (nat.transport != null) {
                RequestScopes.runAs(nat.account, nat.region, () -> {
                    Topology topology = reads.topology(nat.account, nat.region);
                    if (internet(destination,
                            routes(nat.vpc, nat.subnet, topology), nat.vpc, topology)) {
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
                    Topology topology = reads.topology(identity.accountId(), identity.region());
                    if (internet(destination,
                            routes(identity.vpcId(), endpoint.subnet, topology),
                            identity.vpcId(), topology)) {
                        VpcAwsApiBridge.NetworkEndpoint api = reads.awsApi(address.apiNetwork());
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

    /** The IPv4 routes of the subnet, none where they are {@link #unreadable}. */
    private List<VpcRouteSelection.Entry> routes(String vpc, String subnet, Topology topology) {
        if (unreadable(vpc, subnet, topology)) {
            return List.of();
        }
        List<VpcRouteSelection.Entry> routes = VpcRouteSelection.entries(vpc, subnet, topology.tables,
                topology.prefixLists::get);
        routes.forEach(entry -> warnIfUndecided(subnet, entry.destination(), entry.route()));
        return routes;
    }

    /** The IPv6 routes of the subnet by their blocks, none where they are {@link #unreadable}. */
    private Map<String, Route> ipv6Routes(String vpc, String subnet, Topology topology) {
        if (unreadable(vpc, subnet, topology)) {
            return Map.of();
        }
        Map<String, Route> routes = VpcRouteSelection.ipv6(VpcRouteSelection.subnetRoutes(vpc, subnet, topology.tables),
                topology.prefixLists::get);
        routes.forEach((block, route) -> warnIfUndecided(subnet, block, route));
        return routes;
    }

    private void warnIfUndecided(String subnet, Object block, Route route) {
        if (VpcRouteSelection.undecided(route) && warnedRoutes.add(subnet + " " + block)) {
            LOG.warnv("The route table of subnet {0} leads {1} to more than one target, of which AWS takes one at"
                    + " random. Floci follows none of them.", subnet, block);
        }
    }

    /**
     * Whether nobody knows where the routes of the subnet lead. Nothing that routes decide leaves it then until they
     * can be read. Every other subnet keeps its own routes.
     */
    private boolean unreadable(String vpc, String subnet, Topology topology) {
        Optional<String> reason = topology.unreadable.computeIfAbsent(vpc + "/" + subnet, ignored ->
                VpcRouteSelection.unreadable(vpc, subnet, topology.tables, topology.prefixLists::get));
        reason.filter(why -> warnedRoutes.add(subnet + " " + why)).ifPresent(why -> LOG.warnv("Floci follows no route"
                + " of subnet {0} for now: {1}.", subnet, why));
        return reason.isPresent();
    }

    private boolean internet(String destination, List<VpcRouteSelection.Entry> routes, String vpc, Topology topology) {
        return VpcRouteSelection.internet(VpcRouteSelection.to(destination, routes).orElse(null), vpc, topology.gateways);
    }

    private Topology topology(String region) {
        List<RouteTable> tables = ec2.describeRouteTables(region, List.of(), Map.of());
        Map<String, List<String>> prefixLists = new HashMap<>();
        tables.stream().flatMap(table -> table.getRoutes().stream()).map(Route::getDestinationPrefixListId)
                .filter(Objects::nonNull).distinct().forEach(id -> ec2.blocksOfRoutedPrefixList(region, id)
                        .ifPresent(blocks -> prefixLists.put(id, blocks)));
        return new Topology(tables, prefixLists, new ConcurrentHashMap<>(),
                ec2.natGatewaysAsStored(region),
                ec2.describeInternetGateways(region, List.of(), Map.of()),
                ec2.describeEgressOnlyInternetGateways(region, List.of(), Map.of()),
                ec2.describeVpcEndpoints(region, List.of(), Map.of()));
    }

    /** The VPC's associated IPv6 CIDR blocks, which its local route covers; none for an IPv4-only VPC. */
    private Ipv6Blocks ipv6Blocks(String region, String vpc) {
        if (!config.services().ec2().guestIpv6()) {
            return new Ipv6Blocks(List.of(), List.of());
        }
        List<VpcIpv6CidrBlockAssociation> associated = ec2.describeVpcs(region, List.of(vpc), Map.of()).stream()
                .flatMap(found -> found.getIpv6CidrBlockAssociationSet().stream())
                .filter(association -> "associated".equals(association.getIpv6CidrBlockState()))
                .filter(association -> association.getIpv6CidrBlock() != null
                        && association.getIpv6CidrBlock().contains(":")).toList();
        return new Ipv6Blocks(canonicalBlocks(associated.stream()),
                canonicalBlocks(associated.stream().filter(VpcIpv6Blocks::onTheInternet)));
    }

    private static List<String> canonicalBlocks(Stream<VpcIpv6CidrBlockAssociation> associations) {
        return associations.map(VpcIpv6Blocks::block).distinct().sorted().toList();
    }

    private Cidr4 vpcCidr(String account, String region, String vpc) {
        return VpcRouteSelection.cidr(vpcs.effectiveVpcCidr(account, region, vpc)
                .orElseThrow(() -> new IllegalStateException("Native VPC has no packet network")));
    }

    /**
     * The instance's addresses live in the helper's namespace, outside Docker's address management, so Docker
     * would happily give the transport network a range that contains one and then fail the attachment with an
     * opaque error. Refuse that here, naming both.
     */
    private void rejectTransportOverlap(String transportNetwork, SecurityGroupNftCompiler.Endpoint endpoint) {
        Network network = docker.inspectNetworkCmd().withNetworkId(transportNetwork).exec();
        if (network == null || network.getIpam() == null || network.getIpam().getConfig() == null) {
            return;
        }
        List<String> addresses = new ArrayList<>();
        addresses.add(endpoint.logicalAddress());
        if (endpoint.additionalTransportAddresses() != null) {
            addresses.addAll(endpoint.additionalTransportAddresses());
        }
        for (Network.Ipam.Config ipam : network.getIpam().getConfig()) {
            Optional<Cidr4> range = Cidr4.parse(ipam.getSubnet());
            for (String address : addresses) {
                Optional<Cidr4> host = Cidr4.parse(address + "/32");
                if (range.isPresent() && host.isPresent() && range.get().overlaps(host.get())) {
                    throw new IllegalStateException("The public transport network " + range.get()
                            + " contains the instance address " + address
                            + "; remove the transport network so it is recreated on a free range");
                }
            }
        }
    }

    private String publicNetwork() {
        if (publicNetwork != null) {
            return publicNetwork;
        }
        String name = ContainerStorageHelper.resourceName(config, COMPONENT, null, "network");
        try {
            Network existing = docker.inspectNetworkCmd().withNetworkId(name).exec();
            if (!FlociOwnership.owns(config, existing.getLabels())
                    || !COMPONENT.equals(existing.getLabels().get(ContainerStorageHelper.COMPONENT_LABEL))
                    || Boolean.TRUE.equals(existing.getInternal())
                    || existing.getOptions() == null
                    || !"false".equals(existing.getOptions().get("com.docker.network.bridge.enable_ip_masquerade"))) {
                throw new IllegalStateException("Public transport name belongs to a different network");
            }
            publicNetwork = existing.getId();
            LOG.infov("Reusing the public transport network {0} on {1}", name, ipamSubnets(existing));
        } catch (NotFoundException absent) {
            // Docker's internal bridge drops packets whose native public source or destination
            // is outside its transport subnet. Namespace filters and explicit routes own isolation.
            publicNetwork = createPublicNetwork(name);
        }
        return publicNetwork;
    }

    /**
     * Creates the transport network on a range reserved for benchmarking (RFC 2544), which no VPC is expected
     * to use. Left to Docker's default pools, the network can land on 172.31.0.0/16 once the daemon holds many
     * networks, which is the default VPC's range and holds instance addresses programmed in helper namespaces.
     * Two reserved ranges exist, so a third Floci on one Docker daemon, or a host that routes the reserved space,
     * falls back to Docker's choice with a warning; the attachment then refuses an overlapping network by name.
     * Only IPv4 addresses are checked: the transport network has no IPv6 range.
     */
    private String createPublicNetwork(String name) {
        DockerException firstRefusal = null;
        for (String subnet : TRANSPORT_SUBNETS) {
            try {
                return createPublicNetwork(name, subnet);
            } catch (DockerException unavailable) {
                if (firstRefusal == null) {
                    firstRefusal = unavailable;
                }
                LOG.warnv("Could not create the public transport network on {0}: {1}", subnet, unavailable.getMessage());
            }
        }
        LOG.warnv("No reserved range is free for the public transport network; using Docker''s choice (first refusal: {0})",
                firstRefusal == null ? "none" : firstRefusal.getMessage());
        return createPublicNetwork(name, null);
    }

    /** One create call; a null {@code subnet} leaves the range to Docker. */
    private String createPublicNetwork(String name, String subnet) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        labels.putAll(FlociOwnership.labels(config, Map.of(ContainerStorageHelper.SERVICE_LABEL, "ec2")));
        CreateNetworkCmd create = docker.createNetworkCmd().withName(name).withInternal(false)
                .withOptions(Map.of("com.docker.network.bridge.enable_ip_masquerade", "false"))
                .withLabels(ContainerStorageHelper.CONTAINER_LABEL_ALIASES.withLegacyAliases(labels));
        if (subnet != null) {
            create.withIpam(new Network.Ipam().withConfig(new Network.Ipam.Config().withSubnet(subnet)));
        }
        String id = create.exec().getId();
        // Docker chose the range when none was asked for, so name the one it assigned.
        List<String> assigned = subnet != null ? List.of(subnet)
                : ipamSubnets(docker.inspectNetworkCmd().withNetworkId(id).exec());
        LOG.infov("Created the public transport network {0} on {1}", name, assigned);
        return id;
    }

    private static List<String> ipamSubnets(Network network) {
        if (network.getIpam() == null || network.getIpam().getConfig() == null) {
            return List.of();
        }
        return network.getIpam().getConfig().stream().map(Network.Ipam.Config::getSubnet).toList();
    }

    private String allocateFrontendAddress() {
        Set<String> allocated = publicAddresses.values().stream().map(address -> address.address)
                .collect(Collectors.toSet());
        for (int host = 1; host <= 254; host++) {
            String candidate = FRONTEND_ADDRESSES.addressAt(host).orElseThrow();
            if (!allocated.contains(candidate)) {
                return candidate;
            }
        }
        throw new AwsException("TooManyLoadBalancers", "The managed public IPv4 address pool is exhausted.", 400);
    }

    private String networkAddress(String helper, String network) {
        return networkAddress(docker.inspectContainerCmd(helper).exec(), network);
    }

    private static String networkAddress(InspectContainerResponse inspection, String network) {
        return inspection.getNetworkSettings().getNetworks().values().stream()
                .filter(value -> network.equals(value.getNetworkID())).map(ContainerNetwork::getIpAddress)
                .filter(value -> value != null && !value.isBlank()).findFirst()
                .orElseThrow(() -> new IllegalStateException("Public transport attachment has no address"));
    }

    private String deviceFor(String helper, String address) {
        return deviceFor(addresses(helper), address);
    }

    private JsonNode addresses(String helper) {
        return addresses(helper, ContainerExec.run(docker, helper, new String[]{"ip", "-j", "-4", "address"}, 10));
    }

    /** The namespace's devices and their addresses, as {@code ip -j address} prints them. */
    private JsonNode addresses(String helper, ContainerExec.Result result) {
        result.throwIfTimedOut(helper);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot inspect namespace addresses: " + result.summary());
        }
        try {
            return mapper.readTree(result.stdout());
        } catch (JacksonException failure) {
            throw new IllegalStateException("Cannot decode namespace addresses", failure);
        }
    }

    private static String deviceFor(JsonNode devices, String address) {
        String literal = VpcRouteSelection.ipv4(address);
        List<String> matches = new ArrayList<>();
        for (JsonNode device : devices) {
            for (JsonNode value : device.path("addr_info")) {
                if (literal.equals(value.path("local").asString())) {
                    matches.add(VpcRoutingCommands.device(device.path("ifname").asString()));
                }
            }
        }
        if (matches.size() != 1) {
            throw new IllegalStateException("Native address is absent or ambiguous inside its namespace: " + literal);
        }
        return matches.getFirst();
    }

    private NetworkNamespaceLease namespace(String helper) {
        InspectContainerResponse inspection = docker.inspectContainerCmd(helper).exec();
        return new NetworkNamespaceLease(helper, inspection.getName());
    }

    private void retireNat(NatRuntime runtime) {
        runtime.retiring = true;
        if (runtime.namespace != null) {
            if (running(runtime.namespace.id())) {
                close(runtime.namespace.id(), VpcRoutingCommands.natGuard());
            }
            runtime.applied = null;
            removeNatNamespace(runtime.namespace);
        }
        // The native owner releases the address only after this retirement succeeds.
    }

    private void removeNatNamespace(NetworkNamespaceLease namespace) {
        namespace.requireUnused(docker);
        // Docker would delete them in the queue in which it attaches those of whatever starts meanwhile.
        NamespaceLinks.delete(docker, namespace.id());
        lifecycle.removeIfExistsStrict(namespace.id());
        scripts.removed(namespace.id());
    }

    /**
     * Removes what a Floci that was killed left of this gateway, which has no runtime: its container still holds the
     * private address. Only the labels decide, never the address: a container that names another owner, state directory
     * or gateway stays, and the gateway then fails to start as long as that one holds its address.
     */
    private void removeLeftoverNats(String account, String region, String id) {
        for (Container left : FlociOwnership.listContainers(config, docker,
                ContainerStorageHelper.resourceIdentityLabels(NAT_SERVICE, id, account, region))) {
            if (FlociOwnership.ofAnotherState(config, left.getLabels())) {
                continue;
            }
            LOG.infov("Removing container {0}, which an earlier run left of NAT gateway {1}", left.getId(), id);
            removeNatNamespace(new NetworkNamespaceLease(left.getId(), left.getNames()[0]));
        }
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

    /** Closes the namespace, or stops one that cannot be closed; {@code open} receives it if neither works. */
    private void quarantine(String helper, boolean nat, Map<String, RuntimeException> open) {
        quarantine(helper, nat, open, false);
    }

    /**
     * As above. With {@code ended} the helper has probably ended, and is not stopped once the pass is disturbed.
     *
     * @return whether it took its guard
     */
    private boolean quarantine(String helper, boolean nat, Map<String, RuntimeException> open, boolean ended) {
        // The guard also closes the interfaces of this namespace that had their routes.
        endpoints.values().stream().filter(endpoint -> helper.equals(endpoint.helper))
                .forEach(endpoint -> endpoint.applied = null);
        try {
            close(helper, nat ? VpcRoutingCommands.natGuard() : VpcRoutingCommands.endpointGuard());
            return true;
        } catch (RuntimeException guardFailure) {
            if (ended && !undisturbed()) {
                open.put(helper, guardFailure);
                return false;
            }
            LOG.debugv(guardFailure, "Could not install the guard of VPC namespace {0}; stopping it", helper);
            try {
                docker.stopContainerCmd(helper).withTimeout(0).exec();
                reportStop(helper, guardFailure.getMessage());
            } catch (NotFoundException | NotModifiedException gone) {
                LOG.debugv("VPC namespace {0} ended by itself", helper);
            } catch (RuntimeException stopFailure) {
                LOG.debugv(stopFailure, "Could not stop VPC namespace {0}", helper);
                open.put(helper, stopFailure);
            }
            return false;
        }
    }

    private void reportStop(String helper, String reason) {
        if (!undisturbed() || draining) {
            return;
        }
        for (Map.Entry<String, NatRuntime> gateway : nats.entrySet()) {
            NatRuntime runtime = gateway.getValue();
            if (runtime.namespace != null && helper.equals(runtime.namespace.id())) {
                String key = gateway.getKey();
                replacements.stopped(key, "NAT gateway " + key.substring(key.lastIndexOf('/') + 1) + " at "
                        + runtime.privateIp, helper, reason, () -> replaceNat(key, runtime));
                return;
            }
        }
        endpoints.values().stream().filter(endpoint -> helper.equals(endpoint.helper)).findFirst()
                .ifPresent(endpoint -> stops.accept(
                        new StoppedHelper(helper, endpoint.identity.eniId(), reason)));
    }

    /**
     * Makes the gateway of a stopped namespace again, if it is still declared and routes lead to it. The stopped
     * namespace goes first, as it holds the gateway's private address.
     */
    private boolean replaceNat(String key, NatRuntime stopped) {
        synchronized (this) {
            NatRuntime current = nats.get(key);
            if (draining || deletingNats.contains(key) || current != null && current != stopped) {
                return false;
            }
        }
        if (nats.containsKey(key)) {
            removeNatNamespace(stopped.namespace);
            synchronized (this) {
                nats.remove(key, stopped);
                forgetUnownedNamespaces();
            }
        }
        makeRoutedNats(List.of(stopped.vpc));
        try {
            reconcile();
        } catch (ClosedNamespaceException closed) {
            LOG.debugv("The pass for the new NAT gateway {0} left others closed: {1}", key, closed.getMessage());
        }
        return nats.containsKey(key);
    }

    /** One error for all of them: when Docker does not answer, that is every namespace, for the same reason. */
    private static void reportOpen(Map<String, RuntimeException> open) {
        if (!open.isEmpty()) {
            LOG.errorv(open.values().iterator().next(),
                    "Could not quarantine {0} VPC namespace(s): {1}. The first failure follows",
                    open.size(), String.join(", ", open.keySet()));
        }
    }

    /** {@link #run} for the routes that a pass writes. */
    private void writeRoutes(String helper, String script) {
        try {
            run(helper, script, routeSeconds);
        } catch (RuntimeException failure) {
            failedWrites.add(helper);
            throw failure;
        }
    }

    private void run(String helper, String script) {
        run(helper, script, 20);
    }

    private void run(String helper, String script, int timeoutSeconds) {
        requireDone(helper, scripts.run(helper, script, timeoutSeconds), timeoutSeconds);
    }

    /** {@link #run} for a guard, which also shuts out what a former Floci had asked for in the helper. */
    private void close(String helper, String guard) {
        requireDone(helper, scripts.close(helper, guard, 20), 20);
    }

    private static void requireDone(String helper, ContainerExec.Result result, int timeoutSeconds) {
        if (result.timedOut()) {
            throw new UnendedCommandException(helper, timeoutSeconds);
        }
        if (result.exitCode() != 0) {
            throw new RoutingCommandException(result.summary());
        }
    }

    private void removeEmptyPublicNetwork() {
        if (publicNetwork == null || !nats.isEmpty() || !natStarts.isEmpty() || !publicAddresses.isEmpty()
                || hasPublicInstances() || joiningInstances > 0) {
            return;
        }
        awsApi.retire();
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

    /** Without the monitor, which the pass this ends still holds. */
    @Override
    public void beginShutdown() {
        shuttingDown = true;
        othersAsked.release();
    }

    @Override
    public synchronized void beginTeardown() {
        draining = true;
        othersAsked.release();
        publishPublicInstances();
    }

    @Override
    public void stopManagedContainers() {
        beginTeardown();
        // No start is admitted any more. Those admitted need the monitor to end, and are then retired with the others.
        List<NatStart> starts;
        synchronized (this) {
            starts = List.copyOf(natStarts.values());
        }
        starts.forEach(start -> start.ended.join());
        retireManagedContainers();
    }

    private synchronized void retireManagedContainers() {
        // Nobody waits for the departures among them, and their addresses keep the public network.
        makeWaitingChanges();
        // Each NAT owns its namespace, so only their Docker calls run together; the map stays with this thread.
        Set<String> retired = ConcurrentHashMap.newKeySet();
        ContainerTeardowns.stopEach(List.copyOf(nats.entrySet()), entry -> {
            try {
                retireNat(entry.getValue());
                retired.add(entry.getKey());
            } catch (RuntimeException failure) {
                LOG.errorv(failure, "NAT namespace remains reserved during shutdown: {0}", entry.getKey());
            }
        }, "Could not retire every NAT namespace");
        nats.keySet().removeAll(retired);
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
        // Nobody waits for the departures among them.
        makeWaitingChanges();
        removeEmptyPublicNetwork();
        if (!endpoints.isEmpty() || !nats.isEmpty() || !natStarts.isEmpty() || !publicAddresses.isEmpty()
                || publicNetwork != null) {
            throw new IllegalStateException("VPC packet resources have not finished retirement");
        }
        unavailableNamespaces.clear();
        withdrawnNamespaces.clear();
        deletingNats.clear();
        warnedRoutes.clear();
    }

    @Override
    public synchronized void afterReset() {
        draining = false;
        publishPublicInstances();
    }

    /** After the firewall, which removes the namespaces that are routed here and then gives up their routes. */
    @Override
    public int purgeOrder() {
        return 3;
    }

    @Override
    public void purgeAccount(String accountId) {
        String prefix = accountId + "/";
        Set<String> gateways = new LinkedHashSet<>();
        synchronized (this) {
            gateways.addAll(nats.keySet());
            gateways.addAll(natStarts.keySet());
        }
        gateways.removeIf(key -> !key.startsWith(prefix));
        AccountPurgeable.purgeEach(gateways, key -> {
            String[] gateway = key.split("/", 3);
            prepareNatDeletion(accountId, gateway[1], gateway[2]);
            natDeleted(accountId, gateway[1], gateway[2]);
        });
        releaseInterfacesOf(prefix);
    }

    /** Gives up the routes and public addresses of an account's interfaces, none of whose namespaces may be left. */
    private synchronized void releaseInterfacesOf(String prefix) {
        Set<String> left = new LinkedHashSet<>(endpoints.keySet());
        left.addAll(publicAddresses.keySet());
        left.removeIf(key -> !key.startsWith(prefix));
        for (String key : left) {
            Endpoint endpoint = endpoints.get(key);
            if (endpoint != null && exists(endpoint.helper)) {
                throw new IllegalStateException("The namespace of " + key + " is still there");
            }
        }
        if (!left.isEmpty()) {
            share(new Departure(() -> List.copyOf(left)));
        }
    }

    private void requireRunning() {
        if (shuttingDown) {
            throw new IllegalStateException("VPC packet routing is shutting down");
        }
    }

    private void requireActive() {
        if (draining) {
            throw new IllegalStateException("VPC packet routing is shutting down or resetting");
        }
    }

    private String owner() {
        return ContainerStorageHelper.ownerIdentity(config);
    }

    private String key(SecurityGroupNftCompiler.Endpoint identity) {
        return key(identity.accountId(), identity.region(), identity.eniId());
    }

    private String key(String account, String region, String id) {
        return account + "/" + region + "/" + id;
    }

    private static final class InvalidPublicInterfaceException extends IllegalStateException {
        private InvalidPublicInterfaceException() {
            super("Native public API caller lost its unique public interface");
        }
    }

    private static final class UnavailableNamespaceException extends IllegalStateException {
        private UnavailableNamespaceException() {
            super("A native public routing namespace is stopped");
        }
    }

    /** The VPCs that {@code helpers}' namespaces have an interface in. */
    private Set<String> vpcsOf(Set<String> helpers) {
        Set<String> vpcs = new HashSet<>();
        for (Endpoint endpoint : activeEndpoints()) {
            if (helpers.contains(endpoint.helper)) {
                vpcs.add(endpoint.identity.vpcId());
                endpoint.attached.values().forEach(attached -> vpcs.add(attached.identity().vpcId()));
            }
        }
        activeNats().stream().filter(nat -> helpers.contains(nat.namespace.id())).forEach(nat -> vpcs.add(nat.vpc));
        return vpcs;
    }

    /**
     * Namespaces did not take the routes of a pass and are closed. All others have theirs, and a pass that nobody waits
     * for tries the closed ones again.
     */
    public static final class ClosedNamespaceException extends IllegalStateException {
        private final Set<String> vpcIds;
        private final Set<String> helpers;

        public ClosedNamespaceException(Map<String, RuntimeException> closed, Set<String> vpcIds) {
            super("VPC namespaces that did not take their routes are closed: " + String.join(", ", closed.keySet())
                    + ": " + closed.values().iterator().next().getMessage(), closed.values().iterator().next());
            this.vpcIds = Set.copyOf(vpcIds);
            this.helpers = Set.copyOf(closed.keySet());
        }

        private boolean isAnyOf(Set<String> changed) {
            return changed.stream().anyMatch(helpers::contains);
        }

        /** Whether one of the closed namespaces has an interface in one of {@code changed}. */
        public boolean isIn(Collection<String> changed) {
            return changed.stream().anyMatch(vpcId -> vpcId == null || vpcIds.contains(vpcId));
        }
    }

    private static final class RoutingCommandException extends IllegalStateException {
        private RoutingCommandException(String summary) {
            super("Cannot reconcile native VPC routing: " + summary);
        }
    }

    /** The command goes on in the helper until the next one there ends it, see {@link HelperScripts}. */
    private static final class UnendedCommandException extends IllegalStateException {
        private UnendedCommandException(String helper, int seconds) {
            super("Command in " + helper + " did not end within " + seconds + " s");
        }
    }

    /**
     * {@code prefixLists} are the blocks of those that a route names and an account has, {@code unreadable} the answers
     * of {@link #unreadable} so far.
     */
    private record Topology(List<RouteTable> tables, Map<String, List<String>> prefixLists,
                            Map<String, Optional<String>> unreadable,
                            List<NatGateway> nats, List<InternetGateway> gateways,
                            List<EgressOnlyInternetGateway> egressOnly, List<VpcEndpoint> vpcEndpoints) {}

    /** A VPC's IPv6 blocks, and those of them that a gateway carries to the internet. */
    private record Ipv6Blocks(List<String> local, List<String> internet) {}

    /**
     * What one pass reads, each once however many namespaces ask for it: the EC2 topology of an account in a Region,
     * a VPC's IPv6 blocks, and the members of a Docker network. The namespaces of a fleet share one transport network,
     * whose description lists every container on it, so reading it for each of them made a pass quadratic while it held
     * this monitor. A change made while a pass runs is left to the next one, as it already was for the namespaces
     * planned before it. The plans of a pass read it side by side.
     */
    private final class PassReads {
        private final Map<String, Topology> topologies = new ConcurrentHashMap<>();
        private final Map<String, Set<String>> sharedIpv6Blocks = new ConcurrentHashMap<>();
        private final Map<String, Ipv6Blocks> ipv6Blocks = new ConcurrentHashMap<>();
        private final Map<String, Optional<Map<String, Network.ContainerNetworkConfig>>> members =
                new ConcurrentHashMap<>();
        private final Map<String, Network> networks = new ConcurrentHashMap<>();
        private final Map<String, VpcAwsApiBridge.NetworkEndpoint> awsApis = new ConcurrentHashMap<>();

        /** The caller runs as {@code account} in {@code region}. */
        Topology topology(String account, String region) {
            return topologies.computeIfAbsent(account + "/" + region,
                    ignored -> VpcRoutingManager.this.topology(region));
        }

        /** The caller runs as {@code account} in {@code region}. */
        Ipv6Blocks ipv6Blocks(String account, String region, String vpc) {
            return ipv6Blocks.computeIfAbsent(key(account, region, vpc),
                    ignored -> VpcRoutingManager.this.ipv6Blocks(region, vpc));
        }

        /** The IPv6 blocks that more than one VPC has, of every account and Region. */
        Set<String> sharedIpv6Blocks() {
            return sharedIpv6Blocks.computeIfAbsent("", ignored -> VpcIpv6Blocks.of(ec2.ipv6BlocksOfEachVpc()).shared());
        }

        /** The network of this name, which every instance with a public address asks for. */
        Network network(String name) {
            return networks.computeIfAbsent(name, ignored -> docker.inspectNetworkCmd().withNetworkId(name).exec());
        }

        /** Where the public API bridge is on this network; the instances with a public address mostly share one. */
        VpcAwsApiBridge.NetworkEndpoint awsApi(String network) {
            return awsApis.computeIfAbsent(network, awsApi::onNetwork);
        }

        /** Null for a network that is gone, which leaves the namespaces that were on it, and no others, unrouted. */
        Map<String, Network.ContainerNetworkConfig> members(String network) {
            // An Optional, so that a network Docker reports without members is asked for once, too.
            return members.computeIfAbsent(network, ignored -> {
                try {
                    return Optional.ofNullable(
                            docker.inspectNetworkCmd().withNetworkId(network).exec().getContainers());
                } catch (NotFoundException gone) {
                    LOG.warnv("Docker network {0} of a VPC namespace is gone: {1}", network, gone.getMessage());
                    return Optional.empty();
                }
            }).orElse(null);
        }
    }

    /** Counts work in progress, for one that lets it go first. */
    private static final class InProgress {
        private int count;

        void during(Runnable work) {
            synchronized (this) {
                count++;
            }
            try {
                work.run();
            } finally {
                synchronized (this) {
                    count--;
                    notifyAll();
                }
            }
        }

        /** Returns once there is none, and after {@code nanos} in any case. */
        synchronized void awaitNone(long nanos) {
            long deadline = System.nanoTime() + nanos;
            try {
                for (long left = nanos; count > 0 && left > 0; left = deadline - System.nanoTime()) {
                    TimeUnit.NANOSECONDS.timedWait(this, left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record EndpointPolicy(Endpoint endpoint, String script) {}

    private record Arrival(String key, Endpoint endpoint) {}

    private record NativePublicAddress(String address, String network, String device, String transport,
                                       boolean separateTransport, String apiNetwork, String apiDevice,
                                       String nativeDevice, String addressNetwork, List<String> attachments) {}

    /** An interface of another VPC whose device a routed namespace holds, attached while its instance ran. */
    private record AttachedInterface(SecurityGroupNftCompiler.Endpoint identity, String subnet, String device) {}

    private static final class Endpoint {
        final SecurityGroupNftCompiler.Endpoint identity;
        final String subnet;
        final String helper;
        final List<String> resolvers;
        String privateDevice;
        String applied;
        NativePublicAddress publicAddress;
        /** The transport device once a Gateway endpoint routed it; its rules are then always rewritten. */
        String gatewayDevice;
        /** The Docker network of the transport address, which the helper keeps for as long as the network is there. */
        String transportNetwork;
        /** By interface id. Read without the monitor by {@link #isIn}. */
        final Map<String, AttachedInterface> attached = new ConcurrentHashMap<>();

        Endpoint(SecurityGroupNftCompiler.Endpoint identity, String subnet, String helper,
                 String privateDevice, List<String> resolvers) {
            this.identity = identity;
            this.subnet = subnet;
            this.helper = helper;
            this.privateDevice = privateDevice;
            this.resolvers = resolvers;
        }

        /** Whether the namespace has an interface in the VPC. */
        boolean isIn(String vpc) {
            return vpc.equals(identity.vpcId())
                    || attached.values().stream().anyMatch(each -> vpc.equals(each.identity().vpcId()));
        }
    }

    private record External(String device, String ipv6Range) {
        static final External NONE = new External(null, null);
    }

    private static final class PublicAddress {
        final String address;
        final NetworkNamespaceLease namespace;
        volatile String transport;
        String device;
        volatile String externalTransport;
        String externalDevice;
        volatile String dnsTransport;
        volatile String externalIpv6;
        /** The IPv6 range of the Docker network that address is on. */
        volatile String externalIpv6Range;
        volatile Set<Integer> listeners = Set.of();

        PublicAddress(String address, NetworkNamespaceLease namespace) {
            this.address = address;
            this.namespace = namespace;
        }

        boolean publishes(FrontendListeners wanted) {
            return dnsTransport != null && listeners.equals(wanted.ports())
                    && Objects.equals(externalTransport, wanted.externalTransport())
                    && Objects.equals(externalIpv6, wanted.externalIpv6());
        }
    }

    /** One gateway whose namespace is being made; {@link #ended} completes once that has succeeded or failed. */
    private static final class NatStart {
        final NatRuntime runtime;
        final CompletableFuture<Void> ended = new CompletableFuture<>();

        NatStart(NatRuntime runtime) {
            this.runtime = runtime;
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
        /** Whether every namespace with a public address has had its way back to the gateway. */
        boolean answered;
        /** Set with the monitor held or by the gateway's own start, which reads it without. */
        volatile boolean retiring;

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
