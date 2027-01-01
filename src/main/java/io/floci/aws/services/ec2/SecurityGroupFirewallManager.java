package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SweepWorker;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.NetworkNamespaceLease;
import io.floci.aws.core.common.docker.TransientDockerFailure;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.ClosedDevices;
import io.floci.aws.services.ec2.net.NamespaceDevices;
import io.floci.aws.services.ec2.net.NamespaceLinks;
import io.floci.aws.services.ec2.net.StartTimes;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager.StoppedHelper;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerRetry;
import io.floci.core.docker.LabelAliases;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

/** Owns the protected namespace and the Floci-only nftables table for each managed ENI. */
@ApplicationScoped
public class SecurityGroupFirewallManager
        implements ContainerTeardown, DnsClientVpcSource, WorkloadSecurityGroups, Resettable, AccountPurgeable {

    /**
     * The directory under the persistent path that holds a record per helper. A reset keeps it, since a helper without
     * its record counts as one that may still have a writer.
     */
    public static final String POLICY_WRITERS_DIRECTORY = "security-group-writers";

    private static final Logger LOG = Logger.getLogger(SecurityGroupFirewallManager.class);
    private static final int MIN_NAMESPACE_SETUP_TIMEOUT_SECONDS = 10;
    private static final String PROTECTED_HELPER_PREFIX = "sg";
    private static final String SHARED_HELPER_PREFIX = "netns";
    private final DockerClient dockerClient;
    private final PolicyWriterJournal policyWriters;
    private static final String POLICY_WRITER =
            "f=/tmp/floci-sg.nft; printf %s \"$@\" | base64 -d | gunzip >$f && exec nft -f $f";
    /** Linux takes at most 128 KiB in one argument of a command, and 2 MiB in all of them. */
    private static final int MAX_ARGUMENT = 100_000;
    static final int MAX_PACKED_POLICY = 1_900_000;
    private static final int SEND_ATTEMPTS = 6;
    private static final long SEND_BACKOFF_MS = 500;
    /** Never reuse a namespace whose remote policy writer has no proven terminal result. */
    private final Set<String> uncertainPolicyWriters = ConcurrentHashMap.newKeySet();
    /** The helpers in which the last failed write of the pass that runs now failed. Used with the monitor held. */
    private Set<String> failedWrites = Set.of();
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final EmbeddedDnsServer embeddedDnsServer;
    // Written under this monitor; concurrent so emulatorRoute can read a current identity without it.
    private final Map<String, ProtectedEndpoint> endpoints = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> pendingHelperCleanup = new HashMap<>();
    private final Set<String> requestedHelperCleanup = new HashSet<>();
    /** Those that have asked for a removal and still work on it. */
    private final Set<Retirement> retirements = ConcurrentHashMap.newKeySet();
    private final Map<String, CompletableFuture<Void>> helperRemovalsInProgress = new HashMap<>();
    private final List<Consumer<String>> beforeHelperRemoval = new CopyOnWriteArrayList<>();
    private final List<Predicate<StoppedHelper>> onHelperStop = new CopyOnWriteArrayList<>();
    private final ConcurrentMap<String, DnsOrigin> dnsOrigins = new ConcurrentHashMap<>();
    /** Every address of each admitted endpoint, for {@link #emulatorRoute}; read without the monitor. */
    private final ConcurrentMap<String, Set<DnsOrigin>> routeOrigins = new ConcurrentHashMap<>();
    private final AtomicBoolean emulatorOriginRefreshQueued = new AtomicBoolean();
    private boolean peerPoliciesNeedRefresh;
    /** Whether the process is shutting down, not resetting ({@link #beginShutdown}). */
    private volatile boolean shuttingDown;
    /** Whether {@link #stopManagedContainers} is making the shutdown's one refresh, guarded by this monitor. */
    private boolean lastRefresh;
    /** The last policy pass did not finish, so a namespace may hold an old policy or none: any rule change runs one. */
    private volatile boolean policiesUnsettled;
    /** What each admitted helper's nftables table currently enforces, recorded only after it installed. */
    private final Map<String, Applied> applied = new HashMap<>();
    /** Rule changes that no pass has installed yet. Added to without the monitor. */
    private final Queue<RuleChange> waitingRules = new ConcurrentLinkedQueue<>();
    /**
     * The registrations that the last complete pass found, by identity: each of them and all that were there with it
     * enforce their complete policies toward each other. Replaced, never changed, so it is read without the monitor.
     */
    private volatile Set<DnsOrigin> admittedOnce = Set.of();
    /** Each namespace's {@link PeerView} while one pass plans, built once; null outside a pass. */
    private Map<ProtectedEndpoint, PeerView> passViews;
    /** The endpoints for AWS services in each VPC, read once in a pass. */
    private Map<ClientVpc, List<SecurityGroupNftCompiler.ServiceEndpoint>> passEndpoints;
    /**
     * Hot-attached interfaces, by the primary interface whose protected namespace holds their devices. Written under
     * this monitor; concurrent so {@link #enforcesAny} can read it without.
     */
    private final Map<String, Map<String, AttachedPolicy>> attachedDevices = new ConcurrentHashMap<>();
    /** Devices detached since their namespace's policy last installed; that policy's next install flushes them. */
    private final Map<String, Set<SecurityGroupNftCompiler.AttachedDevice>> retiredDevices = new HashMap<>();
    /** By helper, the devices of its namespace that no interface's policy holds, if it has any. */
    private final Map<String, UnnamedDevices> unnamedDevices = new HashMap<>();
    /** The endpoint of every registration that entered {@link #register} and has not left it, for {@link #enforcesAny}. */
    private final Map<Arrival, SecurityGroupNftCompiler.Endpoint> registering = new ConcurrentHashMap<>();
    /** Registrations that entered {@link #register} and have not installed their own policy yet. */
    private final AtomicInteger arriving = new AtomicInteger();
    /** Retirements queued for ownership capture or namespace quarantine. */
    private final AtomicInteger retiring = new AtomicInteger();
    private RetirementRefresh retirementRefresh;
    /** Cleared when a refresh begins to read, so a change made before it asks for one is always in one. */
    private final AtomicBoolean peerRefreshScheduled = new AtomicBoolean();
    private long peerRefreshFailures;
    private RuntimeException lastPeerRefreshFailure;
    /** What all policy passes took so far, so that a registration can tell them from its waiting. */
    private long policyPassNanos;
    private Arrival currentArrival;
    /**
     * How often a policy pass goes over all namespaces before it gives up and quarantines them. It ends once a round changes
     * nothing, and a launch needs three. A rule change edits its group at once, also while a pass runs, and only then waits
     * for a pass of its own, so each one can add a round.
     */
    private static final int MAX_ROUNDS = 20;
    /**
     * So many rounds of a pass let rule changes in between their writes. A caller that is answered can change its rules
     * again, which the next round finds, so a pass that always gave way might never end. Later rounds let callers wait.
     */
    private static final int ROUNDS_THAT_GIVE_WAY = 3;
    /** A registration burst waits at most this long for its own policies before peers refresh. */
    private static final long COALESCE_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long ADMISSION_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(5);
    private final Executor peerRefresh;
    @Inject
    Instance<VpcRoutingManager> vpcRouting;
    /** Null in unit tests, whose callers give every prefix list. */
    @Inject
    Instance<Ec2Service> ec2;
    @Inject
    Instance<EmulatorOriginSource> emulatorOriginSources;
    /** Null in unit tests, which model Floci in a container. */
    @Inject
    ContainerDetector containerDetector;
    /** Null in unit tests, which fall back to the embedded DNS address as Floci's only address. */
    @Inject
    CurrentContainerNetworkResolver currentContainer;
    private final Map<String, List<SecurityGroupNftCompiler.EmulatorOrigin>> lastEmulatorOrigins =
            new ConcurrentHashMap<>();
    private volatile List<SelfAddress> lastSelfAddresses = List.of();
    /**
     * Caller cleanup reserved for its exact owner, guarded by this monitor. Owners, such as ECS
     * tasks, are compared by identity; the completed set relies on their identity equality too.
     */
    private final Map<Object, OwnedCleanup> ownerCleanups = new IdentityHashMap<>();
    private final Map<Object, Boolean> completedOwnerCleanups = new WeakHashMap<>();
    /** Held while a continuation runs, after its owner's monitor, so reset can drain one in progress. */
    private final ReentrantLock ownerCleanupExecution = new ReentrantLock();
    private boolean ownerCleanupPaused;
    private final SweepWorker dnsOriginObserver = new SweepWorker(
            "protected-namespace-dns", true, 1, false, ignored -> retireDnsOrigins());

    @Inject
    public SecurityGroupFirewallManager(DockerClient dockerClient, ContainerBuilder containerBuilder,
                                        ContainerLifecycleManager lifecycleManager, EmulatorConfig config,
                                        EmbeddedDnsServer embeddedDnsServer) {
        this(dockerClient, containerBuilder, lifecycleManager, config, embeddedDnsServer, new PolicyWriterJournal(config));
    }

    SecurityGroupFirewallManager(DockerClient dockerClient, ContainerBuilder containerBuilder,
                                 ContainerLifecycleManager lifecycleManager, EmulatorConfig config,
                                 EmbeddedDnsServer embeddedDnsServer, PolicyWriterJournal policyWriters) {
        this(dockerClient, containerBuilder, lifecycleManager, config, embeddedDnsServer, policyWriters,
                task -> Thread.ofVirtual().name("security-group-peer-refresh").start(task));
    }

    SecurityGroupFirewallManager(DockerClient dockerClient, ContainerBuilder containerBuilder,
                                 ContainerLifecycleManager lifecycleManager, EmulatorConfig config,
                                 EmbeddedDnsServer embeddedDnsServer, PolicyWriterJournal policyWriters,
                                 Executor peerRefresh) {
        this.dockerClient = dockerClient;
        this.peerRefresh = peerRefresh;
        this.policyWriters = policyWriters;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.embeddedDnsServer = embeddedDnsServer;
    }

    public boolean enabled() {
        return config.network().securityGroupEnforcement().enabled();
    }

    /** Resolve the caller only from addresses actually attached to an admitted namespace. */
    @Override
    public Optional<ClientVpc> vpcForClient(String clientAddress) {
        if (clientAddress == null || clientAddress.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(dnsOrigins.get(clientAddress)).map(DnsOrigin::vpc);
    }

    @Override
    public Optional<String> availabilityZoneForClient(String clientAddress) {
        DnsOrigin origin = clientAddress == null ? null : dnsOrigins.get(clientAddress);
        if (origin == null || ec2 == null || ec2.isUnsatisfied()) {
            return Optional.empty();
        }
        ClientVpc vpc = origin.vpc();
        return RequestScopes.callAs(vpc.accountId(), vpc.region(), () -> ec2.get()
                .describeNetworkInterfaces(vpc.accountId(), vpc.region(), List.of(origin.eniId()), Map.of())
                .networkInterfaces().stream().map(NetworkInterface::getAvailabilityZone).filter(Objects::nonNull)
                .findFirst());
    }

    @Override
    public Optional<DnsAnswer> controlDependency(String name, int type, String clientAddress) {
        DnsOrigin origin = clientAddress == null ? null : dnsOrigins.get(clientAddress);
        ProtectedEndpoint current = origin == null ? null : endpoints.get(origin.eniId());
        if (current == null || current.dnsOrigin() != origin || name == null) {
            return Optional.empty();
        }
        SecurityGroupNftCompiler.ControlConnection connection =
                current.endpoint().nativePeerDependencies().get(name.toLowerCase(Locale.ROOT));
        if (connection == null || !current.endpoint().controlConnections().contains(connection)) {
            return Optional.empty();
        }
        return Optional.of(type == 1 ? DnsAnswer.records(List.of(connection.address()), 5) : DnsAnswer.noData());
    }

    /** A workload in a protected namespace, by an address of the namespace's that Floci sees its connections from. */
    @Override
    public Optional<SecurityGroupPolicy.Peer> peerAt(String address, VpcNetworkOwner vpc) {
        DnsOrigin origin = address == null ? null : dnsOrigins.get(address);
        ProtectedEndpoint current = origin == null ? null : endpoints.get(origin.eniId());
        // A VPC shared with the workload's account is its owner's, so the VPC's ID alone tells it.
        return current == null || current.dnsOrigin() != origin || !origin.vpc().vpcId().equals(vpc.vpcId())
                ? Optional.empty() : Optional.of(current.endpoint().peer());
    }

    /** VPC routing programs the namespaces admitted here and no others. */
    @Override
    public boolean hasVpcRoutes(String clientAddress) {
        return vpcRouting == null || vpcRouting.isUnsatisfied() || !vpcRouting.get().enabled()
                || dnsOrigins.containsKey(clientAddress);
    }

    @Override
    public Set<String> gatewayEndpointServices(String clientAddress) {
        DnsOrigin origin = clientAddress == null ? null : dnsOrigins.get(clientAddress);
        ProtectedEndpoint current = origin == null ? null : endpoints.get(origin.eniId());
        if (current == null || current.dnsOrigin() != origin || vpcRouting == null || vpcRouting.isUnsatisfied()) {
            return Set.of();
        }
        ClientVpc vpc = origin.vpc();
        return vpcRouting.get().gatewayEndpointServices(vpc.accountId(), vpc.region(), vpc.vpcId(), origin.eniId());
    }

    @Override
    public Map<String, List<String>> interfaceEndpoints(String clientAddress) {
        DnsOrigin origin = clientAddress == null ? null : dnsOrigins.get(clientAddress);
        ProtectedEndpoint current = origin == null ? null : endpoints.get(origin.eniId());
        if (current == null || current.dnsOrigin() != origin || vpcRouting == null || vpcRouting.isUnsatisfied()) {
            return Map.of();
        }
        ClientVpc vpc = origin.vpc();
        return vpcRouting.get().interfaceEndpoints(vpc.accountId(), vpc.region(), vpc.vpcId());
    }

    /**
     * Marks the coming teardown as the process shutdown. From here a retirement costs only its own namespace, and no
     * policy is written, nor a namespace created or admitted: every peer is being retired as well, so refreshing all
     * of them for each one, under this monitor, made the shutdown of a few hundred workloads take minutes. No address
     * is handed on meanwhile, because nothing new is launched.
     */
    @Override
    public void beginShutdown() {
        shuttingDown = true;
        if (enabled()) {
            peerRefresh.execute(this::wakeAdmissions);
        }
    }

    /** Lets admissions still waiting for their peers give up now, not when their own timeout expires. */
    private synchronized void wakeAdmissions() {
        notifyAll();
    }

    /** After every service has retired its own workloads. */
    @Override
    public int teardownOrder() {
        return 90;
    }

    /**
     * On the process shutdown, tries once more to remove each helper whose removal failed, then refreshes the policies
     * of the workloads that stay, such as a stopped persistent instance or a node EKS keeps running, once for all the
     * retirements before it. A reset, whose retirements each refreshed their peers, needs neither.
     */
    @Override
    public void stopManagedContainers() {
        if (!shuttingDown || !enabled()) {
            return;
        }
        retryRequestedHelperCleanup();
        synchronized (this) {
            if (!peerPoliciesNeedRefresh || endpoints.isEmpty()) {
                return;
            }
            lastRefresh = true;
            try {
                reconcileAll();
                peerPoliciesNeedRefresh = false;
            } catch (RuntimeException failure) {
                // What stays admits only addresses nothing holds any more, and the next start installs its policies.
                LOG.warnv(failure, "Could not refresh the security-group policies of the workloads that stay");
            } finally {
                lastRefresh = false;
            }
        }
    }

    /** Whether the caller, which holds the monitor, leaves its policy work to {@link #stopManagedContainers}. */
    private boolean leftToShutdown() {
        if (!shuttingDown || lastRefresh) {
            return false;
        }
        peerPoliciesNeedRefresh = true;
        return true;
    }

    /** Ends a refresh the shutdown overtook at its next helper, so its monitor is free for the retirements. */
    private void requireRefreshing() {
        if (shuttingDown && !lastRefresh) {
            throw new IllegalStateException("The shutdown overtook a security-group policy refresh");
        }
    }

    private void requireRunning() {
        if (shuttingDown) {
            throw new IllegalStateException("Security-group enforcement is shutting down");
        }
    }

    void startDnsOriginObserver(@Observes StartupEvent event) {
        if (enabled()) {
            dnsOriginObserver.start();
        }
    }

    @PreDestroy
    void stopDnsOriginObserver() {
        dnsOriginObserver.stop();
        dnsOrigins.clear();
        routeOrigins.clear();
        lastEmulatorOrigins.clear();
    }

    /** Observe Docker outside the firewall monitor; never inspect a container on a DNS query. */
    void retireDnsOrigins() {
        if (shuttingDown) {
            return;
        }
        try {
            observeDnsOrigins();
        } finally {
            try {
                retryRequestedHelperCleanup();
            } finally {
                retryOwnerCleanups();
            }
        }
    }

    private void observeDnsOrigins() {
        Map<String, DnsOrigin> observed = Map.copyOf(dnsOrigins);
        if (observed.isEmpty()) {
            retireEndpoints(List.of());
            return;
        }
        Map<String, Set<String>> liveAddresses = new HashMap<>();
        Map<String, Set<String>> liveNetworks = new HashMap<>();
        List<String> helperIds = observed.values().stream().map(DnsOrigin::helperId).distinct().toList();
        for (Container container : dockerClient.listContainersCmd().withShowAll(true).withIdFilter(helperIds).exec()) {
            if ("running".equals(container.getState()) && container.getNetworkSettings() != null
                    && container.getNetworkSettings().getNetworks() != null) {
                Set<String> addresses = new HashSet<>();
                container.getNetworkSettings().getNetworks().values().stream()
                        .flatMap(network -> Stream.of(network.getIpAddress(), network.getGlobalIPv6Address()))
                        .filter(address -> address != null && !address.isBlank()).forEach(addresses::add);
                liveAddresses.put(container.getId(), addresses);
                liveNetworks.put(container.getId(), container.getNetworkSettings().getNetworks().keySet());
            }
        }
        List<DnsOrigin> retired = new ArrayList<>();
        observed.forEach((address, origin) -> {
            if (!liveAddresses.getOrDefault(origin.helperId(), Set.of()).contains(address)
                    || origin.nativeNetwork() != null
                    && !liveNetworks.getOrDefault(origin.helperId(), Set.of()).contains(origin.nativeNetwork())) {
                // A new registration may already own this address; retire only the observed identity.
                dnsOrigins.computeIfPresent(address, (key, current) -> {
                    if (current != origin) {
                        return current;
                    }
                    retired.add(origin);
                    return null;
                });
            }
        });
        retired.forEach(this::removeDnsOrigin);
        retireEndpoints(retired);
    }

    private synchronized void retireEndpoints(List<DnsOrigin> retired) {
        List<String> helpers = new ArrayList<>();
        for (DnsOrigin origin : retired) {
            ProtectedEndpoint current = endpoints.get(origin.eniId());
            if (current != null && current.dnsOrigin() == origin) {
                removeDnsOrigin(current);
                endpoints.remove(origin.eniId());
                pendingHelperCleanup.computeIfAbsent(origin.eniId(), ignored -> new HashSet<>())
                        .add(current.helperId());
                peerPoliciesNeedRefresh = true;
                helpers.add(current.helperId());
            } else if (pendingHelperCleanup.getOrDefault(origin.eniId(), Set.of()).contains(origin.helperId())
                    && !helperRemovalsInProgress.containsKey(origin.helperId())
                    && endpoints.values().stream()
                    .noneMatch(endpoint -> endpoint.helperId().equals(origin.helperId()))) {
                // A replacement leaves its old helper pending. An owner's cleanup must not be replayed.
                helpers.add(origin.helperId());
            }
        }
        RuntimeException failure = null;
        try {
            quarantineAll(helpers);
        } catch (RuntimeException quarantineFailure) {
            failure = quarantineFailure;
        }
        // Retry peer cleanup even when namespace retirement failed or the last DNS origin is gone.
        try {
            reconcileRetirements();
        } catch (RuntimeException refreshFailure) {
            if (failure == null) {
                failure = refreshFailure;
            } else {
                failure.addSuppressed(refreshFailure);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * The observer retries removals an owning service requested but Docker has not completed. One whose retirement still
     * runs is that one's: it takes the namespace out of its peers' policies and routes first, all of its helpers in one
     * routing pass. The observer would ask for another pass, and the retirement would wait for that one, too. A process
     * that shuts down takes those as well: it may end before the retirement does.
     */
    private void retryRequestedHelperCleanup() {
        Set<String> helpers;
        synchronized (this) {
            helpers = Set.copyOf(requestedHelperCleanup);
        }
        for (String helper : helpers) {
            synchronized (this) {
                if (helperRemovalsInProgress.containsKey(helper) || !shuttingDown
                        && retirements.stream().anyMatch(retirement -> retirement.helpers.contains(helper))) {
                    continue;
                }
            }
            try {
                removeRequestedHelper(helper);
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not remove retired security-group helper {0}; retaining cleanup", helper);
            }
        }
    }

    /** Removes a retired batch's helpers, a few at once; each is attempted, and the failures are thrown together. */
    private void removeRequestedHelpers(Set<String> helpers) {
        if (helpers.size() == 1) {
            removeRequestedHelper(helpers.iterator().next());
            return;
        }
        Set<String> withdrawn = new HashSet<>();
        if (!helpers.isEmpty() && vpcRouting != null && !vpcRouting.isUnsatisfied()) {
            try {
                withdrawn.addAll(vpcRouting.get().prepareNamespaceRemovals(helpers));
            } catch (RuntimeException failure) {
                // Each removal then prepares its own helper and reports what keeps failing.
                LOG.debugv(failure, "Could not withdraw the routes of {0} retiring namespaces together",
                        helpers.size());
            }
        }
        ContainerTeardowns.stopEach(List.copyOf(helpers),
                helper -> removeRequestedHelper(helper, withdrawn.contains(helper)),
                "Could not remove every retired security-group helper");
    }

    /**
     * Has {@code action} take away, before a helper is removed, what leads to it from elsewhere: Docker may give its
     * addresses to another container then.
     */
    public void beforeHelperRemoval(Consumer<String> action) {
        beforeHelperRemoval.add(action);
    }

    /**
     * Tells {@code owner} of each helper that Floci stops because it takes no rules, of its security groups or its
     * routes. An owner that answers true makes another one. It is asked with a monitor held, so it may not wait.
     */
    public void onHelperStop(Predicate<StoppedHelper> owner) {
        onHelperStop.add(owner);
    }

    private void stopped(StoppedHelper stopped) {
        if (onHelperStop.stream().anyMatch(owner -> owner.test(stopped))) {
            return;
        }
        // What shares its network keeps a namespace without interfaces, also when the helper is started again.
        LOG.warnv("Stopped network helper {0} of network interface {1}, which did not take its rules: {2}. What shares"
                + " its network has none until it is stopped and started again, or another one takes its place",
                stopped.helper(), stopped.interfaceId(), stopped.reason());
    }

    private void removeRequestedHelper(String helper) {
        removeRequestedHelper(helper, false);
    }

    /**
     * Removes a requested helper outside the monitor; a concurrent caller joins the removal in progress. One whose
     * routes are {@code routesWithdrawn} already does not wait for a routing pass again.
     */
    private void removeRequestedHelper(String helper, boolean routesWithdrawn) {
        CompletableFuture<Void> removal;
        boolean startRemoval;
        synchronized (this) {
            if (!requestedHelperCleanup.contains(helper)) {
                return;
            }
            removal = helperRemovalsInProgress.get(helper);
            startRemoval = removal == null;
            if (startRemoval) {
                removal = new CompletableFuture<>();
                helperRemovalsInProgress.put(helper, removal);
            }
        }
        if (!startRemoval) {
            try {
                removal.join();
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) {
                    throw cause;
                }
                throw new IllegalStateException("Security-group helper removal failed", failure.getCause());
            }
            return;
        }
        try {
            for (Consumer<String> action : beforeHelperRemoval) {
                try {
                    action.accept(helper);
                } catch (RuntimeException failure) {
                    LOG.warnv(failure, "Something may still lead to retired security-group helper {0}", helper);
                }
            }
            boolean withdrawn = routesWithdrawn || vpcRouting == null || vpcRouting.isUnsatisfied()
                    || vpcRouting.get().prepareNamespaceRemoval(helper);
            if (withdrawn || shuttingDown) {
                isolateForRemoval(helper);
            }
            // Of any other one Docker deletes the interfaces as it stops it. A routing pass that still writes to it
            // then finds it gone, and not a namespace that runs without them.
            lifecycleManager.removeIfExistsStrict(helper);
            synchronized (this) {
                // Wait for policy batches and observer quarantine to release their writer leases.
                policyWriters.forget(helper);
                uncertainPolicyWriters.remove(helper);
                forgetHelperCleanup(helper);
                // Registration also forgets pending state; only a strict removal proves absence.
                ownerCleanups.values().forEach(cleanup -> cleanup.remainingHelpers.remove(helper));
            }
            removal.complete(null);
        } catch (RuntimeException | Error failure) {
            removal.completeExceptionally(failure);
            throw failure;
        } finally {
            synchronized (this) {
                helperRemovalsInProgress.remove(helper, removal);
            }
        }
    }

    /**
     * Cuts a namespace off before its helper goes, by deleting its interfaces inside it. Docker would delete them in
     * the one queue in which it attaches those of whatever starts meanwhile, which then waits behind each of them. In
     * a shutdown this stands in place of the quarantine and the peer refresh that a retirement makes otherwise, so one
     * whose interfaces could not be deleted, such as a stopped one, is quarantined then.
     */
    private void isolateForRemoval(String helper) {
        if (NamespaceLinks.delete(dockerClient, helper) || !shuttingDown) {
            return;
        }
        synchronized (this) {
            quarantine(helper);
        }
    }

    private void forgetHelperCleanup(String helper) {
        requestedHelperCleanup.remove(helper);
        pendingHelperCleanup.values().forEach(helpers -> helpers.remove(helper));
        pendingHelperCleanup.values().removeIf(Set::isEmpty);
    }

    private void removeDnsOrigin(ProtectedEndpoint protectedEndpoint) {
        removeDnsOrigin(protectedEndpoint.dnsOrigin());
    }

    private void removeDnsOrigin(DnsOrigin origin) {
        origin.transportAddresses().forEach(transport ->
                dnsOrigins.computeIfPresent(transport,
                        (address, current) -> current == origin ? null : current));
        removeRouteOrigin(origin);
    }

    private void addRouteOrigin(DnsOrigin origin) {
        origin.routeAddresses().forEach(address -> routeOrigins.merge(address, Set.of(origin), (holders, added) -> {
            Set<DnsOrigin> merged = new HashSet<>(holders);
            merged.addAll(added);
            return Set.copyOf(merged);
        }));
    }

    private void removeRouteOrigin(DnsOrigin origin) {
        origin.routeAddresses().forEach(routed -> routeOrigins.computeIfPresent(routed, (address, holders) -> {
            Set<DnsOrigin> remaining = new HashSet<>(holders);
            remaining.removeIf(holder -> holder == origin);
            return remaining.isEmpty() ? null : Set.copyOf(remaining);
        }));
    }

    /**
     * The address Floci dials for a load balancer in the given VPC to reach {@code address}. With
     * isolated VPC address spaces a protected endpoint of that VPC is reached at its transport address
     * on Floci's main network, since its private address lives only inside its namespace; otherwise
     * the address named is dialled, as Floci joins the VPC network. An address that only protected
     * endpoints of other VPCs or accounts hold, or any protected address when {@code vpcId} is null,
     * gives null: no load balancer reaches them on AWS. Any other address is returned unchanged.
     */
    public String emulatorRoute(String accountId, String region, String vpcId, String address) {
        return emulatorRoute(accountId, region, vpcId, address, -1, null);
    }

    /**
     * As {@link #emulatorRoute(String, String, String, String)}, and a protected endpoint is also
     * refused (null) unless its ingress admits tcp {@code port} from a peer in {@code originGroups},
     * the dialling load balancer's own security groups, at the address Floci sends from. The firewall's
     * rule admits Floci's shared address for every such load balancer of the VPC, so this decides per
     * load balancer, as AWS does. {@code originGroups} null skips the check.
     */
    public String emulatorRoute(String accountId, String region, String vpcId, String address,
                                int port, Set<String> originGroups) {
        String canonical = canonicalAddress(address);
        Set<DnsOrigin> holders = canonical == null ? null : routeOrigins.get(canonical);
        if (holders == null || holders.isEmpty()) {
            return address;
        }
        if (vpcId == null) {
            // A target group or load balancer outside any VPC reaches no protected endpoint.
            return null;
        }
        ClientVpc vpc = new ClientVpc(accountId, region, vpcId);
        Optional<DnsOrigin> holder = holders.stream().filter(candidate -> candidate.vpc().equals(vpc))
                .min(Comparator.comparing((DnsOrigin candidate) -> !canonical.equals(candidate.transportAddress()))
                        .thenComparing(DnsOrigin::eniId));
        if (holder.isEmpty()) {
            return null;
        }
        if (originGroups != null && !admitsOrigin(holder.get(), accountId, vpcId, port, originGroups)) {
            return null;
        }
        // Floci joins shared-address VPC networks and reaches a VPC address from its own address
        // there; an isolated VPC address lives only inside the namespace.
        return isolatedAddressSpaces() ? holder.get().transportAddress() : canonical;
    }

    private boolean admitsOrigin(DnsOrigin holder, String accountId, String vpcId, int port,
                                 Set<String> originGroups) {
        ProtectedEndpoint current = endpoints.get(holder.eniId());
        if (current == null) {
            return false;
        }
        List<String> sources = emulatorAddresses(current.endpoint(), lastSelfAddresses);
        String source = sources.isEmpty() ? null : sources.getFirst();
        return SecurityGroupPolicy.allows(current.endpoint().groups(), false, "tcp", port, -1,
                new SecurityGroupPolicy.Peer(source, accountId, vpcId, Set.copyOf(originGroups)),
                current.prefixLists());
    }

    /**
     * A target that a load balancer's node hands a caller's connection to: its namespace, whether the node's own security
     * groups let it connect there, whether a rule of the target names one of them, which admits every caller, and
     * whether its rules admit this caller, for that reason or by its address or groups.
     */
    public record CallerTarget(Namespace namespace, boolean reachable, boolean admitsNode, boolean admitsCaller) {}

    /**
     * The protected endpoint at {@code address} in the VPC of the node {@code nodeEni}, for its TCP {@code port} and a
     * connection from {@code caller}.
     */
    public Optional<CallerTarget> callerTarget(String nodeEni, String caller, String address, int port) {
        ProtectedEndpoint node = endpoints.get(nodeEni);
        if (node == null) {
            return Optional.empty();
        }
        SecurityGroupNftCompiler.Endpoint from = node.endpoint();
        ClientVpc vpc = new ClientVpc(from.accountId(), from.region(), from.vpcId());
        return protectedAt(vpc, address).map(target -> {
            boolean admitsNode = SecurityGroupPolicy.allows(target.endpoint().groups(), false, "tcp", port, -1,
                    new SecurityGroupPolicy.Peer(null, from.accountId(), from.vpcId(), from.groupIds()), Map.of());
            Set<String> callerGroups = protectedAt(vpc, caller).map(held -> held.endpoint().groupIds())
                    .orElse(Set.of());
            return new CallerTarget(new Namespace(target.helperId(), target.endpoint().transportAddress()),
                    SecurityGroupPolicy.allows(from.groups(), true, "tcp", port, -1, target.endpoint().peer(),
                            node.prefixLists()),
                    admitsNode,
                    admitsNode || SecurityGroupPolicy.allows(target.endpoint().groups(), false, "tcp", port, -1,
                            new SecurityGroupPolicy.Peer(caller, from.accountId(), from.vpcId(), callerGroups),
                            target.prefixLists()));
        });
    }

    private Optional<ProtectedEndpoint> protectedAt(ClientVpc vpc, String address) {
        return routeOrigins.getOrDefault(canonicalAddress(address), Set.of()).stream()
                .filter(holder -> holder.vpc().equals(vpc)).map(holder -> endpoints.get(holder.eniId()))
                .filter(Objects::nonNull).findFirst();
    }

    /** One spelling per address, so an IPv4-mapped or expanded IPv6 form finds the same endpoint. */
    private static String canonicalAddress(String address) {
        if (address != null && address.length() > 2 && address.startsWith("[") && address.endsWith("]")) {
            // A bracketed IPv6 literal resolves to the same address as its bare form.
            address = address.substring(1, address.length() - 1);
        }
        if (address != null && address.indexOf('%') > 0 && address.indexOf(':') >= 0) {
            // A zone-scoped IPv6 literal dials the same address without its scope.
            address = address.substring(0, address.indexOf('%'));
        }
        if (address == null || address.isBlank() || address.contains("%")
                || !address.matches("[0-9a-fA-F:.]+")) {
            return address;
        }
        try {
            return InetAddress.ofLiteral(address).getHostAddress();
        } catch (IllegalArgumentException e) {
            return address;
        }
    }

    /** {@link #emulatorRoute} through a load balancer's optional manager; unchanged without enforcement. */
    public static String emulatorRoute(Instance<SecurityGroupFirewallManager> firewall, String accountId,
                                       String region, String vpcId, String address,
                                       int port, Set<String> originGroups) {
        if (firewall == null || !firewall.isResolvable()) {
            return address;
        }
        SecurityGroupFirewallManager manager = firewall.get();
        return manager.enabled()
                ? manager.emulatorRoute(accountId, region, vpcId, address, port, originGroups) : address;
    }

    @PostConstruct
    void quarantineSurvivingNamespaces() {
        if (!enabled()) {
            return;
        }
        if (vpcRouting != null && !vpcRouting.isUnsatisfied()) {
            vpcRouting.get().onHelperStop(this::stopped);
        }
        try {
            LabelAliases aliases = ContainerStorageHelper.CONTAINER_LABEL_ALIASES;
            List<Container> survivors = aliases.listByLabels(Map.of(ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true"),
                            filter -> dockerClient.listContainersCmd().withShowAll(true)
                                    .withLabelFilter(filter).exec(),
                            Container::getId).stream()
                    .filter(container -> aliases.consistent(container.getId(), container.getLabels())
                            && FlociOwnership.owns(config, container.getLabels()))
                    .toList();
            RuntimeException failure = null;
            for (Container container : survivors) {
                try {
                    recoverPolicyWriter(container.getId());
                    if ("running".equals(container.getState())) {
                        quarantine(container.getId());
                    } else {
                        stopNamespaceWorkloads(container.getId());
                    }
                    if ("ecs".equals(container.getLabels().get(ContainerStorageHelper.SERVICE_LABEL))) {
                        removeNamespaceWorkloads(container.getId());
                        lifecycleManager.removeIfExists(container.getId());
                    }
                } catch (RuntimeException retirementFailure) {
                    if (failure == null) {
                        failure = retirementFailure;
                    } else {
                        failure.addSuppressed(retirementFailure);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
            forgetRemovedPolicyWriters();
        } catch (Exception e) {
            throw new IllegalStateException("Could not safely recover surviving security-group namespaces", e);
        }
    }

    private void recoverPolicyWriter(String helperId) {
        try (PolicyWriterJournal.Lease lease = policyWriters.acquire(helperId)) {
            String pending = lease.pendingExecId();
            if (pending != null) {
                terminalPolicyWriter(helperId, pending);
                lease.completed(pending);
            }
        } catch (RuntimeException failure) {
            // Neither an absent record nor a missing exec means that the previous writer exited.
            uncertainPolicyWriters.add(helperId);
            LOG.errorv(failure, "Cannot resolve the previous policy writer for {0}; retiring its namespace", helperId);
        }
    }

    private void forgetRemovedPolicyWriters() {
        for (String helperId : policyWriters.helpers()) {
            forgetPolicyWriterIfAbsent(helperId);
        }
    }

    private void forgetPolicyWriterIfAbsent(String helperId) {
        try {
            dockerClient.inspectContainerCmd(helperId).exec();
        } catch (NotFoundException expected) {
            // Only the daemon's absence of this exact helper releases its durable writer record.
            policyWriters.forget(helperId);
            uncertainPolicyWriters.remove(helperId);
        }
    }

    /** The helper starts before any workload process and owns all published ports. */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings, Map.of());
    }

    /** {@link #createNamespace} with extra labels on the helper, as the owning service tracks it by. */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings, extraLabels, null);
    }

    /**
     * {@link #createNamespace(String, String, String, String, Optional, Map, Map)} for what has IPv4 only: once its
     * first process runs, none of its interfaces has an IPv6 address, link-local ones included. Otherwise each
     * namespace whose groups allow all IPv6 needs a rule of its own against the address that Docker gives the helper
     * on a network with IPv6.
     */
    public Namespace createIpv4Namespace(String service, String resourceId, String accountId, String region,
                                         Optional<String> dockerNetwork, Map<String, String> extraLabels) {
        Namespace namespace = createNamespace(service, resourceId, accountId, region, dockerNetwork, Map.of(),
                extraLabels, null, null, Ipv6.OFF, List.of(), List.of(), null, null);
        // Docker before version 28 still reports the address that it did not give to the interface.
        return hasIpv6(namespace.helperId()) ? namespace
                : new Namespace(namespace.helperId(), namespace.transportAddress(), null, namespace.resolver());
    }

    private boolean networkHasIpv6(String networkMode) {
        String network = networkMode == null || networkMode.isBlank() || "default".equals(networkMode) ? "bridge"
                : networkMode;
        try {
            return Boolean.TRUE.equals(dockerClient.inspectNetworkCmd().withNetworkId(network).exec().getEnableIPv6());
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot tell whether Docker network " + network + " has IPv6", e);
        }
    }

    /** Whether an interface in the helper has an IPv6 address. True also when that can't be told: peers then drop it. */
    private boolean hasIpv6(String helperId) {
        try {
            ContainerExec.Result addresses = ContainerExec.run(dockerClient, helperId, new String[]{"sh", "-c",
                    "[ ! -e /proc/net/if_inet6 ] || cat /proc/net/if_inet6"}, namespaceSetupTimeoutSeconds());
            return addresses.timedOut() || addresses.exitCode() != 0 || !addresses.stdout().isBlank();
        } catch (RuntimeException unknown) {
            LOG.debugv(unknown, "Could not read the IPv6 addresses of protected namespace {0}", helperId);
            return true;
        }
    }

    /** Lets the owning service choose the host interface for published namespace ports. */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, null, false, List.of());
    }

    /**
     * Adds link-local addresses to the helper's Docker endpoint, so every workload in the namespace
     * can reach the ECS metadata and credential endpoint.
     */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> linkLocalIps) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, null, false, linkLocalIps == null ? List.of() : linkLocalIps);
    }

    /** With {@code ipv6}, the namespace starts with IPv6 enabled, so interfaces connected later carry it too. */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                     boolean ipv6) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, workloadHosts, ipv6, List.of());
    }

    /** Composes workload hosts, IPv6 and link-local addresses in the same protected namespace. */
    /** Composes additional workload hosts with the namespace's existing link-local addressing. */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> linkLocalIps,
                                     List<String> extraHosts) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, null, false, linkLocalIps, extraHosts);
    }

    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                     boolean ipv6, List<String> linkLocalIps) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, workloadHosts, ipv6, linkLocalIps, List.of());
    }

    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                     boolean ipv6, List<String> linkLocalIps, List<String> extraHosts) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings, extraLabels,
                hostIp, workloadHosts, ipv6, linkLocalIps, extraHosts, null);
    }

    /**
     * As above, the helper's endpoint on {@code dockerNetwork} holding {@code endpointIpv4Address} from before it
     * starts, so it is never on that network, or any other, at another address (null = the network's IPAM picks).
     */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                     boolean ipv6, List<String> linkLocalIps, List<String> extraHosts,
                                     String endpointIpv4Address) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings, extraLabels,
                hostIp, workloadHosts, ipv6, linkLocalIps, extraHosts, endpointIpv4Address, null);
    }

    /** As above, {@code hostName} being the host name of the helper and its workloads (null = the helper's ID). */
    public Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                     boolean ipv6, List<String> linkLocalIps, List<String> extraHosts,
                                     String endpointIpv4Address, String hostName) {
        return createNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings, extraLabels,
                hostIp, workloadHosts, ipv6 ? Ipv6.ON : Ipv6.AS_ITS_NETWORK, linkLocalIps, extraHosts,
                endpointIpv4Address, hostName);
    }

    private enum Ipv6 { ON, OFF, AS_ITS_NETWORK }

    private Namespace createNamespace(String service, String resourceId, String accountId, String region,
                                      Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                      Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                      Ipv6 ipv6, List<String> linkLocalIps, List<String> extraHosts,
                                      String endpointIpv4Address, String hostName) {
        if (!enabled()) {
            throw new IllegalStateException("Security-group enforcement is disabled");
        }
        requireRunning();
        Info daemon = dockerClient.infoCmd().exec();
        if (!"linux".equalsIgnoreCase(daemon.getOsType())) {
            throw new IllegalStateException("Security-group enforcement requires a Linux Docker daemon");
        }
        if (daemon.getSecurityOptions() != null && daemon.getSecurityOptions().stream()
                .anyMatch(option -> option.toLowerCase(Locale.ROOT).contains("rootless"))) {
            throw new IllegalStateException("Security-group enforcement requires rootful Docker");
        }
        ensureHelperImage();
        String name = ContainerStorageHelper.resourceName(config, "sg", null,
                resourceId.replaceAll("[^a-zA-Z0-9_.-]", "-"));
        ContainerBuilder.Builder builder = containerBuilder.newContainer(config.network().securityGroupEnforcement().helperImage())
                .withName(name)
                .withDockerNetwork(dockerNetwork)
                .withEndpointIpv4Address(endpointIpv4Address)
                .withDnsName(hostName)
                // Workloads join this network namespace and use its resolver and hosts file.
                .withEmbeddedDns()
                .withIdleProcess()
                .withNetworkSysctl(CallerRelay.ACCEPT_MARK, "1")
                .withNetworkSysctl(CallerRelay.REFLECT_MARK, "1")
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(service, resourceId, accountId, region))
                .withLabels(Map.of(ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true",
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .withLabels(extraLabels);
        if (workloadHosts == null) {
            builder.withHostDockerInternalOnLinux();
        } else {
            for (String entry : workloadHosts) {
                int separator = entry.indexOf(':');
                builder.withExtraHost(entry.substring(0, separator), entry.substring(separator + 1));
            }
        }
        for (String entry : extraHosts) {
            int separator = entry.indexOf(':');
            builder.withExtraHost(entry.substring(0, separator), entry.substring(separator + 1));
        }
        if (ipv6 == Ipv6.ON) {
            enableIpv6(builder);
        }
        linkLocalIps.forEach(builder::withLinkLocalIp);
        if (portBindings != null) {
            portBindings.forEach((containerPort, hostPort) -> {
                if (hostIp == null) {
                    builder.withPortBinding(containerPort, hostPort);
                } else {
                    builder.withPortBinding(containerPort, hostPort, hostIp);
                }
            });
        }
        return withTransientRetry(resourceId, () -> {
            if (ipv6 == Ipv6.OFF && networkHasIpv6(builder.build().networkMode())) {
                // Only there, as Docker gives no IPv6 address elsewhere, and a host whose kernel has no IPv6 lacks
                // these settings; that Docker refuses the container then is expected, not tried.
                // Interfaces that come later start as "default" says.
                builder.withNetworkSysctl("net.ipv6.conf.all.disable_ipv6", "1")
                        .withNetworkSysctl("net.ipv6.conf.default.disable_ipv6", "1");
            }
            return prepareNamespace(builder.build(), resourceId);
        });
    }

    /** Back-offs between the attempts to prepare a namespace: three attempts, 250 ms, 1 s and 4 s apart at most. */
    private static final long[] NAMESPACE_RETRY_BACKOFF_MILLIS = {250, 1000, 4000};

    /** Sleeps between attempts; a test replaces it. */
    LongConsumer namespaceRetrySleeper = SecurityGroupFirewallManager::sleepInterruptibly;

    /**
     * Runs {@code attempt}, again after a back-off with jitter while it fails for a reason a retry can cure: the
     * Docker API answering 5xx or a conflict, or a setup command timing out. Each attempt starts a helper of its own
     * and removes it when it fails, so a retry begins from nothing. Any other failure, and the last attempt's, is
     * thrown as it is.
     */
    private Namespace withTransientRetry(String resourceId, Supplier<Namespace> attempt) {
        for (int index = 0; ; index++) {
            try {
                return attempt.get();
            } catch (IllegalStateException failure) {
                if (index >= NAMESPACE_RETRY_BACKOFF_MILLIS.length || !TransientDockerFailure.in(failure)) {
                    throw failure;
                }
                long base = NAMESPACE_RETRY_BACKOFF_MILLIS[index];
                long delay = base / 2 + ThreadLocalRandom.current().nextLong(base / 2 + 1);
                LOG.warnv("Retrying the protected network namespace for {0} in {1} ms after: {2}", resourceId,
                        delay, failure.getCause() == null ? failure.getMessage() : failure.getCause().toString());
                namespaceRetrySleeper.accept(delay);
            }
        }
    }

    private static void sleepInterruptibly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while preparing a protected network namespace", e);
        }
    }

    private Namespace prepareNamespace(ContainerSpec spec, String resourceId) {
        String helperId = null;
        try {
            helperId = lifecycleManager.createAndStart(spec).containerId();
            String ip = lifecycleManager.resolveContainerNetworkIp(helperId, spec.networkMode());
            if (ip == null || ip.isBlank()) {
                throw new IllegalStateException("Firewall helper has no Docker IP");
            }
            policyWriters.initialize(helperId);
            apply(helperId, SecurityGroupNftCompiler.initialRuleset());
            String resolver = namespaceResolver(spec.networkMode());
            if (resolver != null) {
                // Docker's resolver does not forward from internal networks. Workloads inherit
                // this file, so finish configuring the VPC resolver before admitting any workload.
                ContainerExec.Result result = ContainerExec.run(dockerClient, helperId, new String[]{
                        "sh", "-c", "printf 'nameserver %s\\noptions ndots:0\\n' \"$1\" > /etc/resolv.conf",
                        "floci-vpc-dns", resolver}, namespaceSetupTimeoutSeconds()).throwIfTimedOut(helperId);
                if (result.exitCode() != 0) {
                    throw new IllegalStateException("Cannot configure namespace DNS: " + result.summary());
                }
                ContainerExec.Result routing = ContainerExec.run(dockerClient, helperId,
                        new String[]{"sh", "-c", VpcResolverRouting.commands(resolver)},
                        namespaceSetupTimeoutSeconds()).throwIfTimedOut(helperId);
                if (routing.exitCode() != 0) {
                    throw new IllegalStateException("Cannot route the VPC link-local resolver: " + routing.summary());
                }
            }
            Map<String, ContainerNetwork> networks = dockerClient.inspectContainerCmd(helperId).exec()
                    .getNetworkSettings().getNetworks();
            return new Namespace(helperId, ip, firstAddress(networks, ContainerNetwork::getGlobalIPv6Address)
                    .orElse(null), resolver);
        } catch (Exception e) {
            if (helperId != null) {
                try {
                    lifecycleManager.removeIfExists(helperId);
                    forgetPolicyWriterIfAbsent(helperId);
                } catch (RuntimeException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
            }
            throw new IllegalStateException("Cannot prepare protected network namespace for " + resourceId, e);
        }
    }

    /**
     * A shell command for a namespace's helper that keeps the name {@code localhost} on 127.0.0.1. Docker's hosts file,
     * which the workloads share, also has a line {@code ::1 localhost}. In a namespace with IPv6 a resolver answers
     * {@code ::1} first, so a client that tries only one address misses a server that listens on IPv4. The command
     * drops the name from the {@code ::1} lines, and a line left without a name. It writes into the file, as Docker
     * mounts it and it cannot be replaced.
     */
    public static final String LOCALHOST_ON_IPV4 = "hosts=$(awk '$1 == \"::1\" { out = $1;"
            + " for (i = 2; i <= NF; i++) if ($i != \"localhost\") out = out \"\\t\" $i;"
            + " if (out != $1) print out; next } { print }' /etc/hosts) && printf '%s\\n' \"$hosts\" > /etc/hosts";

    /**
     * Runs a setup script in a namespace's helper before any workload joins it, failing the launch if it
     * does not finish with exit code 0. Like the commands {@link #createNamespace} runs, it is not safe to
     * run again.
     */
    public void runNamespaceSetup(String helperId, String script, String purpose) {
        ContainerExec.Result result = ContainerExec.run(dockerClient, helperId, new String[]{"sh", "-c", script},
                namespaceSetupTimeoutSeconds()).throwIfTimedOut(helperId);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot " + purpose + " in the task namespace: " + result.summary());
        }
    }

    /**
     * How long a namespace setup command may take. The commands themselves finish in milliseconds,
     * so only a stalled daemon slows them, and it gets the API timeout every other Docker call gets.
     * A shorter budget fails the namespace while the command still runs, and these commands are not
     * safe to run again (the resolver route and its DNAT rules are added, not replaced).
     */
    private int namespaceSetupTimeoutSeconds() {
        return Math.toIntExact(Math.max(MIN_NAMESPACE_SETUP_TIMEOUT_SECONDS,
                config.docker().apiTimeout().toSeconds()));
    }

    private void ensureHelperImage() {
        LocallyBuiltHelperImage.ensureBuilt(dockerClient, containerBuilder,
                config.network().securityGroupEnforcement().helperImage(), "floci/network-helper:local",
                "/docker/network-helper.Dockerfile");
    }

    /**
     * Registers only after the default-deny table exists, before workload startup. Returns once the
     * endpoint and every peer enforce their complete policies toward each other, as a full reconcile
     * would leave them.
     */
    public void register(SecurityGroupNftCompiler.Endpoint endpoint, String helperId,
                         Map<String, List<String>> prefixLists) {
        register(endpoint, helperId, prefixLists, true);
    }

    /**
     * {@link #register} that, with {@code awaitPeers} false, returns once the endpoint's own policy is
     * installed. Peers learn the endpoint in one coalesced refresh per registration burst. Until a peer
     * enforces the endpoint's identity, the endpoint's own policy withholds every accept toward that
     * peer, so no pair is ever more permissive than its complete policies allow.
     */
    public void register(SecurityGroupNftCompiler.Endpoint endpoint, String helperId,
                         Map<String, List<String>> prefixLists, boolean awaitPeers) {
        Arrival arrival = new Arrival();
        // Before it waits for the monitor, so a rule change meanwhile refreshes the policy it registers with.
        registering.put(arrival, endpoint);
        arriving.incrementAndGet();
        try {
            registerQueued(endpoint, helperId, prefixLists, awaitPeers, arrival);
        } finally {
            registering.remove(arrival);
            arrived(arrival);
            clearArrival(arrival);
        }
    }

    /** One endpoint of a {@link #registerAll} batch: its helper, and the prefix lists its groups' rules name. */
    public record Protection(SecurityGroupNftCompiler.Endpoint endpoint, String helperId,
                             Map<String, List<String>> prefixLists) {}

    /**
     * {@link #register(SecurityGroupNftCompiler.Endpoint, String, Map)} for endpoints that start together, such as a
     * load balancer's zones. All of them hold their own policy before one refresh teaches every peer all of them, and
     * one route pass then routes them. When one fails, none stays registered.
     */
    public void registerAll(List<Protection> batch) {
        Map<Arrival, Protection> arrivals = new LinkedHashMap<>();
        batch.forEach(member -> arrivals.put(new Arrival(), member));
        // All at once and before any waits for the monitor, as register does, so no refresh starts between two of them.
        arrivals.forEach((arrival, member) -> registering.put(arrival, member.endpoint()));
        arriving.addAndGet(arrivals.size());
        List<Registration> registrations = new ArrayList<>();
        try {
            long asked = System.nanoTime();
            synchronized (this) {
                StartTimes.since(StartTimes.Step.WAITING, asked);
                long installing = System.nanoTime();
                arrivals.forEach((arrival, member) -> registrations.add(admitRegistration(member.endpoint(),
                        member.helperId(), member.prefixLists(), false, arrival)));
                StartTimes.since(StartTimes.Step.POLICIES, installing);
                long passesBefore = policyPassNanos;
                long awaiting = System.nanoTime();
                awaitPeers(registrations.stream().map(Registration::registered).toList());
                long passes = policyPassNanos - passesBefore;
                StartTimes.spent(StartTimes.Step.POLICIES, passes);
                StartTimes.since(StartTimes.Step.WAITING, awaiting + passes);
            }
            if (vpcRouting != null && !vpcRouting.isUnsatisfied()) {
                vpcRouting.get().registerAll(batch.stream().map(member ->
                        new VpcRoutingManager.Namespace(member.endpoint(), member.helperId())).toList(), vpcResolvers());
            }
            long asking = System.nanoTime();
            synchronized (this) {
                StartTimes.since(StartTimes.Step.WAITING, asking);
                completeRegistrations(registrations);
            }
        } catch (RuntimeException failure) {
            for (Registration registration : registrations) {
                try {
                    revertRegistration(registration);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        } finally {
            arrivals.keySet().forEach(arrival -> {
                registering.remove(arrival);
                arrived(arrival);
                clearArrival(arrival);
            });
        }
    }

    /** Runs with the monitor held; an endpoint retired meanwhile fails the batch before any is published to DNS. */
    private void completeRegistrations(List<Registration> registrations) {
        registrations.forEach(this::requireAdmitted);
        registrations.forEach(this::completeRegistration);
    }

    /**
     * Whether an interface of {@code accountId} in {@code region} that is protected, attached to a protected namespace
     * or being registered holds any of {@code groupIds}. Only such an interface's policy is built from those groups'
     * rules, so a change to the rules of groups none holds changes no policy. True for every group after a policy pass
     * failed, so the next rule change still installs what it did not and restores what it quarantined. Read without
     * the monitor, which a policy pass holds across Docker I/O.
     */
    public boolean enforcesAny(String accountId, String region, Set<String> groupIds) {
        if (policiesUnsettled) {
            return true;
        }
        // A registration is in registering until it is in endpoints, so reading them in this order never misses it.
        return registering.values().stream().anyMatch(endpoint -> holdsAny(endpoint, accountId, region, groupIds))
                || endpoints.values().stream()
                        .anyMatch(current -> holdsAny(current.endpoint(), accountId, region, groupIds))
                || attachedDevices.values().stream().flatMap(held -> held.values().stream())
                        .anyMatch(policy -> holdsAny(policy.endpoint(), accountId, region, groupIds));
    }

    private static boolean holdsAny(SecurityGroupNftCompiler.Endpoint endpoint, String accountId, String region,
                                    Set<String> groupIds) {
        return accountId.equals(endpoint.accountId()) && region.equals(endpoint.region())
                && !Collections.disjoint(endpoint.groupIds(), groupIds);
    }

    private synchronized void clearArrival(Arrival arrival) {
        if (currentArrival == arrival) {
            currentArrival = null;
        }
    }

    /** One registration's place in {@link #arriving}; it leaves exactly once. */
    private static final class Arrival {
        private boolean left;
    }

    private synchronized void arrived(Arrival arrival) {
        if (arrival != null && !arrival.left) {
            arrival.left = true;
            arriving.decrementAndGet();
            notifyAll();
        }
    }

    private void registerQueued(SecurityGroupNftCompiler.Endpoint endpoint, String helperId,
                                Map<String, List<String>> prefixLists, boolean awaitPeers, Arrival arrival) {
        Registration registration = admitRegistration(endpoint, helperId, prefixLists, awaitPeers, arrival);
        try {
            if (vpcRouting != null && !vpcRouting.isUnsatisfied()) {
                // Outside this monitor: VPC routing has its own and holds it across Docker I/O, so one registration's
                // routes would otherwise hold up every other registration and policy pass. The workload starts only
                // once this returns, so nothing sends by the routes before they are complete.
                vpcRouting.get().register(endpoint, helperId, vpcResolvers());
            }
            completeRegistration(registration);
        } catch (RuntimeException e) {
            revertRegistration(registration);
            throw e;
        }
    }

    /** One admitted registration, until its routes are installed too. */
    private record Registration(ProtectedEndpoint registered, ProtectedEndpoint previous, List<String> addresses) {}

    private synchronized Registration admitRegistration(SecurityGroupNftCompiler.Endpoint endpoint, String helperId,
                                                        Map<String, List<String>> prefixLists, boolean awaitPeers,
                                                        Arrival arrival) {
        // The monitor is held from here until admit() has installed this endpoint's own policy.
        currentArrival = arrival;
        requireRunning();
        if (ownerCleanups.values().stream().anyMatch(cleanup -> Objects.equals(cleanup.eniId, endpoint.eniId())
                || cleanup.capturedHelpers.contains(helperId))) {
            throw new IllegalStateException("Caller cleanup still reserves this ENI or helper");
        }
        if (helperRemovalsInProgress.containsKey(helperId)) {
            throw new IllegalStateException("Security-group helper removal is in progress");
        }
        List<String> addresses = endpoint.transports();
        if (endpoints.values().stream().map(ProtectedEndpoint::endpoint)
                .anyMatch(existing -> !existing.eniId().equals(endpoint.eniId())
                        && sharesTransport(existing, endpoint))) {
            quarantine(helperId);
            throw new IllegalStateException("Two managed ENIs share a Docker transport address");
        }
        String nativeNetwork = null;
        boolean holdsAttached = false;
        if (isolatedAddressSpaces()) {
            nativeNetwork = VpcNetworkManager.nativeNetworkName(
                    config, endpoint.accountId(), endpoint.region(), endpoint.vpcId());
            InspectContainerResponse helper = dockerClient.inspectContainerCmd(helperId).exec();
            if (!endpoint.additionalTransportAddresses().contains(endpoint.logicalAddress())
                    || helper.getNetworkSettings() == null || helper.getNetworkSettings().getNetworks() == null
                    || !helper.getNetworkSettings().getNetworks().containsKey(nativeNetwork)) {
                quarantine(helperId);
                throw new IllegalStateException("The protected endpoint has no native VPC attachment");
            }
            addresses = List.of(endpoint.transportAddress());
            holdsAttached = NamespaceDevices.holdAttached(config, helper.getNetworkSettings().getNetworks().keySet(),
                    nativeNetwork);
        }
        ProtectedEndpoint registered = new ProtectedEndpoint(endpoint, helperId, prefixListsNow(endpoint, prefixLists),
                new DnsOrigin(endpoint.eniId(), helperId,
                        new ClientVpc(endpoint.accountId(), endpoint.region(), endpoint.vpcId()),
                        addresses, nativeNetwork, endpoint.transportAddress(), routeAddresses(endpoint)));
        ProtectedEndpoint previous = endpoints.put(endpoint.eniId(), registered);
        Registration registration = new Registration(registered, previous, addresses);
        // Indexed before its policy admits anyone, so no load balancer of another VPC dials it meanwhile.
        addRouteOrigin(registered.dnsOrigin());
        try {
            if (holdsAttached) {
                // Before its first policy here: an earlier Floci attached them, and that policy names none of them.
                closeUnnamed(registered);
                closeRoutes(registered);
            }
            admit(endpoint.eniId(), awaitPeers);
            return registration;
        } catch (RuntimeException e) {
            revertRegistration(registration);
            throw e;
        }
    }

    /** Publishes the endpoint to DNS and retires the helper it replaced, once both its policy and its routes are in place. */
    private synchronized void completeRegistration(Registration registration) {
        ProtectedEndpoint admitted = requireAdmitted(registration);
        String eniId = admitted.endpoint().eniId();
        String helperId = admitted.helperId();
        ProtectedEndpoint previous = registration.previous();
        if (previous != null) {
            removeDnsOrigin(previous);
            if (!previous.helperId().equals(helperId) && endpoints.values().stream()
                    .noneMatch(current -> current.helperId().equals(previous.helperId()))) {
                // The replaced helper stays the ENI owner's to remove.
                pendingHelperCleanup.computeIfAbsent(eniId, ignored -> new HashSet<>()).add(previous.helperId());
                quarantine(previous.helperId());
            }
        }
        registration.addresses().forEach(address -> dnsOrigins.put(address, admitted.dnsOrigin()));
        forgetHelperCleanup(helperId);
    }

    private ProtectedEndpoint requireAdmitted(Registration registration) {
        String eniId = registration.registered().endpoint().eniId();
        ProtectedEndpoint admitted = endpoints.get(eniId);
        if (admitted == null || admitted.dnsOrigin() != registration.registered().dnsOrigin()) {
            throw new IllegalStateException("Protected endpoint " + eniId + " was retired before its routes were ready");
        }
        return admitted;
    }

    private synchronized void revertRegistration(Registration registration) {
        ProtectedEndpoint registered = registration.registered();
        String eniId = registered.endpoint().eniId();
        String helperId = registered.helperId();
        removeDnsOrigin(registered);
        ProtectedEndpoint holder = endpoints.get(eniId);
        // Revert only this registration: a concurrent one for the same ENI may have replaced it.
        if (holder != null && holder.dnsOrigin() == registered.dnsOrigin()) {
            if (registration.previous() == null) {
                endpoints.remove(eniId);
                applied.remove(eniId);
            } else {
                endpoints.put(eniId, registration.previous());
            }
            if (endpoints.values().stream().noneMatch(current -> current.helperId().equals(helperId))) {
                // Registration may have reserved a public address before route reconciliation failed.
                pendingHelperCleanup.computeIfAbsent(eniId, ignored -> new HashSet<>()).add(helperId);
            }
        }
        if (shuttingDown) {
            // The launch that failed here removes its helper, and nothing else is written.
            return;
        }
        try {
            quarantine(helperId);
        } finally {
            // Peers may still enforce the reverted identity; refresh even when retirement failed.
            schedulePeerRefresh();
        }
    }

    /**
     * Installs the registered endpoint's own policy, then (with {@code awaitPeers}) waits for the
     * coalesced peer refresh to leave the endpoint and its peers with their complete policies.
     */
    void admit(String eniId, boolean awaitPeers) {
        ProtectedEndpoint target = endpoints.get(eniId);
        if (lostGroup(target.endpoint())) {
            throw new IllegalArgumentException("Protected endpoint needs valid security groups");
        }
        install(target, peerEndpoints(), vpcResolvers(), emulatorOrigins(), selfAddresses(),
                publicInstanceAddresses(), false);
        if (!waitingRules.isEmpty() && !policiesUnsettled) {
            // Many registrations in a row would keep a rule change from the monitor.
            planning(this::installWaitingRules);
        }
        Arrival arrival = currentArrival;
        currentArrival = null;
        arrived(arrival);
        if (!awaitPeers) {
            schedulePeerRefresh();
            return;
        }
        awaitPeers(List.of(target));
    }

    /**
     * Waits until the endpoint, which {@link #register(SecurityGroupNftCompiler.Endpoint, String, Map, boolean)} left to
     * its peers' refresh, and all that were there when it came enforce their complete policies toward each other. Its
     * workload starts after that. An endpoint that comes later waits for the policies between the two itself.
     */
    public void awaitPeers(String eniId) {
        ProtectedEndpoint target = endpoints.get(eniId);
        if (target == null) {
            throw new IllegalStateException("Protected endpoint " + eniId + " was retired before admission");
        }
        if (!admittedOnce.contains(target.dnsOrigin())) {
            synchronized (this) {
                awaitPeers(List.of(target));
            }
        }
    }

    /** Waits, with the monitor held, until each of {@code targets} and its peers enforce their complete policies. */
    private void awaitPeers(List<ProtectedEndpoint> targets) {
        long failures = peerRefreshFailures;
        long deadline = System.nanoTime() + ADMISSION_TIMEOUT_NANOS;
        while (true) {
            requireRunning();
            ProtectedEndpoint incomplete = null;
            for (ProtectedEndpoint target : targets) {
                String eniId = target.endpoint().eniId();
                ProtectedEndpoint current = endpoints.get(eniId);
                if (current == null || !current.helperId().equals(target.helperId())) {
                    throw new IllegalStateException("Protected endpoint " + eniId + " was retired before admission");
                }
                if (incomplete == null && !admittedOnce.contains(current.dnsOrigin()) && !complete(current)) {
                    incomplete = current;
                }
            }
            if (incomplete == null) {
                return;
            }
            if (peerRefreshFailures != failures) {
                throw new IllegalStateException("Peer security-group policies could not be refreshed",
                        lastPeerRefreshFailure);
            }
            schedulePeerRefresh();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IllegalStateException("Protected endpoint " + incomplete.endpoint().eniId()
                        + " was not admitted by its peers");
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted awaiting peer security-group policies", e);
            }
        }
    }

    private void schedulePeerRefresh() {
        if (peerRefreshScheduled.compareAndSet(false, true)) {
            try {
                peerRefresh.execute(this::refreshPeers);
            } catch (RuntimeException e) {
                peerRefreshScheduled.set(false);
                throw e;
            }
        }
    }

    /** One coalesced pass: lets queued registrations install their own policies first (bounded). */
    synchronized void refreshPeers() {
        long deadline = System.nanoTime() + COALESCE_NANOS;
        try {
            long remaining;
            while (!shuttingDown && arriving.get() > 0 && (remaining = deadline - System.nanoTime()) > 0) {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        peerRefreshScheduled.set(false);
        try {
            policyPass(false);
        } catch (RuntimeException e) {
            peerRefreshFailures++;
            lastPeerRefreshFailure = e;
            if (leftToShutdown()) {
                LOG.debugv(e, "Left a refresh of peer security-group policies to the shutdown");
            } else {
                LOG.errorv(e, "Could not refresh peer security-group policies");
            }
        } finally {
            notifyAll();
        }
    }

    private boolean isolatedAddressSpaces() {
        return config.services().ec2().vpcNetworks().isolateAddressSpaces();
    }

    private boolean sharesTransport(SecurityGroupNftCompiler.Endpoint first,
                                     SecurityGroupNftCompiler.Endpoint second) {
        if (!isolatedAddressSpaces() || first.sameVpc(second)) {
            return first.transports().stream().anyMatch(second.transports()::contains);
        }
        return first.transports().stream().anyMatch(address -> address.equals(second.transportAddress())
                || address.equals(second.transportIpv6Address()))
                || second.transports().stream().anyMatch(address -> address.equals(first.transportAddress())
                || address.equals(first.transportIpv6Address()));
    }

    /** Removes the port-owning helper without forgetting its identity if Docker fails. */
    public void removeNamespaceStrict(String eniId) {
        Set<String> helpers;
        synchronized (this) {
            helpers = new HashSet<>(pendingHelperCleanup.getOrDefault(eniId, Set.of()));
            ProtectedEndpoint endpoint = endpoints.get(eniId);
            if (endpoint != null) {
                helpers.add(endpoint.helperId());
            }
            requestedHelperCleanup.addAll(helpers);
        }
        for (String helper : helpers) {
            removeRequestedHelper(helper);
        }
    }

    public void unregister(String eniId) {
        retire(retirement -> captureRetirement(eniId).accept(retirement));
    }

    /**
     * Retires a selected batch behind shared peer-policy refreshes. A failed batch retains per-ENI
     * cleanup state so its owner can retry individual retirements.
     */
    public void unregisterAll(List<String> eniIds) {
        unregisterAll(eniIds, false);
    }

    /**
     * {@link #unregisterAll(List)} for interfaces that their owner deletes. Returns once their helpers are gone and every
     * other namespace refuses their addresses, without waiting until the routing has forgotten them.
     */
    public void unregisterForGood(List<String> eniIds) {
        unregisterAll(eniIds, true);
    }

    private void unregisterAll(List<String> eniIds, boolean forGood) {
        // The addresses of all instances change while they come and go, which is no reason for these to wait.
        boolean peersKnowTheirAddress = !forGood || vpcRouting != null && !vpcRouting.isUnsatisfied()
                && vpcRouting.get().anyPublicInstance(eniIds);
        retire(retirement -> {
            Set<String> helpers = new LinkedHashSet<>();
            Map<String, ProtectedEndpoint> capturedEndpoints = new LinkedHashMap<>();
            Set<String> previousPublicAddresses;
            synchronized (this) {
                previousPublicAddresses = publicInstanceAddresses();
                for (String eniId : List.copyOf(eniIds)) {
                    ProtectedEndpoint captured = endpoints.get(eniId);
                    capturedEndpoints.put(eniId, captured);
                    Set<String> capturedHelpers = new HashSet<>(pendingHelperCleanup.getOrDefault(eniId, Set.of()));
                    if (captured != null) {
                        capturedHelpers.add(captured.helperId());
                    }
                    helpers.addAll(prepareUnregister(eniId, captured, capturedHelpers, retirement));
                }
                retirementPrepared(retirement);
                reconcileRetirements();
            }
            completeUnregister(helpers, capturedEndpoints,
                    peersKnowTheirAddress ? previousPublicAddresses : null, forGood);
        });
    }

    /** Captures ownership before asynchronous teardown makes a retained ENI available again. */
    public Runnable captureUnregister(String eniId) {
        Consumer<Retirement> captured = captureRetirement(eniId);
        return () -> retire(captured);
    }

    /**
     * Reserves cleanup for its exact caller before asynchronous teardown. Until the returned
     * continuation completes, neither the captured ENI nor a captured helper can be registered again,
     * no other caller can capture them, and an emulator reset is refused. {@code stepsFactory} runs
     * once, outside this monitor, after the reservation is published. The continuation first retires
     * the captured registration and removes its helpers strictly, then runs the caller's steps in
     * order; a completed step is never repeated. The observer resumes a started continuation once a
     * strict helper-removal retry succeeds.
     */
    public OwnedCleanup captureOwnerCleanup(Object owner, String eniId, BooleanSupplier stillOwned,
                                            Supplier<List<CleanupStep>> stepsFactory) {
        OwnedCleanup cleanup;
        synchronized (this) {
            if (ownerCleanupPaused) {
                throw new IllegalStateException("Caller cleanup is paused for reset");
            }
            OwnedCleanup existing = ownerCleanups.get(owner);
            if (existing != null) {
                if (!Objects.equals(existing.eniId, eniId)) {
                    throw new IllegalStateException("Caller cleanup belongs to another captured ENI");
                }
                return existing;
            }
            ProtectedEndpoint endpoint = eniId == null ? null : endpoints.get(eniId);
            Set<String> helpers = new HashSet<>(pendingHelperCleanup.getOrDefault(eniId, Set.of()));
            if (endpoint != null) {
                helpers.add(endpoint.helperId());
            }
            boolean completedBefore = completedOwnerCleanups.containsKey(owner);
            if (!completedBefore && ownerCleanups.values().stream().anyMatch(other ->
                    eniId != null && eniId.equals(other.eniId)
                            || helpers.stream().anyMatch(other.capturedHelpers::contains))) {
                throw new IllegalStateException("Another caller owns cleanup for this ENI or helper");
            }
            cleanup = new OwnedCleanup(owner, eniId, endpoint, helpers, stillOwned);
            if (completedBefore) {
                // A completed owner never captures new work, such as a replacement registration.
                cleanup.completed = true;
                return cleanup;
            }
            ownerCleanups.put(owner, cleanup);
        }
        // Reset admission sees the reservation first; no other service is called under this monitor.
        try {
            List<CleanupStep> steps = List.copyOf(stepsFactory.get());
            synchronized (this) {
                cleanup.steps = steps;
            }
        } catch (RuntimeException failure) {
            cleanup.cancelBeforeStart();
            throw failure;
        }
        return cleanup;
    }

    /** As {@link #captureOwnerCleanup}, then runs the continuation on the calling thread. */
    public void runOwnerCleanup(Object owner, String eniId, BooleanSupplier stillOwned,
                                Supplier<List<CleanupStep>> stepsFactory) {
        captureOwnerCleanup(owner, eniId, stillOwned, stepsFactory).run();
    }

    /**
     * One caller bookkeeping phase. A failed step without {@code retryAfterFailure}, such as an
     * unqualified lease release whose outcome is unknown, is never repeated: it could free a lease
     * that was handed out again. Its cleanup stays reserved and keeps refusing a reset.
     */
    public record CleanupStep(Runnable action, boolean retryAfterFailure) {}

    /** The observer resumes started continuations whose captured helpers a strict removal proved gone. */
    private void retryOwnerCleanups() {
        List<OwnedCleanup> cleanups;
        synchronized (this) {
            if (ownerCleanupPaused) {
                return;
            }
            cleanups = ownerCleanups.values().stream()
                    .filter(cleanup -> cleanup.started && cleanup.remainingHelpers.isEmpty()
                            && !cleanup.ownershipLost && !cleanup.uncertainStep)
                    .toList();
        }
        for (OwnedCleanup cleanup : cleanups) {
            try {
                cleanup.run();
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Caller cleanup remains incomplete for ENI {0}", cleanup.eniId);
            }
        }
    }

    /**
     * Cleanup reserved for one caller; see {@link #captureOwnerCleanup}. Its state is guarded by the
     * manager's monitor, and its progress by the owner's monitor and the execution lock.
     */
    public final class OwnedCleanup implements Runnable {
        private final Object owner;
        private final String eniId;
        private final ProtectedEndpoint captured;
        private final Set<String> capturedHelpers;
        private final Set<String> remainingHelpers;
        private final BooleanSupplier stillOwned;
        private List<CleanupStep> steps;
        private boolean started;
        private boolean completed;
        private boolean ownershipLost;
        private boolean uncertainStep;
        private int nextStep;

        private OwnedCleanup(Object owner, String eniId, ProtectedEndpoint captured, Set<String> helpers,
                             BooleanSupplier stillOwned) {
            this.owner = Objects.requireNonNull(owner);
            this.eniId = eniId;
            this.captured = captured;
            this.capturedHelpers = Set.copyOf(helpers);
            this.remainingHelpers = new HashSet<>(helpers);
            this.stillOwned = Objects.requireNonNull(stillOwned);
        }

        /** Releases a reservation whose continuation never started, such as a rejected submission's. */
        public void cancelBeforeStart() {
            synchronized (SecurityGroupFirewallManager.this) {
                if (!started && !completed) {
                    ownerCleanups.remove(owner, this);
                    completed = true;
                }
            }
        }

        /**
         * Takes the owner's monitor before the execution lock, so a caller already holding its owner's
         * monitor, as ECS task teardown does, keeps one lock order with the observer.
         */
        @Override
        public void run() {
            synchronized (owner) {
                ownerCleanupExecution.lock();
                try {
                    runOwned();
                } finally {
                    ownerCleanupExecution.unlock();
                }
            }
        }

        private void runOwned() {
            List<CleanupStep> phases;
            synchronized (SecurityGroupFirewallManager.this) {
                if (completed) {
                    return;
                }
                if (ownerCleanupPaused) {
                    throw new IllegalStateException("Caller cleanup is paused for reset");
                }
                if (steps == null) {
                    throw new IllegalStateException("Caller cleanup capture has not completed");
                }
                phases = steps;
                started = true;
                if (ownershipLost || uncertainStep) {
                    throw new IllegalStateException("Captured caller ownership or release outcome is uncertain");
                }
                ProtectedEndpoint current = eniId == null ? null : endpoints.get(eniId);
                if (current != null && (captured == null || current.dnsOrigin() != captured.dnsOrigin())) {
                    ownershipLost = true;
                    throw new IllegalStateException("A replacement owns the captured ENI");
                }
            }
            if (!stillOwned.getAsBoolean()) {
                synchronized (SecurityGroupFirewallManager.this) {
                    ownershipLost = true;
                }
                throw new IllegalStateException("Captured caller identity changed");
            }
            if (eniId != null) {
                retire(retirement -> unregisterCaptured(eniId, captured, capturedHelpers, retirement));
            }
            synchronized (SecurityGroupFirewallManager.this) {
                if (!remainingHelpers.isEmpty()) {
                    throw new IllegalStateException("Captured helper absence is not established");
                }
            }
            while (nextStep < phases.size()) {
                CleanupStep step = phases.get(nextStep);
                try {
                    step.action().run();
                } catch (RuntimeException failure) {
                    if (!step.retryAfterFailure()) {
                        synchronized (SecurityGroupFirewallManager.this) {
                            uncertainStep = true;
                        }
                    }
                    throw failure;
                }
                nextStep++;
            }
            synchronized (SecurityGroupFirewallManager.this) {
                completed = true;
                ownerCleanups.remove(owner, this);
                completedOwnerCleanups.put(owner, Boolean.TRUE);
            }
        }
    }

    /** Refuses a reset while any caller cleanup is still reserved: reset would discard its identity. */
    @Override
    public synchronized void checkReset() {
        if (!ownerCleanups.isEmpty()) {
            throw new IllegalStateException("Caller cleanup must complete before reset");
        }
    }

    /** Stops new captures and observer retries, drains a running continuation, then checks again. */
    @Override
    public void beforeReset() {
        synchronized (this) {
            ownerCleanupPaused = true;
        }
        dnsOriginObserver.pause();
        ownerCleanupExecution.lock();
        try {
            checkReset();
        } finally {
            ownerCleanupExecution.unlock();
        }
    }

    @Override
    public synchronized void clear() {
        // A pending identity is never discarded as successful cleanup by reset.
        checkReset();
        completedOwnerCleanups.clear();
    }

    /** After the containers that run in the namespaces, the instances' included. */
    @Override
    public int purgeOrder() {
        return 2;
    }

    @Override
    public void purgeAccount(String accountId) {
        List<ProtectedEndpoint> owned = endpoints.values().stream()
                .filter(protectedEndpoint -> accountId.equals(protectedEndpoint.endpoint().accountId())).toList();
        AccountPurgeable.purgeEach(owned, protectedEndpoint -> {
            new NetworkNamespaceLease(protectedEndpoint.helperId(), null).requireUnused(dockerClient);
            unregister(protectedEndpoint.endpoint().eniId());
        });
    }

    /** Runs even when an earlier hook or the storage wipe failed, so admission always resumes. */
    @Override
    public void afterReset() {
        synchronized (this) {
            ownerCleanupPaused = false;
        }
        dnsOriginObserver.resume();
    }

    private synchronized Consumer<Retirement> captureRetirement(String eniId) {
        ProtectedEndpoint captured = endpoints.get(eniId);
        Set<String> helpers = new HashSet<>(pendingHelperCleanup.getOrDefault(eniId, Set.of()));
        if (captured != null) {
            helpers.add(captured.helperId());
        }
        return retirement -> unregisterCaptured(eniId, captured, helpers, retirement);
    }

    private void retire(Consumer<Retirement> action) {
        Retirement retirement = new Retirement();
        retiring.incrementAndGet();
        try {
            action.accept(retirement);
        } finally {
            // What it could not remove is the observer's from now on.
            retirements.remove(retirement);
            // Read without the monitor, which a pass can hold for long: only this thread sets it.
            if (!retirement.prepared) {
                retirementPrepared(retirement);
            }
        }
    }

    private static final class Retirement {
        private boolean prepared;
        /** Whose removal it has asked for. */
        private final Set<String> helpers = ConcurrentHashMap.newKeySet();
    }

    private static final class RetirementRefresh {
        private boolean complete;
        private Throwable failure;
    }

    private synchronized void retirementPrepared(Retirement retirement) {
        if (!retirement.prepared) {
            retirement.prepared = true;
            retiring.decrementAndGet();
            notifyAll();
        }
    }

    /** A completed batch remains its callers' barrier even when another batch starts. */
    private void reconcileRetirements() {
        if (!peerPoliciesNeedRefresh || leftToShutdown()) {
            return;
        }
        RetirementRefresh refresh = retirementRefresh;
        if (refresh != null) {
            try {
                while (!refresh.complete) {
                    wait();
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while awaiting security-group retirement", error);
            }
            if (refresh.failure instanceof RuntimeException failure) {
                throw failure;
            }
            if (refresh.failure instanceof Error failure) {
                throw failure;
            }
            return;
        }
        refresh = new RetirementRefresh();
        retirementRefresh = refresh;
        try {
            long deadline = System.nanoTime() + COALESCE_NANOS;
            try {
                long remaining;
                while (retiring.get() > 0 && (remaining = deadline - System.nanoTime()) > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while preparing security-group retirement", error);
            }
            refreshSurvivors();
            peerPoliciesNeedRefresh = false;
        } catch (RuntimeException failure) {
            if (!leftToShutdown()) {
                refresh.failure = failure;
                throw failure;
            }
            // The namespace is removed all the same: its peers, unless they stay, retire next.
            LOG.debugv(failure, "Left the peers of a security-group retirement to the shutdown");
        } catch (Error failure) {
            refresh.failure = failure;
            throw failure;
        } finally {
            refresh.complete = true;
            retirementRefresh = null;
            notifyAll();
        }
    }

    private void unregisterCaptured(String eniId, ProtectedEndpoint captured, Set<String> capturedHelpers,
                                    Retirement retirement) {
        Set<String> helpers;
        Set<String> previousPublicAddresses;
        synchronized (this) {
            previousPublicAddresses = publicInstanceAddresses();
            helpers = prepareUnregister(eniId, captured, capturedHelpers, retirement);
            retirementPrepared(retirement);
            reconcileRetirements();
        }
        completeUnregister(helpers, Collections.singletonMap(eniId, captured), previousPublicAddresses, false);
    }

    /** @param previousPublicAddresses {@code null} when what leaves had no public address that its peers know */
    private void completeUnregister(Set<String> helpers, Map<String, ProtectedEndpoint> capturedEndpoints,
                                    Set<String> previousPublicAddresses, boolean forGood) {
        try {
            removeRequestedHelpers(helpers);
            unregisterRouting(capturedEndpoints, forGood);
            // The peers gave up what leaves before its helper was removed. Only a public address that went with the
            // routes concerns them now; without one there is no reason to wait for the monitor and the passes of others.
            if (previousPublicAddresses != null && !previousPublicAddresses.equals(publicInstanceAddresses())) {
                synchronized (this) {
                    peerPoliciesNeedRefresh = true;
                    reconcileRetirements();
                }
            }
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                peerPoliciesNeedRefresh = true;
            }
            throw failure;
        }
    }

    /**
     * Without the monitor: what leaves at the same time then shares a routing pass, and what starts meanwhile is
     * admitted instead of waiting behind the pass of each that leaves.
     */
    private void unregisterRouting(Map<String, ProtectedEndpoint> capturedEndpoints, boolean forGood) {
        if (vpcRouting == null || vpcRouting.isUnsatisfied()) {
            return;
        }
        // A replacement registered while Docker removed the captured helper keeps its routes.
        Predicate<String> left = eniId -> {
            ProtectedEndpoint current = endpoints.get(eniId);
            ProtectedEndpoint captured = capturedEndpoints.get(eniId);
            return current == null || captured != null && current.dnsOrigin() == captured.dnsOrigin();
        };
        List<String> leaving = capturedEndpoints.keySet().stream().filter(left).toList();
        if (leaving.isEmpty()) {
            return;
        }
        if (forGood) {
            vpcRouting.get().unregisterForGood(leaving, left);
        } else {
            vpcRouting.get().unregisterAll(leaving, left);
        }
    }

    private Set<String> publicInstanceAddresses() {
        return vpcRouting == null || vpcRouting.isUnsatisfied()
                ? Set.of() : vpcRouting.get().publicInstanceAddresses();
    }

    private synchronized Set<String> prepareUnregister(String eniId, ProtectedEndpoint captured,
                                                        Set<String> capturedHelpers, Retirement retirement) {
        ProtectedEndpoint current = endpoints.get(eniId);
        boolean owned = captured != null && current != null && current.dnsOrigin() == captured.dnsOrigin();
        if (owned) {
            endpoints.remove(eniId);
            applied.remove(eniId);
            attachedDevices.remove(eniId);
            retiredDevices.remove(eniId);
            removeDnsOrigin(current);
            pendingHelperCleanup.computeIfAbsent(eniId, ignored -> new HashSet<>()).add(current.helperId());
            peerPoliciesNeedRefresh = true;
        }
        // Retiring peer permissions must not discard the owning service's later cleanup obligation.
        Set<String> helpers = new HashSet<>(capturedHelpers);
        helpers.removeIf(helper -> endpoints.values().stream()
                .anyMatch(endpoint -> endpoint.helperId().equals(helper)));
        helpers.retainAll(pendingHelperCleanup.getOrDefault(eniId, Set.of()));
        retirement.helpers.addAll(helpers);
        retirements.add(retirement);
        requestedHelperCleanup.addAll(helpers);
        if (owned && !shuttingDown) {
            quarantine(current.helperId());
        }
        return helpers;
    }

    public synchronized void publishPublicAddress(String eniId, String address) {
        ProtectedEndpoint current = endpoints.get(eniId);
        if (current == null) {
            if (address == null) {
                return;
            }
            throw new IllegalStateException("Public address has no admitted security-group endpoint");
        }
        if (vpcRouting != null && !vpcRouting.isUnsatisfied()) {
            VpcRoutingManager routing = vpcRouting.get();
            Set<String> previous = routing.publicInstanceAddresses();
            routing.attachPublicInstance(current.endpoint(), current.helperId(), address);
            if (!previous.equals(routing.publicInstanceAddresses())) {
                settling(() -> converge(false));
            }
        }
    }

    /**
     * {@link #publishPublicAddress} for an instance whose guest has not started. Returns once the instance's own
     * namespace routes by the address. The other namespaces learn it afterwards, and refuse it until then. Without the
     * monitor, so that other endpoints are admitted meanwhile.
     */
    public void publishStartingAddress(String eniId, String address) {
        ProtectedEndpoint current = endpoints.get(eniId);
        if (current == null) {
            throw new IllegalStateException("Public address has no admitted security-group endpoint");
        }
        if (vpcRouting != null && !vpcRouting.isUnsatisfied()) {
            VpcRoutingManager routing = vpcRouting.get();
            Set<String> previous = routing.publicInstanceAddresses();
            routing.attachStartingInstance(current.endpoint(), current.helperId(), address);
            if (!previous.equals(routing.publicInstanceAddresses())) {
                schedulePeerRefresh();
            }
        }
    }

    /** The devices of one namespace that no interface's policy holds. Guarded by this monitor. */
    private static final class UnnamedDevices {
        /** The interfaces whose device Docker is about to add. */
        final Set<String> expected = new HashSet<>();
        /** The namespace's own devices, read when the last of them was expected. */
        Set<String> own = Set.of();
        /** Those it holds already, by name. */
        final Set<String> devices = new HashSet<>();
    }

    private ClosedDevices closedDevices(ProtectedEndpoint primary) {
        UnnamedDevices unnamed = unnamedDevices.get(primary.helperId());
        return unnamed == null ? ClosedDevices.NONE
                : new ClosedDevices(unnamed.devices, unnamed.expected.isEmpty() ? Set.of() : unnamed.own);
    }

    /** Reads which devices the namespace of {@code primary} holds without a policy of their own; its next policy closes them. */
    private NamespaceDevices closeUnnamed(ProtectedEndpoint primary) {
        SecurityGroupNftCompiler.Endpoint identity = primary.endpoint();
        NamespaceDevices held = NamespaceDevices.read(dockerClient, config, primary.helperId(),
                VpcNetworkManager.nativeNetworkName(config, identity.accountId(), identity.region(), identity.vpcId()));
        UnnamedDevices unnamed = unnamedDevices.computeIfAbsent(primary.helperId(), ignored -> new UnnamedDevices());
        unnamed.devices.clear();
        unnamed.devices.addAll(held.attached());
        attachedOf(identity.eniId()).forEach(policy -> unnamed.devices.remove(policy.device().device()));
        return held;
    }

    private void closeRoutes(ProtectedEndpoint primary) {
        if (vpcRouting != null && !vpcRouting.isUnsatisfied()) {
            vpcRouting.get().closeDevices(primary.helperId(), closedDevices(primary));
        }
    }

    /**
     * Called before Docker gives the namespace of {@code primaryEniId} the device of an attached interface: until
     * {@link #attachDevice} names it, or {@link #settleDevices} finds it gone, nothing passes by a device the namespace
     * does not hold now. After a failure the device must not be added.
     */
    public synchronized void expectDevice(String primaryEniId, String attachedEniId) {
        ProtectedEndpoint primary = endpoints.get(primaryEniId);
        if (primary == null) {
            throw new IllegalStateException("Interface " + primaryEniId + " has no protected namespace");
        }
        Set<String> own = closeUnnamed(primary).own();
        if (own.isEmpty()) {
            throw new IllegalStateException("Cannot tell the devices of the protected namespace apart");
        }
        UnnamedDevices unnamed = unnamedDevices.get(primary.helperId());
        unnamed.own = own;
        unnamed.expected.add(attachedEniId);
        policyPass(false);
        closeRoutes(primary);
        // A pass that a shutdown overtakes writes nothing.
        requireRunning();
    }

    /**
     * Called once the device of {@code attachedEniId} is removed, or could not be added or removed: opens the namespace
     * to other devices again. One that is still there without a policy stays closed.
     */
    public synchronized void settleDevices(String primaryEniId, String attachedEniId) {
        ProtectedEndpoint primary = endpoints.get(primaryEniId);
        if (primary == null || !unnamedDevices.containsKey(primary.helperId())) {
            return;
        }
        closeUnnamed(primary);
        unnamedDevices.get(primary.helperId()).expected.remove(attachedEniId);
        policyPass(false);
        closeRoutes(primary);
    }

    /**
     * Enforces a hot-attached interface's own security groups on its device in the protected namespace of
     * {@code primaryEniId}: the device's traffic enters only that interface's chains, and peers of its VPC
     * see it as one more interface of that VPC. Requires isolated address spaces and
     * {@code hot-attach-across-address-spaces}; a failure leaves the namespace without the device's policy,
     * and the device closed.
     */
    public void attachDevice(String primaryEniId, SecurityGroupNftCompiler.Endpoint attached, String device,
                             Map<String, List<String>> prefixLists) {
        Arrival arrival = new Arrival();
        // Before it waits for the monitor, as register does, so a rule change meanwhile refreshes its policy.
        registering.put(arrival, attached);
        try {
            enforceDevice(primaryEniId, attached, device, prefixLists);
        } finally {
            registering.remove(arrival);
        }
    }

    private synchronized void enforceDevice(String primaryEniId, SecurityGroupNftCompiler.Endpoint attached,
                                            String device, Map<String, List<String>> prefixLists) {
        if (!isolatedAddressSpaces() || !config.services().ec2().vpcNetworks().hotAttachAcrossAddressSpaces()) {
            throw new IllegalStateException("Hot attach across address spaces is not enabled");
        }
        ProtectedEndpoint primary = endpoints.get(primaryEniId);
        if (primary == null) {
            throw new IllegalStateException("Interface " + primaryEniId + " has no protected namespace");
        }
        if (endpoints.containsKey(attached.eniId())
                || attachedDevices.values().stream().anyMatch(held -> held.containsKey(attached.eniId())
                        && held != attachedDevices.get(primaryEniId))) {
            throw new IllegalStateException("Interface " + attached.eniId() + " already has a device");
        }
        if (attached.groups() == null || attached.groups().isEmpty()
                || attached.groups().stream().anyMatch(group -> group == null)) {
            throw new IllegalArgumentException("An attached interface needs valid security groups");
        }
        if (attached.sameVpc(primary.endpoint())) {
            throw new IllegalArgumentException("An attached interface in the primary interface's VPC has no own device");
        }
        SecurityGroupNftCompiler.AttachedDevice handle = new SecurityGroupNftCompiler.AttachedDevice(
                device, attached.eniId());
        Map<String, AttachedPolicy> held = attachedDevices.computeIfAbsent(primaryEniId,
                ignored -> new ConcurrentHashMap<>());
        if (held.values().stream().anyMatch(policy -> policy.device().device().equals(device)
                && !policy.device().eniId().equals(attached.eniId()))) {
            throw new IllegalStateException("Device " + device + " already carries another interface");
        }
        AttachedPolicy previous = held.put(attached.eniId(),
                new AttachedPolicy(attached, handle, prefixListsNow(attached, prefixLists)));
        UnnamedDevices unnamed = unnamedDevices.computeIfAbsent(primary.helperId(), ignored -> new UnnamedDevices());
        unnamed.expected.remove(attached.eniId());
        unnamed.devices.remove(device);
        try {
            refreshSurvivors();
            if (vpcRouting != null && !vpcRouting.isUnsatisfied()) {
                vpcRouting.get().attachInterface(primary.endpoint(), attached, device, closedDevices(primary));
            }
        } catch (RuntimeException failure) {
            if (previous == null) {
                held.remove(attached.eniId());
                unnamed.devices.add(device);
            } else {
                held.put(attached.eniId(), previous);
            }
            if (held.isEmpty()) {
                attachedDevices.remove(primaryEniId);
            }
            throw failure;
        }
    }

    /**
     * Withdraws {@link #attachDevice}'s policy; the device's chains are flushed by the namespace's next install. The
     * device is closed until {@link #settleDevices} finds it gone.
     */
    public synchronized void detachDevice(String primaryEniId, String attachedEniId) {
        Map<String, AttachedPolicy> held = attachedDevices.get(primaryEniId);
        AttachedPolicy removed = held == null ? null : held.remove(attachedEniId);
        if (removed == null) {
            return;
        }
        if (held.isEmpty()) {
            attachedDevices.remove(primaryEniId);
        }
        retiredDevices.computeIfAbsent(primaryEniId, ignored -> new LinkedHashSet<>()).add(removed.device());
        ProtectedEndpoint primary = endpoints.get(primaryEniId);
        if (primary != null) {
            unnamedDevices.computeIfAbsent(primary.helperId(), ignored -> new UnnamedDevices())
                    .devices.add(removed.device().device());
        }
        try {
            refreshSurvivors();
        } finally {
            // Also after a pass that failed: the next device gets this one's name, and must not get its routes.
            if (primary != null && vpcRouting != null && !vpcRouting.isUnsatisfied()) {
                vpcRouting.get().detachInterface(primary.endpoint(), attachedEniId, closedDevices(primary));
            }
        }
    }

    /** The device {@link #attachDevice} enforces for {@code attachedEniId}, if any. */
    public synchronized Optional<String> attachedDevice(String primaryEniId, String attachedEniId) {
        Map<String, AttachedPolicy> held = attachedDevices.get(primaryEniId);
        AttachedPolicy policy = held == null ? null : held.get(attachedEniId);
        return policy == null ? Optional.empty() : Optional.of(policy.device().device());
    }

    private List<AttachedPolicy> attachedOf(String primaryEniId) {
        return attachedDevices.getOrDefault(primaryEniId, Map.of()).values().stream()
                .sorted(Comparator.comparing(policy -> policy.endpoint().eniId())).toList();
    }

    public void updateIpv6Addresses(String eniId, List<String> addresses) {
        updateIpv6Addresses(null, eniId, addresses);
    }

    /**
     * Only where the ENI is {@code accountId}'s in its policy, or whosever it is for null. Not forced: a namespace with
     * no rule that depends on the addresses keeps its policy.
     */
    public synchronized void updateIpv6Addresses(String accountId, String eniId, List<String> addresses) {
        ProtectedEndpoint current = endpoints.get(eniId);
        if (current == null) {
            updateAttachedIpv6Addresses(accountId, eniId, addresses);
            return;
        }
        if (isOthers(accountId, current.endpoint())) {
            return;
        }
        ProtectedEndpoint updated = new ProtectedEndpoint(current.endpoint().withIpv6Addresses(addresses),
                current.helperId(), current.prefixLists(), current.dnsOrigin());
        endpoints.put(eniId, updated);
        try {
            refreshSurvivors();
        } catch (RuntimeException failure) {
            // Keep the caller's prior identity without restoring a helper retired during reconciliation.
            endpoints.replace(eniId, updated, current);
            throw failure;
        }
    }

    private static boolean isOthers(String accountId, SecurityGroupNftCompiler.Endpoint endpoint) {
        return accountId != null && !accountId.equals(endpoint.accountId());
    }

    private void updateAttachedIpv6Addresses(String accountId, String eniId, List<String> addresses) {
        for (Map<String, AttachedPolicy> held : attachedDevices.values()) {
            AttachedPolicy current = held.get(eniId);
            if (current == null || isOthers(accountId, current.endpoint())) {
                continue;
            }
            AttachedPolicy updated = new AttachedPolicy(current.endpoint().withIpv6Addresses(addresses),
                    current.device(), current.prefixLists());
            held.put(eniId, updated);
            try {
                refreshSurvivors();
            } catch (RuntimeException failure) {
                held.replace(eniId, updated, current);
                throw failure;
            }
            return;
        }
    }

    public void updateGroups(String eniId, Set<String> groupIds, Map<String, SecurityGroup> groups,
                             Map<String, List<String>> prefixLists) {
        updateGroups(null, eniId, groupIds, groups, prefixLists);
    }

    /** Only where the ENI is {@code accountId}'s in its policy, or whosever it is for null. */
    public synchronized void updateGroups(String accountId, String eniId, Set<String> groupIds,
                                          Map<String, SecurityGroup> groups,
                                          Map<String, List<String>> prefixLists) {
        ProtectedEndpoint current = endpoints.get(eniId);
        if (current == null) {
            updateAttachedGroups(accountId, eniId, groupIds, groups, prefixLists);
            return;
        }
        if (isOthers(accountId, current.endpoint())) {
            return;
        }
        SecurityGroupNftCompiler.Endpoint identity = current.endpoint();
        List<SecurityGroup> attached = groupIds.stream().map(groups::get).toList();
        if (attached.isEmpty() || attached.stream().anyMatch(group -> group == null)) {
            quarantine(current.helperId());
            throw new IllegalArgumentException("Protected endpoint needs valid security groups");
        }
        SecurityGroupNftCompiler.Endpoint updated = identity.withPolicy(Set.copyOf(groupIds), attached);
        endpoints.put(eniId, new ProtectedEndpoint(updated, current.helperId(), prefixListsNow(updated, prefixLists),
                current.dnsOrigin()));
        reconcileAll();
    }

    /**
     * The prefix lists that the rules of {@code endpoint} name now. The caller read {@code given} before it waited for
     * this monitor. A rule added since then can name another list, and that change's refresh ran without this endpoint
     * and is not repeated.
     */
    private Map<String, List<String>> prefixListsNow(SecurityGroupNftCompiler.Endpoint endpoint,
                                                     Map<String, List<String>> given) {
        return ec2 == null || ec2.isUnsatisfied() ? Map.copyOf(given)
                : Map.copyOf(ec2.get().policyPrefixLists(endpoint.accountId(), endpoint.region(), endpoint.groups()));
    }

    private void updateAttachedGroups(String accountId, String eniId, Set<String> groupIds,
                                      Map<String, SecurityGroup> groups, Map<String, List<String>> prefixLists) {
        for (Map.Entry<String, Map<String, AttachedPolicy>> entry : attachedDevices.entrySet()) {
            AttachedPolicy policy = entry.getValue().get(eniId);
            if (policy == null || isOthers(accountId, policy.endpoint())) {
                continue;
            }
            List<SecurityGroup> resolved = groupIds.stream().map(groups::get).toList();
            if (resolved.isEmpty() || resolved.stream().anyMatch(group -> group == null)) {
                quarantine(endpoints.get(entry.getKey()).helperId());
                throw new IllegalArgumentException("Protected endpoint needs valid security groups");
            }
            SecurityGroupNftCompiler.Endpoint updated = withGroups(policy.endpoint(), Set.copyOf(groupIds), resolved);
            entry.getValue().put(eniId, new AttachedPolicy(updated, policy.device(), prefixListsNow(updated, prefixLists)));
            reconcileAll();
            return;
        }
    }

    private static SecurityGroupNftCompiler.Endpoint withGroups(SecurityGroupNftCompiler.Endpoint identity,
                                                                Set<String> groupIds, List<SecurityGroup> groups) {
        return identity.withPolicy(groupIds, groups);
    }

    public synchronized void reconcileAll() {
        policyPass(true);
    }

    /**
     * The pass after a retirement, a change of addresses or a device attached or detached. Not forced: a namespace whose
     * verdicts never depended on what changed keeps its policy, as it does when a peer comes.
     */
    synchronized void refreshSurvivors() {
        policyPass(false);
    }

    /**
     * Brings the policies in a VPC up to its Interface endpoints for AWS services, which every plan reads as they are
     * now. A VPC without a namespace needs no pass, as one that comes later plans with them. Like {@link #enforcesAny}
     * this is read without the monitor, and in the same order.
     */
    public void refreshServiceEndpoints(String vpcId) {
        if (registering.values().stream().anyMatch(endpoint -> vpcId.equals(endpoint.vpcId()))
                || endpoints.values().stream().anyMatch(current -> vpcId.equals(current.endpoint().vpcId()))) {
            synchronized (this) {
                policyPass(false);
            }
        }
    }

    private int policyWriteConcurrency() {
        return config.network().securityGroupEnforcement().policyWriteConcurrency();
    }

    /** One pass over every namespace: retires those that stopped and brings the others to their complete policies. */
    private void policyPass(boolean force) {
        long started = System.nanoTime();
        try {
            settling(() -> {
                retireStoppedHelpers();
                converge(force);
            });
        } finally {
            policyPassNanos += System.nanoTime() - started;
        }
    }

    /** Runs what leaves every namespace with its complete policy, and records whether it did. */
    private void settling(Runnable work) {
        boolean settled = false;
        try {
            work.run();
            settled = true;
        } finally {
            policiesUnsettled = !settled;
        }
    }

    private void retireStoppedHelpers() {
        if (leftToShutdown()) {
            return;
        }
        List<Map.Entry<String, ProtectedEndpoint>> snapshot = new ArrayList<>(endpoints.entrySet());
        Set<String> running = running(snapshot.stream().map(entry -> entry.getValue().helperId()).distinct().toList());
        List<String> helpers = new ArrayList<>();
        for (Map.Entry<String, ProtectedEndpoint> entry : snapshot) {
            if (!running.contains(entry.getValue().helperId()) && endpoints.get(entry.getKey()) == entry.getValue()) {
                removeDnsOrigin(entry.getValue());
                endpoints.remove(entry.getKey());
                applied.remove(entry.getKey());
                pendingHelperCleanup.computeIfAbsent(entry.getKey(), ignored -> new HashSet<>())
                        .add(entry.getValue().helperId());
                peerPoliciesNeedRefresh = true;
                helpers.add(entry.getValue().helperId());
            }
        }
        quarantineAll(helpers);
    }

    /**
     * Which of these helpers run, asked in one call that Docker answers from its records. An inspection waits for its
     * container instead, and one that joins or leaves a network is locked until its turn among all others comes. A pass
     * would wait with it, and every namespace that starts waits for a pass.
     */
    private Set<String> running(List<String> helpers) {
        if (helpers.isEmpty()) {
            return Set.of();
        }
        // Without withShowAll, Docker lists the containers whose state it calls running, a paused one among them.
        return dockerClient.listContainersCmd().withIdFilter(helpers).exec().stream().map(Container::getId)
                .collect(Collectors.toSet());
    }

    /**
     * Brings every endpoint to its complete policy. Each install admits only peers that already
     * enforce the target's current identity, so the order of installs never opens a pair wider than
     * its complete policies. Endpoints whose identity peers do not know yet install first, withdrawing
     * their own accepts before peers learn them. {@code force} re-installs unchanged policies too.
     */
    private void converge(boolean force) {
        if (leftToShutdown()) {
            return;
        }
        while (true) {
            failedWrites = Set.of();
            try {
                convergePolicies(force);
                return;
            } catch (RuntimeException failure) {
                boolean retired = !shuttingDown && retiredAny(failure);
                if (shuttingDown) {
                    // A pass the shutdown interrupts fails on every helper it has left; all of them are going.
                    peerPoliciesNeedRefresh = true;
                    throw failure;
                }
                if (retired) {
                    continue;
                }
                LOG.warnv(failure, "Closing all {0} security-group namespaces until their policies can be written",
                        endpoints.size());
                quarantineAll(endpoints.values().stream().map(ProtectedEndpoint::helperId).toList());
                throw failure;
            }
        }
    }

    /**
     * Retires the helpers that no longer run, after a pass failed. True when there was one: its namespace took no more
     * policy because it left, which says nothing about the others. Each of those enforces the complete policy it had or
     * the one just written, as nftables takes a policy whole or not at all, and one that failed counts as unknown. So they
     * stay open and the next pass writes what is missing. It fails again for a helper that runs and takes no policy.
     *
     * <p>Docker breaks off a write in a helper that dies before it lists the helper as stopped. So a helper that took no
     * policy and runs no command either is closed by itself first, which stops it if it cannot be written, and has that
     * confirmed. One that runs commands has refused its policy, and one that leaves the question open may have.
     */
    private boolean retiredAny(RuntimeException failure) {
        int before = endpoints.size();
        try {
            if (!undisturbed() || !HelperProcess.mayHaveEnded(dockerClient, failedWrites)) {
                return false;
            }
            for (String helper : failedWrites) {
                if (!undisturbed()) {
                    return false;
                }
                quarantine(helper, true);
            }
            retireStoppedHelpers();
            if (endpoints.values().stream().anyMatch(endpoint -> failedWrites.contains(endpoint.helperId()))) {
                // It took the policy that closes it, so it runs.
                return false;
            }
        } catch (RuntimeException incomplete) {
            failure.addSuppressed(incomplete);
            return false;
        }
        int retired = before - endpoints.size();
        if (retired > 0) {
            LOG.debugv("Retrying security-group policies after retiring {0} stopped or missing helpers", retired);
        }
        return retired > 0;
    }

    /** Whether a command that fails says something about its helper: in a shutdown or an interrupted thread all fail. */
    private boolean undisturbed() {
        return !shuttingDown && !Thread.currentThread().isInterrupted();
    }

    private void convergePolicies(boolean force) {
        planning(() -> convergeRounds(force));
    }

    private void planning(Runnable work) {
        // Every policy compares every other namespace's identity, and the monitor keeps identities fixed. All are there
        // before any plan reads them, as the plans of a round are made side by side.
        passViews = new IdentityHashMap<>();
        endpoints.values().forEach(this::peerView);
        passEndpoints = new ConcurrentHashMap<>();
        try {
            work.run();
        } finally {
            passViews = null;
            passEndpoints = null;
        }
    }

    /** The Interface endpoints for AWS services in the VPC of {@code target}, whose namespace translates their use. */
    private List<SecurityGroupNftCompiler.ServiceEndpoint> serviceEndpoints(ProtectedEndpoint target) {
        if (ec2 == null || ec2.isUnsatisfied()) {
            return List.of();
        }
        Function<ClientVpc, List<SecurityGroupNftCompiler.ServiceEndpoint>> read =
                vpc -> ec2.get().serviceEndpoints(vpc.accountId(), vpc.region(), vpc.vpcId());
        ClientVpc vpc = target.dnsOrigin().vpc();
        return passEndpoints == null ? read.apply(vpc) : passEndpoints.computeIfAbsent(vpc, read);
    }

    private void convergeRounds(boolean force) {
        // A namespace that left takes its hot-attached devices with it.
        attachedDevices.keySet().retainAll(endpoints.keySet());
        retiredDevices.keySet().retainAll(endpoints.keySet());
        unnamedDevices.keySet().retainAll(endpoints.values().stream().map(ProtectedEndpoint::helperId)
                .collect(Collectors.toSet()));
        List<String> vpcResolvers = vpcResolvers();
        List<SecurityGroupNftCompiler.EmulatorOrigin> origins = emulatorOrigins();
        List<SelfAddress> self = selfAddresses();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            List<SecurityGroupNftCompiler.Endpoint> peers = peerEndpoints();
            // Read once per round, as the peers are: VPC routing holds its monitor across Docker I/O, so a
            // read per target made one pass wait behind each routing reconciliation in turn, with this
            // monitor held.
            Set<String> publicInstances = publicInstanceAddresses();
            List<ProtectedEndpoint> order = new ArrayList<>(endpoints.values());
            order.sort(Comparator.comparing(target -> target.endpoint().eniId()));
            // Freeze the partition before any install can teach a peer another identity.
            List<ProtectedEndpoint> unknown = new ArrayList<>();
            List<ProtectedEndpoint> stable = new ArrayList<>();
            for (ProtectedEndpoint target : order) {
                if (knownByAllPeers(target)) {
                    stable.add(target);
                } else {
                    unknown.add(target);
                }
            }
            boolean again = force && round == 0;
            Function<ProtectedEndpoint, Installation> planned =
                    target -> plan(target, peers, vpcResolvers, origins, self, publicInstances, again);
            // Withdraw old accepts before any peer learns a changed identity.
            boolean changed = installTogether(unknown, planned, false);
            changed |= installTogether(stable, planned, round < ROUNDS_THAT_GIVE_WAY);
            if (!changed && endpoints.values().stream().allMatch(this::complete)) {
                Set<DnsOrigin> found = Collections.newSetFromMap(new IdentityHashMap<>());
                endpoints.values().forEach(endpoint -> found.add(endpoint.dnsOrigin()));
                admittedOnce = found;
                return;
            }
        }
        throw new IllegalStateException("Security-group policies did not converge");
    }

    /**
     * Plans the policies of {@code targets} side by side, all from what is installed now, and then installs those that
     * changed. Each admits only peers that enforce its target's identity already, so none of them has to come first.
     * With {@code givesWay} it stops between two helpers for rule changes that wait, installs those and plans the rest
     * anew, so a rule change does not wait for all of them. True when Docker ran.
     */
    private boolean installTogether(List<ProtectedEndpoint> targets,
                                    Function<ProtectedEndpoint, Installation> planned, boolean givesWay) {
        boolean ran = false;
        List<ProtectedEndpoint> left = targets;
        while (true) {
            List<ProtectedEndpoint> now = left;
            Installation[] plans = new Installation[now.size()];
            PolicyApplyBatch.run(IntStream.range(0, plans.length).<Runnable>mapToObj(index -> () -> {
                requireRefreshing();
                plans[index] = planned.apply(now.get(index));
            }).toList(), Runtime.getRuntime().availableProcessors());
            Set<String> written = write(plans, givesWay);
            ran |= !written.isEmpty();
            left = new ArrayList<>();
            for (Installation plan : plans) {
                if (plan.changed() && !written.contains(plan.state().helperId())) {
                    left.add(endpoints.get(plan.eniId()));
                } else {
                    applied.put(plan.eniId(), plan.state());
                    retiredDevices.remove(plan.eniId());
                }
            }
            if (left.isEmpty()) {
                return ran;
            }
            installWaitingRules();
            // A rule change gives its namespaces their new groups.
            left.replaceAll(target -> endpoints.get(target.endpoint().eniId()));
        }
    }

    /** Writes the plans that change a policy, or part of them when it gives way. Returns the helpers it wrote. */
    private Set<String> write(Installation[] plans, boolean givesWay) {
        Map<String, List<Installation>> byHelper = new LinkedHashMap<>();
        for (Installation plan : plans) {
            if (plan.changed()) {
                byHelper.computeIfAbsent(plan.state().helperId(), ignored -> new ArrayList<>()).add(plan);
            }
        }
        Set<String> begun = ConcurrentHashMap.newKeySet();
        Set<String> finished = ConcurrentHashMap.newKeySet();
        try {
            // The monitor keeps identities fixed, and every worker finishes before publication or quarantine can write
            // to any helper again.
            PolicyApplyBatch.run(byHelper.entrySet().stream().<Runnable>map(batch -> () -> {
                requireRefreshing();
                begun.add(batch.getKey());
                for (Installation plan : batch.getValue()) {
                    apply(batch.getKey(), plan.state().rules());
                }
                finished.add(batch.getKey());
            }).toList(), policyWriteConcurrency(), () -> givesWay && !waitingRules.isEmpty());
        } catch (RuntimeException failure) {
            // What the others that began enforce now is not known. One that finished stays known to its peers: else the
            // next pass would refuse its new connections until all have learned it again.
            begun.forEach(helper -> byHelper.get(helper).forEach(plan -> {
                if (finished.contains(helper)) {
                    applied.put(plan.eniId(), plan.state());
                } else {
                    applied.remove(plan.eniId());
                }
            }));
            begun.removeAll(finished);
            failedWrites = begun;
            throw failure;
        }
        return begun;
    }

    /** Every registered endpoint in ENI order, so a policy's text depends only on its inputs. */
    private List<SecurityGroupNftCompiler.Endpoint> peerEndpoints() {
        List<SecurityGroupNftCompiler.Endpoint> peers = new ArrayList<>();
        endpoints.values().forEach(endpoint -> peers.add(endpoint.endpoint()));
        // A hot-attached interface is one more peer of its own VPC.
        attachedDevices.values().forEach(held -> held.values().forEach(policy -> peers.add(policy.endpoint())));
        peers.sort(Comparator.comparing(SecurityGroupNftCompiler.Endpoint::eniId));
        return List.copyOf(peers);
    }

    /** Installs {@code target}'s policy toward the peers that enforce its identity; true when Docker ran. */
    private boolean install(ProtectedEndpoint target, List<SecurityGroupNftCompiler.Endpoint> peers,
                            List<String> vpcResolvers, List<SecurityGroupNftCompiler.EmulatorOrigin> origins,
                            List<SelfAddress> self, Set<String> publicInstances, boolean force) {
        Installation plan = plan(target, peers, vpcResolvers, origins, self, publicInstances, force);
        if (plan.changed()) {
            applied.remove(plan.eniId());
            apply(plan.state().helperId(), plan.state().rules());
        }
        applied.put(plan.eniId(), plan.state());
        retiredDevices.remove(plan.eniId());
        return plan.changed();
    }

    private Installation plan(ProtectedEndpoint target, List<SecurityGroupNftCompiler.Endpoint> peers,
                              List<String> vpcResolvers, List<SecurityGroupNftCompiler.EmulatorOrigin> origins,
                              List<SelfAddress> self, Set<String> publicInstances, boolean force) {
        String eniId = target.endpoint().eniId();
        Set<String> admitted = endpoints.values().stream()
                .filter(peer -> peer != target && knows(peer, target))
                .map(peer -> peer.endpoint().eniId())
                .collect(Collectors.toSet());
        // A hot-attached interface's policy lives in its primary interface's namespace: it is admitted
        // exactly when that namespace is.
        Set<String> admittedPeers = new HashSet<>(admitted);
        admitted.forEach(primary -> attachedOf(primary).forEach(policy -> admittedPeers.add(policy.endpoint().eniId())));
        PolicyInputs inputs = new PolicyInputs(target, peers, vpcResolvers, origins, self, publicInstances,
                peer -> admittedPeers.contains(peer.eniId()), attachedOf(eniId));
        Map<String, PeerView> known = endpoints.values().stream()
                .filter(peer -> !peer.endpoint().eniId().equals(eniId))
                .collect(Collectors.toMap(peer -> peer.endpoint().eniId(), this::peerView));
        Applied current = applied.get(eniId);
        // A policy that decides every packet as the installed one does is not written again: a peer that comes or goes
        // changes no verdict of a namespace that accepts nothing in and everything out.
        String decisions = policy(inputs, true);
        boolean unchanged = current != null && current.helperId().equals(target.helperId())
                && current.decisions().equals(decisions);
        String rules = unchanged && !force ? current.rules() : policy(inputs, false);
        return new Installation(eniId, new Applied(target.helperId(), rules, decisions, Map.copyOf(known),
                Set.copyOf(admitted)), !unchanged || force);
    }

    /** Everything one endpoint's policy text depends on in one pass. */
    private record PolicyInputs(ProtectedEndpoint target, List<SecurityGroupNftCompiler.Endpoint> peers,
                                List<String> vpcResolvers, List<SecurityGroupNftCompiler.EmulatorOrigin> origins,
                                List<SelfAddress> self, Set<String> publicInstances,
                                Predicate<SecurityGroupNftCompiler.Endpoint> admitted, List<AttachedPolicy> held) {}

    /** The policy of {@code inputs}' endpoint and its hot-attached interfaces, or only what it decides. */
    private String policy(PolicyInputs inputs, boolean decisionsOnly) {
        SecurityGroupNftCompiler.Endpoint endpoint = inputs.target().endpoint();
        List<AttachedPolicy> held = inputs.held();
        if (lostGroup(endpoint) || held.stream().anyMatch(policy -> lostGroup(policy.endpoint()))) {
            return SecurityGroupNftCompiler.quarantineRuleset();
        }
        List<SecurityGroupNftCompiler.AttachedDevice> devices = held.stream().map(AttachedPolicy::device).toList();
        ClosedDevices closed = closedDevices(inputs.target());
        List<SecurityGroupNftCompiler.ServiceEndpoint> services = serviceEndpoints(inputs.target());
        List<String> emulatorAddresses = emulatorAddresses(endpoint, inputs.self());
        StringBuilder compiled = new StringBuilder(decisionsOnly
                ? SecurityGroupNftCompiler.decisions(endpoint, inputs.peers(), inputs.target().prefixLists(),
                        inputs.vpcResolvers(), isolatedAddressSpaces(), inputs.admitted(), inputs.origins(),
                        emulatorAddresses, inputs.publicInstances(), devices, closed, services)
                : SecurityGroupNftCompiler.compile(endpoint, inputs.peers(), inputs.target().prefixLists(),
                        inputs.vpcResolvers(), isolatedAddressSpaces(), inputs.admitted(), inputs.origins(),
                        emulatorAddresses, inputs.publicInstances(), devices, closed, services));
        for (AttachedPolicy policy : held) {
            compiled.append(decisionsOnly
                    ? SecurityGroupNftCompiler.attachedDecisions(policy.endpoint(), policy.device(), inputs.peers(),
                            policy.prefixLists(), inputs.admitted())
                    : SecurityGroupNftCompiler.compileAttached(policy.endpoint(), policy.device(), inputs.peers(),
                            policy.prefixLists(), inputs.admitted()));
        }
        for (SecurityGroupNftCompiler.AttachedDevice retired : retiredDevices.getOrDefault(endpoint.eniId(), Set.of())) {
            if (held.stream().noneMatch(policy -> policy.device().equals(retired))) {
                compiled.append("flush chain inet floci_sg ").append(retired.ingressChain()).append('\n')
                        .append("flush chain inet floci_sg ").append(retired.egressChain()).append('\n')
                        .append("add chain inet floci_sg ").append(retired.forwardIngressChain()).append('\n')
                        .append("add chain inet floci_sg ").append(retired.forwardEgressChain()).append('\n')
                        .append("flush chain inet floci_sg ").append(retired.forwardIngressChain()).append('\n')
                        .append("flush chain inet floci_sg ").append(retired.forwardEgressChain()).append('\n');
            }
        }
        return compiled.toString();
    }

    private record Installation(String eniId, Applied state, boolean changed) {}

    /** Whether {@code holder}'s installed table enforces {@code subject}'s current identity. */
    private boolean knows(ProtectedEndpoint holder, ProtectedEndpoint subject) {
        Applied state = applied.get(holder.endpoint().eniId());
        return state != null && state.helperId().equals(holder.helperId())
                && peerView(subject).equals(state.known().get(subject.endpoint().eniId()));
    }

    private boolean knownByAllPeers(ProtectedEndpoint target) {
        return endpoints.values().stream()
                .filter(peer -> peer != target)
                .allMatch(peer -> knows(peer, target));
    }

    /** The endpoint and every peer enforce their complete policies toward each other. */
    private boolean complete(ProtectedEndpoint target) {
        Applied state = applied.get(target.endpoint().eniId());
        if (state == null || !state.helperId().equals(target.helperId())) {
            return false;
        }
        for (ProtectedEndpoint peer : endpoints.values()) {
            if (peer == target) {
                continue;
            }
            Applied peerState = applied.get(peer.endpoint().eniId());
            if (!knows(target, peer) || !state.admitted().contains(peer.endpoint().eniId())
                    || !knows(peer, target) || peerState == null
                    || !peerState.admitted().contains(target.endpoint().eniId())) {
                return false;
            }
        }
        return true;
    }

    /** The parts of an endpoint's identity that its peers' compiled policies depend on. */
    private record PeerView(String helperId, String accountId, String region, String vpcId,
                            String transportAddress, List<String> transportAddresses,
                            List<String> logicalIpv6Addresses, boolean ipv6InDns, boolean ipv6InVpc,
                            SecurityGroupPolicy.Peer peer,
                            List<AttachedView> attached) {
        static PeerView of(ProtectedEndpoint endpoint, List<AttachedPolicy> attached) {
            SecurityGroupNftCompiler.Endpoint identity = endpoint.endpoint();
            return new PeerView(endpoint.helperId(), identity.accountId(), identity.region(), identity.vpcId(),
                    identity.transportAddress(), identity.transports(), identity.logicalIpv6Addresses(),
                    identity.ipv6InDns(), identity.ipv6InVpc(), identity.peer(), attached.stream().map(AttachedView::of).toList());
        }
    }

    /** The parts of a hot-attached interface's identity that peers' compiled policies depend on. */
    private record AttachedView(String eniId, String device, String accountId, String region, String vpcId,
                                List<String> transportAddresses, List<String> logicalIpv6Addresses,
                                SecurityGroupPolicy.Peer peer) {
        static AttachedView of(AttachedPolicy policy) {
            SecurityGroupNftCompiler.Endpoint identity = policy.endpoint();
            return new AttachedView(identity.eniId(), policy.device().device(), identity.accountId(),
                    identity.region(), identity.vpcId(), identity.transports(), identity.logicalIpv6Addresses(),
                    identity.peer());
        }
    }

    /** A namespace's identity for its peers, its hot-attached interfaces included. */
    private PeerView peerView(ProtectedEndpoint endpoint) {
        return passViews == null ? PeerView.of(endpoint, attachedOf(endpoint.endpoint().eniId()))
                : passViews.computeIfAbsent(endpoint,
                        ignored -> PeerView.of(endpoint, attachedOf(endpoint.endpoint().eniId())));
    }

    /** The installed policy, what it decides, and the peers it is complete toward. */
    private record Applied(String helperId, String rules, String decisions, Map<String, PeerView> known,
                           Set<String> admitted) {}

    private record DnsOrigin(String eniId, String helperId, ClientVpc vpc, List<String> transportAddresses,
                             String nativeNetwork, String transportAddress, List<String> routeAddresses) {}

    /**
     * Every address the endpoint really holds: its Docker addresses, including its VPC address when
     * attached to a VPC network. A private address without a VPC network exists only on paper and
     * stays dialable as whatever host owns it.
     */
    private static List<String> routeAddresses(SecurityGroupNftCompiler.Endpoint endpoint) {
        Set<String> addresses = new LinkedHashSet<>();
        endpoint.transports().forEach(address -> addresses.add(canonicalAddress(address)));
        endpoint.additionalTransportAddresses().forEach(address -> addresses.add(canonicalAddress(address)));
        return List.copyOf(addresses);
    }

    /** The groups of an account in a Region by id, and the prefix lists that their rules name. */
    public record Rules(Map<String, SecurityGroup> groups, Map<String, List<String>> prefixLists) {}

    /**
     * {@link #refreshPolicies(String, String, Map, Map)} with what {@code current} reads once no other pass runs. Read
     * before, it would lack the group of a namespace that registered while this waited.
     */
    public synchronized void refreshPolicies(String accountId, String region, Supplier<Rules> current) {
        Rules rules = current.get();
        refreshPolicies(accountId, region, rules.groups(), rules.prefixLists());
    }

    /** A change of the rules of {@code groupIds}, until they are in force. */
    private record RuleChange(String accountId, String region, Set<String> groupIds, Supplier<Rules> current,
                              CompletableFuture<Void> done) {}

    /**
     * Installs what {@code current} reads for the rules of {@code groupIds}, in the namespaces that hold one of them.
     * Those rules are in no other policy, so what peers that come or go still have to be told is left to their own
     * pass: the caller would otherwise write it to every namespace of the emulator before its own change. When this
     * returns, the changed rules are in force. A pass that runs meanwhile installs them in between, or this does once
     * it has the monitor.
     */
    public void refreshRules(String accountId, String region, Set<String> groupIds, Supplier<Rules> current) {
        RuleChange change = new RuleChange(accountId, region, Set.copyOf(groupIds),
                () -> RequestScopes.callAs(accountId, region, current), new CompletableFuture<>());
        waitingRules.add(change);
        Thread.ofVirtual().name("security-group-rules").start(() -> installInTurn(change));
        try {
            change.done().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted awaiting changed security-group rules", e);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException failure ? failure
                    : new IllegalStateException("Could not install changed security-group rules", e.getCause());
        }
    }

    private synchronized void installInTurn(RuleChange change) {
        waitingRules.remove(change);
        if (change.done().isDone()) {
            return;
        }
        try {
            refreshRulesAlone(change.accountId(), change.region(), change.groupIds(), change.current());
            change.done().complete(null);
        } catch (Throwable failure) {
            change.done().completeExceptionally(failure);
        }
    }

    /**
     * Installs the rule changes that wait, with the monitor held and no policy being written. Those that fail are left
     * to {@link #installInTurn}.
     */
    private void installWaitingRules() {
        List<RuleChange> waiting = new ArrayList<>();
        for (RuleChange next = waitingRules.poll(); next != null; next = waitingRules.poll()) {
            waiting.add(next);
        }
        waiting.stream().collect(Collectors.groupingBy(change -> List.of(change.accountId(), change.region())))
                .values().forEach(this::installBetween);
    }

    private void installBetween(List<RuleChange> changes) {
        RuleChange any = changes.getFirst();
        try {
            // Each has stored its rules before it came here, so one look sees them all.
            Rules rules = any.current().get();
            takeUp(any.accountId(), any.region(), rules.groups(), rules.prefixLists()).forEach(this::close);
            // The plans are made side by side and only read these.
            endpoints.values().forEach(this::peerView);
            installRules(any.accountId(), any.region(), changes.stream()
                    .flatMap(change -> change.groupIds().stream()).collect(Collectors.toSet()));
            changes.forEach(change -> change.done().complete(null));
        } catch (RuntimeException failure) {
            LOG.debugv(failure, "Left changed rules of {0} to a pass of their own", any.region());
        }
    }

    /** {@link #refreshRules} for a caller that has the monitor, or gets it when no pass runs. */
    synchronized void refreshRulesAlone(String accountId, String region, Set<String> groupIds,
                                        Supplier<Rules> current) {
        Rules rules = current.get();
        if (policiesUnsettled) {
            // A pass that failed closed namespaces, which only a whole one opens again.
            refreshPolicies(accountId, region, rules.groups(), rules.prefixLists());
            return;
        }
        List<ProtectedEndpoint> closing = takeUp(accountId, region, rules.groups(), rules.prefixLists());
        if (!closing.isEmpty()) {
            closeAndPass(closing);
            return;
        }
        if (leftToShutdown()) {
            return;
        }
        long started = System.nanoTime();
        try {
            planning(() -> installRules(accountId, region, groupIds));
            policyPassNanos += System.nanoTime() - started;
        } catch (RuntimeException failure) {
            // Such as a helper that stopped meanwhile. The pass retires it, or closes what it cannot bring up to date.
            LOG.debugv(failure, "Could not install changed rules of {0} alone", groupIds);
            policyPass(false);
        }
    }

    private void installRules(String accountId, String region, Set<String> groupIds) {
        List<ProtectedEndpoint> holders = endpoints.values().stream()
                .filter(target -> holdsAny(target.endpoint(), accountId, region, groupIds)
                        || attachedOf(target.endpoint().eniId()).stream()
                                .anyMatch(held -> holdsAny(held.endpoint(), accountId, region, groupIds)))
                .toList();
        List<SecurityGroupNftCompiler.Endpoint> peers = peerEndpoints();
        List<String> resolvers = vpcResolvers();
        List<SecurityGroupNftCompiler.EmulatorOrigin> origins = emulatorOrigins();
        List<SelfAddress> self = selfAddresses();
        Set<String> publicInstances = publicInstanceAddresses();
        installTogether(holders, target -> plan(target, peers, resolvers, origins, self, publicInstances, false), false);
    }

    /**
     * Refreshes the caller's EC2 instances and ECS tasks after a control-plane rule change. An interface one of whose
     * groups was deleted has its namespace closed, until it gets other groups.
     */
    public synchronized void refreshPolicies(String accountId, String region, Map<String, SecurityGroup> groups,
                                             Map<String, List<String>> prefixLists) {
        closeAndPass(takeUp(accountId, region, groups, prefixLists));
    }

    /** Gives the account's interfaces in the Region their groups as they are now. Returns those that lost one. */
    private List<ProtectedEndpoint> takeUp(String accountId, String region, Map<String, SecurityGroup> groups,
                                           Map<String, List<String>> prefixLists) {
        List<ProtectedEndpoint> closing = new ArrayList<>();
        for (Map.Entry<String, ProtectedEndpoint> entry : new ArrayList<>(endpoints.entrySet())) {
            ProtectedEndpoint current = entry.getValue();
            SecurityGroupNftCompiler.Endpoint identity = current.endpoint();
            if (!accountId.equals(identity.accountId()) || !region.equals(identity.region())) {
                continue;
            }
            SecurityGroupNftCompiler.Endpoint updated = withCurrentGroups(identity, groups);
            if (lostGroup(updated) && !lostGroup(identity)) {
                closing.add(current);
            }
            endpoints.put(entry.getKey(), new ProtectedEndpoint(updated, current.helperId(),
                    Map.copyOf(prefixLists), current.dnsOrigin()));
        }
        for (Map.Entry<String, Map<String, AttachedPolicy>> held : attachedDevices.entrySet()) {
            for (Map.Entry<String, AttachedPolicy> entry : held.getValue().entrySet()) {
                SecurityGroupNftCompiler.Endpoint identity = entry.getValue().endpoint();
                if (!accountId.equals(identity.accountId()) || !region.equals(identity.region())) {
                    continue;
                }
                SecurityGroupNftCompiler.Endpoint updated = withCurrentGroups(identity, groups);
                ProtectedEndpoint primary = endpoints.get(held.getKey());
                if (primary != null && lostGroup(updated) && !lostGroup(identity)) {
                    closing.add(primary);
                }
                entry.setValue(new AttachedPolicy(updated, entry.getValue().device(), Map.copyOf(prefixLists)));
            }
        }
        return closing;
    }

    private void closeAndPass(List<ProtectedEndpoint> closing) {
        try {
            // Before the pass, in which a helper that takes no policy closes every namespace: here it is stopped.
            closing.forEach(this::close);
        } finally {
            policyPass(false);
        }
    }

    /** Closes the namespace of {@code target}. Its peers keep their policies toward it, as it lets nothing through. */
    private void close(ProtectedEndpoint target) {
        if (leftToShutdown()) {
            return;
        }
        String eniId = target.endpoint().eniId();
        Applied before = applied.get(eniId);
        quarantine(target.helperId());
        if (before != null) {
            String closed = SecurityGroupNftCompiler.quarantineRuleset();
            applied.put(eniId, new Applied(target.helperId(), closed, closed, before.known(), before.admitted()));
        }
    }

    /** {@code identity} with its groups as they are in {@code groups}, or with none once one of them is gone. */
    private static SecurityGroupNftCompiler.Endpoint withCurrentGroups(SecurityGroupNftCompiler.Endpoint identity,
                                                                       Map<String, SecurityGroup> groups) {
        if (identity.groupIds().isEmpty()) {
            // An interface without security groups, as a network load balancer can have, keeps the rules it came with.
            return identity;
        }
        List<SecurityGroup> current = identity.groupIds().stream().map(groups::get).filter(Objects::nonNull).toList();
        return withGroups(identity, identity.groupIds(),
                current.size() == identity.groupIds().size() ? current : List.of());
    }

    /** Whether a security group of {@code endpoint} was deleted, as {@link #withCurrentGroups} records it. */
    private static boolean lostGroup(SecurityGroupNftCompiler.Endpoint endpoint) {
        return !endpoint.groupIds().isEmpty() && endpoint.groups().isEmpty();
    }

    /**
     * Re-installs every policy whose load-balancer admission changed, on the peer-refresh executor,
     * so the caller never waits on Docker or this monitor.
     */
    public void emulatorOriginsChanged() {
        if (enabled() && emulatorOriginRefreshQueued.compareAndSet(false, true)) {
            try {
                peerRefresh.execute(() -> {
                    // Cleared first: a change after this point queues another pass that sees it.
                    emulatorOriginRefreshQueued.set(false);
                    refreshPeers();
                });
            } catch (RuntimeException e) {
                emulatorOriginRefreshQueued.set(false);
                throw e;
            }
        }
    }

    /**
     * Load balancers whose traffic Floci sends from {@link #emulatorAddresses()}, read once per pass.
     * A source that fails admits nothing rather than quarantining every endpoint.
     */
    private List<SecurityGroupNftCompiler.EmulatorOrigin> emulatorOrigins() {
        if (emulatorOriginSources == null || emulatorOriginSources.isUnsatisfied()) {
            return List.of();
        }
        List<SecurityGroupNftCompiler.EmulatorOrigin> origins = new ArrayList<>();
        emulatorOriginSources.stream().forEach(source -> {
            String key = source.getClass().getName();
            try {
                List<SecurityGroupNftCompiler.EmulatorOrigin> read = List.copyOf(source.emulatorOrigins());
                lastEmulatorOrigins.put(key, read);
                origins.addAll(read);
            } catch (RuntimeException e) {
                // Keep what this source last reported rather than closing or opening every target.
                LOG.warnv(e, "Could not read load-balancer security groups from {0}; keeping its last answer", key);
                origins.addAll(lastEmulatorOrigins.getOrDefault(key, List.of()));
            }
        });
        return origins.stream().distinct().toList();
    }

    /** One of Floci's own container addresses, with its network's prefix length. */
    private record SelfAddress(String address, int prefixLength) {}

    /** Floci's own container addresses, read once per pass; empty outside a container or in unit tests. */
    private List<SelfAddress> selfAddresses() {
        if (currentContainer == null) {
            return List.of();
        }
        try {
            Optional<String> self = currentContainer.resolveContainerId();
            if (self.isEmpty()) {
                return lastSelfAddresses;
            }
            List<SelfAddress> addresses = new ArrayList<>();
            dockerClient.inspectContainerCmd(self.get()).exec().getNetworkSettings().getNetworks().values()
                    .forEach(network -> {
                        if (network.getIpAddress() != null && !network.getIpAddress().isBlank()
                                && network.getIpPrefixLen() != null) {
                            addresses.add(new SelfAddress(network.getIpAddress(), network.getIpPrefixLen()));
                        }
                    });
            lastSelfAddresses = List.copyOf(addresses);
            return lastSelfAddresses;
        } catch (RuntimeException e) {
            // A transient inspect failure must not move admission to an address Floci does not dial from.
            LOG.warnv("Could not inspect Floci''s own networks, keeping the last answer: {0}", e.getMessage());
            return lastSelfAddresses;
        }
    }

    /**
     * The addresses Floci's own connections to {@code target} leave from: its address on the Docker
     * network it shares with the target, the target's VPC network first where Floci joined it. Only
     * that network's address is admitted, so traffic Floci sends elsewhere never matches. Floci outside
     * Docker reaches containers from a gateway every host process shares, so it admits nothing.
     */
    private List<String> emulatorAddresses(SecurityGroupNftCompiler.Endpoint target, List<SelfAddress> self) {
        if (containerDetector != null && !containerDetector.isRunningInContainer()) {
            return List.of();
        }
        if (self.isEmpty()) {
            return embeddedDnsServer.getServerIp().map(List::of).orElse(List.of());
        }
        List<String> preferred = isolatedAddressSpaces() ? List.of()
                : List.copyOf(new TreeSet<>(target.additionalTransportAddresses()));
        for (List<String> reached : List.of(preferred, target.transportAddress() == null
                ? List.<String>of() : List.of(target.transportAddress()))) {
            List<String> matched = self.stream()
                    .filter(own -> reached.stream().anyMatch(address ->
                            SecurityGroupPolicy.inCidr(address, own.address() + "/" + own.prefixLength())))
                    .map(SelfAddress::address).sorted().toList();
            if (!matched.isEmpty()) {
                return matched;
            }
        }
        return List.of();
    }

    /**
     * Floci's embedded DNS stands in for the VPC's Amazon DNS server, the one resolver security
     * groups never filter on AWS. The fallback resolvers are ordinary internet destinations.
     */
    List<String> vpcResolvers() {
        Set<String> resolvers = new LinkedHashSet<>();
        embeddedDnsServer.getServerIp().ifPresent(resolvers::add);
        resolvers.addAll(embeddedDnsServer.networkResolverIps());
        return List.copyOf(resolvers);
    }

    /** The resolver every container Floci launches is given ({@code withEmbeddedDns}); null while it isn't serving. */
    String primaryResolver() {
        return embeddedDnsServer.getServerIp().orElse(null);
    }

    String namespaceResolver(String networkMode) {
        String primary = embeddedDnsServer.getServerIp().orElse(null);
        if (primary == null || currentContainer == null || networkMode == null || networkMode.isBlank()
                || networkMode.startsWith("container:") || Set.of("host", "none", "bridge", "default")
                .contains(networkMode)) {
            return primary;
        }
        Optional<String> self = currentContainer.resolveContainerId();
        if (self.isEmpty()) {
            return primary;
        }
        Network network = dockerClient.inspectNetworkCmd().withNetworkId(networkMode).exec();
        boolean internal = Boolean.TRUE.equals(network.getInternal());
        Map<String, ContainerNetwork> connected = dockerClient.inspectContainerCmd(self.orElseThrow()).exec()
                .getNetworkSettings().getNetworks();
        String address = connected == null ? null : connected.values().stream()
                .filter(candidate -> network.getId().equals(candidate.getNetworkID()))
                .map(ContainerNetwork::getIpAddress)
                .filter(ip -> ip != null && !ip.isBlank())
                .findFirst().orElse(null);
        if (address == null) {
            if (internal) {
                throw new IllegalStateException("Floci has no owned resolver address on internal network "
                        + networkMode);
            }
            return primary;
        }
        // Docker keeps user-defined bridges apart, so a namespace on a network Floci joins besides its own (an EC2
        // instance's VPC network) reaches Floci's resolver at Floci's address on that network, internal or not.
        return address.equals(primary) ? primary : embeddedDnsServer.resolverOnLocalAddress(address);
    }

    private void quarantineAll(List<String> helperIds) {
        RuntimeException failure = null;
        for (String helperId : new LinkedHashSet<>(helperIds)) {
            if (leftToShutdown()) {
                break;
            }
            try {
                quarantine(helperId);
            } catch (RuntimeException stopFailure) {
                if (failure == null) {
                    failure = stopFailure;
                } else {
                    failure.addSuppressed(stopFailure);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void quarantine(String helperId) {
        quarantine(helperId, false);
    }

    /**
     * As {@link #quarantine(String)}. With {@code ended} the helper has probably ended, so it is no fault that it takes
     * no policy, and it is not stopped once the pass is disturbed.
     */
    private void quarantine(String helperId, boolean ended) {
        applied.values().removeIf(state -> state.helperId().equals(helperId));
        boolean helperUnavailable = false;
        try {
            InspectContainerResponse helper = dockerClient.inspectContainerCmd(helperId).exec();
            if (helper != null && helper.getState() != null) {
                InspectContainerResponse.ContainerState state = helper.getState();
                helperUnavailable = ("exited".equals(state.getStatus()) || "dead".equals(state.getStatus()))
                        && Boolean.FALSE.equals(state.getRunning());
            }
        } catch (NotFoundException absent) {
            helperUnavailable = true;
        } catch (RuntimeException inspectionFailure) {
            LOG.debugv(inspectionFailure, "Could not inspect security-group helper {0}; attempting quarantine", helperId);
        }
        if (helperUnavailable) {
            // Joined workloads can retain the namespace after its helper has stopped or been removed.
            stopNamespaceWorkloads(helperId);
            return;
        }
        try {
            apply(helperId, SecurityGroupNftCompiler.quarantineRuleset());
        } catch (Exception e) {
            if (ended && !undisturbed()) {
                throw new IllegalStateException("Could not close security-group helper " + helperId, e);
            }
            if (ended) {
                LOG.debugv("Security-group helper {0} takes no policy; stopping it", helperId);
            } else {
                LOG.errorv(e, "Failed to quarantine security-group helper {0}", helperId);
            }
            RuntimeException failure = null;
            try {
                stopNamespaceWorkloads(helperId);
            } catch (RuntimeException stopFailure) {
                failure = stopFailure;
            }
            try {
                if (stopExactContainer(helperId) && undisturbed()) {
                    // One that is leaving has no interface here any more.
                    endpoints.entrySet().stream().filter(entry -> helperId.equals(entry.getValue().helperId()))
                            .map(Map.Entry::getKey).findFirst()
                            .ifPresent(eniId -> stopped(new StoppedHelper(helperId, eniId, e.getMessage())));
                }
            } catch (RuntimeException stopFailure) {
                if (failure == null) {
                    failure = stopFailure;
                } else {
                    failure.addSuppressed(stopFailure);
                }
            }
            if (failure != null) {
                throw new IllegalStateException("Could not retire security-group namespace " + helperId, failure);
            }
        }
    }

    private void stopNamespaceWorkloads(String helperId) {
        RuntimeException failure = null;
        for (Container container : dockerClient.listContainersCmd().exec()) {
            try {
                InspectContainerResponse inspect = dockerClient.inspectContainerCmd(container.getId()).exec();
                if (inspect.getHostConfig() != null && ("container:" + helperId)
                        .equals(inspect.getHostConfig().getNetworkMode())) {
                    stopExactContainer(container.getId());
                }
            } catch (NotFoundException expected) {
                // A concurrently removed workload no longer retains the namespace.
            } catch (RuntimeException stopFailure) {
                if (failure == null) {
                    failure = stopFailure;
                } else {
                    failure.addSuppressed(stopFailure);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** @return false if it had stopped already */
    private boolean stopExactContainer(String containerId) {
        try {
            InspectContainerResponse before = dockerClient.inspectContainerCmd(containerId).exec();
            if (!containerId.equals(before.getId())) {
                throw new IllegalStateException("Container identity changed before namespace retirement");
            }
            if (before.getState() != null && Boolean.FALSE.equals(before.getState().getRunning())) {
                return false;
            }
            boolean stopped = true;
            try {
                dockerClient.stopContainerCmd(containerId).withTimeout(0).exec();
            } catch (NotModifiedException ended) {
                // It ended by itself meanwhile, which the inspection confirms.
                stopped = false;
            }
            InspectContainerResponse after = dockerClient.inspectContainerCmd(containerId).exec();
            if (!containerId.equals(after.getId()) || after.getState() == null
                    || !Boolean.FALSE.equals(after.getState().getRunning())) {
                throw new IllegalStateException("Container retirement is not confirmed: " + containerId);
            }
            return stopped;
        } catch (NotFoundException expected) {
            // An absent exact container cannot retain or write this namespace.
            return false;
        }
    }

    private void removeNamespaceWorkloads(String helperId) {
        for (Container container : dockerClient.listContainersCmd().withShowAll(true).exec()) {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(container.getId()).exec();
            if (inspect.getHostConfig() != null && ("container:" + helperId)
                    .equals(inspect.getHostConfig().getNetworkMode())) {
                lifecycleManager.removeIfExists(container.getId());
            }
        }
    }

    private void apply(String helperId, String script) {
        if (uncertainPolicyWriters.contains(helperId)) {
            throw new IllegalStateException("Unresolved remote policy writer for " + helperId);
        }
        try (PolicyWriterJournal.Lease lease = ownedPolicyWriter(helperId)) {
            applyOwned(helperId, script, lease);
        }
    }

    private PolicyWriterJournal.Lease ownedPolicyWriter(String helperId) {
        PolicyWriterJournal.Lease lease = null;
        try {
            lease = policyWriters.acquire(helperId);
            if (lease.pendingExecId() != null) {
                throw new IllegalStateException("Unresolved durable policy writer for " + helperId);
            }
            return lease;
        } catch (RuntimeException failure) {
            uncertainPolicyWriters.add(helperId);
            if (lease != null) {
                try {
                    lease.close();
                } catch (RuntimeException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        }
    }

    /**
     * The command that installs the policy {@code script}, which it carries in its arguments. A file copied into the
     * helper first would do, too, but Docker takes longer for that the more mounts its host has. And a command that
     * reads its standard input can, rarely, wait for it many seconds long. nft starts only when gunzip has confirmed the
     * policy's length and checksum.
     */
    static String[] policyWriter(String script) {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(packed)) {
            gzip.write(script.getBytes(StandardCharsets.UTF_8));
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        String text = Base64.getEncoder().encodeToString(packed.toByteArray());
        if (text.length() > MAX_PACKED_POLICY) {
            throw new IllegalStateException("The security-group policy is too large to install: compressed it has "
                    + text.length() + " bytes, and a command can carry " + MAX_PACKED_POLICY);
        }
        List<String> command = new ArrayList<>(List.of("sh", "-c", POLICY_WRITER, "floci-policy"));
        for (int start = 0; start < text.length(); start += MAX_ARGUMENT) {
            command.add(text.substring(start, Math.min(text.length(), start + MAX_ARGUMENT)));
        }
        return command.toArray(String[]::new);
    }

    private void applyOwned(String helperId, String script, PolicyWriterJournal.Lease lease) {
        String[] command = policyWriter(script);
        for (int attempt = 0; attempt < 120; attempt++) {
            try {
                // Sent again after a broken connection: one more command that never starts does nothing.
                String execId = DockerRetry.call(SEND_ATTEMPTS, SEND_BACKOFF_MS,
                        () -> dockerClient.execCreateCmd(helperId).withAttachStdout(true).withAttachStderr(true)
                                .withCmd(command).exec().getId());
                // This must be durable before exec-start can make the policy writer live.
                lease.started(execId);
                StringBuilder output = new StringBuilder();
                Exception streamFailure = null;
                try (ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<Frame>() {
                    @Override public void onNext(Frame frame) {
                        output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }) {
                    boolean completed = dockerClient.execStartCmd(execId)
                            .exec(callback).awaitCompletion(15, TimeUnit.SECONDS);
                    if (!completed) {
                        streamFailure = new IllegalStateException("nft command timed out");
                    }
                } catch (Exception failure) {
                    streamFailure = failure;
                    if (failure instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
                Long exit;
                try {
                    exit = terminalPolicyWriter(helperId, execId);
                    lease.completed(execId);
                } catch (RuntimeException unresolved) {
                    if (streamFailure != null) {
                        unresolved.addSuppressed(streamFailure);
                    }
                    uncertainPolicyWriters.add(helperId);
                    throw new IllegalStateException("Unresolved remote policy writer for " + helperId, unresolved);
                }
                if (exit != null && exit == 0) {
                    return;
                }
                if (output.toString().contains("not found") && attempt < 119) {
                    Thread.sleep(500);
                    continue;
                }
                throw new IllegalStateException("nft rejected security-group policy: " + output);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted installing security-group policy", e);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to install security-group policy", e);
            }
        }
    }

    private Long terminalPolicyWriter(String helperId, String execId) {
        InspectExecResponse result = dockerClient.inspectExecCmd(execId).exec();
        if (result == null || !execId.equals(result.getId()) || !helperId.equals(result.getContainerID())
                || !Boolean.FALSE.equals(result.isRunning()) || result.getExitCodeLong() == null) {
            throw new IllegalStateException("Remote nft command has no exact terminal result");
        }
        return result.getExitCodeLong();
    }

    /**
     * A namespace helper and its addresses. {@code resolver} is the resolver Floci gave the workloads that join it:
     * the one a protected namespace's resolver file names, or Floci's embedded DNS for a shared one; null when Floci
     * gave none (its DNS server was not listening) or cannot tell, as for a restarted helper.
     */
    public record Namespace(String helperId, String transportAddress, String transportIpv6Address, String resolver) {
        public Namespace(String helperId, String transportAddress) {
            this(helperId, transportAddress, null, null);
        }

        public Namespace(String helperId, String transportAddress, String transportIpv6Address) {
            this(helperId, transportAddress, transportIpv6Address, null);
        }
    }
    private record ProtectedEndpoint(SecurityGroupNftCompiler.Endpoint endpoint, String helperId,
                                     Map<String, List<String>> prefixLists, DnsOrigin dnsOrigin) {}

    private record AttachedPolicy(SecurityGroupNftCompiler.Endpoint endpoint,
                                  SecurityGroupNftCompiler.AttachedDevice device,
                                  Map<String, List<String>> prefixLists) {}

    /**
     * Starts again the protected helper {@code helperId}, stopped by a Docker or host restart, with its default-deny
     * table, before any workload of its namespace runs: a restarted container gets a new network namespace, without
     * the table {@link #createNamespace} applied. {@link #register} then loads its policy, as at launch.
     *
     * <p>Under the lock policies are applied with, so none is applied to a helper that has no table yet. A helper
     * another caller started meanwhile keeps the table it has, and one that gets no table is stopped again, so the
     * next attempt starts it afresh.
     */
    public synchronized void restartNamespace(String helperId) {
        if (!enabled()) {
            throw new IllegalStateException("Security-group enforcement is disabled");
        }
        if (Boolean.TRUE.equals(dockerClient.inspectContainerCmd(helperId).exec().getState().getRunning())) {
            return;
        }
        // The new network namespace holds nothing of what the stopped one enforced.
        applied.values().removeIf(state -> state.helperId().equals(helperId));
        dockerClient.startContainerCmd(helperId).exec();
        try {
            apply(helperId, SecurityGroupNftCompiler.initialRuleset());
        } catch (RuntimeException e) {
            try {
                dockerClient.stopContainerCmd(helperId).withTimeout(0).exec();
            } catch (RuntimeException stopFailure) {
                e.addSuppressed(stopFailure);
            }
            throw e;
        }
    }

    public Namespace createSharedNamespace(String service, String resourceId, String accountId, String region,
                                           Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                           Map<String, String> extraLabels, String hostIp, List<String> linkLocalIps) {
        return createSharedNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, null, false, linkLocalIps);
    }

    /** Gives a shared task namespace the same workload hosts, IPv6 and link-local settings as a protected one. */
    /** Composes additional workload hosts with the namespace's existing link-local addressing. */
    public Namespace createSharedNamespace(String service, String resourceId, String accountId, String region,
                                     Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                     Map<String, String> extraLabels, String hostIp, List<String> linkLocalIps,
                                     List<String> extraHosts) {
        return createSharedNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, null, false, linkLocalIps, extraHosts);
    }

    /**
     * IPv6 on for the whole namespace and for the interface Docker gives the helper on its network, which a workload
     * sharing the namespace sees as its eth0. The namespace-wide settings do not reach that interface: Docker turns
     * IPv6 off on an IPv4-only network's interface whatever {@code all} says, so it is asked for on the endpoint
     * too. The kernel then gives the interface its fe80:: link-local address, as an ENI always has one; nothing
     * here adds a routable IPv6 address or route.
     */
    static void enableIpv6(ContainerBuilder.Builder builder) {
        builder.withNetworkSysctl("net.ipv6.conf.all.disable_ipv6", "0")
                .withNetworkSysctl("net.ipv6.conf.default.disable_ipv6", "0")
                .withEndpointSysctl("net.ipv6.conf.IFNAME.disable_ipv6", "0");
    }

    public Namespace createSharedNamespace(String service, String resourceId, String accountId, String region,
                                           Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                           Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                           boolean ipv6, List<String> linkLocalIps) {
        return createSharedNamespace(service, resourceId, accountId, region, dockerNetwork, portBindings,
                extraLabels, hostIp, workloadHosts, ipv6, linkLocalIps, List.of());
    }

    public Namespace createSharedNamespace(String service, String resourceId, String accountId, String region,
                                           Optional<String> dockerNetwork, Map<Integer, Integer> portBindings,
                                           Map<String, String> extraLabels, String hostIp, List<String> workloadHosts,
                                           boolean ipv6, List<String> linkLocalIps, List<String> extraHosts) {
        requireRunning();
        ContainerBuilder.Builder builder = helperBuilder(SHARED_HELPER_PREFIX, service, resourceId, accountId,
                region, dockerNetwork, portBindings, hostIp)
                .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .withLabels(extraLabels);
        if (workloadHosts == null) {
            builder.withHostDockerInternalOnLinux();
        } else {
            for (String entry : workloadHosts) {
                int separator = entry.indexOf(':');
                builder.withExtraHost(entry.substring(0, separator), entry.substring(separator + 1));
            }
        }
        for (String entry : extraHosts) {
            int separator = entry.indexOf(':');
            builder.withExtraHost(entry.substring(0, separator), entry.substring(separator + 1));
        }
        if (ipv6) {
            enableIpv6(builder);
        }
        linkLocalIps.forEach(builder::withLinkLocalIp);
        return startHelper(builder, resourceId, "shared", helperId -> { });
    }

    public void removeProtectedNamespaceStrict(String resourceId) {
        lifecycleManager.removeIfExistsStrict(protectedNamespaceName(resourceId));
    }

    public void removeSharedNamespaceStrict(String resourceId) {
        lifecycleManager.removeIfExistsStrict(sharedNamespaceName(resourceId));
    }

    public String sharedNamespaceName(String resourceId) {
        return helperName(SHARED_HELPER_PREFIX, resourceId);
    }

    /** The container name of the protected namespace helper for this resource. */
    public String protectedNamespaceName(String resourceId) {
        return helperName(PROTECTED_HELPER_PREFIX, resourceId);
    }

    private String helperName(String prefix, String resourceId) {
        return ContainerStorageHelper.resourceName(config, prefix, null,
                resourceId.replaceAll("[^a-zA-Z0-9_.-]", "-"));
    }

    private ContainerBuilder.Builder helperBuilder(String prefix, String service, String resourceId, String accountId,
                                                   String region, Optional<String> dockerNetwork,
                                                   Map<Integer, Integer> portBindings, String hostIp) {
        ensureHelperImage();
        ContainerBuilder.Builder builder = containerBuilder.newContainer(config.network().securityGroupEnforcement().helperImage())
                .withName(helperName(prefix, resourceId))
                .withDockerNetwork(dockerNetwork)
                // Workloads join this network namespace and use its resolver and hosts file.
                .withEmbeddedDns()
                .withIdleProcess()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(service, resourceId, accountId, region));
        if (portBindings != null) {
            portBindings.forEach((containerPort, hostPort) -> {
                if (hostIp == null) {
                    builder.withPortBinding(containerPort, hostPort);
                } else {
                    builder.withPortBinding(containerPort, hostPort, hostIp);
                }
            });
        }
        return builder;
    }

    private Namespace startHelper(ContainerBuilder.Builder builder, String resourceId, String kind,
                                  Consumer<String> prepare) {
        ContainerSpec spec = builder.build();
        String helperId = null;
        try {
            helperId = lifecycleManager.createAndStart(spec).containerId();
            Map<String, ContainerNetwork> networks = dockerClient.inspectContainerCmd(helperId).exec()
                    .getNetworkSettings().getNetworks();
            String ip = firstAddress(networks, ContainerNetwork::getIpAddress)
                    .orElseThrow(() -> new IllegalStateException("Namespace helper has no Docker IP"));
            prepare.accept(helperId);
            // withEmbeddedDns gave the helper Floci's resolver first, or none while the DNS server is not listening.
            String resolver = spec.dnsServers() == null || spec.dnsServers().isEmpty() ? null
                    : spec.dnsServers().getFirst();
            return new Namespace(helperId, ip, firstAddress(networks, ContainerNetwork::getGlobalIPv6Address)
                    .orElse(null), resolver);
        } catch (Exception e) {
            if (helperId != null) {
                try {
                    lifecycleManager.removeIfExists(helperId);
                    forgetPolicyWriterIfAbsent(helperId);
                } catch (RuntimeException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
            }
            throw new IllegalStateException("Cannot prepare " + kind + " network namespace for " + resourceId, e);
        }
    }

    /**
     * Runs {@code script} ({@code sh -c}) in the network namespace of {@code containerId}, from a container of the
     * helper image that joins that namespace with {@code CAP_NET_ADMIN} and is removed afterwards. It needs nothing
     * from the container's own image, and works whether security groups are enforced or not: {@code containerId} is
     * then a firewall helper or the workload itself.
     *
     * @return the script's exit code and output; a script that didn't finish within {@code timeoutSeconds} is
     *     reported as timed out, and its container removed
     */
    public ContainerExec.Result runInNamespace(String containerId, String script, int timeoutSeconds) {
        return run(HostConfig.newHostConfig()
                .withNetworkMode("container:" + containerId)
                .withCapAdd(Capability.NET_ADMIN), List.of("sh", "-c", script), timeoutSeconds);
    }

    /**
     * The IPv4 addresses {@code host} has for the container {@code containerId}, none when it has none. They are
     * looked up in a container of Floci's own, on {@code network} (null for the network Floci's containers share), with
     * the entries for {@code host} that Docker holds for the other container's hosts file. That file and the resolver
     * file are never read: root in the container can write them, and Floci programs its namespace by these addresses.
     *
     * @throws IllegalStateException when the lookup fails, which says nothing about the name
     */
    public List<String> addressesOf(String host, String containerId, String network) {
        if (VpcRoutes.isValidIpv4Address(host)) {
            return List.of(host);
        }
        if (!VpcRoutes.isHostName(host)) {
            return List.of();
        }
        HostConfig given = dockerClient.inspectContainerCmd(containerId).exec().getHostConfig();
        List<String> entries = given == null || given.getExtraHosts() == null ? List.of()
                : Arrays.stream(given.getExtraHosts())
                        .filter(entry -> entry.regionMatches(true, 0, host + ":", 0, host.length() + 1)).toList();
        Optional<String> own = entries.isEmpty() ? embeddedDnsServer.emulatorAddress(host, null) : Optional.empty();
        if (own.isPresent()) {
            return List.of(own.get());
        }
        String joined = containerBuilder.resolveDockerNetwork(Optional.ofNullable(network)).orElse("bridge");
        HostLookup lookup = new HostLookup(host, joined, entries);
        HostAddresses known = hostAddresses.get(lookup);
        if (known != null && known.expiresAt() - lookupClock.getAsLong() > 0) {
            return known.addresses();
        }
        List<String> addresses = lookUp(lookup);
        if (!addresses.isEmpty()) {
            hostAddresses.put(lookup, new HostAddresses(addresses,
                    lookupClock.getAsLong() + HOST_ADDRESSES_LIFETIME_NANOS));
        }
        return addresses;
    }

    private List<String> lookUp(HostLookup lookup) {
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withNetworkMode(lookup.network())
                .withExtraHosts(lookup.entries().toArray(String[]::new))
                .withCapDrop(Capability.ALL);
        embeddedDnsServer.getServerIp().ifPresent(hostConfig::withDns);
        ContainerExec.Result found = run(hostConfig, List.of("getent", "ahostsv4", lookup.host()), HOST_LOOKUP_SECONDS);
        if (!found.timedOut() && found.exitCode() == GETENT_NOT_FOUND) {
            return List.of();
        }
        List<String> addresses = found.stdout().lines().map(line -> line.strip().split("\\s+", 2)[0])
                .filter(VpcRoutes::isValidIpv4Address).distinct().toList();
        if (found.timedOut() || found.exitCode() != 0 || addresses.isEmpty()) {
            throw new IllegalStateException("Could not look up " + lookup.host() + ": "
                    + (found.timedOut() ? "timed out" : found.summary()));
        }
        return addresses;
    }

    private record HostLookup(String host, String network, List<String> entries) {}

    private record HostAddresses(List<String> addresses, long expiresAt) {}

    /** How {@code getent} exits for a name it finds nowhere. */
    private static final int GETENT_NOT_FOUND = 2;
    private static final int HOST_LOOKUP_SECONDS = 20;
    /** Every instance of a VPC asks for the same names when a route changes. */
    private static final long HOST_ADDRESSES_LIFETIME_NANOS = TimeUnit.MINUTES.toNanos(5);
    private final Map<HostLookup, HostAddresses> hostAddresses = new ConcurrentHashMap<>();
    /** The clock of {@link #hostAddresses}; a test replaces it. */
    LongSupplier lookupClock = System::nanoTime;

    /** Runs {@code command} in a container of the helper image that is removed afterwards. */
    private ContainerExec.Result run(HostConfig hostConfig, List<String> command, int timeoutSeconds) {
        String runnerId = dockerClient.createContainerCmd(networkHelperImage())
                .withHostConfig(hostConfig)
                .withLabels(runnerLabels())
                .withEntrypoint(command.getFirst())
                .withCmd(command.subList(1, command.size()))
                .exec().getId();
        try {
            dockerClient.startContainerCmd(runnerId).exec();
            Integer status;
            WaitContainerResultCallback wait = dockerClient.waitContainerCmd(runnerId).exec(new WaitContainerResultCallback());
            try {
                status = wait.awaitStatusCode(timeoutSeconds, TimeUnit.SECONDS);
            } catch (DockerClientException e) {
                return new ContainerExec.Result(-1, output(runnerId), "", true);
            } finally {
                try {
                    wait.close();
                } catch (IOException e) {
                    LOG.debugv("Could not close the wait for runner {0}: {1}", runnerId, e.getMessage());
                }
            }
            return new ContainerExec.Result(status == null ? -1 : status, output(runnerId), "", false);
        } finally {
            removeRunner(runnerId);
        }
    }

    /**
     * Removes a {@link #run} container, which is routine, unlike the stale ones lifecycle cleanup reports.
     */
    private void removeRunner(String runnerId) {
        try {
            ContainerLifecycleManager.removeWithVolumes(dockerClient, runnerId);
        } catch (NotFoundException ignored) {
            // Already gone.
        } catch (Exception e) {
            LOG.warnv("Could not remove network namespace runner {0}: {1}", runnerId, e.getMessage());
        }
    }

    /**
     * A runner's labels: this deployment's, so one left by a Floci that died mid-run can be told from another's.
     */
    private Map<String, String> runnerLabels() {
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.putAll(FlociOwnership.labels(config));
        return labels;
    }

    /**
     * Both streams of the container {@code containerId}, as it wrote them.
     */
    private String output(String containerId) {
        StringBuilder output = new StringBuilder();
        try (ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<Frame>() {

            @Override
            public void onNext(Frame frame) {
                output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
            }
        }) {
            dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true).exec(callback).awaitCompletion(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            output.append("(output unavailable: ").append(e.getMessage()).append(')');
        }
        return output.toString();
    }

    /**
     * The id of the network helper image ({@code iproute2}, {@code nftables}), built first when it is Floci's local
     * one, for another container that works on network namespaces, as a VPC peering router does.
     */
    public String networkHelperImage() {
        ensureHelperImage();
        // The image registry base and a pull when it is missing apply here as they do to the long-lived helpers.
        return lifecycleManager.resolveImageForLaunch(
                containerBuilder.resolveImage(config.network().securityGroupEnforcement().helperImage()),
                ImagePullPolicy.PREFER_CACHED, null).imageId();
    }

    /** The address on any attached Docker network that {@code pick} gives, the first one set. */
    static Optional<String> firstAddress(Map<String, ContainerNetwork> networks,
                                         Function<ContainerNetwork, String> pick) {
        return networks == null ? Optional.empty() : networks.values().stream().map(pick)
                .filter(address -> address != null && !address.isBlank()).findFirst();
    }
}
