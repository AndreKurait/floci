package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.DeviceRequest;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SweepWorker;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.SharedMounts;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.common.container.WorkloadEndpointEnvironment;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.services.ec2.Ec2MetadataServer.DnsSuspension;
import io.floci.aws.services.ec2.Ec2VolumeBlockDeviceManager.PreparedMount;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.AttachedDeviceUnconfirmedException;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.ec2.net.Ec2ControlNetwork;
import io.floci.aws.services.ec2.net.VpcIpv6Blocks;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ec2instanceconnect.InstanceConnectKeys;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.LabelAliases;
import io.floci.core.docker.RetryingTarCopier;
import io.quarkus.arc.All;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

/**
 * Manages Docker container lifecycle for EC2 instances.
 * Handles launch, stop, start, terminate, and reboot operations.
 * SSH key injection and UserData execution are performed asynchronously after launch.
 * Link-local IMDS routing is prepared before the image starts. SSH initialization and UserData
 * may still be completing in the launch worker when an instance reaches running.
 */
@ApplicationScoped
public class Ec2ContainerManager {

    private static final Logger LOG = Logger.getLogger(Ec2ContainerManager.class);
    private static final List<String> ALLOWED_SSHD_PATHS = List.of("/usr/sbin/sshd", "/usr/local/sbin/sshd", "/sbin/sshd");
    // Inside containers, systemd's generators read PID 1's arguments instead of /proc/cmdline,
    // so these arguments apply runtime unit masks when container=docker is set.
    // https://github.com/systemd/systemd/blob/v252/src/basic/proc-cmdline.c#L17-L36
    // On an instance, systemd makes every mount shared at boot; in a container it doesn't, and the /run tmpfs stays
    // private, so a pod asking for mount propagation from under it (istio-cni's /var/run/netns, a CSI node plugin)
    // fails on a node whose own kubelet runs there. `mount --make-rshared /` runs first, as it does on an EKS cluster's
    // node, and init then takes over PID 1 with its arguments. POSIX sh, as in every image systemd runs in.
    static final List<String> SYSTEMD_INIT_COMMAND = List.of(
            "sh", "-c", SharedMounts.thenExec("/sbin/init", "mount propagation from the guest may not work"), "init",
            "systemd.mask=getty@.service",
            "systemd.mask=autovt@.service",
            "systemd.mask=console-getty.service",
            "systemd.mask=container-getty@.service",
            "systemd.mask=serial-getty@.service",
            "systemd.mask=getty-static.service");
    /** Exit code the sshd install probe uses for "sshd is present but scp is not". See startSshd. */
    static final int SSH_CLIENT_MISSING_EXIT_CODE = 2;
    /**
     * The fewest launches and starts at once, and terminations beside them; from there to the most their number follows
     * the CPUs. A launch mostly waits, for Docker and for its guest, so few CPUs still carry eight.
     */
    private static final int LAUNCH_THREADS_MIN = 8;
    private static final int TERMINATION_THREADS_MIN = 4;
    /** With more than that they only wait for each other: the kernel moves one network interface at a time. */
    private static final int LAUNCH_THREADS_MAX = 16;
    // ponytail: a fixed cap on concurrent post-start guest setups; a start beyond it skips the setup.
    private static final int GUEST_SETUP_CONCURRENCY = 16;
    /** Real host public keys, one line per type, come to well under a kilobyte together. */
    static final int SSH_HOST_KEYS_MAX_BYTES = 16 * 1024;
    /** GetConsoleOutput returns at most the last 64 KiB of an instance's console. */
    static final int CONSOLE_OUTPUT_MAX_BYTES = 64 * 1024;
    // As many lines of a container's log as fill the console output if they are short.
    private static final int CONSOLE_OUTPUT_MAX_LINES = 2_000;
    private static final int SSH_HOST_KEYS_STDERR_BYTES = 1024;
    private static final long USER_DATA_EXECUTION_TIMEOUT_MINUTES = 30;
    /** How often failed teardowns are checked for a backoff that has passed. */
    private static final long TERMINATION_RETRY_SWEEP_SECONDS = 1;
    /** The teardown backoff doubles from one second up to this. */
    private static final int TERMINATION_RETRY_MAX_DELAY_SECONDS = 30;
    private static final Pattern ENVIRONMENT_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern PROCESS_LIMIT = Pattern.compile("([a-z][a-z0-9]*)=(-1|[0-9]+)(?::(-1|[0-9]+))?");
    private static final Set<String> RESERVED_GUEST_ENVIRONMENT = Set.of(
            "AWS_EC2_INSTANCE_ID", "AWS_ACCOUNT_ID", "AWS_REGION", "AWS_DEFAULT_REGION", "AWS_ENDPOINT_URL",
            "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "AWS_SECURITY_TOKEN",
            "AWS_PROFILE", "AWS_DEFAULT_PROFILE", "AWS_SHARED_CREDENTIALS_FILE", "AWS_CONFIG_FILE",
            "AWS_WEB_IDENTITY_TOKEN_FILE", "AWS_ROLE_ARN", "AWS_ROLE_SESSION_NAME",
            "AWS_CONTAINER_AUTHORIZATION_TOKEN", "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE",
            "AWS_IGNORE_CONFIGURED_ENDPOINT_URLS");

    /**
     * Label identifying the Floci deployment that created an EC2 instance container, by its
     * resource namespace and API port. {@link #reconcileOrphanedContainers} lists on the existing
     * {@code io.floci.service=ec2} identity label (see
     * {@link ContainerStorageHelper#resourceIdentityLabels}) and then keeps
     * only containers carrying <em>this</em> deployment's owner: several emulators can share one
     * Docker daemon, and an unscoped sweep would reap a sibling's live instances.
     * {@code floci_namespace} is the documented scoping mechanism for that, but it is absent
     * unless a resource namespace is configured, so it cannot scope the default configuration.
     * Containers created before this label existed carry no owner and are therefore never swept.
     */
    static final String LABEL_OWNER = ContainerStorageHelper.OWNER_LABEL;
    private static final LabelAliases ALIASES = ContainerStorageHelper.CONTAINER_LABEL_ALIASES;
    static final String METADATA_HELPER_LABEL = "io.floci.ec2.metadata-helper";

    /**
     * Identity of the Floci deployment that owns a container, for scoping the startup sweep.
     * The API port alone collides when two independently namespaced Flocis share a Docker daemon
     * on the same internal port, and each would then reap the other's live containers. Composing
     * the documented resource namespace in front of it separates exactly those deployments; an
     * unnamespaced single Floci keeps the bare port it already stamped.
     */
    private String ownerIdentity() {
        return ContainerStorageHelper.ownerIdentity(config);
    }
    static final String LABEL_SERVICE = ContainerStorageHelper.SERVICE_LABEL;
    static final String SERVICE_VALUE = "ec2";
    static final String LABEL_RESOURCE_ID = ContainerStorageHelper.RESOURCE_ID_LABEL;
    /** EC2's state reason for an instance that an internal error ended while it launched. */
    private static final String LAUNCH_FAILED_CODE = "Server.InternalError";
    static final String LABEL_REGION = ContainerStorageHelper.REGION_LABEL;

    private static final int CONTAINER_BRIDGE_IP_ATTEMPTS = 30;
    private static final long CONTAINER_BRIDGE_IP_POLL_MILLIS = 500;
    private static final int PERSIST_ATTEMPTS = 5;
    private static final long PERSIST_RETRY_MILLIS = 100;
    /** Inspects tried, the delay doubling from the first, before an exited container is left unconfirmed. */
    private static final int EXIT_PROBE_ATTEMPTS = 5;
    private static final long EXIT_PROBE_FIRST_RETRY_MILLIS = 200;
    /** Docker's own time from the stop signal of a restart to the kill. */
    private static final int DOCKER_STOP_SECONDS = 10;
    /** What a guest may take to end once Docker has killed it. */
    private static final int KILLED_GUEST_SECONDS = 5;

    private final Ec2ContainerPause pause;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final DockerHostResolver dockerHostResolver;
    private final DockerClient dockerClient;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;
    private final Ec2NativePeerDependencies nativePeerDependencies;
    private final Ec2MetadataServer metadataServer;
    private final Ec2PortForwardManager portForwardManager;
    private final RegionResolver regionResolver;
    private final ContainerNetworkReachability containerNetworkReachability;
    private final VpcNetworkManager vpcNetworkManager;
    private final ContainerReachableEndpoint reachableEndpoint;
    private final Ec2InstanceTypeCatalog instanceTypeCatalog;
    private final Ec2MetadataNamespace metadataNamespaces;
    private final Ec2SystemdV1Runtime systemdV1;
    private final Ec2GuestReboots guestReboots;
    private final Ec2Ipv6VpcRouter ipv6Router;
    private final Ec2GpuResolver gpuResolver;
    private SecurityGroupFirewallManager firewallManager;
    /** Null in a manager made without CDI, whose instances see the usage of the whole Docker host. */
    private Ec2OwnUsage ownUsage;
    private final ExecutorService executor;
    /** Runs the terminations, which must not wait for launches; {@link #executor} where a test supplies that one. */
    private ExecutorService terminationExecutor;
    private final Semaphore guestSetupSlots = new Semaphore(GUEST_SETUP_CONCURRENCY);
    private final Map<String, CompletableFuture<Void>> lifecycleOperations = new ConcurrentHashMap<>();
    private final Map<Instance, Integer> activeLaunches = new ConcurrentHashMap<>();
    /** The launches given to {@link #executor} and not over yet, for {@link #withdrawLaunch}. */
    private final Map<Instance, WorkerTask> launchTasks = new ConcurrentHashMap<>();
    /** The instances whose start still waits for its turn, each with the state that start gave it. */
    private final Map<Instance, InstanceState> waitingStarts = new ConcurrentHashMap<>();
    /** The IDs of the launched instances that are reported running and whose guests are still to start. */
    private final Set<String> bootingInstances = ConcurrentHashMap.newKeySet();
    /** The launched instances not reported running yet. A stop or start of one meanwhile is left to its launch. */
    private final Set<Instance> pendingLaunches = ConcurrentHashMap.newKeySet();
    private int activeCallbacks;
    private final Object launchAdmission = new Object();
    private boolean launchesPaused;
    /**
     * Writes an instance back to the store. The state changes made here run on executor threads
     * after the request that started them has returned, so nothing else would persist them: the
     * stored record would keep the state that request wrote, and a process stopped before the next
     * write would restore it as {@code pending} or {@code shutting-down} for good.
     */
    private volatile Consumer<Instance> persister = instance -> { };
    /** The guest container of each instance that seed files name, and the images of the AMIs they do ({@link #seeded}). */
    private volatile Map<String, String> seededGuests = Map.of();
    private volatile Set<String> seededImages = Set.of();
    /** API reboots queued or running per container, distinct from guest reboot observation. */
    private final Map<String, Integer> apiReboots = new ConcurrentHashMap<>();
    private final Clock clock;
    private final LongSupplier nanoTime;
    private volatile Consumer<Instance> guestShutdownHandler = instance -> { };
    private volatile Consumer<Instance> guestRebootHandler = this::reboot;
    private volatile Consumer<Instance> guestGivenUpHandler = instance -> { };
    private volatile NamespaceListener namespaceListener;
    /** Containers Floci itself is stopping or restarting while their instance stays running. */
    private final Set<String> flociStoppedContainers = ConcurrentHashMap.newKeySet();
    private final Ec2GuestExits guestExits;
    /** Instances whose service-network lookup failed and is retried on the next address read. */
    private final Set<String> serviceNetworkRetries = ConcurrentHashMap.newKeySet();
    /** The latest service-network lookup started per instance; only that one may publish. */
    private final Map<String, Long> serviceNetworkLookups = new ConcurrentHashMap<>();
    private final Set<String> serviceNetworkRetriesRunning = ConcurrentHashMap.newKeySet();
    /** Instances already told that their internal VPC network publishes no SSH host port. */
    private final Set<String> unpublishedSshWarnings = ConcurrentHashMap.newKeySet();
    /** Instances already told that they keep the shared network, as Floci is not on their internal VPC network. */
    private final Set<String> sharedNetworkNotices = ConcurrentHashMap.newKeySet();
    /** Runs IO retries and lifecycle submissions that must not block a launch worker. */
    private final ExecutorService serviceNetworkRetryExecutor;
    private final Map<String, String> networkHelpers = new ConcurrentHashMap<>();
    private final Map<String, TerminationCleanup> pendingTerminations = new ConcurrentHashMap<>();
    private final Map<String, FailedLaunchCleanup> failedLaunchCleanups = new ConcurrentHashMap<>();
    private final AtomicBoolean terminationRetriesStarted = new AtomicBoolean();
    private final SweepWorker terminationRetries;
    private final Duration userDataExecutionTimeout;
    private final Set<ResultCallback<Frame>> activeUserDataCallbacks = ConcurrentHashMap.newKeySet();

    private volatile boolean dockerUnavailableLogged;

    public void refreshSecurityGroups(String accountId, String region,
                                      Supplier<SecurityGroupFirewallManager.Rules> current) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.refreshPolicies(accountId, region, current);
        }
    }

    /** Once only the rules of {@code groupIds} changed. */
    public void refreshSecurityGroupRules(String accountId, String region, Set<String> groupIds,
                                          Supplier<SecurityGroupFirewallManager.Rules> current) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.refreshRules(accountId, region, groupIds, current);
        }
    }

    /** Once an Interface endpoint for an AWS service in {@code vpcId} or a rule of its groups changed. */
    public void refreshServiceEndpoints(String vpcId) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.refreshServiceEndpoints(vpcId);
        }
    }

    /** Whether a protected interface holds any of {@code groupIds}, so a change to their rules changes a policy. */
    public boolean enforcesSecurityGroups(String accountId, String region, Set<String> groupIds) {
        return firewallManager != null && firewallManager.enabled()
                && firewallManager.enforcesAny(accountId, region, groupIds);
    }

    /** Gives a protected ENI's firewall the IPv6 addresses the ENI holds now; nothing when enforcement is off. */
    public void updateIpv6Addresses(String eniId, List<String> addresses) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.updateIpv6Addresses(eniId, addresses);
        }
    }

    /** As {@link #updateIpv6Addresses(String, List)}, only where {@code accountId} has the ENI attached. */
    public void updateIpv6Addresses(String accountId, String eniId, List<String> addresses) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.updateIpv6Addresses(accountId, eniId, addresses);
        }
    }

    /**
     * As {@link #updateSecurityGroups(String, Set, Map, Map)}, only where {@code accountId} has the ENI attached: of an
     * interface two accounts have a record of, the other one's instance keeps its groups.
     */
    public void updateSecurityGroups(String accountId, String eniId, Set<String> groupIds,
                                     Map<String, SecurityGroup> groups, Map<String, List<String>> prefixLists) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.updateGroups(accountId, eniId, groupIds, groups, prefixLists);
        }
    }

    public void updateSecurityGroups(String eniId, Set<String> groupIds,
                                     Map<String, SecurityGroup> groups,
                                     Map<String, List<String>> prefixLists) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.updateGroups(eniId, groupIds, groups, prefixLists);
        }
    }

    private ProtectedNamespace protectedNamespace(Instance instance) {
        return protectedNamespace(instance, instance.getDockerContainerId());
    }

    private ProtectedNamespace protectedNamespace(Instance instance, String containerId) {
        OwnedNamespace namespace = ownedNamespace(instance, containerId);
        if (namespace == null) {
            return null;
        }
        String privateAddress = namespacePrivateAddress(instance, namespace.helperId(), namespace.inspection());
        String transportAddress = namespace.securityGroupsEnforced()
                ? Ec2PublicAddressRouting.primaryAddress(namespace.inspection()) : privateAddress;
        Map<String, ContainerNetwork> networks = namespace.inspection().getNetworkSettings().getNetworks();
        String transportIpv6Address = SecurityGroupFirewallManager.firstAddress(networks,
                ContainerNetwork::getGlobalIPv6Address).orElse(null);
        return new ProtectedNamespace(namespace.helperId(), transportAddress, transportIpv6Address,
                privateAddress, namespace.securityGroupsEnforced());
    }

    private OwnedNamespace ownedNamespace(Instance instance, String containerId) {
        if (containerId == null) {
            return null;
        }
        InspectContainerResponse worker = dockerClient.inspectContainerCmd(containerId).exec();
        if (systemdV1.rememberGuest(instance, worker)) {
            guestReboots.watch(instance);
        }
        String helperId = namespaceOwnerId(worker);
        if (helperId == null) {
            return null;
        }
        return protectedHelper(instance, helperId);
    }

    /** The network helper once its labels show Floci made it for this instance. */
    private OwnedNamespace protectedHelper(Instance instance, String helperId) {
        InspectContainerResponse helper = dockerClient.inspectContainerCmd(helperId).exec();
        Map<String, String> labels = helper.getConfig().getLabels();
        boolean securityGroupsEnforced = ALIASES.matches(
                labels, ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true");
        if (!ALIASES.consistent(helperId, labels)
                || !(securityGroupsEnforced || "true".equals(labels.get(Ec2MetadataNamespace.HELPER_LABEL)))
                || !"ec2".equals(labels.get(LABEL_SERVICE))
                || !instance.getInstanceId().equals(labels.get(LABEL_RESOURCE_ID))
                || !FlociOwnership.owns(config, labels)) {
            throw new IllegalStateException("EC2 workload network namespace is not Floci protected");
        }
        return new OwnedNamespace(helperId, helper, securityGroupsEnforced);
    }

    /**
     * Starts again the firewall helper of a protected instance that a Docker or host restart stopped, with its
     * default-deny table, so its workload can start in the helper's namespace and its policy can be registered: the
     * helper outlives a workload stop, so a stopped instance keeps it running too. Nothing happens when security-group
     * enforcement is off, the instance isn't protected, or its helper runs.
     *
     * @throws RuntimeException when the helper can't be inspected or started
     */
    void restartStoppedFirewallHelper(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (firewallManager == null || !firewallManager.enabled() || containerId == null) {
            return;
        }
        String helperId = namespaceOwnerId(dockerClient.inspectContainerCmd(containerId).exec());
        if (helperId == null) {
            return;
        }
        OwnedNamespace namespace = protectedHelper(instance, helperId);
        if (!namespace.securityGroupsEnforced()) {
            return;
        }
        InspectContainerResponse helper = namespace.inspection();
        if (Boolean.TRUE.equals(helper.getState().getRunning())) {
            return;
        }
        LOG.infov("Starting again the stopped firewall helper of EC2 instance {0}", instance.getInstanceId());
        firewallManager.restartNamespace(helperId);
    }

    private record OwnedNamespace(String helperId, InspectContainerResponse inspection,
                                  boolean securityGroupsEnforced) {}

    private record ProtectedNamespace(String helperId, String transportAddress, String transportIpv6Address, String privateAddress,
                                      boolean securityGroupsEnforced) {}

    /**
     * The container whose network namespace this one joined through a {@code container:} network
     * mode, as a security-group protected guest joins its firewall helper's; null when it has its own.
     */
    private static String namespaceOwnerId(InspectContainerResponse container) {
        String mode = container.getHostConfig() == null ? null : container.getHostConfig().getNetworkMode();
        return mode != null && mode.startsWith("container:") ? mode.substring("container:".length()) : null;
    }

    public void restoreSecurityGroups(Instance instance, String region, List<SecurityGroup> groups,
                                      Map<String, List<String>> prefixLists) {
        if (firewallManager == null || !firewallManager.enabled()) {
            return;
        }
        ProtectedNamespace namespace = protectedNamespace(instance);
        if (namespace == null || !namespace.securityGroupsEnforced()) {
            throw new IllegalStateException("EC2 workload has no protected network namespace");
        }
        String helperId = namespace.helperId();
        String address = namespace.transportAddress();
        boolean ipv6 = restoreGuestIpv6(instance, region, namespace);
        InstanceNetworkInterface eni = instance.getNetworkInterfaces().getFirst();
        String logical = instance.getLogicalPrivateIpAddress() != null
                ? instance.getLogicalPrivateIpAddress() : eni.getPrivateIpAddress();
        enforceHeld(instance, eni, groups, prefixLists, (held, lists) ->
                firewallManager.register(new SecurityGroupNftCompiler.Endpoint(instanceAccount(instance), region,
                        instance.getVpcId(), eni.getNetworkInterfaceId(), logical, eni.getIpv6Addresses(), address,
                        namespace.transportIpv6Address(), instance.getSecurityGroups().stream()
                                .map(GroupIdentifier::getGroupId).collect(Collectors.toSet()), held,
                        nativePeerDependencies.connections(), true,
                        address.equals(namespace.privateAddress()) ? Set.of() : Set.of(namespace.privateAddress()),
                        CallerRelay.listeners(address), nativePeerDependencies.dependencies(), false, ipv6),
                        helperId, lists));
    }

    /** The instance whose container IMDS knows at {@code address}, any of its Docker attachments' addresses. */
    Optional<Instance> instanceRegisteredAt(String address) {
        return metadataServer == null || address == null ? Optional.empty()
                : metadataServer.registeredContainer(address);
    }

    @Inject
    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               SecurityGroupFirewallManager firewallManager,
                               Ec2InstanceTypeCatalog instanceTypeCatalog,
                               Clock clock) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, firewallManager,
                instanceTypeCatalog, Ec2ContainerPause.THREAD_SLEEP, createTerminationRetryScheduler(),
                System::nanoTime, clock);
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               SecurityGroupFirewallManager firewallManager,
                               Ec2InstanceTypeCatalog instanceTypeCatalog) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver,
                dockerClient, portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog);
        this.firewallManager = firewallManager;
    }

    /**
     * The injected wiring with every time source supplied, for tests that own the timeline: the
     * pauses, the timer that retries a failed teardown, the monotonic reading its backoff is measured
     * on, and the clock that stamps a termination.
     */
    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        SecurityGroupFirewallManager firewallManager,
                        Ec2InstanceTypeCatalog instanceTypeCatalog,
                        Ec2ContainerPause pause,
                        ScheduledExecutorService terminationRetryScheduler,
                        LongSupplier nanoTime,
                        Clock clock) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog,
                createLaunchExecutor(), createServiceNetworkRetryExecutor(),
                Duration.ofMinutes(USER_DATA_EXECUTION_TIMEOUT_MINUTES), pause, terminationRetryScheduler,
                nanoTime, clock);
        this.terminationExecutor = createTerminationExecutor();
        this.firewallManager = firewallManager;
    }

    /** The injected wiring with its pauses on {@code pause}, for tests that own the timeline. */
    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        SecurityGroupFirewallManager firewallManager,
                        Ec2InstanceTypeCatalog instanceTypeCatalog,
                        Ec2ContainerPause pause) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog,
                createLaunchExecutor(), createServiceNetworkRetryExecutor(),
                Duration.ofMinutes(USER_DATA_EXECUTION_TIMEOUT_MINUTES), pause);
        this.terminationExecutor = createTerminationExecutor();
        this.firewallManager = firewallManager;
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               SecurityGroupFirewallManager firewallManager) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver,
                dockerClient, portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, firewallManager,
                new Ec2InstanceTypeCatalog());
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               Ec2InstanceTypeCatalog instanceTypeCatalog) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog,
                createLaunchExecutor(), createServiceNetworkRetryExecutor(),
                Duration.ofMinutes(USER_DATA_EXECUTION_TIMEOUT_MINUTES));
        this.terminationExecutor = createTerminationExecutor();
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, new Ec2InstanceTypeCatalog());
    }

    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        Ec2InstanceTypeCatalog instanceTypeCatalog,
                        ExecutorService executor,
                        ExecutorService serviceNetworkRetryExecutor,
                        Duration userDataExecutionTimeout) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog,
                executor, serviceNetworkRetryExecutor, userDataExecutionTimeout, Ec2ContainerPause.THREAD_SLEEP);
    }

    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        Ec2InstanceTypeCatalog instanceTypeCatalog,
                        ExecutorService executor,
                        ExecutorService serviceNetworkRetryExecutor,
                        Duration userDataExecutionTimeout,
                        Ec2ContainerPause pause) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog,
                executor, serviceNetworkRetryExecutor, userDataExecutionTimeout, pause,
                createTerminationRetryScheduler(), System::nanoTime, Clock.systemUTC());
    }

    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        Ec2InstanceTypeCatalog instanceTypeCatalog,
                        ExecutorService executor,
                        ExecutorService serviceNetworkRetryExecutor,
                        Duration userDataExecutionTimeout,
                        Ec2ContainerPause pause,
                        ScheduledExecutorService terminationRetryScheduler,
                        LongSupplier nanoTime,
                        Clock clock) {
        this.pause = pause;
        this.clock = clock;
        this.nanoTime = nanoTime;
        this.guestExits = new Ec2GuestExits(nanoTime);
        this.terminationRetries = new SweepWorker("ec2-termination-retry", TERMINATION_RETRY_SWEEP_SECONDS, false,
                this::retryPendingTerminations, terminationRetryScheduler, clock);
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.dockerHostResolver = dockerHostResolver;
        this.dockerClient = dockerClient;
        this.portAllocator = portAllocator;
        this.config = config;
        this.nativePeerDependencies = new Ec2NativePeerDependencies(config);
        this.regionResolver = regionResolver;
        this.metadataServer = metadataServer;
        this.portForwardManager = portForwardManager;
        this.containerNetworkReachability = containerNetworkReachability;
        this.vpcNetworkManager = vpcNetworkManager;
        this.reachableEndpoint = reachableEndpoint;
        this.instanceTypeCatalog = instanceTypeCatalog != null ? instanceTypeCatalog : new Ec2InstanceTypeCatalog();
        this.metadataNamespaces = new Ec2MetadataNamespace(dockerClient, containerBuilder, lifecycleManager, config);
        this.systemdV1 = new Ec2SystemdV1Runtime(dockerClient, containerBuilder, lifecycleManager, config);
        this.ipv6Router = new Ec2Ipv6VpcRouter(dockerClient, containerBuilder, lifecycleManager, config, vpcNetworkManager,
                () -> vpcIpv6Blocks.get());
        this.gpuResolver = new Ec2GpuResolver(config, this.instanceTypeCatalog);
        this.executor = executor;
        this.terminationExecutor = executor;
        this.serviceNetworkRetryExecutor = serviceNetworkRetryExecutor;
        this.userDataExecutionTimeout = userDataExecutionTimeout;
        this.guestReboots = new Ec2GuestReboots(dockerClient, config,
                (container, operation) -> submitLifecycleOperation(
                        container, operation, serviceNetworkRetryExecutor), this::restartNativeGuest);
    }

    /**
     * Every collaborator and time source supplied, with the network helper the CDI wiring injects, for tests that
     * own the timeline and launch through a working helper.
     */
    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        SecurityGroupFirewallManager firewallManager,
                        Ec2InstanceTypeCatalog instanceTypeCatalog,
                        ExecutorService executor,
                        ExecutorService serviceNetworkRetryExecutor,
                        Duration userDataExecutionTimeout,
                        Ec2ContainerPause pause,
                        ScheduledExecutorService terminationRetryScheduler,
                        LongSupplier nanoTime,
                        Clock clock) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog,
                executor, serviceNetworkRetryExecutor, userDataExecutionTimeout, pause, terminationRetryScheduler,
                nanoTime, clock);
        this.firewallManager = firewallManager;
    }

    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        ExecutorService executor,
                        Duration userDataExecutionTimeout) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, new Ec2InstanceTypeCatalog(),
                executor, createServiceNetworkRetryExecutor(), userDataExecutionTimeout);
    }

    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        SecurityGroupFirewallManager firewallManager,
                        ExecutorService executor,
                        Duration userDataExecutionTimeout) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, new Ec2InstanceTypeCatalog(),
                executor, createServiceNetworkRetryExecutor(), userDataExecutionTimeout);
        this.firewallManager = firewallManager;
    }

    /**
     * Its own virtual threads, never {@link #createLaunchExecutor}'s: a retry would wait there behind every launch.
     */
    static ExecutorService createServiceNetworkRetryExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("ec2-service-network-retry-", 0).factory());
    }

    /** The daemon timer thread that re-submits teardowns whose backoff has passed. */
    static ScheduledExecutorService createTerminationRetryScheduler() {
        return Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "ec2-termination-retry");
            thread.setDaemon(true);
            return thread;
        });
    }

    static ExecutorService createLaunchExecutor() {
        return createLaunchExecutor(Runtime.getRuntime().availableProcessors());
    }

    /**
     * Its queue has no bound, so a launch is accepted at once, as on EC2: whoever launches may hold a lock that others
     * wait for, as an Auto Scaling group's.
     */
    static ThreadPoolExecutor createLaunchExecutor(int cpus) {
        int threads = Math.clamp(cpus, LAUNCH_THREADS_MIN, LAUNCH_THREADS_MAX);
        ThreadPoolExecutor launches = new ThreadPoolExecutor(threads, threads, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "ec2-container-launcher");
                    thread.setDaemon(true);
                    return thread;
                });
        launches.allowCoreThreadTimeOut(true);
        return launches;
    }

    /** Its queue has no bound: a termination is accepted at once. */
    private static ExecutorService createTerminationExecutor() {
        int threads = Math.clamp(Runtime.getRuntime().availableProcessors(), TERMINATION_THREADS_MIN,
                LAUNCH_THREADS_MAX);
        return Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "ec2-container-terminator");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void stop() {
        stop(Duration.ofSeconds(15));
    }

    void stop(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        guestReboots.close();
        closeActiveUserDataCallbacks();
        List<Runnable> unstarted = new ArrayList<>(executor.shutdownNow());
        unstarted.addAll(terminationExecutor.shutdownNow());
        // Half the time at most, so that the terminations have the rest. A launch that is only withdrawn leaves its
        // instance pending without a container, which the next start ends, or the teardown of a run that keeps nothing.
        long withdrawOnly = deadline - timeout.toNanos() / 2;
        for (Runnable discarded : unstarted) {
            if (discarded instanceof WorkerTask task) {
                try {
                    if (System.nanoTime() - withdrawOnly < 0) {
                        task.discard();
                    } else {
                        task.withdraw();
                    }
                } catch (RuntimeException failure) {
                    LOG.warnv(failure, "Discarded EC2 task retained unfinished cleanup");
                }
            }
        }
        terminationRetries.stop();
        try {
            awaitShutdown(executor, deadline);
            awaitShutdown(terminationExecutor, deadline);
            failedLaunchCleanups.values().forEach(this::submitFailedLaunchCleanup);
            pendingTerminations.values().forEach(this::submitTerminationCleanup);
            serviceNetworkRetryExecutor.shutdown();
            awaitShutdown(serviceNetworkRetryExecutor, deadline);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("EC2 cleanup drain interrupted; retaining unfinished cleanup ownership");
        } finally {
            for (Runnable discarded : serviceNetworkRetryExecutor.shutdownNow()) {
                if (discarded instanceof WorkerTask task) {
                    task.discard();
                }
            }
            closeActiveUserDataCallbacks();
        }
        try {
            ipv6Router.retire();
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "IPv6 VPC router was not removed at shutdown");
        }
        if (!pendingTerminations.isEmpty() || !failedLaunchCleanups.isEmpty()) {
            LOG.warnv("EC2 shutdown retained {0} ordinary and {1} failed-launch cleanup operations",
                    pendingTerminations.size(), failedLaunchCleanups.size());
        }
    }

    /** Close launch and callback admission and await existing work without retiring the executor. */
    void pauseAndDrainLaunches(Duration timeout) throws InterruptedException {
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("EC2 launch drain timeout must not be negative");
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (launchAdmission) {
            launchesPaused = true;
            while (!activeLaunches.isEmpty() || activeCallbacks != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IllegalStateException("EC2 launches or callbacks did not finish before the reset deadline");
                }
                TimeUnit.NANOSECONDS.timedWait(launchAdmission, remaining);
            }
        }
    }

    /** The service may reopen admission only after its reset cleanup has succeeded. */
    void resumeLaunchesAfterReset() {
        synchronized (launchAdmission) {
            if (!activeLaunches.isEmpty() || activeCallbacks != 0) {
                throw new IllegalStateException("EC2 launches or callbacks are still draining for reset");
            }
            launchesPaused = false;
        }
    }

    private Runnable admitCallback(boolean required) {
        synchronized (launchAdmission) {
            if (launchesPaused) {
                if (required) {
                    throw new IllegalStateException("EC2 lifecycle admission is paused for reset");
                }
                return null;
            }
            activeCallbacks++;
        }
        AtomicBoolean completed = new AtomicBoolean();
        return () -> {
            if (completed.compareAndSet(false, true)) {
                synchronized (launchAdmission) {
                    activeCallbacks--;
                    launchAdmission.notifyAll();
                }
            }
        };
    }

    private void awaitShutdown(ExecutorService workers, long deadline) throws InterruptedException {
        long remaining = Math.max(0, deadline - System.nanoTime());
        if (!workers.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
            LOG.warn("EC2 workers did not finish before the shared shutdown drain deadline");
        }
    }

    void onStop(@Observes @Priority(1100) ShutdownEvent ignored) {
        // Helpers can exist before the primary container is recorded. Finish launch cleanup
        // before EmulatorLifecycle snapshots the instances for container teardown.
        stop();
    }

    /**
     * Whether the work {@link #stop()} interrupted has ended. Until then a worker can still write an instance back
     * to the store, as {@link #stop()} interrupts the work without waiting for it.
     */
    boolean workersStopped() {
        return executor.isTerminated() && terminationExecutor.isTerminated()
                && serviceNetworkRetryExecutor.isTerminated();
    }

    /**
     * Launches a Docker container for the given EC2 instance.
     * The instance starts in pending state; an async thread transitions it to running
     * and handles SSH key injection and UserData execution. With no Docker daemon
     * reachable the instance goes straight to running as metadata only.
     *
     * @param instance    the EC2 instance model (mutated in-place as state transitions occur)
     * @param dockerImage Docker image URI resolved from the instance's AMI ID
     * @param publicKey   SSH public key content to inject (may be null)
     * @param region      AWS region (for CloudWatch log group naming)
     */
    public void launch(Instance instance, String dockerImage, String publicKey, String region) {
        launch(instance, ResolvedAmiImage.minimal(dockerImage), publicKey, region);
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region) {
        launch(instance, image, publicKey, region, Ec2PortForwardManager.DesiredPorts.NONE);
    }

    /**
     * @param appPorts TCP ports opened by the instance's security groups to publish on the host
     *                 via socat sidecars once the container is running ({@code DesiredPorts.NONE} for none)
     */
    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts) {
        launch(instance, image, publicKey, region, appPorts, List.of(), Map.of());
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts, List<SecurityGroup> groups,
                       Map<String, List<String>> prefixLists) {
        launch(instance, image, publicKey, region, appPorts, groups, prefixLists, List::of, null);
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts, List<SecurityGroup> groups,
                       Map<String, List<String>> prefixLists, Runnable beforeRunning) {
        launch(instance, image, publicKey, region, appPorts, groups, prefixLists, List::of, beforeRunning, null);
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts, List<SecurityGroup> groups,
                       Map<String, List<String>> prefixLists, Supplier<List<PreparedMount>> prepareMounts,
                       Runnable postStart) {
        launch(instance, image, publicKey, region, appPorts, groups, prefixLists, prepareMounts, null, postStart);
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts, List<SecurityGroup> groups,
                       Map<String, List<String>> prefixLists, Supplier<List<PreparedMount>> prepareMounts,
                       Runnable beforeRunning, Runnable postStart) {
        synchronized (instance) {
            if (isLaunchCancelledState(instance)) {
                return;
            }
            synchronized (launchAdmission) {
                if (launchesPaused) {
                    throw new IllegalStateException("EC2 launch admission is paused for reset");
                }
                instance.setState(InstanceState.pending());
                activeLaunches.merge(instance, 1, Integer::sum);
                pendingLaunches.add(instance);
            }
        }
        AtomicBoolean completed = new AtomicBoolean();
        Runnable launchCompleted = () -> {
            if (completed.compareAndSet(false, true)) {
                launchTasks.remove(instance);
                bootEnded(instance);
                synchronized (instance) {
                    pendingLaunches.remove(instance);
                    synchronized (launchAdmission) {
                        activeLaunches.computeIfPresent(instance, (key, count) -> count == 1 ? null : count - 1);
                        launchAdmission.notifyAll();
                    }
                }
                launched(instance, image);
            }
        };
        try {
            launchTracked(instance, image, publicKey, region, appPorts, groups, prefixLists,
                    prepareMounts, beforeRunning, postStart, launchCompleted);
        } catch (RuntimeException | Error failure) {
            launchCompleted.run();
            throw failure;
        }
    }

    /** Whether the instance is being launched, which takes as long as the user data Floci runs in it. */
    boolean isLaunching(Instance instance) {
        return activeLaunches.keySet().stream()
                .anyMatch(launching -> Objects.equals(launching.getInstanceId(), instance.getInstanceId()));
    }

    /**
     * The launch is over. If the instance runs, tells that it has booted. A guest whose own init runs the user data is
     * waited for first, beside the launch.
     */
    private void launched(Instance instance, ResolvedAmiImage image) {
        String containerId = instance.getDockerContainerId();
        if (namespaceListener == null || containerId == null || image.guestVm() || !runsUserDataItself(image)) {
            booted(instance);
            return;
        }
        Thread.ofVirtual().name("floci-ec2-boot-" + instance.getInstanceId()).start(() -> {
            try {
                ContainerExec.run(dockerClient, lifecycleManager.getStreamingDockerClient(), containerId,
                        new String[]{"cloud-init", "status", "--wait"}, List.of(),
                        Math.toIntExact(userDataExecutionTimeout.toSeconds()));
            } catch (RuntimeException e) {
                LOG.debugv("Could not wait for cloud-init in EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
            }
            booted(instance);
        });
    }

    private void booted(Instance instance) {
        NamespaceListener listener = namespaceListener;
        if (listener == null || instance.getState() == null
                || !InstanceState.running().getName().equals(instance.getState().getName())) {
            return;
        }
        try {
            listener.booted(instance);
        } catch (Exception e) {
            LOG.warnv("Error after the boot of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    /** Whether the guest's init consumes metadata, provisions SSH and runs user data itself. */
    private static boolean runsUserDataItself(ResolvedAmiImage image) {
        return image.cloudInit() && (image.systemd() || image.imageRuntime());
    }

    private void launchTracked(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                               Ec2PortForwardManager.DesiredPorts appPorts, List<SecurityGroup> groups,
                               Map<String, List<String>> prefixLists, Supplier<List<PreparedMount>> prepareMounts,
                               Runnable beforeRunning, Runnable postStart, Runnable launchCompleted) {
        // An instance record is metadata: id, addresses, tags and lifecycle state are all
        // served without a container runtime. Only the guest itself (SSH, UserData, SSM
        // commands) needs Docker, so when no daemon is reachable the instance still runs
        // instead of dying: Floci in Docker without a mounted socket, or a stopped daemon
        // on the host, would otherwise terminate every instance the moment it launched.
        if (!isDockerAvailable()) {
            if (!image.volumeMounts().isEmpty() || firewallManager != null && firewallManager.enabled()
                    || requestsGpu(instance)) {
                failLaunch(instance);
            } else {
                markContainerlessRunning(instance);
            }
            launchCompleted.run();
            return;
        }

        // Captured before anything can overwrite it: on a launch that never attaches to the VPC
        // network, exposeReachablePrivateAddress replaces the reported private IP with the bridge
        // one, and the address actually leased would otherwise be unrecoverable on the paths below.
        String leasedPrivateIp = instance.getPrivateIpAddress();
        String accountId = instance.getOwnerId() != null
                ? instance.getOwnerId() : regionResolver.getAccountId();

        try {
            WorkerTask task = new WorkerTask(() -> RequestScopes.runAs(accountId, region, () -> {
                // For a caller that counts its time from here, see awaitsTurn.
                synchronized (instance) {
                    instance.notifyAll();
                }
                Runnable endEarlyWatch = null;
                try {
                    // Its termination may be over by now, so there is nothing left to prepare.
                    if (isLaunchCancelled(instance)) {
                        return;
                    }
                    String instanceId = instance.getInstanceId();
                // IMDS endpoint that this container should use
                String flociHost = dockerHostResolver.resolve();
                int imdsPort = config.services().ec2().imdsPort();
                StartedContainer launched = createAndStartContainer(instance, image, region, flociHost, imdsPort,
                        leasedPrivateIp, groups, prefixLists, prepareMounts);
                if (launched == null) {
                    return;
                }
                int sshHostPort = launched.sshHostPort();
                String containerId = launched.containerId();
                if (isLaunchCancelled(instance)) {
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }

                boolean booting = launched.toStart() == null;
                if (booting && !awaitLaunchedContainer(instance, containerId)) {
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }

                refreshServiceNetworkIp(instance);

                // The helper's public routes were published before guest startup. Only a changed
                // address needs to re-enter shared routing before the instance can report running.
                boolean publicAddressDue = instance.getPublicIpAddress() != null
                        || AutomaticPublicAddress.isDue(instance, false);
                if (publicAddressDue
                        && !Objects.equals(launched.publishedPublicAddress(), reachablePublicAddress(instance))) {
                    exposeReachablePublicAddress(instance);
                }

                // The launch's volumes are attached by the time a poller sees running, and before UserData.
                if (beforeRunning != null) {
                    try {
                        beforeRunning.run();
                    } catch (Exception e) {
                        LOG.warnv("Error in before-running hook for instance {0}: {1}",
                                instanceId, e.getMessage());
                    }
                }

                returnReleasedAddress(instance);
                // The guest may end, to reboot, between here and its watch below, too.
                Ec2GuestExits.Watch early = guestExits.expect(containerId, true);
                endEarlyWatch = () -> guestExits.handled(containerId, early);
                // Published before the state flips, so a poller that sees running never sees it without the address.
                InstanceState state = booting ? markRunning(instance)
                        : runThenBoot(instance, containerId, launched.toStart());
                if (state == null) {
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }
                if (booting) {
                    persist(instance);
                }
                if (postStart != null) {
                    postStart.run();
                }
                while ("stopping".equals(state.getName())) {
                    if (stopsLaunched(instance, containerId, image, launched.trustStore(), publicKey)) {
                        return;
                    }
                    returnReleasedAddress(instance);
                    state = markRunning(instance);
                    if (state == null) {
                        failLaunch(instance, leasedPrivateIp);
                        return;
                    }
                    persist(instance);
                    if (postStart != null) {
                        postStart.run();
                    }
                }
                watchForGuestShutdown(instance, containerId);

                LOG.infov("EC2 instance {0} running in container {1} (SSH host port {2})",
                        instanceId, containerId, String.valueOf(sshHostPort));

                if (!image.systemdV1()) {
                    networkReady(instance, false);
                }

                // A guest VM's own kernel, init and cloud-init provision it: nothing is run in its emulator's container,
                // which is not the guest, so Floci's container bootstrap never answers for it.
                launched.trustStore().ifPresent(store -> refreshTrustStore(containerId, instanceId, store));

                // Publish security-group TCP ingress ports on the host via socat sidecars.
                if (appPorts != null && !appPorts.ports().isEmpty()) {
                    portForwardManager.reconcile(instance, appPorts);
                }

                // Running the compatibility bootstrap as well would execute scripts twice.
                if (image.guestVm() || runsUserDataItself(image)) {
                    return;
                }

                // Inject SSH public key, if one was provided
                if (publicKey != null && !publicKey.isBlank()) {
                    injectSshKey(containerId, publicKey);
                }
                // sshd runs on every instance regardless of whether a key pair was supplied,
                // matching real AWS AMIs (which start it as part of normal boot, independent of
                // key-pair association) - starting it only when a key was present meant
                // run-instances without --key-name produced a "connection refused" instead of AWS's
                // actual behavior: a running daemon with simply nothing to authenticate against.
                // A systemd guest is the exception: its init starts sshd from the image's own unit,
                // as it does on EC2. A second sshd launched here raced that unit for port 22, and
                // whichever lost left either the unit failed or a daemon outside systemd that a
                // later `systemctl restart ssh` could not replace.
                if (!image.systemd()) {
                    startSshd(containerId, instanceId);
                }

                // Execute UserData
                String userData = instance.getUserData();
                if (userData != null && !userData.isBlank()) {
                    executeUserData(containerId, instanceId, userData, region);
                }

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failLaunchKeepingCleanup(instance, leasedPrivateIp);
                } catch (Exception e) {
                    LOG.warnv(e, "Failed to launch EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
                    // The daemon can disappear between the probe above and any of the calls in
                    // this block. Losing Docker is not the instance's fault, so degrade to a
                    // metadata-only instance; a genuine container failure still fails the launch.
                    if ((firewallManager != null && firewallManager.enabled()) || requestsGpu(instance)
                            || isDockerAvailable()) {
                        failLaunchKeepingCleanup(instance, leasedPrivateIp);
                    } else {
                        markContainerlessRunning(instance);
                    }
                } finally {
                    if (endEarlyWatch != null) {
                        endEarlyWatch.run();
                    }
                    launchCompleted.run();
                }
            }), () -> {
                try {
                    failLaunch(instance, leasedPrivateIp);
                } finally {
                    launchCompleted.run();
                }
            }, launchCompleted);
            launchTasks.put(instance, task);
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            LOG.warnv("Could not schedule EC2 instance {0} launch because the launch executor is stopping",
                    instance.getInstanceId());
            try {
                failLaunch(instance, leasedPrivateIp);
            } finally {
                launchCompleted.run();
            }
        }
    }

    /** Whether the instance's launch or start waits behind others. The instance's monitor is notified at its turn. */
    boolean awaitsTurn(Instance instance) {
        WorkerTask task = launchTasks.get(instance);
        return task != null && !task.claimed.get() || waitingStarts.containsKey(instance);
    }

    /** For a start that has its turn or is given up before it. */
    private void endStartWait(Instance instance, InstanceState pending) {
        if (waitingStarts.remove(instance, pending)) {
            synchronized (instance) {
                instance.notifyAll();
            }
        }
    }

    /** Takes the launch of an instance that is ending out of the queue, if it still waits there for its turn. */
    private void withdrawLaunch(Instance instance) {
        WorkerTask task = launchTasks.get(instance);
        if (task != null && task.withdraw() && executor instanceof ThreadPoolExecutor launches) {
            launches.remove(task);
        }
    }

    /**
     * Whether the guest boots only once its instance is running, as on EC2, where an instance is running, and in service
     * in its Auto Scaling group, while its operating system still starts. It holds for a guest that is its image's own
     * program. One whose block devices are made in the running container has to have them first.
     */
    private boolean bootsOnceRunning(ResolvedAmiImage image, boolean enforceSecurityGroups, List<PreparedMount> mounts) {
        return image.imageRuntime() && !runsPrivileged(image, enforceSecurityGroups, mounts);
    }

    private boolean runsPrivileged(ResolvedAmiImage image, boolean enforceSecurityGroups, List<PreparedMount> mounts) {
        return config.services().ec2().privileged()
                && config.services().ec2().allowPrivilegedInstances() && !enforceSecurityGroups
                && mounts.isEmpty() && !image.systemdV1() && !image.guestVm();
    }

    /** Waits until Docker confirms that a launched container runs. False when it doesn't or the launch was cancelled. */
    private boolean awaitLaunchedContainer(Instance instance, String containerId) throws InterruptedException {
        for (int i = 0; i < 30; i++) {
            if (isLaunchCancelled(instance)) {
                return false;
            }
            if (lifecycleManager.isContainerRunning(containerId)) {
                return !isLaunchCancelled(instance);
            }
            pause.pause(500);
        }
        LOG.warnv("EC2 instance {0} container {1} did not reach running state", instance.getInstanceId(), containerId);
        return false;
    }

    /**
     * Reports the instance running, then starts its guest. Both are one operation of its container, so a stop or a
     * reboot that sees the instance running waits until the guest has started. The state as {@link #markRunning} gives it,
     * null when the launch failed.
     *
     * <p>An operation asked for while the instance was pending is not waited for: it needs a launch worker, and launches
     * that wait for theirs could hold them all. One asked for later waits for both.
     */
    private InstanceState runThenBoot(Instance instance, String containerId, ContainerSpec spec) throws InterruptedException {
        CompletableFuture<Void> booted = new CompletableFuture<>();
        CompletableFuture<Void> earlier;
        synchronized (lifecycleOperations) {
            earlier = lifecycleOperations.put(containerId, booted);
        }
        bootingInstances.add(instance.getInstanceId());
        try {
            InstanceState state = markRunning(instance);
            if (state == null) {
                return null;
            }
            persist(instance);
            lifecycleManager.startCreated(containerId, spec);
            if (!awaitLaunchedContainer(instance, containerId)) {
                return null;
            }
            bootEnded(instance);
            return state;
        } finally {
            Runnable completed = () -> {
                booted.complete(null);
                lifecycleOperations.remove(containerId, booted);
            };
            if (earlier == null) {
                completed.run();
            } else {
                earlier.whenComplete((ignored, failure) -> completed.run());
            }
        }
    }

    /** Whether the instance is reported running and its guest is still to start, or the launch still to fail. */
    boolean isBooting(Instance instance) {
        return bootingInstances.contains(instance.getInstanceId());
    }

    private void bootEnded(Instance instance) {
        synchronized (instance) {
            if (bootingInstances.remove(instance.getInstanceId())) {
                instance.notifyAll();
            }
        }
    }

    /**
     * Gives a pending instance the automatic address again that a stop released before a start overtook it. Only while
     * the instance is still its launch's: a stop that comes meanwhile is the launch's too, and releases it again.
     */
    private void returnReleasedAddress(Instance instance) {
        if ("pending".equals(stateName(instance)) && instance.getPublicIpAddress() == null
                && AutomaticPublicAddress.isDue(instance, true)) {
            exposeReachablePublicAddress(instance);
        }
    }

    /**
     * Has the stop that was asked for while the instance was pending carried out. False when a start has overtaken that
     * stop, or the instance was terminated.
     */
    private boolean stopsLaunched(Instance instance, String containerId, ResolvedAmiImage image,
                                  Optional<TrustStore> trustStore, String publicKey) {
        synchronized (instance) {
            InstanceState state = instance.getState();
            if (!"stopping".equals(state.getName())) {
                return false;
            }
            pendingLaunches.remove(instance);
            submitLifecycleOperation(containerId,
                    () -> stopLaunched(instance, containerId, state, image, trustStore, publicKey));
            return true;
        }
    }

    /**
     * Stops a guest once it has what only a launch gives it. Its UserData, which can take long, runs at its next start.
     */
    private void stopLaunched(Instance instance, String containerId, InstanceState stopping, ResolvedAmiImage image,
                              Optional<TrustStore> trustStore, String publicKey) {
        try {
            trustStore.ifPresent(store -> refreshTrustStore(containerId, instance.getInstanceId(), store));
            if (!image.guestVm() && !runsUserDataItself(image)) {
                if (publicKey != null && !publicKey.isBlank()) {
                    injectSshKey(containerId, publicKey);
                }
                instance.setUserDataDue(instance.getUserData() != null && !instance.getUserData().isBlank());
                persist(instance);
            }
        } finally {
            stopContainer(instance, containerId, stopping);
        }
    }

    private static final class WorkerTask implements Runnable {
        private final Runnable work;
        private final Runnable discarded;
        private final Runnable withdrawn;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private WorkerTask(Runnable work, Runnable discarded) {
            this(work, discarded, discarded);
        }

        private WorkerTask(Runnable work, Runnable discarded, Runnable withdrawn) {
            this.work = work;
            this.discarded = discarded;
            this.withdrawn = withdrawn;
        }

        @Override
        public void run() {
            if (claimed.compareAndSet(false, true)) {
                work.run();
            }
        }

        private void discard() {
            if (claimed.compareAndSet(false, true)) {
                discarded.run();
            }
        }

        /** False once the work has begun. */
        private boolean withdraw() {
            boolean waiting = claimed.compareAndSet(false, true);
            if (waiting) {
                withdrawn.run();
            }
            return waiting;
        }
    }

    private StartedContainer createAndStartContainer(Instance instance, ResolvedAmiImage image, String region,
                                                     String flociHost, int imdsPort, String leasedPrivateIp,
                                                     List<SecurityGroup> groups,
                                                     Map<String, List<String>> prefixLists,
                                                     Supplier<List<PreparedMount>> prepareMounts) {
        String instanceId = instance.getInstanceId();
        String accountId = instanceAccount(instance);
        String containerName = ContainerStorageHelper.resourceName(config, "ec2", null, instanceId);
        // Known before the metadata server is told of the instance, which answers a guest VM's own transport only.
        instance.setGuestVm(image.guestVm());
        GuestOptions options = guestOptions(config.services().ec2());
        validateMountOptions(image, options);
        List<PreparedMount> mounts = List.copyOf(prepareMounts.get());
        if (mounts.size() != image.volumeMounts().size()) {
            throw new IllegalStateException("EC2 image data-volume mounts were not prepared");
        }
        String serviceEndpoint = guestServiceEndpoint(options);
        // An instance in a VPC whose network Floci runs starts on that network alone, at its own address: the network
        // Floci's containers share holds every other workload, outside the instance's VPC. Under native public
        // routing the instance's public address is its address on its namespace's primary Docker network, which its
        // security groups filter there, so it keeps that attachment.
        Optional<String> prepared = nativePublicRoutingEnabled() ? Optional.empty()
                : vpcNetworkManager.prepare(instance.getOwnerId(), region, instance.getVpcId(), instance.getSubnetId(),
                        leasedPrivateIp);
        // An internal VPC network Floci running natively is not on has no way to it: there an instance without a
        // firewall reaches Floci on the EC2 control network, which it shares with no container it could reach.
        Optional<Ec2ControlNetwork.Placement> control = prepared.filter(this::controlNetworkServes)
                .map(network -> requireControlNetwork(instanceId, network));
        Optional<String> ownNetwork = control.isPresent() ? Optional.empty()
                : prepared.filter(network -> reachesFlociOn(instanceId, network));
        // Docker also answers a host name, even one that is no alias, on each network the helper is on, with its
        // address there. On the instance's own VPC network that is the private address the name stands for. On the
        // network all instances share, instances of several VPCs can have the same name, and none has its private
        // address there, so on it, as on the control network, the guest keeps its helper's ID.
        String hostName = ownNetwork.isPresent() ? instance.getPrivateDnsName() : null;

        // An sshHostPort of 0 publishes no host port: with disable-ssh-host-publishing, none is allocated.
        IntFunction<StartedContainer> start = sshHostPort -> {
            if (isLaunchCancelled(instance)) {
                portAllocator.release(sshHostPort);
                return null;
            }
            SecurityGroupFirewallManager.Namespace namespace = null;
            String helperId = null;
            // The resolver the network helper on the instance's own VPC network was given; null for Floci's usual one.
            String helperResolver = null;
            String eniId = null;
            String containerId = null;
            boolean recorded = false;
            boolean nativeReleaseStarted = false;
            try {
                boolean ipv6 = guestIpv6(instance) != null;
                if (firewallManager != null && firewallManager.enabled()) {
                    if (instance.getNetworkInterfaces() == null || instance.getNetworkInterfaces().isEmpty()) {
                        throw new IllegalStateException("EC2 instance has no network interface to protect");
                    }
                    InstanceNetworkInterface eni = instance.getNetworkInterfaces().getFirst();
                    eniId = eni.getNetworkInterfaceId();
                    instance.setLogicalPrivateIpAddress(eni.getPrivateIpAddress());
                    namespace = firewallManager.createNamespace("ec2", instanceId, accountId, region, ownNetwork,
                            sshHostPort > 0 ? Map.of(22, sshHostPort) : Map.of(), Map.of(),
                            metadataNamespaces.sshHostBindAddress(), null, ipv6, List.of(), List.of(),
                            ownNetwork.map(network -> leasedPrivateIp).orElse(null), hostName);
                    helperId = namespace.helperId();
                } else if (control.isPresent()) {
                    // On the control network alone at first, with its gateway as resolver; the VPC network joins next.
                    helperResolver = control.get().gateway();
                    helperId = metadataNamespaces.create(instanceId, accountId, region, sshHostPort, ipv6,
                            control.get().network(), null, helperResolver, hostName);
                } else {
                    helperResolver = ownNetwork.map(this::resolverOn).orElse(null);
                    helperId = metadataNamespaces.create(instanceId, accountId, region, sshHostPort, ipv6,
                            ownNetwork.orElse(null), ownNetwork.map(network -> leasedPrivateIp).orElse(null),
                            helperResolver, hostName);
                }
                networkHelpers.put(instanceId, helperId);
                Optional<String> vpcNetwork = vpcNetworkManager.attach(instance.getOwnerId(), region, instance.getVpcId(),
                        instance.getSubnetId(), helperId, leasedPrivateIp, ipv6);
                String vpcAddress = vpcNetwork.map(network -> leasedPrivateIp).orElse(null);
                if (namespace != null && vpcNetworkManager.enabled() && vpcAddress == null) {
                    throw new IllegalStateException("Protected EC2 namespace could not attach to its VPC");
                }
                String containerIp = waitForContainerBridgeIp(helperId, instanceId, instance);
                if (containerIp == null || containerIp.isBlank()) {
                    throw new IllegalStateException("EC2 network helper has no usable metadata address");
                }
                if (vpcAddress != null) {
                    containerIp = vpcAddress;
                } else if (namespace == null) {
                    releasePrivateAddress(instance, instance.getOwnerId(), region, instance.getSubnetId(),
                            leasedPrivateIp);
                }
                if (namespace == null) {
                    exposeReachablePrivateAddress(instance, containerIp,
                            config.services().ec2().awsFaithfulPrivateIp());
                } else {
                    InstanceNetworkInterface primary = instance.getNetworkInterfaces().getFirst();
                    SecurityGroupFirewallManager.Namespace guarded = namespace;
                    enforceHeld(instance, primary, groups, prefixLists, (held, lists) ->
                            firewallManager.register(new SecurityGroupNftCompiler.Endpoint(accountId,
                                    region, instance.getVpcId(), primary.getNetworkInterfaceId(),
                                    instance.getLogicalPrivateIpAddress(), primary.getIpv6Addresses(),
                                    guarded.transportAddress(), guarded.transportIpv6Address(),
                                    instance.getSecurityGroups().stream().map(GroupIdentifier::getGroupId)
                                            .collect(Collectors.toSet()), held, nativePeerDependencies.connections(),
                                    true, vpcAddress == null ? Set.of() : Set.of(vpcAddress),
                                    CallerRelay.listeners(guarded.transportAddress()),
                                    nativePeerDependencies.dependencies(), false, ipv6 && vpcAddress != null),
                                    guarded.helperId(), lists, false));
                }
                if (vpcAddress != null) {
                    configureGuestIpv6(helperId, instance, region, vpcNetwork.get(), vpcAddress);
                }
                instance.setContainerBridgeIp(containerIp);
                metadataServer.registerContainer(containerIp, instanceId, instance);
                refreshImdsSourceRegistration(instance, helperId, containerIp);
                refreshMetadataAddresses(instance, helperId);
                configureLinkLocalMetadataEndpoint(helperId, instance, control.map(Ec2ControlNetwork.Placement::gateway)
                        .orElseGet(() -> metadataHost(vpcNetwork.orElse(null), flociHost)), imdsPort, true);
                preparePublicAddressRouting(helperId, instance);
                String publishedPublicAddress = null;
                if (instance.getPublicIpAddress() != null || AutomaticPublicAddress.isDue(instance, false)) {
                    publishedPublicAddress = exposeReachablePublicAddress(instance, true);
                }
                if (vpcAddress != null) {
                    // Once the helper is on all its networks: Docker writes a line for each one that it joins.
                    nameOwnAddress(helperId, instance, vpcAddress);
                    searchVpcDomain(helperId, instance);
                }
                if (isLaunchCancelled(instance)) {
                    throw new IllegalStateException("EC2 launch was canceled before guest startup");
                }
                if (image.systemdV1()) {
                    systemdV1.prepare(instance, accountId, region);
                }
                // Created from the image the AMI's tag names locally at this launch, pulled only when missing, as ECS
                // and EMR launch theirs: a worker image rebuilt under the same tag is what the next instance runs,
                // and a pull that moves the tag meanwhile can't change what this one does.
                String imageReference = containerBuilder.resolveImage(image.dockerImage());
                LOG.infov("EC2 instance {0} (AMI {1}) starts from Docker image {2}", instanceId,
                        SigV4RequestValidator.sanitizeForLog(instance.getImageId()),
                        SigV4RequestValidator.sanitizeForLog(imageReference));
                ResolvedAmiImage launchImage = image.withDockerImage(lifecycleManager.resolveImageForLaunch(
                        imageReference, ImagePullPolicy.PREFER_CACHED, image.dockerPlatform()).imageId());
                SecurityGroupFirewallManager.Namespace guestNamespace = namespace;
                String guestResolver = helperResolver;
                ContainerSpec spec = buildContainerSpec(containerName, launchImage, region, serviceEndpoint,
                        instanceId, accountId, helperId, namespace != null,
                        () -> guestWithoutFlociResolver(guestNamespace, options, ownNetwork, guestResolver),
                        instance.getIamInstanceProfileArn() != null,
                        instance.getInstanceType(), instance.getGpuDevices(), options, mounts,
                        guestVmIdentity(launchImage, instance, guestVmSubnet(accountId, region, instance)));
                containerId = image.dockerPlatform() == null
                        ? lifecycleManager.create(spec)
                        : lifecycleManager.create(spec, image.dockerPlatform());
                if (!recordCreatedContainer(instance, containerId, sshHostPort)) {
                    lifecycleManager.removeIfExists(containerId);
                    if (image.systemdV1()) {
                        systemdV1.remove(instance);
                    }
                    if (eniId != null) {
                        firewallManager.unregister(eniId);
                    }
                    lifecycleManager.removeIfExistsStrict(helperId);
                    networkHelpers.remove(instanceId, helperId);
                    metadataServer.unregisterInstance(instance);
                    portAllocator.release(sshHostPort);
                    return null;
                }
                recorded = true;
                Optional<TrustStore> trustStore = Optional.empty();
                if (image.guestVm()) {
                    stageGuestVmTrustAnchor(containerId, instanceId);
                    stageGuestVmFiles(containerId, instance);
                } else {
                    trustStore = installTrustAnchors(containerId, instanceId);
                }
                if (namespace != null) {
                    // They have learned the instance meanwhile.
                    firewallManager.awaitPeers(eniId);
                }
                followUsage(instance, containerId);
                boolean bootsOnceRunning = bootsOnceRunning(image, namespace != null, mounts);
                if (!bootsOnceRunning) {
                    lifecycleManager.startCreated(containerId, spec);
                }
                if (image.systemdV1()) {
                    networkReady(instance, false);
                    nativeReleaseStarted = true;
                    releaseNativeGuest(instance, containerId);
                }
                return new StartedContainer(containerId, sshHostPort, publishedPublicAddress,
                        vpcAddress, namespace, eniId, vpcNetwork.orElse(null), trustStore,
                        bootsOnceRunning ? spec : null);
            } catch (Exception e) {
                if (nativeReleaseStarted) {
                    synchronized (instance) {
                        if (!Objects.equals(containerId, instance.getDockerContainerId())
                                || sshHostPort != instance.getSshHostPort()) {
                            return null;
                        }
                    }
                    LOG.warnv(e, "Native EC2 launch failed for {0}; retaining strict workload cleanup",
                            instanceId);
                    try {
                        failLaunch(instance, leasedPrivateIp);
                    } catch (RuntimeException cleanupFailure) {
                        LOG.warnv(cleanupFailure, "Native EC2 launch cleanup retained for {0}", instanceId);
                    }
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }
                boolean ownsCleanup = !recorded || clearRecordedContainer(instance, containerId, sshHostPort);
                if (!ownsCleanup) {
                    // Whoever ends the instance gives its port back, which an exception from here would do as well.
                    failLaunchKeepingCleanup(instance, leasedPrivateIp);
                    return null;
                }
                try {
                    if (containerId != null) {
                        lifecycleManager.removeIfExistsStrict(containerId);
                    }
                    if (image.systemdV1()) {
                        systemdV1.remove(instance);
                    }
                    if (helperId != null) {
                        if (eniId != null) {
                            firewallManager.unregister(eniId);
                        }
                        lifecycleManager.removeIfExistsStrict(helperId);
                        networkHelpers.remove(instanceId, helperId);
                    }
                } catch (RuntimeException removalFailure) {
                    if (!retainFailedLaunch(instance, containerId, sshHostPort)) {
                        throw removalFailure;
                    }
                    // Returning keeps PortAllocator from releasing a port the live helper still publishes.
                    LOG.warnv(removalFailure, "Retaining failed EC2 launch {0} for cleanup retry after: {1}",
                            instanceId, e.getMessage());
                    try {
                        failLaunch(instance, leasedPrivateIp);
                    } catch (RuntimeException cleanupFailure) {
                        LOG.debugv(cleanupFailure, "Failed EC2 launch {0} still needs cleanup", instanceId);
                    }
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }
                metadataServer.unregisterInstance(instance);
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw e instanceof RuntimeException runtime ? runtime
                        : new IllegalStateException("Interrupted while preparing EC2 metadata", e);
            }
        };
        if (config.services().ec2().disableSshHostPublishing() || sshUnpublishable(instanceId, ownNetwork)
                || control.isPresent() && sshUnpublishableOnControlNetwork(instanceId)) {
            return start.apply(0);
        }
        return portAllocator.allocateAndStart(
                config.services().ec2().sshPortRangeStart(),
                config.services().ec2().sshPortRangeEnd(), start);
    }

    /**
     * Whether an instance on {@code network} is placed on the EC2 control network: the network is internal, Floci
     * runs natively on Linux and is not on it, no firewall protects the instance, and Docker Desktop, which holds a
     * network's gateway in its VM, does not run it. On Docker Desktop the instance keeps the shared network.
     */
    private boolean controlNetworkServes(String network) {
        Ec2ControlNetwork control = controlNetwork;
        return control != null && control.applies() && (firewallManager == null || !firewallManager.enabled())
                && dockerHostResolver.attachedAddressOn(network).isEmpty() && !lifecycleManager.isDockerDesktop();
    }

    /** The control network for an instance on {@code network}, or a refused launch when it cannot be had. */
    private Ec2ControlNetwork.Placement requireControlNetwork(String instanceId, String network) {
        try {
            return controlNetwork.require();
        } catch (RuntimeException e) {
            throw new IllegalStateException("EC2 instance " + instanceId + " cannot start: its VPC network " + network
                    + " is internal, and it reaches Floci only on the EC2 control network, which is not available: "
                    + e.getMessage(), e);
        }
    }

    /** No SSH host port on the internal control network, from which Docker publishes none; logged once. */
    private boolean sshUnpublishableOnControlNetwork(String instanceId) {
        if (unpublishedSshWarnings.add(instanceId)) {
            LOG.warnv("EC2 instance {0} gets no SSH host port: it is on internal networks alone, its VPC''s and the"
                    + " EC2 control network, from which Docker publishes none", instanceId);
        }
        return true;
    }

    /**
     * Whether an instance on {@code network} alone still reaches Floci: an internal network has no route off it, so
     * only when Floci is on it, which it joins only when it runs in a container. Otherwise the instance keeps its
     * attachment to the network Floci's containers share, its way to Floci, as before; logged once per instance.
     */
    private boolean reachesFlociOn(String instanceId, String network) {
        if (!config.services().ec2().vpcNetworks().internal() || dockerHostResolver.attachedAddressOn(network)
                .isPresent()) {
            return true;
        }
        if (sharedNetworkNotices.add(instanceId)) {
            LOG.warnv("EC2 instance {0} keeps its attachment to the network Floci''s containers share: its VPC network"
                    + " {1} is internal, and Floci, which is not on it, has no other way to the instance there. Run"
                    + " Floci in a container, which joins its VPC networks, to start instances on those alone",
                    instanceId, network);
        }
        return false;
    }

    /**
     * Whether the guest's SSH gets no host port, so that the instance stays on its own network alone, with no port
     * allocated, rather than joining one Floci's other containers share to get one: on an internal VPC network, from
     * which Docker publishes none, and on Docker Desktop, which publishes a port only for a container created on its
     * default bridge, unless that is opted into. Logged once per instance.
     */
    private boolean sshUnpublishable(String instanceId, Optional<String> ownNetwork) {
        if (ownNetwork.isEmpty()) {
            return false;
        }
        EmulatorConfig.VpcNetworksConfig networks = config.services().ec2().vpcNetworks();
        if (networks.internal()) {
            if (unpublishedSshWarnings.add(instanceId)) {
                LOG.warnv("EC2 instance {0} publishes no SSH host port: its VPC network {1} is internal, and Docker "
                        + "publishes no port from an internal network. Set "
                        + "FLOCI_SERVICES_EC2_VPC_NETWORKS_INTERNAL=false for VPC networks that can publish one",
                        instanceId, ownNetwork.get());
            }
            return true;
        }
        if (networks.dockerDesktopSshHostPublishing() || !lifecycleManager.isDockerDesktop()) {
            return false;
        }
        if (unpublishedSshWarnings.add(instanceId)) {
            LOG.warnv("EC2 instance {0} publishes no SSH host port: Docker Desktop publishes one only from its default "
                    + "bridge, which would let every container there reach the instance, outside its VPC network {1}. "
                    + "Set FLOCI_SERVICES_EC2_VPC_NETWORKS_DOCKER_DESKTOP_SSH_HOST_PUBLISHING=true to publish it at "
                    + "that cost", instanceId, ownNetwork.get());
        }
        return true;
    }

    /**
     * The resolver a container on {@code network} reaches Floci's DNS at: Floci's own address there, where Floci runs
     * in a container ({@link SecurityGroupFirewallManager#namespaceResolver}); empty for Floci's resolver as every
     * container gets it.
     */
    private String resolverOn(String network) {
        if (firewallManager == null) {
            return null;
        }
        String resolver = firewallManager.namespaceResolver(network);
        return resolver == null || resolver.equals(firewallManager.primaryResolver()) ? null : resolver;
    }

    /** The AWS endpoint a guest is handed, as launch and root-volume replacement both build it. */
    private String guestServiceEndpoint(GuestOptions options) {
        boolean customResolver = ownsResolver(options);
        // With guest-tls-endpoint the guest reaches Floci over https, so its requests carry aws:SecureTransport
        // true, as an instance's requests to AWS do; baseUrlWithTls stays http while Floci's TLS is off.
        return config.services().ec2().guestTlsEndpoint()
                ? reachableEndpoint.baseUrlWithTls(!customResolver)
                : (customResolver ? reachableEndpoint.baseUrl(false) : reachableEndpoint.baseUrl());
    }

    /** Why a guest whose root volume is replaced keeps Floci's endpoint variables. */
    private static final String REPLACED_GUEST_KEPT_ENDPOINT = "the guest it replaces kept Floci's endpoint";

    /** Whether the guest {@code container} has an {@code AWS_ENDPOINT_URL}, or an environment Floci cannot read. */
    private static boolean hasFlociEndpoint(InspectContainerResponse container) {
        String[] environment = container.getConfig() == null ? null : container.getConfig().getEnv();
        return environment == null
                || Arrays.stream(environment).anyMatch(value -> value.startsWith("AWS_ENDPOINT_URL="));
    }

    /** Whether the guest's options mount a resolver file of its own over Floci's. */
    private static boolean ownsResolver(GuestOptions options) {
        return options.mounts().stream().anyMatch(mount ->
                "/etc".equals(mount.getTarget()) || "/etc/resolv.conf".equals(mount.getTarget()));
    }

    /**
     * Why a guest does not resolve names through Floci, null when it does: the resolver Floci set in its protected
     * {@code namespace}; or with none, the resolver its network helper on {@code network} was given, Floci's own address
     * there ({@code networkResolver}) or else Floci's embedded DNS, reachable on that network; and no resolver file of
     * its own.
     *
     * @param network the guest's own VPC network its helper is on alone, empty for the network Floci's containers share
     */
    private String guestWithoutFlociResolver(SecurityGroupFirewallManager.Namespace namespace, GuestOptions options,
                                             Optional<String> network, String networkResolver) {
        if (ownsResolver(options)) {
            return WorkloadEndpointEnvironment.OWN_RESOLVER_FILE;
        }
        if (namespace != null) {
            return namespace.resolver() != null ? null : WorkloadEndpointEnvironment.NO_NAMESPACE_RESOLVER;
        }
        if (networkResolver != null) {
            return null;
        }
        return containerBuilder.embeddedDnsServerIpReachableOn(network).isPresent() ? null
                : WorkloadEndpointEnvironment.noResolverOn(containerBuilder.resolveDockerNetwork(network));
    }

    /** A guest VM has a kernel of its own, which counts for itself. */
    private void followUsage(Instance instance, String containerId) {
        if (ownUsage != null && !instance.isGuestVm()) {
            ownUsage.follow(instance.getInstanceId(), containerId, systemdV1.hasGuest(instance));
        }
    }

    private ContainerSpec buildContainerSpec(String containerName, ResolvedAmiImage image, String region,
                                             String serviceEndpoint, String instanceId, String accountId,
                                             String helperId, boolean enforceSecurityGroups,
                                             Supplier<String> withoutFlociResolver,
                                             boolean hasInstanceProfile, String instanceType, List<String> gpuDevices, GuestOptions options,
                                             List<PreparedMount> mounts, Map<String, String> guestVmIdentity) {
        boolean privileged = runsPrivileged(image, enforceSecurityGroups, mounts);
        CatalogInstanceType guestVmType = image.guestVm() ? requireGuestVmLaunch(instanceType, gpuDevices, options, mounts)
                : null;
        if (image.systemd() && !image.systemdV1() && !config.services().ec2().allowPrivilegedInstances()) {
            throw new IllegalStateException("A legacy systemd guest needs floci.services.ec2.allow-privileged-instances");
        }
        List<String> environment = localAwsEnvironment(region, serviceEndpoint, hasInstanceProfile,
                LaunchedContainerAwsEnv.iamEnforced(config));
        // The guest's credentials are the placeholder keys, none, or its instance profile's from the metadata
        // service, never the host's, so only its resolver decides whether it reaches AWS by name.
        if (WorkloadEndpointEnvironment.removesEndpointVariables(config, "EC2", withoutFlociResolver, () -> null)) {
            WorkloadEndpointEnvironment.strip(environment);
        } else if (enforceSecurityGroups) {
            WorkloadEndpointEnvironment.warnIfUnreachable(config, "EC2");
        }
        // Image runtime keeps the image's startup contract; minimal and systemd retain their commands.
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image.dockerImage())
                .withName(containerName)
                .withEmbeddedDns()
                .withDockerNetwork(Optional.empty())
                .withEnv(environment)
                .withEnv("AWS_EC2_INSTANCE_ID", instanceId)
                .withEnv(options.environment())
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "ec2", instanceId, accountId, region))
                // Which Floci owns this container, so the startup reconciler cannot reap a
                // sibling emulator's live instances off a shared daemon. See LABEL_OWNER.
                .withLabels(Map.of(LABEL_OWNER, ownerIdentity()))
                .withNetworkMode("container:" + helperId)
                .withPrivileged(privileged);
        if (guestVmType != null) {
            applyGuestVm(specBuilder, guestVmType, guestVmIdentity,
                    Ec2SystemdV1Runtime.hardwareUuid(accountId, region, instanceId),
                    config.services().ec2().guestVmKvm(),
                    config.services().ec2().guestVmKvm() ? guestVmKvmGroup() : Optional.empty());
        } else {
            List<String> capDrop = config.services().ec2().capDrop().orElse(List.of());
            List<String> capAdd = config.services().ec2().capAdd().orElse(List.of());
            requireDisjointCapabilities(capAdd, capDrop);
            capDrop.forEach(specBuilder::withCapDrop);
            capAdd.forEach(specBuilder::withCapAdd);
        }
        options.ulimits().forEach((name, limit) -> specBuilder.withUlimit(name, limit.soft(), limit.hard()));
        options.mounts().forEach(specBuilder::withMount);
        if (image.dockerRuntime() != null) {
            specBuilder.withRuntime(image.dockerRuntime());
        }
        if (!mounts.isEmpty()) {
            specBuilder.withCapAdd("SYS_RESOURCE");
            Set<String> devices = new HashSet<>();
            for (PreparedMount mount : mounts) {
                specBuilder.withNamedVolume(mount.dockerVolume(), mount.target());
                // Several mounts can be of one local disk.
                if (devices.add(mount.device())) {
                    specBuilder.withDevice(mount.loopDevice(), mount.device(), "rw");
                    if (!mount.device().equals(mount.loopDevice())) {
                        specBuilder.withDevice(mount.loopDevice(), mount.loopDevice(), "rw");
                    }
                }
            }
        }
        // Docker's own defaults are noexec and the mode that the directory has in the image, with root as its owner.
        image.tmpfsMounts().forEach(mount ->
                specBuilder.withTmpfs(mount.target(), "exec,mode=1777,size=" + mount.sizeMib() + "m"));
        if (!image.imageRuntime()) {
            specBuilder.withCmd(image.systemd() ? SYSTEMD_INIT_COMMAND : List.of("tail", "-f", "/dev/null"));
        }
        if (config.services().ec2().instanceOomScoreAdj() != 0) {
            specBuilder.withOomScoreAdj(config.services().ec2().instanceOomScoreAdj());
        }
        CatalogInstanceType limits = null;
        if (guestVmType != null) {
            if (config.services().ec2().instanceResourceLimits()) {
                // The guest has the instance type's memory and vCPUs; its emulator gets the image's memory overhead
                // and one CPU beside them, for its I/O and network threads, so the guest's vCPUs are not starved.
                specBuilder.withMemoryMb(guestVmType.memoryMib + image.guestVmMemoryOverheadMib());
                specBuilder.withCpuUnits((guestVmType.vcpu + 1) * 1024);
            }
        } else if (config.services().ec2().instanceResourceLimits() && instanceType != null && !instanceType.isBlank()) {
            Optional<CatalogInstanceType> catalogType = instanceTypeCatalog.find(instanceType);
            if (catalogType.isPresent()) {
                limits = catalogType.get();
                specBuilder.withMemoryMb(limits.memoryMib);
                specBuilder.withCpuUnits(limits.vcpu * 1024);
                // Docker's own default would let it swap as much as it has memory.
                specBuilder.withMemorySwapBytes((limits.memoryMib + image.swapGib() * 1024L) * 1024 * 1024);
            } else {
                LOG.debugv("EC2 instance {0} has unknown instance type {1}; launching without resource limits",
                        instanceId, instanceType);
            }
        }
        if (ownUsage != null && guestVmType == null) {
            Set<String> mounted = options.mounts().stream().map(Mount::getTarget).collect(Collectors.toSet());
            ownUsage.files(instanceId, limits, image.swapDevice(), image.swapGib(),
                    mounts.stream().map(PreparedMount::volumeId).distinct().toList()).forEach((file, hidden) -> {
                if (!mounted.contains(hidden)) {
                    specBuilder.withReadOnlyBind(file, hidden);
                }
            });
        }
        gpuResolver.applyTo(specBuilder, instanceType, gpuDevices);
        if (enforceSecurityGroups) {
            specBuilder.withLabels(Map.of(ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL, "true"));
        }
        if (image.systemdV1()) {
            // SIGTERM reexecutes native init; its container shutdown signal halts services.
            specBuilder.withStopSignal("SIGRTMIN+3")
                    .withCgroupnsMode("private").withCapAdd("SYS_ADMIN").withCapAdd("SYS_BOOT")
                    .withApparmorProfile(config.services().ec2().nativeInitApparmorProfile().orElse("unconfined"))
                    .withEnv("container", "docker")
                    .withEntrypoint(List.of("/bin/sh", "-c", Ec2SystemdV1Runtime.GATE))
                    .withCmd(List.of("ec2-init", Ec2SystemdV1Runtime.hardwareUuid(accountId, region, instanceId)))
                    .withTmpfs("/run", "rw,nosuid,nodev,exec")
                    .withMount(new Mount().withType(MountType.TMPFS).withTarget("/run/lock"))
                    .withMount(new Mount().withType(MountType.TMPFS).withTarget("/sys/fs/cgroup"))
                    .withMount(new Mount().withType(MountType.TMPFS).withTarget("/sys/hypervisor"))
                    .withLabels(Map.of(Ec2SystemdV1Runtime.RUNTIME_LABEL, ResolvedAmiImage.SYSTEMD_V1_RUNTIME));
        } else if (image.systemd()) {
            applySystemdCgroup(specBuilder, privileged);
            specBuilder
                    .withEnv("container", "docker")
                    .withMount(new Mount().withType(MountType.TMPFS).withTarget("/run"))
                    .withMount(new Mount().withType(MountType.TMPFS).withTarget("/run/lock"));
            // Privileged guests can see the host's virtual consoles. Mask those device paths
            // so a guest getty cannot hang up a host session, and leave pseudo-terminals available.
            specBuilder.withReadOnlyBind("/dev/null", "/dev/console");
            for (int tty = 0; tty < 64; tty++) {
                specBuilder.withReadOnlyBind("/dev/null", "/dev/tty" + tty);
            }
            // The guest shares the Docker host's kernel but ships none of its modules, so
            // `modprobe br_netfilter` (Kubernetes node setup) fails with "not found" even
            // when the module is built in. Only the running kernel's directory is bound: the
            // guest's dpkg owns the rest of /lib/modules, and a read-only bind of the whole
            // tree breaks apt-get upgrade, DKMS and linux-modules-extra.
            String kernelVersion = hostKernelVersion();
            if (kernelVersion != null) {
                String modules = "/lib/modules/" + kernelVersion;
                specBuilder.withReadOnlyBind(modules, modules);
            }
        }
        return specBuilder.build();
    }

    /**
     * Guest VM capabilities: only what its user-mode network sandbox needs, in the bounding set only. They are never
     * effective for its processes because Floci runs it as {@link #GUEST_VM_USER}, never as root, with no new privileges.
     */
    static final List<String> GUEST_VM_CAPABILITIES = List.of("SYS_ADMIN", "SYS_CHROOT");
    /** The non-root user every guest VM container runs as, whatever its image's own USER. */
    static final String GUEST_VM_USER = "65534:65534";
    /**
     * Floci's own label on every guest VM container. A command meant for the guest is never run in such a container,
     * which is the guest's emulator, not the guest: see {@link #isGuestVmContainer}.
     */
    public static final String GUEST_VM_LABEL = "io.floci.ec2.guest-vm";
    static final String GUEST_VM_VCPUS_ENV = "FLOCI_EC2_GUEST_VCPUS";
    static final String GUEST_VM_MEMORY_ENV = "FLOCI_EC2_GUEST_MEMORY_MIB";
    static final String GUEST_VM_IPV4_ENV = "FLOCI_EC2_GUEST_IPV4";
    static final String GUEST_VM_MAC_ENV = "FLOCI_EC2_GUEST_MAC";
    /** The instance's subnet: the guest's lease is its prefix, with the VPC router (its base + 1) as gateway. */
    static final String GUEST_VM_SUBNET_ENV = "FLOCI_EC2_GUEST_SUBNET_CIDR";
    static final String GUEST_VM_SYSTEM_UUID_ENV = "FLOCI_EC2_GUEST_SYSTEM_UUID";
    static final String GUEST_VM_ACCELERATOR_ENV = "FLOCI_EC2_GUEST_ACCELERATOR";
    static final String KVM_DEVICE = "/dev/kvm";

    /**
     * The instance type a guest VM is sized from, refusing a launch it cannot run as one: a type the catalog doesn't
     * know (its guest would get no real memory or vCPU count), a GPU (a device) or any container mount.
     */
    private CatalogInstanceType requireGuestVmLaunch(String instanceType, List<String> gpuDevices, GuestOptions options,
                                                     List<PreparedMount> mounts) {
        CatalogInstanceType type = instanceType == null ? null : instanceTypeCatalog.find(instanceType).orElse(null);
        if (type == null || type.vcpu < 1 || type.memoryMib < 1) {
            throw new IllegalStateException("A guest VM image needs an instance type of the catalog, not " + instanceType);
        }
        if ((gpuDevices != null && !gpuDevices.isEmpty()) || gpuResolver.requestsGpu(instanceType)) {
            throw new IllegalStateException("A guest VM image cannot run instance type " + instanceType
                    + ", which takes GPU devices");
        }
        if (!options.mounts().isEmpty() || !mounts.isEmpty()) {
            throw new IllegalStateException("A guest VM image takes no container mount");
        }
        return type;
    }

    /**
     * A guest VM container boots its guest under the image's own entrypoint, told its size and identity: the instance
     * type's vCPUs and memory, the address and MAC of the interface Floci gave the instance, and the EC2-shaped system
     * UUID cloud-init recognizes EC2 by, the one {@link Ec2SystemdV1Runtime#hardwareUuid} derives. With {@code kvm} it is
     * given {@code /dev/kvm}, its one device, with the device's group as a supplementary group, and told to boot with
     * KVM; otherwise it has no device and emulates. It runs as {@link #GUEST_VM_USER}, so its processes start with no
     * effective or permitted capability, and holds only {@link #GUEST_VM_CAPABILITIES} in its bounding set, which with no
     * new privileges no process gains: its network sandbox uses them only inside its own user namespace. The operator's
     * cap-add and cap-drop apply to other guests.
     */
    private static void applyGuestVm(ContainerBuilder.Builder spec, CatalogInstanceType type,
                                     Map<String, String> identity, String systemUuid, boolean kvm,
                                     Optional<String> kvmGroup) {
        spec.withUser(GUEST_VM_USER).withCapDrop("ALL").withNoNewPrivileges()
                .withLabels(Map.of(GUEST_VM_LABEL, "true"));
        GUEST_VM_CAPABILITIES.forEach(spec::withCapAdd);
        if (kvm) {
            spec.withDevice(KVM_DEVICE, KVM_DEVICE, "rw");
            kvmGroup.ifPresent(spec::withGroupAdd);
        }
        spec.withEnv(GUEST_VM_ACCELERATOR_ENV, kvm ? "kvm" : "tcg");
        spec.withEnv(GUEST_VM_VCPUS_ENV, String.valueOf(type.vcpu))
                .withEnv(GUEST_VM_MEMORY_ENV, String.valueOf(type.memoryMib))
                .withEnv(GUEST_VM_SYSTEM_UUID_ENV, systemUuid);
        identity.forEach(spec::withEnv);
    }

    /** The group of the Docker host's {@code /dev/kvm}: as configured, else as Floci sees the device, else none. */
    private Optional<String> guestVmKvmGroup() {
        Optional<String> configured = config.services().ec2().guestVmKvmGroup()
                .map(String::trim).filter(group -> !group.isEmpty());
        if (configured.isPresent()) {
            if (!configured.get().matches("[0-9]{1,10}")) {
                throw new IllegalStateException("floci.services.ec2.guest-vm-kvm-group must be a numeric group id");
            }
            return configured;
        }
        try {
            Path device = Path.of(KVM_DEVICE);
            return Files.exists(device)
                    ? Optional.of(String.valueOf(Files.getAttribute(device, "unix:gid"))) : Optional.empty();
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            LOG.debugv("Could not read the group of {0}: {1}", KVM_DEVICE, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The effective CIDR of the instance's subnet, the one its helper's address was leased from. The helper's own
     * interface is on the VPC's Docker network, whose prefix is the VPC's, so the guest learns its subnet from this.
     */
    private String guestVmSubnet(String accountId, String region, Instance instance) {
        if (vpcNetworkManager == null || instance.getSubnetId() == null || instance.getSubnetId().isBlank()) {
            return null;
        }
        return vpcNetworkManager.effectiveSubnetCidr(accountId, region, instance.getSubnetId()).orElse(null);
    }

    /** The network identity a guest VM is booted with, or none for any other guest. */
    static Map<String, String> guestVmIdentity(ResolvedAmiImage image, Instance instance) {
        return guestVmIdentity(image, instance, null);
    }

    /**
     * As {@link #guestVmIdentity(ResolvedAmiImage, Instance)}, with the subnet the guest's lease takes its prefix and
     * gateway from, as EC2's DHCP gives them; a subnet that does not hold the helper's address is left out, so the
     * guest falls back to its helper's interface rather than to a lease it could not use.
     */
    static Map<String, String> guestVmIdentity(ResolvedAmiImage image, Instance instance, String subnetCidr) {
        if (!image.guestVm()) {
            return Map.of();
        }
        Map<String, String> identity = new LinkedHashMap<>();
        String address = instance.getContainerBridgeIp();
        if (address == null || address.isBlank()) {
            throw new IllegalStateException("A guest VM needs the address of its network helper");
        }
        identity.put(GUEST_VM_IPV4_ENV, address);
        Optional<Cidr4> subnet = subnetCidr == null ? Optional.empty() : Cidr4.parse(subnetCidr);
        if (subnet.isPresent() && Cidr4.parse(address + "/32").map(subnet.get()::contains).orElse(false)) {
            identity.put(GUEST_VM_SUBNET_ENV, subnet.get().toString());
        }
        if (instance.getNetworkInterfaces() != null && !instance.getNetworkInterfaces().isEmpty()) {
            String mac = instance.getNetworkInterfaces().getFirst().getMacAddress();
            if (mac != null && !mac.isBlank()) {
                identity.put(GUEST_VM_MAC_ENV, mac);
            }
        }
        return Map.copyOf(identity);
    }

    /** The Docker daemon's kernel version, or null when it cannot be read (the modules bind is then skipped). */
    private String hostKernelVersion() {
        try {
            String version = dockerClient.infoCmd().exec().getKernelVersion();
            if (version != null && !version.isBlank()) {
                return version;
            }
        } catch (Exception e) {
            LOG.debugv("Could not read the Docker host''s kernel version: {0}", e.getMessage());
        }
        LOG.warn("Docker host kernel version unknown; systemd guest launches without /lib/modules");
        return null;
    }

    /**
     * The cgroup setup a systemd guest boots with. A privileged guest gets a private cgroup namespace,
     * as kind gives its nodes: Docker mounts that namespace's cgroupfs read-write for a privileged
     * container, so the guest's systemd owns its own subtree. With the host namespace and the host's
     * {@code /sys/fs/cgroup} bound in, every guest's systemd managed the same tree, so two Kubernetes
     * nodes shared one {@code kubepods.slice} and each kubelet tore down the other's pod sandboxes.
     *
     * <p>A guest under security-group enforcement runs unprivileged, and Docker mounts an unprivileged
     * container's private cgroupfs read-only, where systemd cannot create its slices. That guest keeps
     * the host namespace and the read-write bind it booted with before, and with it the shared tree.
     */
    static void applySystemdCgroup(ContainerBuilder.Builder spec, boolean privileged) {
        if (privileged) {
            spec.withCgroupnsMode("private");
        } else {
            spec.withCgroupnsMode("host").withBind("/sys/fs/cgroup", "/sys/fs/cgroup");
        }
    }

    /**
     * Watches the container of a running instance for an exit Floci did not cause: a guest that powers
     * itself off. A stop or terminate has moved the instance out of running first; a reboot or Floci's
     * own shutdown marks the container instead, and a container running again after a reboot is no exit.
     */
    private void watchForGuestShutdown(Instance instance, String containerId) {
        watchForGuestShutdown(instance, containerId, guestExits.expect(containerId, true));
    }

    private void watchForGuestShutdown(Instance instance, String containerId, Ec2GuestExits.Watch watch) {
        flociStoppedContainers.remove(containerId);
        ContainerExitWatcher.watch(dockerClient, lifecycleManager.getStreamingDockerClient(), containerId,
                exitCode -> {
                    if (guestExits.isCurrent(containerId, watch)
                            && !restartsAfterExit(instance, containerId, watch, exitCode)) {
                        guestExits.handled(containerId, watch);
                    }
                });
    }

    /** Whether the guest is to start again, which then handles its exit; any other exit has been handled. */
    private boolean restartsAfterExit(Instance instance, String containerId, Ec2GuestExits.Watch watch, int exitCode) {
        if (flociStoppedContainers.contains(containerId) || apiReboots.containsKey(containerId)
                || guestReboots.isRebooting(containerId)) {
            return false;
        }
        InstanceState running;
        synchronized (instance) {
            if (!containerId.equals(instance.getDockerContainerId()) || !"running".equals(stateName(instance))) {
                return false;
            }
            running = instance.getState();
        }
        // Only a container Docker reports stopped is a shutdown; one running again after a reboot is
        // not. The watch has reported its one exit, so a failed inspect is tried again, not dropped.
        ContainerLiveness liveness = lifecycleManager.probeContainer(containerId);
        for (int attempt = 1; liveness == ContainerLiveness.UNKNOWN && attempt < EXIT_PROBE_ATTEMPTS; attempt++) {
            if (!pause(EXIT_PROBE_FIRST_RETRY_MILLIS << (attempt - 1))) {
                return false;
            }
            liveness = lifecycleManager.probeContainer(containerId);
        }
        if (liveness != ContainerLiveness.NOT_RUNNING) {
            if (liveness == ContainerLiveness.UNKNOWN) {
                LOG.warnv("EC2 instance {0}: Docker could not confirm its container {1} stopped after it "
                        + "exited, so a shutdown from its guest is not applied", instance.getInstanceId(), containerId);
            }
            return false;
        }
        if (systemdV1.hasGuest(instance)) {
            try {
                if (Ec2GuestReboots.requestedReboot(dockerClient.inspectContainerCmd(containerId).exec())) {
                    guestReboots.watch(instance);
                    return false;
                }
            } catch (DockerException failure) {
                LOG.warnv(failure, "Could not distinguish reboot from shutdown for EC2 instance {0}",
                        instance.getInstanceId());
                return false;
            }
        } else if (Ec2GuestReboots.isRebootExit(exitCode)) {
            LOG.infov("EC2 instance {0} rebooted from its guest", instance.getInstanceId());
            restartGuest(instance, containerId, running, watch);
            return true;
        }
        LOG.infov("EC2 instance {0} shut down from its guest (container exit code {1})",
                instance.getInstanceId(), String.valueOf(exitCode));
        try {
            (watch.started() ? guestShutdownHandler : guestGivenUpHandler).accept(instance);
        } catch (Exception e) {
            LOG.warnv("Could not apply the shutdown behavior of EC2 instance {0}: {1}",
                    instance.getInstanceId(), e.getMessage());
        }
        return false;
    }

    /**
     * Starts a guest again that rebooted itself, or that a reboot could not start. One that keeps ending gets a longer
     * pause each time and is then given up. A stop, a termination or a start meanwhile ends that.
     */
    private void restartGuest(Instance instance, String containerId, InstanceState running, Ec2GuestExits.Watch watch) {
        OptionalLong pause = guestExits.pauseBeforeRestart(containerId, watch);
        Runnable restart = () -> {
            try {
                // A reboot asked for during the pause starts the guest as well.
                if (instance.getState() != running || !containerId.equals(instance.getDockerContainerId())
                        || !guestExits.isCurrent(containerId, watch) || apiReboots.containsKey(containerId)) {
                    return;
                }
                if (pause.isEmpty()) {
                    LOG.warnv("EC2 instance {0} is stopped: its guest ended after each of {1} restarts",
                            instance.getInstanceId(), String.valueOf(Ec2GuestExits.QUICK_RESTARTS));
                    guestExits.forgetRestarts(instance);
                    guestGivenUpHandler.accept(instance);
                } else {
                    guestRebootHandler.accept(instance);
                }
            } catch (Exception e) {
                LOG.warnv("Could not reboot EC2 instance {0} as its guest asked: {1}",
                        instance.getInstanceId(), e.getMessage());
            } finally {
                guestExits.handled(containerId, watch);
            }
        };
        long millis = pause.orElse(0);
        if (millis == 0) {
            restart.run();
            return;
        }
        // Neither Docker's callback thread nor a lifecycle worker is held for the pause.
        Thread.ofVirtual().name("ec2-guest-restart-" + instance.getInstanceId()).start(() -> {
            if (pause(millis)) {
                restart.run();
            } else {
                guestExits.handled(containerId, watch);
            }
        });
    }

    /**
     * Whether the end of the running instance's guest, whose container Docker shows stopped, is still to be handled: it
     * may be a reboot, after which the same instance goes on.
     */
    boolean isExitUnhandled(Instance instance) {
        String containerId = instance.getDockerContainerId();
        return containerId != null && "running".equals(stateName(instance))
                && !guestReboots.recoveryFailed(containerId) && guestExits.isUnhandled(containerId);
    }

    /** Called when an instance's guest shuts itself down, so its shutdown behavior can be applied. */
    void setGuestShutdownHandler(Consumer<Instance> guestShutdownHandler) {
        this.guestShutdownHandler = guestShutdownHandler;
    }

    /** Called when an instance's guest reboots itself, so its container starts again as after RebootInstances. */
    void setGuestRebootHandler(Consumer<Instance> guestRebootHandler) {
        this.guestRebootHandler = guestRebootHandler;
    }

    /** Called when an instance's guest could not be kept running, so that the instance stops. */
    void setGuestGivenUpHandler(Consumer<Instance> guestGivenUpHandler) {
        this.guestGivenUpHandler = guestGivenUpHandler;
    }

    /**
     * Names what the records say that EC2 keeps in memory but read from seed files
     * ({@code floci.storage.memory.load-on-start}) at its start: the guest container by instance, with its root disk, and
     * the images that AMIs were captured in. The files still name them when the process ends, for the next one that reads
     * them, so this one never removes them. An instance that ends is stopped.
     */
    public void seeded(Map<String, String> guests, Set<String> images) {
        seededGuests = Map.copyOf(guests);
        seededImages = Set.copyOf(images);
    }

    void setPersister(Consumer<Instance> persister) {
        this.persister = persister;
    }

    /** Reads the security groups an interface holds, for the policy it is about to get. */
    interface HeldGroups {

        /**
         * Runs {@code enforce} with the groups {@code eni} holds and the prefix lists their rules name. No request
         * changes its groups or IPv6 addresses until that has ended.
         */
        void whileHeld(Instance instance, InstanceNetworkInterface eni,
                       BiConsumer<List<SecurityGroup>, Map<String, List<String>>> enforce);
    }

    /**
     * Told when an instance's network namespace comes up and when it goes, and when a new instance has booted or could
     * not be launched.
     */
    interface NamespaceListener {

        /**
         * The namespace is up: at launch, before user data runs; when the instance starts again; after a reboot.
         *
         * @param mayHoldRoutes whether the namespace may hold routes Floci set before (a firewall helper's, which
         *     outlives the workload), rather than being new
         */
        void namespaceReady(Instance instance, boolean mayHoldRoutes);

        /** The instance stopped (its state stored), so it no longer runs in its namespace. */
        void namespaceGone(Instance instance);

        /** The instance's container is about to restart (a reboot): its namespace goes, and a new one comes up. */
        default void namespaceRestarting(Instance instance) {
        }

        /** A new instance runs, and its user data has run. */
        default void booted(Instance instance) {
        }

        /** A new instance ended before it ran, and its container is gone. Told again when it is cancelled again. */
        default void launchFailed(Instance instance) {
        }
    }

    /** The other services' files for the guest VMs they launch (see {@link GuestVmFileSource}). */
    @Inject
    void guestVmFileSources(@All List<GuestVmFileSource> sources) {
        this.guestVmFileSources = List.copyOf(sources);
    }

    private volatile List<GuestVmFileSource> guestVmFileSources = List.of();

    /** The network instances on internal VPC networks reach Floci on natively ({@link Ec2ControlNetwork}). */
    @Inject
    void controlNetwork(Ec2ControlNetwork controlNetwork) {
        this.controlNetwork = controlNetwork;
    }

    /** With the hand-built constructors nobody checks. */
    @Inject
    Ec2InstanceStatusChecks statusChecks = new Ec2InstanceStatusChecks();

    @Inject
    void ownUsage(Ec2OwnUsage ownUsage) {
        this.ownUsage = ownUsage;
    }

    /** Null outside CDI, as in tests that do not set it, where no instance is placed on a control network. */
    private volatile Ec2ControlNetwork controlNetwork;

    /** The IPv6 blocks of every VPC there is, for the router between them. */
    void setVpcIpv6Blocks(Supplier<VpcIpv6Blocks> vpcIpv6Blocks) {
        this.vpcIpv6Blocks = vpcIpv6Blocks;
    }

    private volatile Supplier<VpcIpv6Blocks> vpcIpv6Blocks = () -> VpcIpv6Blocks.of(List.of());

    /** After a VPC got or lost an IPv6 block. */
    void vpcIpv6BlocksChanged() {
        ipv6Router.blocksChanged();
    }

    /** The domain name an instance's VPC gives it by its DHCP options; null when it gives none. */
    void setVpcDomainName(Function<Instance, String> vpcDomainName) {
        this.vpcDomainName = vpcDomainName;
    }

    /** Outside the EC2 service the domain name of the default DHCP options. */
    private volatile Function<Instance, String> vpcDomainName =
            instance -> AwsRegions.ec2PrivateDnsDomain(instance.getRegion());

    /** Outside the EC2 service nobody changes an interface's groups, and the ones given are taken. */
    private volatile HeldGroups heldGroups;

    void setHeldGroups(HeldGroups heldGroups) {
        this.heldGroups = heldGroups;
    }

    /**
     * Builds an interface's policy from the security groups it holds by now. The {@code given} ones were read before
     * Docker made its namespace or its device, which takes seconds, and a change since then found no policy to change.
     */
    private void enforceHeld(Instance instance, InstanceNetworkInterface eni, List<SecurityGroup> given,
                             Map<String, List<String>> prefixLists,
                             BiConsumer<List<SecurityGroup>, Map<String, List<String>>> enforce) {
        HeldGroups held = heldGroups;
        if (held == null) {
            enforce.accept(given, prefixLists);
        } else {
            held.whileHeld(instance, eni, enforce);
        }
    }

    void setNamespaceListener(NamespaceListener namespaceListener) {
        this.namespaceListener = namespaceListener;
    }

    private void networkReady(Instance instance, boolean mayHoldRoutes) {
        NamespaceListener listener = namespaceListener;
        if (listener == null) {
            return;
        }
        try {
            listener.namespaceReady(instance, mayHoldRoutes);
        } catch (Exception e) {
            LOG.warnv("Error preparing the network of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    private void networkRestarting(Instance instance) {
        NamespaceListener listener = namespaceListener;
        if (listener == null) {
            return;
        }
        try {
            listener.namespaceRestarting(instance);
        } catch (Exception e) {
            LOG.warnv("Error releasing the network of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    private void networkGone(Instance instance) {
        NamespaceListener listener = namespaceListener;
        if (listener == null) {
            return;
        }
        try {
            listener.namespaceGone(instance);
        } catch (Exception e) {
            LOG.warnv("Error releasing the network of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    /** Whether {@code containerId} runs in a firewall helper's namespace; true when that can't be told. */
    private boolean isProtected(String containerId) {
        try {
            return namespaceOwnerId(dockerClient.inspectContainerCmd(containerId).exec()) != null;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * The host names (or addresses) at which {@code instance} reaches Floci: its metadata endpoint's host, Floci's
     * address on the Docker host, and its AWS service endpoint's host, as the instance's own environment names them.
     */
    List<String> flociHosts(Instance instance) {
        Set<String> hosts = new LinkedHashSet<>();
        hosts.add(dockerHostResolver.resolve());
        try {
            hosts.add(URI.create(reachableEndpoint.baseUrl()).getHost());
        } catch (RuntimeException e) {
            // A service endpoint that isn't a URI is no host to resolve; the guard fails closed on what is left blank.
            hosts.add("");
        }
        hosts.add(flociHostFor(instance));
        return hosts.stream().map(host -> host == null ? "" : host).toList();
    }

    /**
     * The addresses of {@link #flociHosts}, as Docker gave {@code instance} those names
     * ({@link SecurityGroupFirewallManager#addressesOf}), and a blank, on which {@link VpcRoutes#script} fails closed,
     * for a name without one.
     */
    List<String> flociAddresses(Instance instance) {
        if (firewallManager == null || instance.getDockerContainerId() == null) {
            return List.of("");
        }
        String owner = namespaceHolder(instance);
        Set<String> addresses = new LinkedHashSet<>();
        for (String host : flociHosts(instance)) {
            List<String> found = firewallManager.addressesOf(host, owner, null);
            if (found.isEmpty()) {
                LOG.warnv("EC2 instance {0} reaches Floci at {1}, which has no IPv4 address", instance.getInstanceId(),
                        host);
                addresses.add("");
            }
            addresses.addAll(found);
        }
        return List.copyOf(addresses);
    }

    /** As {@link Ec2Service#addressFor}. */
    String addressFor(Instance instance, String host) {
        if (firewallManager == null || instance.getDockerContainerId() == null) {
            return host;
        }
        return firewallManager.addressesOf(host, namespaceHolder(instance), null).stream().findFirst()
                .orElseThrow(() -> new IllegalStateException(host + " has no IPv4 address"));
    }

    /** The container that holds {@code instance}'s network namespace: its network helper, or its own without one. */
    private String namespaceHolder(Instance instance) {
        ProtectedNamespace namespace = protectedNamespace(instance);
        return namespace != null ? namespace.helperId() : instance.getDockerContainerId();
    }

    /** As {@link Ec2Service#networkNamespaceOf}: the network helper's, or the guest's own where it has none. */
    Optional<SecurityGroupFirewallManager.Namespace> networkNamespaceOf(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null || isGuestVmContainer(containerId)) {
            return Optional.empty();
        }
        InspectContainerResponse holder = dockerClient.inspectContainerCmd(containerId).exec();
        String helperId = namespaceOwnerId(holder);
        if (helperId != null) {
            holder = dockerClient.inspectContainerCmd(helperId).exec();
        }
        String[] resolvers = holder.getHostConfig() == null ? null : holder.getHostConfig().getDns();
        return Optional.of(new SecurityGroupFirewallManager.Namespace(helperId != null ? helperId : containerId,
                instance.getContainerBridgeIp(), null, resolvers == null || resolvers.length == 0 ? null : resolvers[0]));
    }

    /** As {@link Ec2Service#provideGuestFile}. */
    void provideGuestFile(Instance instance, String path, String content) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null || isGuestVmContainer(containerId)) {
            return;
        }
        ContainerExec.Result written = execInContainerForResult(containerId, new String[]{"sh", "-c",
                "[ -s \"$1\" ] || { mkdir -p \"${1%/*}\" && printf '%s' \"$2\" > \"$1\"; }", "sh", path, content}, 30);
        if (written.exitCode() != 0) {
            LOG.warnv("Could not write {0} in EC2 instance {1}: {2}", path, instance.getInstanceId(), written.summary());
        }
    }

    /**
     * Runs {@code script} in {@code instance}'s network namespace (its firewall helper's, when security groups are
     * enforced), through {@link SecurityGroupFirewallManager#runInNamespace}.
     *
     * @return the result, or empty for an instance without a container, or when Floci has no firewall manager
     */
    Optional<ContainerExec.Result> runInNetworkNamespace(Instance instance, String script, int timeoutSeconds) {
        if (firewallManager == null || instance.getDockerContainerId() == null) {
            return Optional.empty();
        }
        return Optional.of(firewallManager.runInNamespace(namespaceHolder(instance), script, timeoutSeconds));
    }

    /**
     * Writes the instance's current state, and narrows the window in which an older state can be
     * the last one the store commits. A store may take its snapshot of the instance before it
     * commits it, as the write-ahead log does, so a slow writer can commit an older state after a
     * newer one. When the state moved on while a write was in flight the instance is written
     * again, without a lock around the store.
     *
     * <p>This is a mitigation, not an ordering guarantee. The check and the corrective write are not
     * atomic with the store's commit, and they cover only the writes made here: those the request
     * threads make through the service are not covered.
     *
     * <p>A write that fails is retried a few times before it is reported.
     */
    private void persist(Instance instance) {
        for (int attempt = 1; attempt <= PERSIST_ATTEMPTS; attempt++) {
            String writing = stateName(instance);
            try {
                persister.accept(instance);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not persist the state of EC2 instance {0} (attempt {1} of {2})",
                        instance.getInstanceId(), attempt, PERSIST_ATTEMPTS);
                if (!pause(PERSIST_RETRY_MILLIS)) {
                    return;
                }
                continue;
            }
            if (writing.equals(stateName(instance))) {
                return;
            }
        }
        LOG.errorv("Could not confirm that the current state of EC2 instance {0} reached the store; "
                + "a later write or the next start will correct it", instance.getInstanceId());
    }

    private static String stateName(Instance instance) {
        InstanceState state = instance.getState();
        return state == null ? "" : state.getName();
    }

    /** Sleeps; false when the thread was interrupted, which also restores its interrupt flag. */
    private boolean pause(long millis) {
        try {
            pause.pause(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Docker applies a named add over a drop, so a capability configured in both lists would
     * silently be granted. Refuse that configuration instead of guessing which one was meant.
     */
    static void requireDisjointCapabilities(List<String> capAdd, List<String> capDrop) {
        Set<String> dropped = capDrop.stream().map(Ec2ContainerManager::capabilityName)
                .collect(Collectors.toSet());
        List<String> both = capAdd.stream().map(Ec2ContainerManager::capabilityName)
                .filter(dropped::contains).distinct().sorted().toList();
        if (!both.isEmpty()) {
            throw new IllegalStateException("EC2 guest capabilities both added and dropped: " + both);
        }
    }

    private static String capabilityName(String capability) {
        String name = capability.trim().toUpperCase(Locale.ROOT);
        return name.startsWith("CAP_") ? name.substring(4) : name;
    }

    private void validateMountOptions(ResolvedAmiImage image, GuestOptions options) {
        if (image.systemd()) {
            for (Mount mount : options.mounts()) {
                if (Set.of("/run", "/run/lock", "/sys/fs/cgroup").contains(mount.getTarget())
                        || (image.systemdV1() && Set.of("/sys/hypervisor", "/run/floci-init-ready",
                        "/run/floci-init-binary-ready", "/run/floci-time-ready").contains(mount.getTarget()))) {
                    throw new IllegalArgumentException("Read-only bind target is reserved for systemd: "
                            + mount.getTarget());
                }
            }
        }
        if (image.systemdV1() && config.services().ec2().capDrop().orElse(List.of()).stream().anyMatch(capability ->
                "SYS_ADMIN".equalsIgnoreCase(capability) || "CAP_SYS_ADMIN".equalsIgnoreCase(capability)
                        || "SYS_BOOT".equalsIgnoreCase(capability) || "CAP_SYS_BOOT".equalsIgnoreCase(capability)
                        || "ALL".equalsIgnoreCase(capability))) {
            throw new IllegalStateException(
                    "The systemd-v1 runtime requires SYS_ADMIN and SYS_BOOT in its private guest namespace");
        }
        if (image.volumeMounts().isEmpty()) {
            return;
        }
        if (config.services().ec2().capDrop().orElse(List.of()).stream().anyMatch(capability ->
                "SYS_RESOURCE".equalsIgnoreCase(capability) || "CAP_SYS_RESOURCE".equalsIgnoreCase(capability)
                        || "ALL".equalsIgnoreCase(capability))) {
            throw new IllegalStateException("EC2 data-volume mounts require SYS_RESOURCE");
        }
        for (Ec2ImageCatalog.VolumeMount mapping : image.volumeMounts()) {
            Path target = Path.of(mapping.target());
            for (Mount mount : options.mounts()) {
                Path existing = Path.of(mount.getTarget()).normalize();
                if (target.startsWith(existing) || existing.startsWith(target)) {
                    throw new IllegalStateException("EC2 data-volume target overlaps a configured mount");
                }
            }
        }
    }

    private record GuestOptions(List<String> environment, Map<String, ContainerSpec.ResourceLimit> ulimits,
                                List<Mount> mounts) {}

    private static GuestOptions guestOptions(EmulatorConfig.Ec2ServiceConfig ec2) {
        Map<String, String> environment = new LinkedHashMap<>();
        for (String entry : ec2.extraEnv().orElse(List.of())) {
            int split = entry == null ? -1 : entry.indexOf('=');
            if (split <= 0 || !ENVIRONMENT_KEY.matcher(entry.substring(0, split)).matches()
                    || entry.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("EC2 extra-env requires explicit KEY=VALUE entries");
            }
            String key = entry.substring(0, split);
            if (RESERVED_GUEST_ENVIRONMENT.contains(key) || key.startsWith("AWS_ENDPOINT_URL_")
                    || key.startsWith("AWS_EC2_METADATA_") || key.startsWith("AWS_CONTAINER_CREDENTIALS_")) {
                throw new IllegalArgumentException("EC2 extra-env cannot override a reserved guest setting: " + key);
            }
            if (environment.putIfAbsent(key, entry.substring(split + 1)) != null) {
                throw new IllegalArgumentException("EC2 extra-env contains a duplicate key: " + key);
            }
        }
        Map<String, ContainerSpec.ResourceLimit> limits = new LinkedHashMap<>();
        for (String entry : ec2.ulimits().orElse(List.of())) {
            Matcher matcher = PROCESS_LIMIT.matcher(entry == null ? "" : entry);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("EC2 ulimits requires name=soft[:hard] entries");
            }
            long soft;
            long hard;
            try {
                soft = Long.parseLong(matcher.group(2));
                hard = matcher.group(3) == null ? soft : Long.parseLong(matcher.group(3));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("EC2 process limit exceeds the supported integer range", e);
            }
            if (limits.putIfAbsent(matcher.group(1), new ContainerSpec.ResourceLimit(soft, hard)) != null) {
                throw new IllegalArgumentException("EC2 ulimits contains a duplicate name: " + matcher.group(1));
            }
        }
        Map<String, Mount> mounts = new LinkedHashMap<>();
        for (EmulatorConfig.Ec2ServiceConfig.GuestReadOnlyBind bind : ec2.readOnlyBinds()) {
            String source = guestMountPath(bind.source());
            String target = guestMountPath(bind.target());
            if ("/".equals(target)) {
                throw new IllegalArgumentException("EC2 read-only bind cannot replace the guest root");
            }
            Mount mount = new Mount().withType(MountType.BIND).withSource(source).withTarget(target)
                    .withReadOnly(true);
            if (mounts.putIfAbsent(target, mount) != null) {
                throw new IllegalArgumentException("EC2 read-only binds contain a duplicate target: " + target);
            }
        }
        return new GuestOptions(environment.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue()).toList(), Map.copyOf(limits),
                List.copyOf(mounts.values()));
    }

    private static String guestMountPath(String value) {
        if (value == null || !value.startsWith("/") || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("EC2 read-only binds require normalized absolute paths");
        }
        // These paths belong to a Linux daemon even when Floci runs on Windows.
        if (!"/".equals(value)) {
            for (String part : value.substring(1).split("/", -1)) {
                if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                    throw new IllegalArgumentException("EC2 read-only binds require normalized absolute paths");
                }
            }
        }
        return value;
    }

    private boolean requiresNamespaceCleanupConfirmation(Instance instance) {
        return networkHelpers.containsKey(instance.getInstanceId())
                || (instance.getSubnetId() != null && !instance.getSubnetId().isBlank()
                && instance.getPrivateIpAddress() != null && !instance.getPrivateIpAddress().isBlank());
    }

    private void failLaunch(Instance instance) {
        failLaunch(instance, instance.getPrivateIpAddress());
    }

    /**
     * {@link #failLaunch(Instance, String)} for the launch worker's last resort. A refused removal leaves the
     * instance shutting down with its cleanup registered and retried, so it must not also end the worker
     * thread: an uncaught exception there reaches whatever uncaught-exception handler the process has.
     */
    private void failLaunchKeepingCleanup(Instance instance, String leasedPrivateIp) {
        try {
            failLaunch(instance, leasedPrivateIp);
        } catch (RuntimeException cleanupFailure) {
            LOG.debugv(cleanupFailure, "Failed EC2 launch {0} still needs cleanup", instance.getInstanceId());
        }
    }

    /**
     * Ends a launch that never reached RUNNING.
     *
     * <p>The private address was leased before the container existed, and {@link #terminate}, the
     * only other place it is given back, does not own failed launches. Keep a protected instance
     * shutting down with its container identity until cleanup succeeds, so a restart can finish
     * teardown. Docker reserves the address until the endpoint is detached.
     */
    private void failLaunch(Instance instance, String leasedPrivateIp) {
        FailedLaunchCleanup cleanup;
        boolean dueGpus = dueGpusForTeardown(instance);
        synchronized (instance) {
            // Whoever cancels a launch has moved the instance on, so what is not ending yet failed by itself.
            if (!isLaunchCancelledState(instance)) {
                instance.setStateReasonCode(LAUNCH_FAILED_CODE);
                instance.setStateReasonMessage(LAUNCH_FAILED_CODE + ": Internal error on launch");
            }
            instance.setPublicIpAddress(null);
            instance.setPublicDnsName(null);
            cleanup = failedLaunchCleanups.get(instance.getInstanceId());
            if (cleanup == null) {
                boolean alreadyCleaned = "terminated".equals(stateName(instance))
                        && instance.getDockerContainerId() == null
                        && instance.getSshHostPort() <= 0
                        && (instance.getContainerBridgeIp() == null || instance.getContainerBridgeIp().isBlank())
                        && !networkHelpers.containsKey(instance.getInstanceId());
                if (!alreadyCleaned) {
                    markUnrecordedGpuHold(instance, dueGpus);
                }
                boolean confirmNamespace = !alreadyCleaned && requiresNamespaceCleanupConfirmation(instance);
                if (confirmNamespace) {
                    // One whose termination is over stays terminated.
                    if (!"terminated".equals(stateName(instance))) {
                        instance.setState(InstanceState.shuttingDown());
                    }
                } else {
                    instance.markTerminated(clock.millis());
                }
                if (!alreadyCleaned) {
                    String eniId = instance.getNetworkInterfaces() == null || instance.getNetworkInterfaces().isEmpty()
                            ? null : instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId();
                    String accountId = instance.getOwnerId() != null ? instance.getOwnerId() : regionResolver.getAccountId();
                    cleanup = new FailedLaunchCleanup(instance, accountId, new AtomicBoolean(),
                            instance.getDockerContainerId(), instance.getSshHostPort(),
                            instance.getContainerBridgeIp(),
                            systemdV1.captureRemoval(instance), networkHelpers.get(instance.getInstanceId()),
                            firewallManager != null && firewallManager.enabled() && eniId != null
                                    ? firewallManager.captureUnregister(eniId) : null,
                            instance.getRegion(), instance.getVpcId(),
                            instance.getSubnetId(), leasedPrivateIp, confirmNamespace);
                    failedLaunchCleanups.put(instance.getInstanceId(), cleanup);
                    if (!confirmNamespace) {
                        clearFailedLaunchContainer(instance);
                    }
                    serviceNetworkRetries.remove(instance.getInstanceId());
                    serviceNetworkLookups.remove(instance.getInstanceId());
                }
            }
        }
        persist(instance);
        if (cleanup == null) {
            releaseGpuDevicesAtTheEnd(instance);
            launchFailed(instance);
            return;
        }
        try {
            if (completeFailedLaunchCleanup(cleanup)) {
                launchFailed(instance);
            }
        } catch (RuntimeException failure) {
            startTerminationRetries();
            throw failure;
        }
    }

    /** Whether this call finished the cleanup, which another may have finished before or a retry has still to. */
    private boolean completeFailedLaunchCleanup(FailedLaunchCleanup cleanup) {
        synchronized (cleanup) {
            String instanceId = cleanup.instance().getInstanceId();
            if (failedLaunchCleanups.get(instanceId) != cleanup) {
                return false;
            }
            Instance instance = cleanup.instance();
            if (!finishFailedLaunch(instance, cleanup)) {
                startTerminationRetries();
                return false;
            }
            if (cleanup.confirmNamespace()) {
                synchronized (instance) {
                    clearFailedLaunchContainer(instance);
                    instance.markTerminated(clock.millis());
                }
                persist(instance);
            }
            return failedLaunchCleanups.remove(instanceId, cleanup);
        }
    }

    /** Tells that a launch failed, once nothing of its container is left to use what the launch made. */
    private void launchFailed(Instance instance) {
        NamespaceListener listener = namespaceListener;
        if (listener == null) {
            return;
        }
        try {
            listener.launchFailed(instance);
        } catch (Exception e) {
            LOG.warnv("Error after the failed launch of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    private static void clearFailedLaunchContainer(Instance instance) {
        instance.setDockerContainerId(null);
        instance.setSshHostPort(0);
        instance.setContainerBridgeIp(null);
        instance.setServiceNetworkIp(null);
    }

    private record FailedLaunchCleanup(Instance instance, String accountId, AtomicBoolean retrying,
                                       String containerId, int sshHostPort, String containerIp,
                                       Runnable initCleanup, String helperId, Runnable firewallCleanup,
                                       String region, String vpcId, String subnetId,
                                       String leasedPrivateIp, boolean confirmNamespace) {
    }

    private boolean finishFailedLaunch(Instance instance, FailedLaunchCleanup cleanup) {
        String containerId = cleanup.containerId();
        int sshHostPort = cleanup.sshHostPort();
        String containerIp = cleanup.containerIp();
        try {
            portForwardManager.unpublishAll(instance);
        } catch (Exception e) {
            LOG.warnv("Error removing EC2 port forwards during failed launch of {0}: {1}",
                    instance.getInstanceId(), e.getMessage());
        }
        if (containerId != null) {
            lifecycleManager.removeIfExistsStrict(containerId);
        }
        if (!releaseGpuDevicesAtTheEnd(instance)) {
            return false;
        }
        cleanup.initCleanup().run();
        if (cleanup.firewallCleanup() != null) {
            cleanup.firewallCleanup().run();
        }
        removeNetworkHelper(instance, cleanup.helperId());
        if (ownUsage != null) {
            ownUsage.forget(instance.getInstanceId());
        }
        try {
            vpcNetworkManager.detach(cleanup.accountId(), cleanup.region(), cleanup.vpcId(), containerId);
            releasePrivateAddress(instance, cleanup.accountId(), cleanup.region(), cleanup.subnetId(),
                    cleanup.leasedPrivateIp());
        } catch (Exception e) {
            LOG.warnv("Error releasing the VPC address of failed EC2 launch {0}: {1}",
                    instance.getInstanceId(), e.getMessage());
        }
        releaseSshHostPort(instance, sshHostPort);
        metadataServer.unregisterInstance(instance);
        if (containerIp != null && !containerIp.isBlank()) {
            try {
                metadataServer.unregisterContainer(containerIp, instance);
            } catch (Exception e) {
                LOG.warnv("Error unregistering failed EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
            }
        }
        return true;
    }

    /**
     * Gives back the lease on the instance's private address, once: a failed launch and a termination may both come
     * here, and by the second time another instance may have the address.
     */
    private void releasePrivateAddress(Instance instance, String accountId, String region, String subnetId,
                                       String address) {
        synchronized (instance) {
            if (!instance.isPrivateAddressReleased()) {
                vpcNetworkManager.releasePrivateIp(accountId, region, subnetId, address);
                instance.setPrivateAddressReleased(true);
            }
        }
    }

    /** Gives back the instance's SSH host port, if it has one, once, as {@link #releasePrivateAddress} does. */
    private void releaseSshHostPort(Instance instance, int sshHostPort) {
        synchronized (instance) {
            if (sshHostPort > 0 && !instance.isSshHostPortReleased()) {
                portAllocator.release(sshHostPort);
                instance.setSshHostPortReleased(true);
            }
        }
    }

    private void retryPendingTerminations(Instant now) {
        failedLaunchCleanups.values().forEach(this::submitFailedLaunchCleanup);
        long readyAt = nanoTime.getAsLong();
        pendingTerminations.values().stream()
                .filter(cleanup -> cleanup.retryArmed && readyAt - cleanup.retryAtNanos >= 0)
                .forEach(this::submitTerminationCleanup);
    }

    private void startTerminationRetries() {
        if (!executor.isShutdown() && terminationRetriesStarted.compareAndSet(false, true)) {
            terminationRetries.start();
        }
    }

    private void submitFailedLaunchCleanup(FailedLaunchCleanup cleanup) {
        if (serviceNetworkRetryExecutor.isShutdown() || !cleanup.retrying().compareAndSet(false, true)) {
            return;
        }
        try {
            serviceNetworkRetryExecutor.execute(() -> {
                try {
                    RequestScopes.runAs(cleanup.accountId(), cleanup.region(), () -> {
                        if (completeFailedLaunchCleanup(cleanup)) {
                            launchFailed(cleanup.instance());
                        }
                    });
                } catch (RuntimeException failure) {
                    LOG.debugv(failure, "Failed EC2 launch {0} still needs cleanup", cleanup.instance().getInstanceId());
                } finally {
                    cleanup.retrying().set(false);
                }
            });
        } catch (RuntimeException failure) {
            cleanup.retrying().set(false);
            LOG.debugv(failure, "Could not schedule failed EC2 launch cleanup for {0}",
                    cleanup.instance().getInstanceId());
        }
    }

    /**
     * Cancels a pending asynchronous launch. Returns {@code false} only when the instance reached
     * running state while the caller was waiting, in which case it must not be torn down as a timeout.
     *
     * <p>The cancellation state is established atomically before cleanup. The launch worker checks
     * that state between phases, and {@link #recordCreatedContainer(Instance, String, int)} rejects and
     * removes a container whose blocking Docker create call returns after cancellation. A timed-out
     * CloudFormation waiter therefore cannot leave a late worker able to transition the instance to
     * running.</p>
     */
    boolean cancelLaunch(Instance instance) {
        synchronized (instance) {
            String state = stateName(instance);
            if ("running".equals(state)) {
                return false;
            }
            if (!"terminated".equals(state)
                    && ("shutting-down".equals(state) || requiresNamespaceCleanupConfirmation(instance))) {
                instance.setState(InstanceState.shuttingDown());
            } else {
                instance.markTerminated(clock.millis());
            }
        }
        withdrawLaunch(instance);
        failLaunch(instance);
        return true;
    }

    private static boolean isLaunchCancelled(Instance instance) {
        synchronized (instance) {
            return isLaunchCancelledState(instance);
        }
    }

    /**
     * Reports a launched instance running, or leaves it stopping when a stop was asked for while it was pending, which
     * {@link #stopsLaunched} then settles. Returns that state, or null when the launch is cancelled.
     */
    private InstanceState markRunning(Instance instance) {
        synchronized (instance) {
            if (isLaunchCancelledState(instance)) {
                return null;
            }
            if (!"stopping".equals(stateName(instance))) {
                pendingLaunches.remove(instance);
                instance.setState(InstanceState.running());
            }
            return instance.getState();
        }
    }

    /** Whether the instance's launch has still to report it running, and so carries out {@code asked}, its new state. */
    private boolean leftToLaunch(Instance instance, InstanceState asked) {
        synchronized (instance) {
            if (!pendingLaunches.contains(instance)) {
                return false;
            }
            if (!isLaunchCancelledState(instance)) {
                instance.setState(asked);
            }
            return true;
        }
    }

    private static boolean recordCreatedContainer(Instance instance, String containerId, int sshHostPort) {
        synchronized (instance) {
            if (isLaunchCancelledState(instance)) {
                return false;
            }
            instance.setSshHostPort(sshHostPort);
            instance.setDockerContainerId(containerId);
            return true;
        }
    }

    /**
     * Records a failed launch's guest and SSH host port again after Docker refused one of their removals, so
     * {@link #failLaunch(Instance, String)} keeps the instance shutting down with that identity, the port
     * and the address lease until a retry establishes the removals. Only while no other cleanup owns the
     * instance: a concurrent cancel that already captured it keeps the failure on the caller's path.
     */
    private boolean retainFailedLaunch(Instance instance, String containerId, int sshHostPort) {
        synchronized (instance) {
            if (failedLaunchCleanups.containsKey(instance.getInstanceId())
                    || "terminated".equals(stateName(instance))
                    || instance.getDockerContainerId() != null || instance.getSshHostPort() > 0) {
                return false;
            }
            instance.setDockerContainerId(containerId);
            instance.setSshHostPort(sshHostPort);
            return true;
        }
    }

    /** False when the record is not the launch's any more, or belongs to whoever ends the instance. */
    private static boolean clearRecordedContainer(Instance instance, String containerId, int sshHostPort) {
        synchronized (instance) {
            if (isLaunchCancelledState(instance) || !Objects.equals(containerId, instance.getDockerContainerId())
                    || sshHostPort != instance.getSshHostPort()) {
                return false;
            }
            instance.setDockerContainerId(null);
            instance.setSshHostPort(0);
            return true;
        }
    }

    private static boolean isLaunchCancelledState(Instance instance) {
        String state = instance.getState() != null ? instance.getState().getName() : null;
        return "shutting-down".equals(state) || "terminated".equals(state);
    }

    private record StartedContainer(String containerId, int sshHostPort, String publishedPublicAddress,
                                    String vpcAddress, SecurityGroupFirewallManager.Namespace namespace,
                                    String eniId, String vpcNetwork, Optional<TrustStore> trustStore,
                                    ContainerSpec toStart) {
    }

    private void removeNetworkHelper(Instance instance, String helperId) {
        if (helperId != null) {
            lifecycleManager.removeIfExistsStrict(helperId);
            networkHelpers.remove(instance.getInstanceId(), helperId);
        }
    }

    private void removeOrphanedNetworkHelpers(String instanceId, String accountId, String region) {
        if (accountId == null || accountId.isBlank() || region == null || region.isBlank()) {
            return;
        }
        List<Container> candidates = dockerClient.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(LABEL_SERVICE, SERVICE_VALUE, LABEL_RESOURCE_ID, instanceId)).exec();
        for (Container candidate : candidates) {
            Map<String, String> labels = candidate.getLabels() == null ? Map.of() : candidate.getLabels();
            boolean helper = "true".equals(labels.get(Ec2MetadataNamespace.HELPER_LABEL))
                    || ALIASES.matches(labels, ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true");
            if (helper && ALIASES.consistent(candidate.getId(), labels)
                    && FlociOwnership.owns(config, labels)
                    && SERVICE_VALUE.equals(labels.get(LABEL_SERVICE))
                    && instanceId.equals(labels.get(LABEL_RESOURCE_ID))
                    && region.equals(labels.get(LABEL_REGION))
                    && accountId.equals(labels.get(ContainerStorageHelper.ACCOUNT_LABEL))) {
                lifecycleManager.removeIfExistsStrict(candidate.getId());
            }
        }
    }

    /**
     * Where the instance's link-local IMDS proxy sends requests: Floci's address on the instance's VPC network when
     * Floci is on it, so IMDS sees the instance's own address there and answers for it, even with a docker host
     * override (a name or address other hosts reach Floci by, through which the request would come from the Docker
     * host, or which the guest resolves to something else). Otherwise {@code flociHost}.
     */
    private String metadataHost(String vpcNetwork, String flociHost) {
        return dockerHostResolver.attachedAddressOn(vpcNetwork).orElse(flociHost);
    }

    /**
     * As above, for an instance launched before: its VPC's network when its container is on it, as it is when the
     * launch joined it. One the launch left on the bridge keeps {@code resolve()}, which it reaches. One that is
     * {@code starting} again on the EC2 control network needs Floci listening there, as a launch does.
     */
    private String metadataHost(Instance instance, String containerId, boolean starting) {
        // One on the EC2 control network reaches Floci at its gateway alone.
        Ec2ControlNetwork control = controlNetwork;
        if (control != null && control.applies() && isOnNetwork(containerId, control.networkName())) {
            return (starting ? control.require() : control.locate()).gateway();
        }
        String vpcNetwork = instance.getVpcId() == null ? null : vpcNetworkManager.networkNameFor(
                        instance.getOwnerId(), instance.getRegion(), instance.getVpcId())
                .filter(network -> isOnNetwork(containerId, network)).orElse(null);
        return metadataHost(vpcNetwork, dockerHostResolver.resolve());
    }

    /**
     * The address {@code instance} reaches Floci at, as its IMDS relay dials it ({@link #metadataHost(Instance,
     * String, boolean)}), or the Docker host for an instance without a container.
     */
    String flociHostFor(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return dockerHostResolver.resolve();
        }
        // An instance whose security groups are enforced joined its firewall helper's namespace: the helper holds
        // the network attachments, as at launch.
        ProtectedNamespace namespace = protectedNamespace(instance);
        return metadataHost(instance, namespace != null ? namespace.helperId() : containerId, false);
    }

    /** Whether the container is attached to {@code network}; false when it can't be inspected. */
    private boolean isOnNetwork(String containerId, String network) {
        try {
            return attachments(containerId).containsKey(network);
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the networks of EC2 container {0}; its IMDS proxy dials the docker host: {1}",
                    containerId, e.getMessage());
            return false;
        }
    }

    /** The container's network attachments by network name, as Docker reports them; empty when it gives none. */
    private Map<String, ContainerNetwork> attachments(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null
                ? Map.of() : inspect.getNetworkSettings().getNetworks();
    }

    /**
     * Reports whether a Docker daemon is reachable, logging the transition in each
     * direction once rather than on every launch.
     */
    public boolean isDockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            if (dockerUnavailableLogged) {
                dockerUnavailableLogged = false;
                LOG.info("Docker daemon is reachable again; new EC2 instances get a backing container.");
            }
            return true;
        } catch (Exception e) {
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). EC2 instances are emulated as "
                        + "metadata only: they reach running and honour stop, start and terminate, but have "
                        + "no backing container, so SSH, UserData and SSM command execution stay unavailable "
                        + "until a daemon is reachable.", e.getMessage());
            }
            return false;
        }
    }

    /** Whether the instance's container is due GPUs, counting a type its launch would refuse as one. */
    private boolean requestsGpu(Instance instance) {
        try {
            return gpuResolver.requestsGpu(instance.getInstanceType());
        } catch (AwsException refused) {
            LOG.debugv("EC2 instance {0} asks for GPUs Floci cannot give: {1}",
                    instance.getInstanceId(), refused.getMessage());
            return true;
        }
    }

    /**
     * Brings an instance to running with no container behind it. Stop, start, terminate and
     * reboot already handle a null container id, so the rest of the lifecycle keeps working.
     */
    private void markContainerlessRunning(Instance instance) {
        synchronized (instance) {
            InstanceState state = markRunning(instance);
            if (state == null) {
                return;
            }
            if ("stopping".equals(state.getName())) {
                pendingLaunches.remove(instance);
                instance.setState(InstanceState.stopped());
            }
        }
        persist(instance);
        LOG.infov("EC2 instance {0} is {1} without a backing container (no Docker daemon reachable)",
                instance.getInstanceId(), stateName(instance));
    }

    /**
     * Synchronous stop for emulator shutdown: tears down the port-forward sidecars and
     * stops the container with a short timeout so N instances cannot exhaust the SIGTERM
     * grace window. Unlike {@link #stop}, runs on the caller's thread (the async executor
     * would be abandoned mid-flight during shutdown) and leaves state handling to the caller.
     */
    public void stopForShutdown(Instance instance) {
        guestReboots.forget(instance);
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return;
        }
        flociStoppedContainers.add(containerId);
        portForwardManager.unpublishAll(instance);
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(5).exec();
            metadataServer.suspendDns(instance);
        } catch (NotFoundException | NotModifiedException ignored) {
            // The workload is confirmed absent or already stopped.
            metadataServer.suspendDns(instance);
        } catch (Exception e) {
            LOG.warnv("Error stopping EC2 container {0} on shutdown: {1}", containerId, e.getMessage());
        }
    }

    private CompletableFuture<Void> submitLifecycleOperation(String containerId, Runnable operation) {
        return submitLifecycleOperation(containerId, operation, executor);
    }

    private CompletableFuture<Void> submitLifecycleOperation(String containerId, Runnable operation,
                                                             ExecutorService workers) {
        return submitLifecycleOperation(containerId, operation, workers, admitCallback(true));
    }

    private CompletableFuture<Void> submitLifecycleOperation(String containerId, Runnable operation,
                                                             Runnable callbackCompleted) {
        return submitLifecycleOperation(containerId, operation, executor, callbackCompleted);
    }

    private CompletableFuture<Void> submitLifecycleOperation(String containerId, Runnable operation,
                                                             ExecutorService workers, Runnable callbackCompleted) {
        CompletableFuture<Void> previous;
        CompletableFuture<Void> completed = new CompletableFuture<>();
        completed.whenComplete((ignored, failure) -> callbackCompleted.run());
        synchronized (lifecycleOperations) {
            previous = lifecycleOperations.put(containerId, completed);
        }
        Runnable discarded = () -> failLifecycleSubmission(containerId, completed,
                new RejectedExecutionException("EC2 lifecycle operation discarded during shutdown"));
        Runnable submit = () -> {
            try {
                workers.execute(new WorkerTask(() -> {
                    try {
                        operation.run();
                        completed.complete(null);
                    } catch (RuntimeException | Error failure) {
                        completed.completeExceptionally(failure);
                        throw failure;
                    } finally {
                        lifecycleOperations.remove(containerId, completed);
                    }
                }, discarded));
            } catch (RuntimeException | Error failure) {
                failLifecycleSubmission(containerId, completed, failure);
            }
        };
        if (previous == null) {
            submit.run();
        } else {
            previous.whenComplete((ignored, failure) -> {
                try {
                    serviceNetworkRetryExecutor.execute(new WorkerTask(submit, discarded));
                } catch (RuntimeException | Error rejected) {
                    failLifecycleSubmission(containerId, completed, rejected);
                }
            });
        }
        return completed;
    }

    private void failLifecycleSubmission(String containerId, CompletableFuture<Void> completed, Throwable failure) {
        lifecycleOperations.remove(containerId, completed);
        completed.completeExceptionally(failure);
        LOG.warnv(failure, "Could not schedule lifecycle operation for EC2 container {0}", containerId);
    }

    /**
     * Puts an interface AttachNetworkInterface attached into the instance's network namespace, as a
     * hot attach adds a device to a running instance: the interface's MAC and primary private
     * IPv4 on its own VPC's network (EC2 User Guide, "Attach a network interface to an instance").
     * The interface stays record-only, as before, wherever this backend cannot give it its own
     * device with its own security groups; the reason is returned and logged.
     *
     * @return empty once plugged, otherwise why the interface is record-only
     */
    public Optional<String> plugNetworkInterface(Instance instance, InstanceNetworkInterface eni) {
        return plugNetworkInterface(instance, eni, List.of(), Map.of());
    }

    /**
     * As above, with the interface's own security groups and their prefix lists, which a protected
     * namespace enforces on the attached device (isolated address spaces with
     * {@code hot-attach-across-address-spaces}).
     */
    public Optional<String> plugNetworkInterface(Instance instance, InstanceNetworkInterface eni,
                                                 List<SecurityGroup> groups, Map<String, List<String>> prefixLists) {
        try {
            return plugNetworkInterfaceOrFail(instance, eni, groups, prefixLists);
        } catch (RuntimeException failure) {
            String reason = failure.getMessage() == null || failure.getMessage().isBlank()
                    ? failure.getClass().getSimpleName() : failure.getMessage();
            logRecordOnly(instance, eni, reason);
            return Optional.of(reason);
        }
    }

    private static void logRecordOnly(Instance instance, InstanceNetworkInterface eni, String reason) {
        LOG.infov("Interface {0} attached to EC2 instance {1} is record-only: {2}",
                eni.getNetworkInterfaceId(), instance.getInstanceId(), reason);
    }

    /**
     * {@link #plugNetworkInterface(Instance, InstanceNetworkInterface, List, Map)}, except that a device this backend
     * should have added and could not is a failure, and not one more reason to be record-only.
     */
    public Optional<String> plugNetworkInterfaceOrFail(Instance instance, InstanceNetworkInterface eni,
                                                       List<SecurityGroup> groups,
                                                       Map<String, List<String>> prefixLists) {
        String reason = hotAttachBlocker(instance, eni);
        if (reason == null && !vpcNetworkManager.isolatesAddressSpaces()) {
            EmulatorConfig.VpcNetworksConfig networks = config == null ? null : config.services().ec2().vpcNetworks();
            if (!config.services().ec2().hotAttachNetworkInterfaces()
                    && (networks == null || !networks.hotAttachEnabled())) {
                reason = "shared VPC hot attach is off (FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED)";
            }
        }
        if (reason == null && isolatedHotAttach() && (groups == null || groups.isEmpty() || groups.stream().anyMatch(Objects::isNull))) {
            reason = "the interface's security groups are unknown";
        }
        if (reason == null) {
            if (isolatedHotAttach()) {
                reason = plugProtected(instance, eni, groups, prefixLists);
            } else {
                String helper = networkContainerOf(instance);
                OwnedNamespace namespace = ownedNamespace(instance, instance.getDockerContainerId());
                if (namespace != null && namespace.securityGroupsEnforced()) {
                    return Optional.of("retained security-group rules filter the primary interface only");
                }
                if (vpcNetworkManager.attachInterface(interfaceAccount(instance, eni), instance.getRegion(), eni.getVpcId(), eni.getSubnetId(),
                        helper, eni.getPrivateIpAddress(), eni.getMacAddress()).isEmpty()) {
                    reason = "its address is not on a VPC network Floci created";
                } else {
                    eni.setSharedNetworkContainerId(helper);
                }
            }
        }
        if (reason != null) {
            logRecordOnly(instance, eni, reason);
        }
        return Optional.ofNullable(reason);
    }

    /**
     * Removes the device {@link #plugNetworkInterface} added, when there is one.
     *
     * @return why the instance may still have the device; empty when it has none
     */
    public Optional<String> unplugNetworkInterface(Instance instance, InstanceNetworkInterface eni) {
        boolean recordedAttachment = eni.getSharedNetworkContainerId() != null;
        if (hotAttachBlocker(instance, eni, recordedAttachment) != null) {
            return Optional.empty();
        }
        try {
            String helper = networkContainerOf(instance);
            if (recordedAttachment && !helper.equals(eni.getSharedNetworkContainerId())) {
                return Optional.empty();
            }
            if (isolatedHotAttach()) {
                String primary = primaryInterfaceId(instance);
                Optional<String> device = Optional.empty();
                if (primary != null) {
                    device = firewallManager.attachedDevice(primary, eni.getNetworkInterfaceId());
                    try {
                        firewallManager.detachDevice(primary, eni.getNetworkInterfaceId());
                    } catch (RuntimeException failure) {
                        // The rules close the device or the namespace; either way the device itself can go.
                        LOG.warnv("Could not write the rules of EC2 instance {0} without interface {1}, whose device is"
                                + " removed all the same: {2}", instance.getInstanceId(), eni.getNetworkInterfaceId(),
                                failure.getMessage());
                    }
                }
                removeProtectedDevice(instance, eni, helper, primary);
                if (device.isPresent()) {
                    unloadGoneDevicesIptables(instance, helper, device.get());
                }
            } else {
                vpcNetworkManager.detachInterface(interfaceAccount(instance, eni), instance.getRegion(), eni.getVpcId(), networkContainerOf(instance),
                        eni.getPrivateIpAddress(), eni.getMacAddress());
            }
            return Optional.empty();
        } catch (NotFoundException gone) {
            LOG.debugv("Interface {0} of EC2 instance {1} went with its container or network: {2}",
                    eni.getNetworkInterfaceId(), instance.getInstanceId(), gone.getMessage());
            return Optional.empty();
        } catch (RuntimeException failure) {
            LOG.warnv("Could not unplug interface {0} from EC2 instance {1}: {2}",
                    eni.getNetworkInterfaceId(), instance.getInstanceId(), failure.getMessage());
            return Optional.of(String.valueOf(failure.getMessage()));
        }
    }

    /**
     * Isolated address spaces: the device joins the instance's protected helper on the attached interface's
     * own native VPC network, and its own security groups are enforced on that device only.
     */
    private String plugProtected(Instance instance, InstanceNetworkInterface eni, List<SecurityGroup> groups,
                                 Map<String, List<String>> prefixLists) {
        String helper = networkContainerOf(instance);
        String primary = primaryInterfaceId(instance);
        if (helper == null || helper.equals(instance.getDockerContainerId()) || primary == null) {
            return "the instance has no protected namespace";
        }
        Optional<String> device = Optional.empty();
        try {
            // The primary interface's rules hold for a device no policy names, so it is closed before Docker adds it.
            firewallManager.expectDevice(primary, eni.getNetworkInterfaceId());
            device = vpcNetworkManager.attachInterfaceAcrossAddressSpaces(instance.getRegion(),
                    eni.getVpcId(), eni.getSubnetId(), helper, instanceAccount(instance), eni.getPrivateIpAddress(),
                    eni.getMacAddress(), interfaceAccount(instance, eni));
            if (device.isPresent()) {
                String name = device.get();
                loadGuestIptables(instance, eni, helper, name);
                enforceHeld(instance, eni, groups, prefixLists, (held, lists) -> firewallManager.attachDevice(primary,
                        attachedIdentity(instance, eni, held), name, lists));
                return null;
            }
        } catch (AttachedDeviceUnconfirmedException unconfirmed) {
            // Not settled: the namespace stays closed to a device Docker can still add, until the interface is detached.
            throw unconfirmed;
        } catch (RuntimeException failure) {
            try {
                if (device.isPresent()) {
                    removeProtectedDevice(instance, eni, helper, primary);
                    unloadGuestIptables(helper, device.get());
                } else {
                    firewallManager.settleDevices(primary, eni.getNetworkInterfaceId());
                }
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        firewallManager.settleDevices(primary, eni.getNetworkInterfaceId());
        return "its address is not on a native VPC network Floci created";
    }

    /**
     * Gives {@code device}, the one of the attached interface {@code eni}, the rules that the guest's own service would
     * load for it. The device is still closed then, and does not open when they cannot be loaded. A guest that does not
     * enable the service gets none, as on EC2, and loses those that an earlier device of this name left.
     */
    private void loadGuestIptables(Instance instance, InstanceNetworkInterface eni, String helper, String device) {
        String guest = instance.getDockerContainerId();
        if (!config.services().ec2().vpcNetworks().guestIptablesForAttached()) {
            return;
        }
        if (GuestIptables.ENABLED.stream().noneMatch(link -> ContainerFiles.exists(dockerClient, guest, link))) {
            LOG.infov("EC2 instance {0} does not enable its iptables service, so interface {1} has its security groups only",
                    instance.getInstanceId(), eni.getNetworkInterfaceId());
            unloadGuestIptables(helper, device);
            return;
        }
        Optional<byte[]> file = ContainerFiles.read(dockerClient, guest, GuestIptables.FILE, GuestIptables.MAX_BYTES + 1);
        if (file.isEmpty()) {
            throw new IllegalStateException("The guest enables iptables, but its " + GuestIptables.FILE + " is no file");
        }
        if (file.get().length > GuestIptables.MAX_BYTES) {
            throw new IllegalStateException("The guest's " + GuestIptables.FILE + " is too large");
        }
        runGuestIptables(helper, GuestIptables.load(new String(file.get(), StandardCharsets.UTF_8), eni.getDeviceIndex(),
                device), "loaded");
    }

    /** Takes the rules of a device that is gone away, because Docker can give its name to another one. */
    private void unloadGuestIptables(String helper, String device) {
        if (config.services().ec2().vpcNetworks().guestIptablesForAttached()) {
            runGuestIptables(helper, GuestIptables.unload(device), "removed");
        }
    }

    /** As above, for a detach: the next device of that name loads or unloads its rules first, so these may stay. */
    private void unloadGoneDevicesIptables(Instance instance, String helper, String device) {
        try {
            unloadGuestIptables(helper, device);
        } catch (RuntimeException failure) {
            LOG.warnv("Could not take the rules of the removed device {0} from EC2 instance {1}: {2}", device,
                    instance.getInstanceId(), failure.getMessage());
        }
    }

    private void runGuestIptables(String helper, String script, String done) {
        ContainerExec.Result result = firewallManager.runInNamespace(helper, script, 60);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("The guest's " + GuestIptables.FILE + " could not be " + done + ": "
                    + (result.stdout() + result.stderr()).strip());
        }
    }

    /**
     * Removes the device of an attached interface, if the namespace holds it. One that cannot be removed stays closed,
     * and so does the namespace to one that Docker can still add.
     */
    private void removeProtectedDevice(Instance instance, InstanceNetworkInterface eni, String helper, String primary) {
        boolean settled = true;
        try {
            vpcNetworkManager.detachInterfaceAcrossAddressSpaces(instance.getRegion(), eni.getVpcId(), helper,
                    eni.getPrivateIpAddress(), eni.getMacAddress(), interfaceAccount(instance, eni));
        } catch (AttachedDeviceUnconfirmedException unconfirmed) {
            settled = false;
            throw unconfirmed;
        } finally {
            if (settled && firewallManager != null && primary != null) {
                settleDevices(instance, eni, primary);
            }
        }
    }

    /** The device is gone or stays closed by now, so a failure here says nothing about it. */
    private void settleDevices(Instance instance, InstanceNetworkInterface eni, String primary) {
        try {
            firewallManager.settleDevices(primary, eni.getNetworkInterfaceId());
        } catch (RuntimeException failure) {
            LOG.warnv("Could not open EC2 instance {0} again after the end of interface {1}: {2}",
                    instance.getInstanceId(), eni.getNetworkInterfaceId(), failure.getMessage());
        }
    }

    /**
     * After an emulator restart, gives a hot-attached interface of a protected namespace its device and
     * policy again. Where this backend no longer hot-attaches across address spaces (the setting was turned
     * off), a device left from before is removed, so no traffic reaches the namespace outside a policy.
     */
    public void restoreAttachedInterface(Instance instance, InstanceNetworkInterface eni, List<SecurityGroup> groups,
                                         Map<String, List<String>> prefixLists) {
        if (vpcNetworkManager == null || !vpcNetworkManager.isolatesAddressSpaces() || eni.getDeviceIndex() < 1
                || instance.getDockerContainerId() == null) {
            return;
        }
        Optional<String> device = Optional.empty();
        try {
            String helper = networkContainerOf(instance);
            String primary = primaryInterfaceId(instance);
            boolean usable = isolatedHotAttach() && hotAttachBlocker(instance, eni) == null && primary != null
                    && groups != null && !groups.isEmpty() && groups.stream().noneMatch(Objects::isNull);
            if (!usable) {
                removeProtectedDevice(instance, eni, helper, primary);
                return;
            }
            device = vpcNetworkManager.restoreInterfaceAcrossAddressSpaces(instance.getRegion(),
                    eni.getVpcId(), eni.getSubnetId(), helper, eni.getPrivateIpAddress(), eni.getMacAddress(),
                    interfaceAccount(instance, eni));
            if (device.isEmpty()) {
                plugNetworkInterface(instance, eni, groups, prefixLists);
                return;
            }
            String name = device.get();
            loadGuestIptables(instance, eni, helper, name);
            enforceHeld(instance, eni, groups, prefixLists, (held, lists) -> firewallManager.attachDevice(primary,
                    attachedIdentity(instance, eni, held), name, lists));
        } catch (RuntimeException failure) {
            LOG.warnv("Could not restore interface {0} attached to EC2 instance {1}: {2}",
                    eni.getNetworkInterfaceId(), instance.getInstanceId(), failure.getMessage());
            try {
                removeProtectedDevice(instance, eni, networkContainerOf(instance), primaryInterfaceId(instance));
                if (device.isPresent()) {
                    unloadGuestIptables(networkContainerOf(instance), device.get());
                }
            } catch (RuntimeException cleanup) {
                LOG.warnv("Could not remove the device of interface {0}: {1}", eni.getNetworkInterfaceId(),
                        cleanup.getMessage());
            }
        }
    }

    private String instanceAccount(Instance instance) {
        if (instance.getOwnerId() != null) {
            return instance.getOwnerId();
        }
        List<InstanceNetworkInterface> interfaces = Objects.requireNonNullElse(instance.getNetworkInterfaces(), List.of());
        return interfaces.stream().filter(other -> other.getDeviceIndex() == 0)
                .map(InstanceNetworkInterface::getOwnerId).filter(Objects::nonNull).findFirst()
                .orElseGet(regionResolver::getAccountId);
    }

    private String interfaceAccount(Instance instance, InstanceNetworkInterface eni) {
        return eni.getOwnerId() != null ? eni.getOwnerId() : instanceAccount(instance);
    }

    /** The attached interface as its VPC's peers and its own policy see it: its own account, address and groups. */
    private SecurityGroupNftCompiler.Endpoint attachedIdentity(Instance instance, InstanceNetworkInterface eni,
                                                               List<SecurityGroup> groups) {
        String account = interfaceAccount(instance, eni);
        return new SecurityGroupNftCompiler.Endpoint(account, instance.getRegion(), eni.getVpcId(),
                eni.getNetworkInterfaceId(), eni.getPrivateIpAddress(), eni.getIpv6Addresses(),
                eni.getPrivateIpAddress(), null,
                groups.stream().map(SecurityGroup::getGroupId).collect(Collectors.toSet()), List.copyOf(groups),
                List.of(), false, Set.of(eni.getPrivateIpAddress()), List.of(), Map.of());
    }

    private static String primaryInterfaceId(Instance instance) {
        return instance.getNetworkInterfaces().stream().filter(other -> other.getDeviceIndex() == 0)
                .map(InstanceNetworkInterface::getNetworkInterfaceId).filter(Objects::nonNull).findFirst()
                .orElse(null);
    }

    /** Isolated address spaces with hot attach across them turned on. */
    private boolean isolatedHotAttach() {
        if (vpcNetworkManager == null || !vpcNetworkManager.isolatesAddressSpaces() || config == null) {
            return false;
        }
        EmulatorConfig.VpcNetworksConfig networks = config.services().ec2().vpcNetworks();
        return networks != null && networks.hotAttachAcrossAddressSpaces();
    }

    /** Null when this backend can give the attached interface its own device; otherwise why not. */
    String hotAttachBlocker(Instance instance, InstanceNetworkInterface eni) {
        return hotAttachBlocker(instance, eni, false);
    }

    private String hotAttachBlocker(Instance instance, InstanceNetworkInterface eni, boolean recordedAttachment) {
        if (!recordedAttachment && !config.services().ec2().hotAttachNetworkInterfaces()
                && !config.services().ec2().vpcNetworks().hotAttachEnabled() && !isolatedHotAttach()) {
            return "physical network-interface attachment is disabled"
                    + " (FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED is off)";
        }
        if (vpcNetworkManager == null || !vpcNetworkManager.enabled()) {
            return "VPC networks are disabled";
        }
        if (instance.getDockerContainerId() == null) {
            return "the instance has no container";
        }
        if (vpcNetworkManager.isolatesAddressSpaces()) {
            if (!isolatedHotAttach()) {
                return "isolated VPC address spaces keep one native address space per namespace"
                        + " (FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ACROSS_ADDRESS_SPACES is off)";
            }
            if (firewallManager == null || !firewallManager.enabled()) {
                return "isolated VPC address spaces need security-group enforcement";
            }
        } else if (firewallManager != null && firewallManager.enabled()) {
            return "security-group enforcement filters the namespace with the primary interface's groups only";
        }
        if (eni.getVpcId() == null || eni.getMacAddress() == null || eni.getPrivateIpAddress() == null) {
            return "the interface has no VPC, MAC or private address";
        }
        if ((Objects.equals(interfaceAccount(instance, eni), instanceAccount(instance))
                && eni.getVpcId().equals(instance.getVpcId())) || instance.getNetworkInterfaces().stream().anyMatch(other ->
                other != eni && !Objects.equals(other.getNetworkInterfaceId(), eni.getNetworkInterfaceId())
                        && Objects.equals(interfaceAccount(instance, other), interfaceAccount(instance, eni))
                        && eni.getVpcId().equals(other.getVpcId()))) {
            return "the instance already holds an interface in VPC " + eni.getVpcId()
                    + ", and Docker gives a namespace one endpoint per network";
        }
        return null;
    }

    /** The container that owns the instance's network namespace: its helper, or the guest itself. */
    private String networkContainerOf(Instance instance) {
        String containerId = instance.getDockerContainerId();
        OwnedNamespace namespace = ownedNamespace(instance, containerId);
        if (namespace == null) {
            return containerId;
        }
        InspectContainerResponse helper = namespace.inspection();
        Map<String, String> labels = helper.getConfig().getLabels();
        String mode = helper.getHostConfig() == null ? null : helper.getHostConfig().getNetworkMode();
        if (mode == null || "host".equals(mode) || mode.startsWith("container:")
                || !Objects.equals(instanceAccount(instance), labels.get(ContainerStorageHelper.ACCOUNT_LABEL))
                || !Objects.equals(instance.getRegion(), labels.get(ContainerStorageHelper.REGION_LABEL))) {
            throw new IllegalStateException("Hot attachment requires the instance's own network namespace helper");
        }
        return namespace.helperId();
    }

    private void restoreSharedNetworkInterfaces(Instance instance) {
        if (vpcNetworkManager == null || vpcNetworkManager.isolatesAddressSpaces()) {
            return;
        }
        for (InstanceNetworkInterface eni : List.copyOf(instance.getNetworkInterfaces())) {
            if (eni.getDeviceIndex() < 1 || eni.getSharedNetworkContainerId() == null
                    || hotAttachBlocker(instance, eni) != null) {
                continue;
            }
            try {
                String owner = networkContainerOf(instance);
                if (eni.getSharedNetworkContainerId().equals(owner)) {
                    vpcNetworkManager.restoreInterface(interfaceAccount(instance, eni), instance.getRegion(), eni.getVpcId(), owner,
                            eni.getPrivateIpAddress(), eni.getMacAddress());
                }
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not restore interface {0} of EC2 instance {1}",
                        eni.getNetworkInterfaceId(), instance.getInstanceId());
            }
        }
    }

    /** Serves the instance's current record from IMDS after its network interfaces change. */
    public void refreshInstanceMetadata(Instance instance) {
        if (metadataServer != null) {
            metadataServer.refreshInstance(instance);
        }
    }

    /**
     * Puts an interface AttachNetworkInterface attached into the instance's network namespace, as a
     * hot attach adds a device to a running instance: the interface's MAC and primary private
     * IPv4 on its own VPC's network (EC2 User Guide, "Attach a network interface to an instance").
     * The interface stays record-only, as before, wherever this backend cannot give it its own
     * device with its own security groups; the reason is returned and logged.
     *
     * @return empty once plugged, otherwise why the interface is record-only
     */


    /** Removes the device {@link #plugNetworkInterface} added, when there is one. */


    /** Null when this backend can give the attached interface its own device; otherwise why not. */


    /** The container that owns the instance's network namespace: its helper, or the guest itself. */


    /** Docker can restore its original endpoint MAC when a standalone workload restarts. */
    void restoreAttachedNetworkInterfaces(Instance instance) {
        for (InstanceNetworkInterface eni : List.copyOf(instance.getNetworkInterfaces())) {
            if (eni.getDeviceIndex() == 0 || eni.getSharedNetworkContainerId() == null
                    || hotAttachBlocker(instance, eni) != null) {
                continue;
            }
            try {
                String helper = networkContainerOf(instance);
                if (!helper.equals(eni.getSharedNetworkContainerId())) {
                    continue;
                }
                vpcNetworkManager.restoreInterface(interfaceAccount(instance, eni), instance.getRegion(), eni.getVpcId(),
                        helper, eni.getPrivateIpAddress(), eni.getMacAddress());
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not restore interface {0} of EC2 instance {1}",
                        eni.getNetworkInterfaceId(), instance.getInstanceId());
            }
        }
    }



    /** Serves the instance's current interfaces after attachment or detachment. */


    /**
     * Gracefully stops a running container (30 second timeout then SIGKILL; a guest VM's,
     * {@code guest-vm-stop-seconds}).
     * Updates instance state through stopping → stopped.
     */
    public void stop(Instance instance) {
        Runnable callbackCompleted = admitCallback(true);
        try {
            stopTracked(instance, callbackCompleted);
        } catch (RuntimeException | Error failure) {
            callbackCompleted.run();
            throw failure;
        }
    }

    private void stopTracked(Instance instance, Runnable callbackCompleted) {
        guestReboots.forget(instance);
        InstanceState stopping = InstanceState.stopping();
        if (leftToLaunch(instance, stopping)) {
            callbackCompleted.run();
            return;
        }
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            instance.setState(InstanceState.stopped());
            callbackCompleted.run();
            return;
        }
        instance.setState(stopping);
        submitLifecycleOperation(containerId, () -> stopContainer(instance, containerId, stopping), callbackCompleted);
    }

    /**
     * Stops an instance left in the state {@code stopping} by a stop that may have ended without settling it. Does
     * nothing once the instance has left that state, such as for a termination or another start.
     */
    void settleStop(Instance instance, InstanceState stopping) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            instance.compareAndSetState(stopping, InstanceState.stopped());
            return;
        }
        submitLifecycleOperation(containerId, () -> {
            if (instance.getState() == stopping) {
                stopContainer(instance, containerId, stopping);
            }
        });
    }

    private void stopContainer(Instance instance, String containerId, InstanceState stopping) {
        // Sidecars forward to the container's current IP, which Docker reassigns on the
        // next start; tear them down so no forward is left pointing at a stale address.
        portForwardManager.unpublishAll(instance);
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(stopTimeoutSeconds(containerId)).exec();
            metadataServer.suspendDns(instance);
        } catch (NotFoundException | NotModifiedException ignored) {
            // The workload is confirmed absent or already stopped.
            metadataServer.suspendDns(instance);
        } catch (Exception e) {
            LOG.warnv("Error stopping EC2 container {0}: {1}", containerId, e.getMessage());
        }
        refreshPublicRouting(instance, null);
        if (instance.compareAndSetState(stopping, InstanceState.stopped())) {
            persist(instance);
            networkGone(instance);
        }
    }

    /**
     * Starts a previously stopped container.
     * Updates instance state through pending → running.
     */
    public void start(Instance instance) {
        start(instance, null);
    }

    /**
     * Whether Docker confirms the instance's container exists and is stopped: false when it runs, is gone, or Docker
     * can't say. {@link ContainerLifecycleManager#probeContainer} reads a container that is gone as stopped too.
     */
    boolean containerStopped(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return false;
        }
        try {
            return Boolean.FALSE.equals(dockerClient.inspectContainerCmd(containerId).exec().getState().getRunning());
        } catch (NotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            LOG.warnv("Could not tell whether EC2 instance {0}''s container is stopped: {1}", instance.getInstanceId(),
                    e.getMessage());
            return false;
        }
    }

    /**
     * Starts a previously stopped container, executing postStart once the container is running.
     */
    public void start(Instance instance, Runnable postStart) {
        start(instance, null, postStart, null);
    }

    /**
     * As above; {@code beforeStart} runs before the container is started, and {@code onFailedStart} when it does not
     * start, before the instance is back to stopped, so the caller can take back what it changed for the start.
     */
    public void start(Instance instance, Runnable beforeStart, Runnable postStart, Runnable onFailedStart) {
        Runnable callbackCompleted = admitCallback(true);
        try {
            startTracked(instance, beforeStart, postStart, onFailedStart, callbackCompleted);
        } catch (RuntimeException | Error failure) {
            callbackCompleted.run();
            throw failure;
        }
    }

    private void startTracked(Instance instance, Runnable beforeStart, Runnable postStart, Runnable onFailedStart,
                              Runnable callbackCompleted) {
        InstanceState pending = InstanceState.pending();
        if (leftToLaunch(instance, pending)) {
            callbackCompleted.run();
            return;
        }
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            if (beforeStart != null) {
                beforeStart.run();
            }
            instance.setState(InstanceState.running());
            if (postStart != null) {
                postStart.run();
            }
            callbackCompleted.run();
            return;
        }
        String accountId = instance.getOwnerId() != null ? instance.getOwnerId() : regionResolver.getAccountId();
        waitingStarts.put(instance, pending);
        instance.setState(pending);
        submitLifecycleOperation(containerId, () -> RequestScopes.runAs(accountId, instance.getRegion(), () -> {
            endStartWait(instance, pending);
            if (isLaunchCancelled(instance)) {
                return;
            }
            boolean setUpMetadataEndpoint = false;
            Set<String> addedMetadataAddresses = new LinkedHashSet<>();
            ProtectedNamespace namespace = null;
            // A firewall helper keeps its namespace and existing routes across workload restarts.
            boolean helperNamespace = false;
            boolean confirmedRunning = false;
            DnsSuspension dnsSuspension;
            try {
                if (beforeStart != null) {
                    beforeStart.run();
                }
                dnsSuspension = metadataServer.suspendDns(instance);
                namespace = protectedNamespace(instance);
                helperNamespace = namespace != null;
                if (namespace != null) {
                    if (firewallManager != null && firewallManager.enabled() && !namespace.securityGroupsEnforced()) {
                        throw new IllegalStateException("Recreate the EC2 instance to enable security-group enforcement");
                    }
                    Set<String> addresses = new LinkedHashSet<>();
                    addresses.add(namespace.privateAddress());
                    addresses.add(namespace.transportAddress());
                    // The helper asks for metadata from its address on the EC2 control network where it is on that one,
                    // which a Floci started since the launch does not know.
                    attachments(namespace.helperId()).values().forEach(network -> addresses.add(network.getIpAddress()));
                    for (String address : addresses) {
                        registerProtectedStartAddress(instance, address, addedMetadataAddresses);
                    }
                    configureLinkLocalMetadataEndpoint(namespace.helperId(), instance,
                            metadataHost(instance, namespace.helperId(), true), config.services().ec2().imdsPort(),
                            true);
                    preparePublicAddressRouting(namespace.helperId(), instance);
                    if (instance.getPublicIpAddress() != null || AutomaticPublicAddress.isDue(instance, true)) {
                        exposeReachablePublicAddress(instance);
                    }
                }
                if (ownUsage != null) {
                    ownUsage.resume();
                }
                dockerClient.startContainerCmd(containerId).exec();
                releaseNativeGuest(instance, containerId);
                boolean running = false;
                for (int i = 0; i < 20 && !running; i++) {
                    running = lifecycleManager.isContainerRunning(containerId);
                    if (!running) {
                        pause.pause(500);
                    }
                }
                confirmedRunning = running;
                setUpMetadataEndpoint = refreshStartedContainerAddresses(instance, containerId, namespace);
            } catch (InterruptedException e) {
                settleFailedStart(instance, pending, onFailedStart);
                rollbackProtectedMetadataRegistration(instance, addedMetadataAddresses);
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                LOG.warnv("Error starting EC2 container {0}: {1}", containerId, e.getMessage());
                settleFailedStart(instance, pending, onFailedStart);
                rollbackProtectedMetadataRegistration(instance, addedMetadataAddresses);
                return;
            }
            restoreAttachedNetworkInterfaces(instance);
            InstanceState running = InstanceState.running();
            // The guest may end, to reboot, between here and its watch below, too.
            Ec2GuestExits.Watch early = guestExits.expect(containerId, true);
            if (!instance.compareAndSetState(pending, running)) {
                guestExits.handled(containerId, early);
                rollbackProtectedMetadataRegistration(instance, addedMetadataAddresses);
                return;
            }
            if (namespace != null) {
                refreshImdsSourceRegistration(instance, namespace.helperId(), namespace.privateAddress());
                refreshMetadataAddresses(instance, namespace.helperId());
            }
            if (confirmedRunning) {
                metadataServer.resumeDns(instance, dnsSuspension);
            }
            persist(instance);
            guestExits.forgetRestarts(instance);
            watchForGuestShutdown(instance, containerId);
            networkReady(instance, helperNamespace);
            if (postStart != null) {
                try {
                    postStart.run();
                } catch (Exception e) {
                    LOG.warnv("Error in post-start hook for instance {0}: {1}",
                            instance.getInstanceId(), e.getMessage());
                }
            }
            setUpGuestWhileRunning(instance, containerId, running, setUpMetadataEndpoint);
        }), callbackCompleted)
                .whenComplete((ended, failure) -> endStartWait(instance, pending));
    }

    /**
     * Leaves an instance whose container did not start stopped, unless something moved it on meanwhile. Takes back what
     * the start changed first: who waits for the instance reads that as soon as it is stopped.
     */
    private void settleFailedStart(Instance instance, InstanceState pending, Runnable onFailedStart) {
        synchronized (instance) {
            if (instance.getState() != pending) {
                return;
            }
            if (onFailedStart != null) {
                onFailedStart.run();
            }
            instance.setState(InstanceState.stopped());
        }
        persist(instance);
    }

    private void registerProtectedStartAddress(Instance instance, String address, Set<String> addedAddresses) {
        if (address == null || address.isBlank()) {
            return;
        }
        boolean retained = metadataServer.registeredContainer(address)
                .filter(registered -> registered == instance).isPresent();
        if (!retained) {
            addedAddresses.add(address);
        }
        metadataServer.registerContainer(address, instance.getInstanceId(), instance);
    }

    private void rollbackProtectedMetadataRegistration(Instance instance, Set<String> addedAddresses) {
        for (String address : addedAddresses) {
            metadataServer.rollbackContainerRegistration(address, instance);
        }
    }

    /**
     * Re-reads the addresses a started or restarted container answers on and publishes them to
     * the instance and its IMDS registration. Returns whether the workload's own link-local
     * metadata endpoint still has to be set up, which is the case only without a helper namespace.
     */
    private boolean refreshStartedContainerAddresses(Instance instance, String containerId,
                                                     ProtectedNamespace namespace) throws InterruptedException {
        restoreSharedNetworkInterfaces(instance);
        String instanceId = instance.getInstanceId();
        // A protected workload shares the helper's namespace, so it has no Docker network
        // attachment of its own to rediscover: the helper keeps its private address
        // across the workload's stop/start, exactly as launch used it.
        String containerIp = namespace == null
                ? waitForContainerBridgeIp(containerId, instanceId)
                : namespace.privateAddress();
        if (containerIp == null || containerIp.isBlank()) {
            return false;
        }
        instance.setContainerBridgeIp(containerIp);
        refreshServiceNetworkIp(instance);
        if (namespace == null) {
            exposeReachablePrivateAddress(instance, containerIp,
                    config.services().ec2().awsFaithfulPrivateIp());
        }
        // Docker hands out a new bridge IP on restart, so the previously reported
        // public address can now point at another container entirely. An address the
        // stop left in place is an Elastic IP's; a released automatic one is replaced
        // only when the shared rule allows it.
        if (instance.getPublicIpAddress() != null || AutomaticPublicAddress.isDue(instance, true)) {
            exposeReachablePublicAddress(instance);
        }
        if (namespace == null) {
            metadataServer.registerContainer(containerIp, instanceId, instance);
            refreshImdsSourceRegistration(instance, containerId, containerIp);
            refreshMetadataAddresses(instance, containerId);
        }
        return namespace == null;
    }

    /**
     * Brings up what a restarted container lost, as its boot would on EC2: the link-local IMDS endpoint when
     * {@code setUpMetadataEndpoint}, and sshd, which a minimal guest has no init to start (a systemd guest starts it
     * from the image's own unit, as at launch).
     *
     * <p>Best effort with its own bounded commands, as at launch, and off the container's lifecycle
     * queue: a slow setup holds neither the instance pending nor a stop queued behind this start.
     * It goes ahead only while {@code running} is still the instance's state, so a stop, terminate
     * or later start makes it stand down; an exec against a container already stopped just fails.
     *
     * <p>Not on {@link #executor}, where it would wait behind every launch. A setup waits for a free slot on its own
     * virtual thread, holding no lifecycle worker, and stands down if the instance left {@code running} meanwhile.
     */
    private void setUpGuestWhileRunning(Instance instance, String containerId, InstanceState running,
                                        boolean setUpMetadataEndpoint) {
        String instanceId = instance.getInstanceId();
        Runnable callbackCompleted = admitCallback(false);
        if (callbackCompleted == null) {
            return;
        }
        BooleanSupplier stillRunning = () -> instance.getState() == running;
        try {
            Thread.ofVirtual().name("ec2-guest-setup-" + instanceId).start(() -> {
                boolean acquired = false;
                try {
                    guestSetupSlots.acquire();
                    acquired = true;
                    if (!stillRunning.getAsBoolean()) {
                        return;
                    }
                    if (setUpMetadataEndpoint) {
                        try {
                            configureLinkLocalMetadataEndpoint(containerId, instance,
                                    metadataHost(instance, containerId, true), config.services().ec2().imdsPort(),
                                    false, stillRunning);
                        } catch (RuntimeException failure) {
                            LOG.warnv("Could not restore the IMDS endpoint of EC2 instance {0}: {1}",
                                    instanceId, failure.getMessage());
                        }
                    }
                    if (stillRunning.getAsBoolean() && !runsSystemd(containerId)) {
                        startSshd(containerId, instanceId);
                    }
                    if (stillRunning.getAsBoolean() && instance.isUserDataDue()) {
                        instance.setUserDataDue(false);
                        persist(instance);
                        RequestScopes.runAs(instanceAccount(instance), instance.getRegion(), () -> executeUserData(
                                containerId, instanceId, instance.getUserData(), instance.getRegion()));
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    LOG.warnv("Gave up the guest setup of EC2 instance {0} while waiting for a slot", instanceId);
                } catch (RuntimeException failure) {
                    LOG.warnv("Could not set up EC2 instance {0} after its container started: {1}",
                            instanceId, failure.getMessage());
                } finally {
                    if (acquired) {
                        guestSetupSlots.release();
                    }
                    callbackCompleted.run();
                }
            });
        } catch (RuntimeException failure) {
            callbackCompleted.run();
            LOG.warnv("Could not schedule the guest setup of EC2 instance {0}: {1}", instanceId, failure.getMessage());
        }
    }

    /** Whether the container was created with the systemd guest runtime, whose init owns sshd. */
    private boolean runsSystemd(String containerId) {
        ContainerConfig containerConfig = dockerClient.inspectContainerCmd(containerId).exec().getConfig();
        return containerConfig != null
                && (containerConfig.getLabels() != null && ResolvedAmiImage.SYSTEMD_V1_RUNTIME.equals(
                        containerConfig.getLabels().get(Ec2SystemdV1Runtime.RUNTIME_LABEL))
                    || containerConfig.getCmd() != null
                        && isSystemdInitCommand(Arrays.asList(containerConfig.getCmd())));
    }

    /**
     * The current systemd command, or the bare {@code /sbin/init} one that a container created before the shared-mount
     * wrapper still carries.
     */
    static boolean isSystemdInitCommand(List<String> command) {
        return SYSTEMD_INIT_COMMAND.equals(command) || (!command.isEmpty() && "/sbin/init".equals(command.getFirst()));
    }

    /** Setup slots not held by a running guest setup; all are free once every setup has finished. */
    int freeGuestSetupSlots() {
        return guestSetupSlots.availablePermits();
    }

    /** The setup slots themselves, so a test can hold them all as a burst of slow setups would. */
    Semaphore guestSetupSlots() {
        return guestSetupSlots;
    }

    ContainerLiveness probeContainer(String containerId) {
        if (containerId == null || containerId.isBlank() || guestReboots.recoveryFailed(containerId)) {
            return ContainerLiveness.NOT_RUNNING;
        }
        if (apiReboots.containsKey(containerId)) {
            return ContainerLiveness.RUNNING;
        }
        ContainerLiveness liveness = lifecycleManager.probeContainer(containerId);
        return liveness == ContainerLiveness.RUNNING || guestReboots.isRebooting(containerId)
                ? ContainerLiveness.RUNNING : liveness;
    }

    boolean isContainerRunning(String containerId) {
        return isRunningOrThrow(probeContainer(containerId), containerId);
    }

    /** Whether the container is paused now, but not for a capture. False, too, where Docker does not say. */
    boolean isPaused(String containerId) {
        try {
            return Boolean.TRUE.equals(dockerClient.inspectContainerCmd(containerId).exec().getState().getPaused())
                    && !statusChecks.isCaptured(containerId);
        } catch (RuntimeException e) {
            LOG.warnv("Could not see whether EC2 container {0} is paused: {1}", containerId, e.getMessage());
            return false;
        }
    }

    static boolean isRunningOrThrow(ContainerLiveness liveness, String identifier) {
        if (liveness == ContainerLiveness.UNKNOWN) {
            throw new IllegalStateException("Cannot determine EC2 container liveness: " + identifier);
        }
        return liveness == ContainerLiveness.RUNNING;
    }

    /**
     * Removes EC2 instance containers this Floci left behind on a previous run.
     *
     * <p>{@link #terminate} removes the container asynchronously after flipping the record to
     * {@code shutting-down}, and {@code launch} persists the container id only once Docker has
     * created it. A process killed across either edge — SIGKILL, OOM, {@code docker kill} — leaves
     * a container on the daemon that no surviving record refers to, so nothing on the next run
     * would ever collect it. {@code Ec2Service.stopManagedContainers} only covers the graceful
     * ShutdownEvent path, and {@code restoreMetadataRegistration} deliberately skips records in
     * {@code terminated}/{@code shutting-down}, so neither reaches these.
     *
     * <p><strong>Stopped instances are not orphans.</strong> Floci stops every running container
     * on shutdown and keeps the id so StartInstances can revive it; those records come back as
     * {@code stopped} and {@code stillDeclared} keeps them. Only containers with no surviving
     * record, or whose record is already terminated/shutting-down, are removed.
     *
     * <p><strong>Routers are left to their own sweep.</strong> The routers of VPC peering
     * connections and transit gateways carry the EC2 service label too, with no Region and no
     * instance id. While Docker-backed VPC networking is on, {@code VpcRouters.retainOnly} keeps
     * the routers of active resources and removes the rest at startup, so a router, as
     * {@code VpcRouters} labels it, is left alone here; with networking off nothing else removes
     * it, and it is swept as before.
     *
     * @param stillDeclared answers whether (region, instanceId) is still a live instance record
     * @return the number of containers removed
     */
    public int reconcileOrphanedContainers(BiPredicate<String, String> stillDeclared) {
        if (!config.services().ec2().reconcileContainersOnStartup()) {
            return 0;
        }
        int removed = 0;
        try {
            List<Container> containers = dockerClient.listContainersCmd()
                    .withShowAll(true)
                    .withLabelFilter(Map.of(LABEL_SERVICE, SERVICE_VALUE))
                    .exec();
            for (Container container : containers) {
                Map<String, String> labels = container.getLabels() == null ? Map.of() : container.getLabels();
                if (!ALIASES.consistent(container.getId(), labels) || !FlociOwnership.owns(config, labels)
                        || sweptByVpcRouters(labels)) {
                    continue;
                }
                String instanceId = labels.get(LABEL_RESOURCE_ID);
                String region = labels.get(LABEL_REGION);
                if (instanceId != null && !instanceId.isBlank()
                        && region != null && !region.isBlank()
                        && stillDeclared.test(region, instanceId)) {
                    continue;
                }
                // A guest VM's NBD helper is its instance's: kept while that instance is, as a running guest reads
                // its disk through it; only one of an instance gone is collected.
                String nbdInstance = labels.get(Ec2GuestVmVolumes.NBD_INSTANCE_LABEL);
                if (nbdInstance != null && !nbdInstance.isBlank() && region != null && !region.isBlank()
                        && stillDeclared.test(region, nbdInstance)) {
                    continue;
                }
                if (FlociOwnership.keptByAnotherState(config, labels)) {
                    continue;
                }
                try {
                    lifecycleManager.removeIfExistsStrict(container.getId());
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Could not remove orphaned EC2 container {0}; retaining its DNS origin",
                            container.getId());
                    continue;
                }
                metadataServer.suspendContainerDns(container.getId());
                removed++;
                LOG.infov("Reconciled orphaned EC2 container {0} (instance {1}) left by a previous run",
                        container.getId(), String.valueOf(instanceId));
            }
            systemdV1.reconcileOrphans(stillDeclared);
            if (ownUsage != null) {
                ownUsage.reconcile();
            }
        } catch (Exception e) {
            LOG.warnv("Could not reconcile orphaned EC2 containers: {0}", e.getMessage());
        }
        if (removed > 0) {
            LOG.infov("Removed {0} orphaned EC2 container(s)", String.valueOf(removed));
        }
        return removed;
    }

    /**
     * Whether {@code labels} are those of a router {@code VpcRouters.retainOnly} sweeps at startup:
     * Docker-backed VPC networking is on, and the router component is paired with its own resource
     * label naming the container's resource, which an instance's image labels would not carry.
     */
    private boolean sweptByVpcRouters(Map<String, String> labels) {
        if (vpcNetworkManager == null || !vpcNetworkManager.enabled()) {
            return false;
        }
        String component = labels.get(ContainerStorageHelper.COMPONENT_LABEL);
        String routerLabel = TransitGatewayRouters.COMPONENT.equals(component) ? TransitGatewayRouters.GATEWAY_LABEL
                : VpcPeeringRouters.COMPONENT.equals(component) ? VpcPeeringRouters.CONNECTION_LABEL : null;
        String resourceId = labels.get(LABEL_RESOURCE_ID);
        return routerLabel != null && resourceId != null && resourceId.equals(labels.get(routerLabel));
    }

    private void refreshMetadataAddresses(Instance instance, String containerId) {
        try {
            Set<String> addresses = new HashSet<>();
            for (ContainerNetwork network : attachments(containerId).values()) {
                if (network != null && network.getIpAddress() != null && !network.getIpAddress().isBlank()) {
                    addresses.add(network.getIpAddress());
                }
            }
            // An incomplete Docker response must not discard the last known registrations.
            if (!addresses.isEmpty()) {
                metadataServer.reconcileContainerAddresses(addresses, instance);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not refresh IMDS addresses for EC2 instance {0}, keeping existing registrations: {1}",
                    instance.getInstanceId(), e.getMessage());
        }
    }

    boolean restoreMetadataRegistration(Instance instance) {
        if (instance == null || instance.getDockerContainerId() == null) {
            return false;
        }
        String containerId = instance.getDockerContainerId();
        DnsSuspension dnsSuspension = metadataServer.dnsSuspension(instance);
        boolean running = lifecycleManager.isContainerRunning(containerId);
        if (!running) {
            String state = instance.getState() == null ? "" : instance.getState().getName();
            if (!("pending".equals(state) || "running".equals(state))) {
                return false;
            }
            try {
                InspectContainerResponse guest = dockerClient.inspectContainerCmd(containerId).exec();
                if (!Ec2GuestReboots.requestedReboot(guest) || !systemdV1.rememberGuest(instance, guest)) {
                    return false;
                }
                guestReboots.watch(instance);
            } catch (DockerException | IllegalStateException failure) {
                LOG.warnv(failure, "Could not restore native reboot observation for EC2 instance {0}",
                        instance.getInstanceId());
                return false;
            }
        }

        ProtectedNamespace namespace;
        try {
            namespace = protectedNamespace(instance);
        } catch (IllegalStateException failure) {
            guestReboots.failed(instance);
            LOG.warnv(failure, "Could not verify restored EC2 instance {0} ownership", instance.getInstanceId());
            return false;
        } catch (DockerException e) {
            LOG.warnv("Could not inspect the network namespace of EC2 instance {0}, keeping known IMDS addresses: {1}",
                    instance.getInstanceId(), e.getMessage());
            Set<String> known = new HashSet<>();
            if (instance.getContainerBridgeIp() != null && !instance.getContainerBridgeIp().isBlank()) {
                known.add(instance.getContainerBridgeIp());
            }
            if (instance.getImdsSourceIp() != null && !instance.getImdsSourceIp().isBlank()) {
                known.add(instance.getImdsSourceIp());
            }
            known.forEach(address -> metadataServer.registerContainer(address, instance.getInstanceId(), instance));
            boolean restored = !known.isEmpty() && (!running || restoreNativeBoot(instance, containerId));
            if (restored && running) {
                metadataServer.resumeDns(instance, dnsSuspension);
            }
            return restored;
        }
        String networkContainer = namespace == null ? containerId : namespace.helperId();
        String containerIp = namespace == null ? getContainerBridgeIp(networkContainer) : namespace.privateAddress();
        if (containerIp == null || containerIp.isBlank()) {
            containerIp = instance.getContainerBridgeIp();
        }
        if (containerIp == null || containerIp.isBlank()) {
            LOG.warnv("Could not restore IMDS registration for EC2 instance {0}: no container IP",
                    instance.getInstanceId());
            return false;
        }

        String previousContainerIp = instance.getContainerBridgeIp();
        if (previousContainerIp != null && !previousContainerIp.isBlank() && !previousContainerIp.equals(containerIp)) {
            metadataServer.unregisterContainer(previousContainerIp, instance);
        }
        instance.setContainerBridgeIp(containerIp);
        refreshServiceNetworkIp(instance);
        if (firewallManager == null || !firewallManager.enabled()) {
            exposeReachablePrivateAddress(instance, containerIp, config.services().ec2().awsFaithfulPrivateIp());
        }
        metadataServer.registerContainer(containerIp, instance.getInstanceId(), instance);
        refreshImdsSourceRegistration(instance, networkContainer, containerIp);
        refreshMetadataAddresses(instance, networkContainer);
        if (running) {
            restoreSharedNetworkInterfaces(instance);
        }
        if (namespace != null) {
            preparePublicAddressRouting(networkContainer, instance);
        }
        if (instance.getPublicIpAddress() != null || AutomaticPublicAddress.isDue(instance, true)) {
            exposeReachablePublicAddress(instance);
        }
        boolean restored = !running || restoreNativeBoot(instance, containerId);
        if (restored && running) {
            metadataServer.resumeDns(instance, dnsSuspension);
        }
        return restored;
    }

    /** Restore IMDS before releasing native init, retaining ordinary guests' cached-address fallback. */
    private boolean restoreNativeBoot(Instance instance, String containerId) {
        try {
            releaseNativeGuest(instance, containerId);
            return true;
        } catch (DockerException failure) {
            if (!systemdV1.hasGuest(instance)) {
                return true;
            }
            LOG.warnv(failure, "Could not restore native boot for EC2 instance {0}", instance.getInstanceId());
            return false;
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not restore native boot for EC2 instance {0}", instance.getInstanceId());
            return false;
        }
    }

    /**
     * Keeps the IMDS registration of a VPC-attached instance's bridge address current.
     *
     * <p>An instance on a VPC network has two addresses, and only one of them is the one IMDS
     * sees. {@code Ec2MetadataServer} resolves an instance from the source address of the
     * request, and the container's default route is the bridge, so its metadata requests arrive
     * from the bridge address. The address Floci reports, and the one
     * {@link #getContainerBridgeIp} prefers, is the VPC address, so registering only that one
     * leaves IMDS with no entry for the address the requests actually come from.
     *
     * <p>{@code launch} gets this right. {@link #start} and {@link #restoreMetadataRegistration}
     * did not, and both are exactly where it goes wrong: Docker hands out a fresh bridge address
     * when a stopped container starts again, and an emulator restart rebuilds the registration
     * map empty. Either way the instance came back with its bridge address unregistered and
     * {@code imdsSourceIp} still naming the address of a previous run, which then also survived
     * as a stale entry pointing at this instance.
     *
     * @param reportedIp the address the instance reports, already registered by the caller; when
     *                   the bridge address is the same one, there is no second address to track
     */
    private void refreshImdsSourceRegistration(Instance instance, String containerId, String reportedIp) {
        String bridgeIp;
        try {
            bridgeIp = bridgeNetworkIp(containerId);
        } catch (RuntimeException e) {
            // An inspect that failed says nothing about where the container is attached, and the
            // unregister below is only correct for a container that definitely has no separate
            // bridge address. Reading "I could not find out" as "there is none" would tear down a
            // healthy instance's IMDS source registration over a transient Docker hiccup and put
            // nothing in its place, leaving its metadata requests unresolvable until some later
            // start or restore happened to succeed. Leave the registration exactly as it is; the
            // next start or restore refreshes it once inspect works again.
            LOG.warnv("Could not inspect container {0} for its bridge IP, leaving the IMDS source "
                    + "registration of EC2 instance {1} unchanged: {2}",
                    containerId, instance.getInstanceId(), e.getMessage());
            return;
        }
        // Nothing to track separately when the reported address is the bridge address: that is a
        // plain bridge-only instance, and the caller has already registered it.
        String current = bridgeIp != null && !bridgeIp.isBlank() && !bridgeIp.equals(reportedIp) ? bridgeIp : null;
        String previous = instance.getImdsSourceIp();

        if (previous != null && !previous.isBlank() && !previous.equals(current)) {
            metadataServer.unregisterContainer(previous, instance);
            instance.setImdsSourceIp(null);
        }
        if (current != null) {
            instance.setImdsSourceIp(current);
            metadataServer.registerContainer(current, instance.getInstanceId(), instance);
        }
    }

    /**
     * The container's address on Docker's default bridge, which is where its default route, and
     * so the source address of its IMDS requests, lives. Distinct from
     * {@link #getContainerBridgeIp}, which despite the name prefers the VPC network's address.
     *
     * <p>Returning null has to mean one thing only, "this container has no bridge address",
     * because callers act on that answer. A failed inspect is a different answer, "I could not
     * find out", so it propagates instead of being folded into the same null.
     *
     * @return the address, or null when the container is not on the default bridge at all
     * @throws RuntimeException if the container could not be inspected, leaving its bridge
     *                          attachment unknown rather than known to be absent
     */
    private String bridgeNetworkIp(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        if (inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null) {
            return null;
        }
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        // On the EC2 control network its IMDS requests come from its address there, where Floci's IMDS listens.
        Ec2ControlNetwork control = controlNetwork;
        String controlName = control == null ? null : control.networkName();
        ContainerNetwork bridge = networks.get(controlName != null && networks.containsKey(controlName)
                ? controlName : "bridge");
        return bridge == null || bridge.getIpAddress() == null || bridge.getIpAddress().isBlank()
                ? null : bridge.getIpAddress();
    }

    /**
     * The address Floci is willing to hand out as this instance's public address — chosen so
     * that whatever dials it reaches the guest on the service's own port.
     *
     * <p>Where container IPs are routable that is the container's IP: port 22 is really port
     * 22 there, and so is every other port the guest listens on, with no published mapping to
     * translate. Where they are not, it falls back to {@code 127.0.0.1}, which is where the
     * published high host ports live — reachable, though not on the ports AWS clients assume.
     *
     * A prepared VPC guest uses its primary Docker network for public traffic;
     * namespace-local translation delivers it to the private listener.
     *
     * @return the address, or null if the instance has no container IP yet
     */
    public String reachablePublicAddress(Instance instance) {
        if (instance == null) {
            return null;
        }
        if (config.services().ec2().publicIpFromServiceNetwork()) {
            retryServiceNetworkIp(instance);
            String serviceNetworkIp = instance.getServiceNetworkIp();
            if (serviceNetworkIp != null && !serviceNetworkIp.isBlank()) {
                return serviceNetworkIp;
            }
        }
        String containerIp = instance.getContainerPublicIp();
        if (containerIp == null && !nativePublicRoutingEnabled()) {
            containerIp = instance.getContainerBridgeIp();
        }
        if (containerIp == null || containerIp.isBlank()) {
            return null;
        }
        return containerNetworkReachability.isContainerIpRoutable(containerIp) ? containerIp : "127.0.0.1";
    }

    private boolean nativePublicRoutingEnabled() {
        return vpcNetworkManager != null && vpcNetworkManager.enabled()
                && config.network().securityGroupEnforcement().enabled()
                && config.network().vpcRouting().enabled();
    }

    private void preparePublicAddressRouting(String namespaceId, Instance instance) {
        InspectContainerResponse namespace = dockerClient.inspectContainerCmd(namespaceId).exec();
        String primary = Ec2PublicAddressRouting.primaryAddress(namespace);
        String privateAddress = namespacePrivateAddress(instance, namespaceId, namespace);
        if (!primary.equals(privateAddress)) {
            ContainerExec.Result result = execInContainerForResult(namespaceId,
                    Ec2PublicAddressRouting.command(privateAddress, primary), 15);
            if (result.exitCode() != 0) {
                throw new IllegalStateException("Cannot prepare EC2 public-address routing: " + result.summary());
            }
        }
        instance.setContainerPublicIp(primary);
    }

    /**
     * Records the instance's address on Floci's own Docker network, when
     * {@code publicIpFromServiceNetwork} is on and Floci runs as a container, so
     * {@link #reachablePublicAddress} reports it without asking Docker. Called where the container's
     * addresses are (re)learned: launch, start and restore.
     */
    void refreshServiceNetworkIp(Instance instance) {
        String instanceId = instance.getInstanceId();
        // A result is published only while the instance still runs the container the lookup read
        // and no later lookup has started, so a lookup that outlives a replacement, a teardown or a
        // stop and start of the same container cannot overwrite what came after it. Docker is asked
        // outside the instance lock.
        String containerId;
        long lookup;
        synchronized (instance) {
            if (isLaunchCancelledState(instance)) {
                // Torn down or going: nothing to report, and no lookup state to leave behind.
                return;
            }
            containerId = instance.getDockerContainerId();
            lookup = serviceNetworkLookups.merge(instanceId, 1L, Long::sum);
        }
        String address;
        try {
            address = resolveServiceNetworkIp(instanceId, containerId);
        } catch (RuntimeException e) {
            synchronized (instance) {
                if (containerId != null && isLatestServiceNetworkLookup(instance, containerId, lookup)) {
                    // A Docker hiccup is not an answer: keep what was recorded and let the next
                    // address read retry the lookup in the background.
                    serviceNetworkRetries.add(instanceId);
                }
            }
            LOG.debugv("Could not read the service-network address of {0}, will retry: {1}",
                    instanceId, e.getMessage());
            return;
        }
        synchronized (instance) {
            if (!isLatestServiceNetworkLookup(instance, containerId, lookup)) {
                return;
            }
            instance.setServiceNetworkIp(address);
            serviceNetworkRetries.remove(instanceId);
        }
    }

    boolean hasServiceNetworkLookupStateForTest(String instanceId) {
        return serviceNetworkLookups.containsKey(instanceId) || serviceNetworkRetries.contains(instanceId);
    }

    /** Called under the instance lock. */
    private boolean isLatestServiceNetworkLookup(Instance instance, String containerId, long lookup) {
        return Objects.equals(containerId, instance.getDockerContainerId())
                && Objects.equals(lookup, serviceNetworkLookups.get(instance.getInstanceId()));
    }

    /**
     * Retries a failed {@link #refreshServiceNetworkIp} in the background, at most one attempt per
     * instance at a time, so the address read that notices it never waits on Docker.
     */
    private void retryServiceNetworkIp(Instance instance) {
        String instanceId = instance.getInstanceId();
        if (!serviceNetworkRetries.contains(instanceId) || !serviceNetworkRetriesRunning.add(instanceId)) {
            return;
        }
        Runnable callbackCompleted = admitCallback(false);
        if (callbackCompleted == null) {
            serviceNetworkRetriesRunning.remove(instanceId);
            return;
        }
        Runnable finish = () -> {
            serviceNetworkRetriesRunning.remove(instanceId);
            callbackCompleted.run();
        };
        try {
            serviceNetworkRetryExecutor.execute(new WorkerTask(() -> {
                try {
                    refreshServiceNetworkIp(instance);
                } finally {
                    finish.run();
                }
            }, finish));
        } catch (RuntimeException e) {
            // Only a shutting-down executor refuses; the next address read tries again.
            finish.run();
            LOG.warnv("Could not schedule the service-network lookup retry for {0}: {1}",
                    instanceId, e.getMessage());
        }
    }

    private String resolveServiceNetworkIp(String instanceId, String containerId) {
        if (!config.services().ec2().publicIpFromServiceNetwork() || !containerDetector.isRunningInContainer()
                || containerId == null) {
            return null;
        }
        Optional<String> network = containerBuilder.resolveDockerNetwork(Optional.empty());
        if (network.isEmpty()) {
            return null;
        }
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        // A security-group protected guest joins its firewall helper's network namespace and has
        // no attachment of its own: the helper's address on the network is the guest's.
        String helperId = namespaceOwnerId(inspect);
        if (helperId != null) {
            inspect = dockerClient.inspectContainerCmd(helperId).exec();
        }
        if (inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null) {
            return null;
        }
        ContainerNetwork attached = inspect.getNetworkSettings().getNetworks().get(network.get());
        return attached == null || attached.getIpAddress() == null || attached.getIpAddress().isBlank()
                ? null : attached.getIpAddress();
    }

    /**
     * Publishes {@link #reachablePublicAddress} as the instance's public IP and DNS name. The DNS name has AWS's
     * form ({@link #publicDnsName}); Floci's DNS answers it with the same address.
     *
     * @return the published address, or null when none is reachable
     */
    String exposeReachablePublicAddress(Instance instance) {
        return exposeReachablePublicAddress(instance, false);
    }

    /** With {@code starting}, for a guest that has not started: it does not wait until every other namespace knows it. */
    private String exposeReachablePublicAddress(Instance instance, boolean starting) {
        String publicAddress = reachablePublicAddress(instance);
        if (publicAddress == null) {
            return null;
        }
        instance.setPublicIpAddress(publicAddress);
        instance.setPublicDnsName(publicDnsName(publicAddress, instance.getRegion()));
        if (starting && protectedByFirewall(instance)) {
            firewallManager.publishStartingAddress(
                    instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId(), publicAddress);
        } else {
            refreshPublicRouting(instance, publicAddress);
        }
        return publicAddress;
    }

    private boolean protectedByFirewall(Instance instance) {
        return firewallManager != null && firewallManager.enabled()
                && instance.getNetworkInterfaces() != null && !instance.getNetworkInterfaces().isEmpty();
    }

    /**
     * The public DNS name for {@code publicIp}: AWS's {@code ec2-a-b-c-d...} name, which Floci's DNS resolves back to
     * the address, or {@code localhost} for the loopback address a host-local Floci publishes; null without an address.
     */
    static String publicDnsName(String publicIp, String region) {
        if (publicIp == null) {
            return null;
        }
        return "127.0.0.1".equals(publicIp) ? "localhost" : AwsEndpoints.ec2PublicDns(publicIp, region);
    }

    void refreshPublicRouting(Instance instance) {
        refreshPublicRouting(instance, instance.getPublicIpAddress());
    }

    void refreshPublicRouting(Instance instance, String address) {
        if (protectedByFirewall(instance)) {
            firewallManager.publishPublicAddress(instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId(),
                    address);
        }
    }

    static void exposeReachablePrivateAddress(Instance instance, String privateIp) {
        exposeReachablePrivateAddress(instance, privateIp, false);
    }

    /**
     * Overwrite the instance's reported private address with the container's
     * reachable bridge IP — unless {@code awsFaithful} is true (#1983), in which
     * case the CFN/subnet-allocated private IP set at launch is left untouched.
     * The container bridge IP is tracked separately (setContainerBridgeIp) and
     * used for routing/IMDS regardless of this flag.
     */
    static void exposeReachablePrivateAddress(Instance instance, String privateIp, boolean awsFaithful) {
        if (instance == null || privateIp == null || privateIp.isBlank()) {
            return;
        }
        if (awsFaithful) {
            return;
        }

        String privateDnsName = AwsRegions.ec2PrivateIpDnsName(privateIp, instance.getRegion());
        instance.setPrivateIpAddress(privateIp);
        instance.setPrivateDnsName(Ec2HostNames.privateDnsName(instance));
        if (instance.getNetworkInterfaces() != null) {
            instance.getNetworkInterfaces().stream()
                    .filter(networkInterface -> networkInterface.getDeviceIndex() == 0)
                    .forEach(networkInterface -> {
                        networkInterface.setPrivateIpAddress(privateIp);
                        networkInterface.setPrivateDnsName(privateDnsName);
                    });
        }
    }

    private String namespacePrivateAddress(Instance instance, String namespaceId,
                                            InspectContainerResponse namespace) {
        if (vpcNetworkManager != null && vpcNetworkManager.isolatesAddressSpaces()) {
            InstanceNetworkInterface ipv6 = guestIpv6(instance);
            return vpcNetworkManager.requireNativePrivateAddress(
                    instance.getOwnerId() != null ? instance.getOwnerId() : regionResolver.getAccountId(),
                    instance.getRegion(), instance.getVpcId(),
                    instance.getSubnetId(), namespaceId, instance.getContainerBridgeIp(),
                    ipv6 == null ? null : ipv6.getIpv6Addresses().get(0));
        }
        return Ec2PublicAddressRouting.privateAddress(namespace, instance.getContainerBridgeIp());
    }

    /**
     * Terminates an instance: forcefully removes the container.
     * Updates state through shutting-down → terminated.
     * Sets terminatedAt for TTL pruning.
     */
    public void terminate(Instance instance) {
        terminate(instance, null);
    }

    /**
     * Terminates an instance and runs {@code afterTeardown} once the container is actually gone.
     *
     * <p>The teardown scheduled here is asynchronous, so anything that depends on the container
     * no longer holding a Docker resource cannot run at the call site. Reclaiming a deregistered
     * AMI's captured layer is the case that needs this: attempted while the container still
     * exists, the daemon refuses to delete the image, and with no later attempt the layer stays
     * on disk for the lifetime of the emulator.
     *
     * <p>The callback runs on the teardown executor, and only once the container is established
     * to be gone: removed, already absent, or never launched. Everything after removal can fail
     * without making the callback wrong, so it runs from a finally block, but running it when
     * removal itself failed would attempt work Docker is bound to refuse. A skip is logged, and
     * physical cleanup retries retain the callback. Anything it throws is logged and swallowed rather
     * than killing the executor task.
     *
     * <p>Every release of the teardown is best effort and independent of the container removal, so
     * one that fails neither skips the removal nor keeps the instance from terminating. The
     * instance ends {@code terminated} even when Docker refuses the removal; the callback is then
     * skipped until physical removal succeeds. Failed releases retain their captured ownership for retry.
     */
    public void terminate(Instance instance, Runnable afterTeardown) {
        guestReboots.forget(instance);
        guestExits.forgetRestarts(instance);
        TerminationCleanup cleanup = terminationCleanup(instance, afterTeardown);
        withdrawLaunch(instance);
        if (cleanup == null) {
            return;
        }
        if (!cleanup.submitted.compareAndSet(false, true)) {
            return;
        }
        Runnable discarded = () -> {
            cleanup.retryAtNanos = nanoTime.getAsLong();
            cleanup.retryArmed = true;
            cleanup.submitted.set(false);
        };
        try {
            terminationExecutor.execute(new WorkerTask(() -> {
                try {
                    keepConsole(cleanup.instance);
                    completeTerminationCleanup(cleanup);
                } catch (RuntimeException failure) {
                    LOG.debugv(failure, "EC2 instance {0} retains unfinished termination cleanup",
                            cleanup.instance.getInstanceId());
                } finally {
                    cleanup.submitted.set(false);
                }
            }, discarded));
        } catch (RejectedExecutionException failure) {
            discarded.run();
            startTerminationRetries();
            throw failure;
        }
    }

    // The container's log goes with the container, but AWS shows the console of a terminated instance, too: "buffered
    // information that was posted shortly after an instance transition state (start, stop, reboot, and terminate)".
    private void keepConsole(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null || instance.getLastConsoleOutput() != null) {
            return;
        }
        try {
            instance.setLastConsoleOutput(isGuestVmContainer(containerId)
                    ? readGuestConsole(containerId) : readConsole(containerId));
        } catch (RuntimeException e) {
            LOG.debugv("The console of EC2 instance {0} is not kept: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    /**
     * Complete ephemeral teardown after admitted launch work has finished, without submitting more work. A launch that
     * still waits for its turn is withdrawn.
     */
    public void terminateForShutdown(Instance instance) {
        withdrawLaunch(instance);
        TerminationCleanup cleanup;
        synchronized (instance) {
            if (activeLaunches.containsKey(instance)) {
                throw new IllegalStateException("EC2 instance launch has not completed: " + instance.getInstanceId());
            }
            cleanup = terminationCleanup(instance, null);
        }
        FailedLaunchCleanup failedLaunch = failedLaunchCleanups.get(instance.getInstanceId());
        if (failedLaunch != null) {
            RequestScopes.runAs(failedLaunch.accountId(), failedLaunch.region(),
                    () -> completeFailedLaunchCleanup(failedLaunch));
            if (failedLaunchCleanups.get(instance.getInstanceId()) == failedLaunch) {
                throw new IllegalStateException("EC2 failed launch teardown did not complete: " + instance.getInstanceId());
            }
        }
        if (cleanup == null) {
            return;
        }
        RequestScopes.runAs(cleanup.accountId, cleanup.region, () -> completeTerminationCleanup(cleanup));
        if (!cleanup.complete) {
            throw new IllegalStateException("EC2 instance teardown did not complete: " + instance.getInstanceId());
        }
    }

    private TerminationCleanup terminationCleanup(Instance instance, Runnable afterTeardown) {
        synchronized (instance) {
            return captureTerminationCleanup(instance, afterTeardown);
        }
    }

    private TerminationCleanup captureTerminationCleanup(Instance instance, Runnable afterTeardown) {
        TerminationCleanup pending = pendingTerminations.get(instance.getInstanceId());
        if (pending != null) {
            return pending;
        }
        if ("terminated".equals(stateName(instance)) || failedLaunchCleanups.containsKey(instance.getInstanceId())) {
            return null;
        }
        boolean dueGpus = dueGpusForTeardown(instance);
        String accountId;
        String region;
        String subnetId;
        String privateIp;
        String containerId;
        String capturedHelperId;
        String containerIp;
        String imdsSourceIp;
        String firewallEniId;
        int sshHostPort;
        synchronized (instance) {
            accountId = instance.getOwnerId();
            region = instance.getRegion();
            subnetId = instance.getSubnetId();
            privateIp = instance.getPrivateIpAddress();
            containerId = instance.getDockerContainerId();
            capturedHelperId = networkHelpers.get(instance.getInstanceId());
            containerIp = instance.getContainerBridgeIp();
            imdsSourceIp = instance.getImdsSourceIp();
            sshHostPort = instance.getSshHostPort();
            firewallEniId = instance.getNetworkInterfaces() == null || instance.getNetworkInterfaces().isEmpty()
                    ? null : instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId();
            markUnrecordedGpuHold(instance, dueGpus);
            instance.setState(InstanceState.shuttingDown());
            metadataServer.revokeInstanceCredentials(instance);
            // In-flight lookups no longer match and publish nothing; later ones see the state.
            serviceNetworkRetries.remove(instance.getInstanceId());
            serviceNetworkLookups.remove(instance.getInstanceId());
            unpublishedSshWarnings.remove(instance.getInstanceId());
            sharedNetworkNotices.remove(instance.getInstanceId());
        }
        if (seededGuests.containsKey(instance.getInstanceId())) {
            return registerTermination(new TerminationCleanup(instance, accountId, region, capturedHelperId, afterTeardown,
                    task -> leaveSeededGuest(task, containerId, containerIp, imdsSourceIp)));
        }
        // Capture ownership before asynchronous Docker cleanup permits a replacement registration.
        Runnable firewallCleanup = firewallManager != null && firewallManager.enabled() && firewallEniId != null
                ? firewallManager.captureUnregister(firewallEniId) : null;
        Runnable initCleanup = systemdV1.captureRemoval(instance);
        TerminationCleanup cleanup = new TerminationCleanup(instance, accountId, region, capturedHelperId, afterTeardown, task -> {
            boolean containerGone = containerId == null || task.workloadGone;
            boolean removedWorkload = false;
            boolean helperCleanupPending = containerId != null && !task.helperResolved
                    || task.helperId != null && !task.helperGone;
            try {
                cleanupStep(task, "port forwards", () -> portForwardManager.unpublishAll(instance));
                if (containerId != null && !task.workloadGone) {
                    if (!task.helperResolved) {
                        try {
                            OwnedNamespace namespace = ownedNamespace(instance, containerId);
                            if (namespace != null) {
                                task.helperId = namespace.helperId();
                                networkHelpers.putIfAbsent(instance.getInstanceId(), task.helperId);
                            }
                            task.helperResolved = true;
                        } catch (NotFoundException ignored) {
                            // A missing helper does not establish that the workload is also gone.
                            task.helperResolved = true;
                            task.recoverOrphanedHelpers = task.helperId == null;
                        }
                    }
                    helperCleanupPending = task.helperId != null && !task.helperGone;
                    containerGone = removeContainer(containerId);
                    task.workloadGone = containerGone;
                    removedWorkload = containerGone;
                }
                if (!containerGone) {
                    return;
                }
                instance.setInterfacesFreed(true);
                metadataServer.suspendDns(instance);
                // iptables/veth teardown lags behind successful removal; prevents port-reuse conflicts.
                if (removedWorkload) {
                    pause(500);
                }
                containerGone = false;
                helperCleanupPending = true;
                if (!task.initGone) {
                    initCleanup.run();
                    task.initGone = true;
                }
                if (!task.completedSteps.contains("firewall registration")) {
                    if (firewallCleanup != null) {
                        firewallCleanup.run();
                    }
                    task.completedSteps.add("firewall registration");
                }
                if (task.helperId != null && !task.helperGone) {
                    helperCleanupPending = true;
                    if (!task.workloadGone && containerId != null) {
                        return;
                    }
                    containerGone = false;
                    lifecycleManager.removeIfExistsStrict(task.helperId);
                    networkHelpers.remove(instance.getInstanceId(), task.helperId);
                    task.helperGone = true;
                    helperCleanupPending = false;
                    containerGone = true;
                }
                if (task.recoverOrphanedHelpers) {
                    removeOrphanedNetworkHelpers(instance.getInstanceId(), accountId, region);
                    task.recoverOrphanedHelpers = false;
                }
                containerGone = true;
                helperCleanupPending = false;
                cleanupStep(task, "firewall registration", () -> {
                    if (firewallCleanup != null) {
                        firewallCleanup.run();
                    }
                });
                if (!task.completedSteps.contains("GPU devices")) {
                    if (!releaseGpuDevicesOfLeftover(instance)) {
                        containerGone = false;
                        return;
                    }
                    task.completedSteps.add("GPU devices");
                }
                cleanupStep(task, "own usage", () -> {
                    if (ownUsage != null) {
                        ownUsage.forget(instance.getInstanceId());
                    }
                });
                cleanupStep(task, "SSH host port", () -> releaseSshHostPort(instance, sshHostPort));
                cleanupStep(task, "bridge metadata", () -> metadataServer.unregisterContainer(containerIp, instance));
                cleanupStep(task, "IMDS metadata", () -> metadataServer.unregisterContainer(imdsSourceIp, instance));
                cleanupStep(task, "instance metadata", () -> metadataServer.unregisterInstance(instance));
                cleanupStep(task, "private address", () -> releasePrivateAddress(
                        instance, accountId, region, subnetId, privateIp));
                task.complete = containerGone && task.completedSteps.size() == 9;
            } finally {
                // API termination and physical cleanup completion are independent.
                boolean terminalChanged = !helperCleanupPending && !task.terminalMarked;
                if (terminalChanged) {
                    synchronized (instance) {
                        instance.markTerminated(clock.millis());
                        if (!task.completedSteps.contains("GPU devices")) {
                            markUnrecordedGpuHold(instance, dueGpus);
                        }
                    }
                    task.terminalMarked = true;
                }
                if (terminalChanged || !task.stateWriteAttempted) {
                    persist(instance);
                    task.stateWriteAttempted = true;
                }
                task.callbackReady = containerGone;
            }
        });
        return registerTermination(cleanup);
    }

    private TerminationCleanup registerTermination(TerminationCleanup cleanup) {
        TerminationCleanup existing = pendingTerminations.putIfAbsent(cleanup.instance.getInstanceId(), cleanup);
        return existing == null ? cleanup : existing;
    }

    /**
     * Ends a {@link #seeded} instance for this run alone: its guest is stopped as at a shutdown, so it keeps its root
     * disk and its network helper, which holds its address, its firewall and its SSH port. A guest that this run put in
     * its place, with another root volume, is removed.
     */
    private void leaveSeededGuest(TerminationCleanup task, String containerId, String containerIp, String imdsSourceIp) {
        Instance instance = task.instance;
        boolean guestEnded = containerId == null
                || (seededGuests.containsValue(containerId) ? stopAndConfirm(instance) : removeContainer(containerId));
        synchronized (instance) {
            instance.markTerminated(clock.millis());
            instance.setInterfacesFreed(guestEnded);
            if (guestEnded) {
                instance.setGpuDevices(null);
                instance.setGpuDevicesUnidentified(false);
            }
        }
        persist(instance);
        if (!guestEnded) {
            return;
        }
        cleanupStep(task, "port forwards", () -> portForwardManager.unpublishAll(instance));
        cleanupStep(task, "own usage", () -> {
            if (ownUsage != null) {
                ownUsage.forget(instance.getInstanceId());
            }
        });
        cleanupStep(task, "bridge metadata", () -> metadataServer.unregisterContainer(containerIp, instance));
        cleanupStep(task, "IMDS metadata", () -> metadataServer.unregisterContainer(imdsSourceIp, instance));
        cleanupStep(task, "instance metadata", () -> metadataServer.unregisterInstance(instance));
        task.callbackReady = true;
        task.complete = task.completedSteps.size() == 5;
    }

    private static final class TerminationCleanup {
        private final Instance instance;
        private final String accountId;
        private final String region;
        private final Consumer<TerminationCleanup> action;
        private final Runnable afterTeardown;
        private final AtomicBoolean submitted = new AtomicBoolean();
        private final Set<String> completedSteps = new HashSet<>();
        private String helperId;
        private boolean helperResolved;
        private boolean helperGone;
        private boolean recoverOrphanedHelpers;
        private boolean initGone;
        private boolean workloadGone;
        private volatile boolean retryArmed;
        private volatile long retryAtNanos;
        private int retryDelaySeconds = 1;
        private boolean terminalMarked;
        private boolean stateWriteAttempted;
        private boolean callbackAttempted;
        private boolean callbackReady;
        private volatile boolean complete;

        private TerminationCleanup(Instance instance, String accountId, String region, String helperId,
                                   Runnable afterTeardown, Consumer<TerminationCleanup> action) {
            this.instance = instance;
            this.accountId = accountId;
            this.region = region;
            this.helperId = helperId;
            this.afterTeardown = afterTeardown;
            this.action = action;
        }
    }

    private void completeTerminationCleanup(TerminationCleanup cleanup) {
        Runnable callback = null;
        try {
            // Shutdown and asynchronous retries share the exact captured operation and its progress.
            synchronized (cleanup) {
                if (cleanup.complete || pendingTerminations.get(cleanup.instance.getInstanceId()) != cleanup) {
                    return;
                }
                try {
                    cleanup.action.accept(cleanup);
                } finally {
                    if (cleanup.complete) {
                        pendingTerminations.remove(cleanup.instance.getInstanceId(), cleanup);
                    } else {
                        cleanup.retryAtNanos = nanoTime.getAsLong()
                                + TimeUnit.SECONDS.toNanos(cleanup.retryDelaySeconds);
                        cleanup.retryArmed = true;
                        cleanup.retryDelaySeconds = Math.min(
                                TERMINATION_RETRY_MAX_DELAY_SECONDS, cleanup.retryDelaySeconds * 2);
                        startTerminationRetries();
                    }
                    if (cleanup.callbackReady && !cleanup.callbackAttempted && cleanup.afterTeardown != null) {
                        cleanup.callbackAttempted = true;
                        callback = cleanup.afterTeardown;
                    }
                }
            }
        } finally {
            // A callback can wait for shutdown on another thread, so it must not hold the phase monitor.
            if (callback != null) {
                try {
                    callback.run();
                } catch (Exception failure) {
                    LOG.warnv("Post-teardown hook failed for instance {0}: {1}",
                            cleanup.instance.getInstanceId(), failure.getMessage());
                }
            }
        }
    }

    private void submitTerminationCleanup(TerminationCleanup cleanup) {
        if (serviceNetworkRetryExecutor.isShutdown() || !cleanup.submitted.compareAndSet(false, true)) {
            return;
        }
        try {
            serviceNetworkRetryExecutor.execute(() -> {
                try {
                    RequestScopes.runAs(cleanup.accountId, cleanup.region,
                            () -> completeTerminationCleanup(cleanup));
                } catch (RuntimeException failure) {
                    LOG.debugv(failure, "EC2 instance {0} still needs termination cleanup",
                            cleanup.instance.getInstanceId());
                } finally {
                    cleanup.submitted.set(false);
                }
            });
        } catch (RuntimeException failure) {
            cleanup.submitted.set(false);
            LOG.debugv(failure, "Could not schedule EC2 termination cleanup for {0}",
                    cleanup.instance.getInstanceId());
        }
    }

    private void cleanupStep(TerminationCleanup cleanup, String step, Runnable release) {
        if (cleanup.completedSteps.contains(step)) {
            return;
        }
        try {
            release.run();
            cleanup.completedSteps.add(step);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not release the {0} of EC2 instance {1} during termination; "
                    + "continuing with the rest", step, cleanup.instance.getInstanceId());
        }
    }

    /**
     * Ends what a terminated instance holds of the host's GPUs, which is only over once Docker
     * says its container is gone. An instance due GPUs with no devices recorded, as every instance
     * in {@code count} mode is, is first marked as holding devices that cannot be identified: if
     * its container cannot be removed now, the mark is what keeps its GPUs from being given out
     * after a switch to a mode that names devices.
     */
    private boolean releaseGpuDevicesAtTheEnd(Instance instance) {
        boolean dueGpus = requestsGpu(instance);
        boolean marked;
        synchronized (instance) {
            marked = markUnrecordedGpuHold(instance, dueGpus);
        }
        boolean released = releaseGpuDevicesOfLeftover(instance);
        if (!released && marked) {
            persist(instance);
        }
        return released;
    }

    /**
     * Called holding the instance's monitor.
     *
     * @return true when the instance was marked just now
     */
    private static boolean markUnrecordedGpuHold(Instance instance, boolean dueGpus) {
        if (!dueGpus || instance.getGpuDevices() != null || instance.isGpuDevicesUnidentified()) {
            return false;
        }
        instance.setGpuDevicesUnidentified(true);
        return true;
    }

    /** As {@link #requestsGpu}, for a teardown that has to finish whatever this runs into. */
    private boolean dueGpusForTeardown(Instance instance) {
        try {
            return requestsGpu(instance);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not tell whether EC2 instance {0} is due GPUs during termination",
                    instance.getInstanceId());
            return false;
        }
    }

    /**
     * Frees the GPU devices a terminated instance still holds, once its container is established
     * to be gone. The instance is marked terminated before a failed launch's container is removed,
     * and stays terminated when Docker refuses a removal, and in both cases the container can
     * still use the devices, so they are not free to give to another instance yet. Removes the
     * container by name, which finds it whatever the instance still records of it. An instance
     * whose devices could not be identified holds them the same way, and is freed the same way.
     *
     * @return true when the instance holds no devices any more
     */
    boolean releaseGpuDevicesOfLeftover(Instance instance) {
        synchronized (instance) {
            if (instance.getGpuDevices() == null && !instance.isGpuDevicesUnidentified()) {
                return true;
            }
        }
        if (!seededGuests.containsKey(instance.getInstanceId())
                && !removeContainer(ContainerStorageHelper.resourceName(config, "ec2", null, instance.getInstanceId()))) {
            return false;
        }
        synchronized (instance) {
            instance.setGpuDevices(null);
            instance.setGpuDevicesUnidentified(false);
        }
        persist(instance);
        return true;
    }

    /**
     * The GPU devices the instance's container was created with, read from the daemon, for an
     * instance that has none recorded. A stopped container still has its request, and gets the
     * same devices when it starts again.
     *
     * @return the devices, none when the instance has no container or its container was given no
     *         GPU; empty when they cannot be told, because the container was given GPUs by count
     *         and the daemon chose them, or the daemon could not be asked
     */
    Optional<List<String>> gpuDevicesOfContainer(Instance instance) {
        String container = ContainerStorageHelper.resourceName(config, "ec2", null, instance.getInstanceId());
        List<DeviceRequest> requests;
        try {
            HostConfig hostConfig = dockerClient.inspectContainerCmd(container).exec().getHostConfig();
            requests = hostConfig == null ? null : hostConfig.getDeviceRequests();
        } catch (NotFoundException e) {
            return Optional.of(List.of());
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the GPU devices of EC2 container {0}: {1}", container, e.getMessage());
            return Optional.empty();
        }
        List<String> devices = new ArrayList<>();
        for (DeviceRequest request : requests == null ? List.<DeviceRequest>of() : requests) {
            if (request.getDeviceIds() == null || request.getDeviceIds().isEmpty()) {
                return Optional.empty();
            }
            devices.addAll(request.getDeviceIds());
        }
        return Optional.of(List.copyOf(devices));
    }

    /**
     * @return true when the container is gone, including when it was already absent
     */
    private boolean removeContainer(String containerId) {
        try {
            ContainerLifecycleManager.removeWithVolumes(dockerClient, containerId);
            return true;
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Error removing EC2 container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /**
     * Stops an instance's container for startup recovery and reports whether it is confirmed
     * stopped or gone. A Docker error while stopping, or while checking afterwards, is not
     * confirmation: the container may still be running.
     */
    boolean stopAndConfirm(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            metadataServer.suspendDns(instance);
            return true;
        }
        stopForShutdown(instance);
        boolean stopped = lifecycleManager.probeContainer(containerId) == ContainerLiveness.NOT_RUNNING;
        if (stopped) {
            metadataServer.suspendDns(instance);
        }
        return stopped;
    }

    /**
     * Reboots an instance via docker restart.
     */
    public void reboot(Instance instance) {
        reboot(instance, null);
    }

    /**
     * Reboots as {@link #reboot(Instance)} does, then re-reads the container's addresses and runs
     * {@code postReboot}, so the caller publishes them only after Docker restarted the container.
     *
     * <p>The instance stays running throughout, as on AWS: Auto Scaling must not replace it in the
     * moment between Docker's stop and start, and a reboot that fails after Docker stopped the
     * container starts it again.
     *
     * <p>The guest is watched again only once the reboot is through. Docker tells of an exit that came before, too, so
     * a guest that ends again meanwhile is seen then.
     */
    public void reboot(Instance instance, Runnable postReboot) {
        Runnable callbackCompleted = admitCallback(true);
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            callbackCompleted.run();
            return;
        }
        InstanceState expected = instance.getState();
        // As for start: the lifecycle worker has no request context, and native VPC address
        // spaces are keyed by account, so the default account would find no subnet at all.
        String accountId = instance.getOwnerId() != null ? instance.getOwnerId() : regionResolver.getAccountId();
        Runnable uncount = countRestart(containerId);
        submitLifecycleOperation(containerId, () -> RequestScopes.runAs(accountId, instance.getRegion(), () -> {
            if (instance.getState() != expected || expected == null || !"running".equals(expected.getName())
                    || !containerId.equals(instance.getDockerContainerId())) {
                return;
            }
            flociStoppedContainers.add(containerId);
            networkRestarting(instance);
            boolean protectedWorkload = true;
            boolean restarted = false;
            ContainerLiveness guest = ContainerLiveness.UNKNOWN;
            boolean guestVm = labelledGuestVm(containerId);
            String previousStart = containerStartedAt(containerId);
            try {
                if (guestVm) {
                    // Docker's default 10 seconds would cut the guest's power-down short.
                    dockerClient.restartContainerCmd(containerId).withTimeout(guestVmStopSeconds()).exec();
                } else {
                    dockerClient.restartContainerCmd(containerId).exec();
                }
                restarted = true;
                guest = ContainerLiveness.RUNNING;
                guestReboots.forget(instance);
                releaseNativeGuest(instance, containerId);
                refreshStartedContainerAddresses(instance, containerId, protectedNamespace(instance));
                if (postReboot != null) {
                    postReboot.run();
                }
                LOG.infov("Rebooted EC2 container {0}", containerId);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.debugv(e, "Interrupted address refresh after rebooting EC2 container {0}", containerId);
            } catch (Exception e) {
                LOG.warnv("Error rebooting EC2 container {0}: {1}", containerId, e.getMessage());
                if (!restarted && startedAgainAfterFailedReboot(instance, containerId, expected, previousStart,
                        guestVm ? guestVmStopSeconds() : DOCKER_STOP_SECONDS)) {
                    // Its watch tells of the new guest's end too when that has come already.
                    guest = ContainerLiveness.RUNNING;
                } else if (!restarted || systemdV1.hasGuest(instance)) {
                    guest = startAfterFailedReboot(instance, containerId, expected);
                }
            } finally {
                try {
                    protectedWorkload = isProtected(containerId);
                    // Even a restart that reported an error may have given the container a new namespace; it is
                    // programmed again. The instance stays running throughout, so others keep their routes through it,
                    // as on AWS.
                    if (namespaceListener != null) {
                        networkReady(instance, protectedWorkload);
                    }
                    if (instance.getState() == expected && "running".equals(expected.getName())) {
                        setUpGuestWhileRunning(instance, containerId, expected, restarted && !protectedWorkload);
                    }
                } finally {
                    if (guest == ContainerLiveness.NOT_RUNNING && !systemdV1.hasGuest(instance)) {
                        Ec2GuestExits.Watch watch = guestExits.expect(containerId, false);
                        uncount.run();
                        restartGuest(instance, containerId, expected, watch);
                    } else {
                        watchAfterRestart(instance, containerId, guest == ContainerLiveness.RUNNING, uncount);
                    }
                }
            }
        }), callbackCompleted).whenComplete((ignored, failure) -> uncount.run());
    }

    /** Counts the container as being restarted by Floci. Running the answer ends that, once. */
    private Runnable countRestart(String containerId) {
        apiReboots.merge(containerId, 1, Integer::sum);
        AtomicBoolean counted = new AtomicBoolean(true);
        return () -> {
            if (counted.compareAndSet(true, false)) {
                apiReboots.computeIfPresent(containerId, (id, count) -> count > 1 ? count - 1 : null);
            }
        };
    }

    /**
     * Watches the guest of a container Floci is through restarting. The watch is expected before the restart stops
     * counting, so that no moment is left in which the guest's end looks like that of an instance that has failed.
     */
    private void watchAfterRestart(Instance instance, String containerId, boolean started, Runnable uncount) {
        Ec2GuestExits.Watch watch = guestExits.expect(containerId, started);
        uncount.run();
        watchForGuestShutdown(instance, containerId, watch);
    }

    /**
     * Whether Docker has started the container anew although its restart reported an error. While the old guest still
     * runs, Docker may be stopping it for that restart, and an end it causes is not the guest's: this waits until the
     * old guest has ended or the time Docker gives it to stop is over.
     */
    private boolean startedAgainAfterFailedReboot(Instance instance, String containerId, InstanceState expected,
                                                  String previousStart, int stopSeconds) {
        long since = nanoTime.getAsLong();
        long graceNanos = TimeUnit.SECONDS.toNanos(stopSeconds + KILLED_GUEST_SECONDS);
        long delayMillis = EXIT_PROBE_FIRST_RETRY_MILLIS;
        while (instance.getState() == expected) {
            try {
                InspectContainerResponse.ContainerState state =
                        dockerClient.inspectContainerCmd(containerId).exec().getState();
                if (state != null) {
                    if (previousStart != null && state.getStartedAt() != null
                            && !previousStart.equals(state.getStartedAt())) {
                        return true;
                    }
                    if (Boolean.FALSE.equals(state.getRunning())) {
                        return false;
                    }
                }
            } catch (NotFoundException gone) {
                return false;
            } catch (RuntimeException e) {
                LOG.debugv(e, "Could not inspect EC2 container {0} after its reboot failed; retrying", containerId);
            }
            long leftMillis = TimeUnit.NANOSECONDS.toMillis(graceNanos - (nanoTime.getAsLong() - since));
            if (leftMillis <= 0 || !pause(Math.min(delayMillis, leftMillis))) {
                return false;
            }
            delayMillis = Math.min(delayMillis * 2, TimeUnit.SECONDS.toMillis(1));
        }
        return false;
    }

    /** When Docker last started the container, or null where it does not say. */
    private String containerStartedAt(String containerId) {
        try {
            InspectContainerResponse.ContainerState state =
                    dockerClient.inspectContainerCmd(containerId).exec().getState();
            return state == null ? null : state.getStartedAt();
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read the start time of EC2 container {0} before its reboot", containerId);
            return null;
        }
    }

    /**
     * A failed reboot must not leave the guest stopped, which Auto Scaling would take for a dead instance.
     *
     * @return whether the guest runs now
     */
    private ContainerLiveness startAfterFailedReboot(Instance instance, String containerId, InstanceState expected) {
        if (instance.getState() != expected) {
            return ContainerLiveness.UNKNOWN;
        }
        try {
            if (!lifecycleManager.isContainerRunning(containerId)) {
                dockerClient.startContainerCmd(containerId).exec();
                releaseNativeGuest(instance, containerId);
                LOG.infov("Started EC2 container {0} again after its reboot failed", containerId);
            }
            return ContainerLiveness.RUNNING;
        } catch (RuntimeException failure) {
            LOG.warnv("Could not start EC2 container {0} again after its reboot failed: {1}",
                    containerId, failure.getMessage());
            return lifecycleManager.probeContainer(containerId);
        }
    }

    /**
     * Replaces a running guest's root file system, as CreateReplaceRootVolumeTask does: the workload
     * container is recreated from {@code image} inside the same network helper, so the instance id,
     * its interfaces, private address, SSH port, tags and attached volumes stay as they are.
     *
     * <p>Runs on the container's lifecycle queue, like a reboot, and the instance stays running
     * throughout: the old and the new container count as running while they are swapped, so Auto
     * Scaling does not take the gap for a dead instance. {@code inProgress} runs once the work has
     * started, {@code replaced} once the new guest runs, and {@code failed} with a reason otherwise;
     * a failure leaves the old container running.
     */
    public void replaceRoot(Instance instance, ResolvedAmiImage image, String publicKey,
                            Runnable inProgress, Runnable replaced, Consumer<String> failed) {
        replaceRoot(instance, image, publicKey, List::of, inProgress, replaced, failed);
    }

    /**
     * @param prepareMounts the data-volume mounts the new guest takes over, as launch's supplier
     *                      prepares them; it runs on the lifecycle worker while the old guest still
     *                      runs, so it can read back the mounts that guest holds
     */
    public void replaceRoot(Instance instance, ResolvedAmiImage image, String publicKey,
                            Supplier<List<PreparedMount>> prepareMounts,
                            Runnable inProgress, Runnable replaced, Consumer<String> failed) {
        Runnable callbackCompleted = admitCallback(true);
        String oldId = instance.getDockerContainerId();
        if (oldId == null) {
            // A containerless instance has no root file system to swap.
            callbackCompleted.run();
            inProgress.run();
            replaced.run();
            return;
        }
        InstanceState expected = instance.getState();
        String accountId = instance.getOwnerId() != null ? instance.getOwnerId() : regionResolver.getAccountId();
        Runnable uncount = countRestart(oldId);
        submitLifecycleOperation(oldId, () -> RequestScopes.runAs(accountId, instance.getRegion(), () -> {
            if (instance.getState() != expected || expected == null || !"running".equals(expected.getName())
                    || !oldId.equals(instance.getDockerContainerId())) {
                failed.accept("The instance is no longer running.");
                return;
            }
            inProgress.run();
            String reason = recreateGuest(instance, oldId, image, publicKey, accountId, prepareMounts, replaced,
                    uncount);
            if (reason != null) {
                failed.accept(reason);
                return;
            }
        }), callbackCompleted).whenComplete((ignored, failure) -> {
            uncount.run();
            if (failure != null) {
                failed.accept("The root volume replacement could not run: " + failure.getMessage());
            }
        });
    }

    /** Swaps the workload container; returns null on success, or the reason the old guest was kept. */
    private String recreateGuest(Instance instance, String oldId, ResolvedAmiImage image, String publicKey,
                                 String accountId, Supplier<List<PreparedMount>> prepareMounts, Runnable replaced,
                                 Runnable uncountOld) {
        String instanceId = instance.getInstanceId();
        String region = instance.getRegion();
        String oldImageId = instance.getImageId();
        InspectContainerResponse old;
        try {
            old = dockerClient.inspectContainerCmd(oldId).exec();
        } catch (RuntimeException e) {
            return "The instance's guest could not be inspected: " + e.getMessage();
        }
        Map<String, String> labels = old.getConfig() == null || old.getConfig().getLabels() == null
                ? Map.of() : old.getConfig().getLabels();
        if (!FlociOwnership.owns(config, labels)
                || !ALIASES.matches(labels, ContainerStorageHelper.RESOURCE_ID_LABEL, instanceId)) {
            return "The instance's guest is not owned by this emulator.";
        }
        String helperId = namespaceOwnerId(old);
        if (helperId == null) {
            return "The instance's guest has no network helper to keep its interfaces.";
        }
        boolean oldNative = ResolvedAmiImage.SYSTEMD_V1_RUNTIME.equals(labels.get(Ec2SystemdV1Runtime.RUNTIME_LABEL));
        if (oldNative != image.systemdV1()) {
            return "Replacing the root volume cannot change the guest's init runtime.";
        }
        boolean enforced = ALIASES.matches(labels, ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL, "true");
        String name = ContainerStorageHelper.resourceName(config, "ec2", null, instanceId);
        String parkedName = name + "-replaced-" + oldId.substring(0, Math.min(12, oldId.length()));
        String newId = null;
        Runnable uncountNew = () -> { };
        boolean parked = false;
        boolean oldStopped = false;
        boolean swapped = false;
        try {
            GuestOptions options = guestOptions(config.services().ec2());
            validateMountOptions(image, options);
            // Read while the old guest still runs and the instance still names it: the mounts it
            // holds are carried over with the same Docker volume and loop device, as an EBS data
            // volume stays attached through a real root volume swap.
            List<PreparedMount> mounts = List.copyOf(prepareMounts.get());
            if (image.systemdV1()) {
                systemdV1.prepare(instance, accountId, region);
            }
            dockerClient.renameContainerCmd(oldId).withName(parkedName).exec();
            parked = true;
            instance.setGuestVm(image.guestVm());
            // The guest keeps its helper and so its resolver, which only the old guest's environment tells: it reached
            // AWS by name only if it was given no endpoint.
            InspectContainerResponse oldGuest = old;
            ContainerSpec spec = buildContainerSpec(name, image, region, guestServiceEndpoint(options), instanceId, accountId,
                    helperId, enforced, () -> hasFlociEndpoint(oldGuest) ? REPLACED_GUEST_KEPT_ENDPOINT
                            : guestWithoutFlociResolver(null, options, Optional.empty(), null),
                    instance.getIamInstanceProfileArn() != null,
                    instance.getInstanceType(), instance.getGpuDevices(), options, mounts,
                    guestVmIdentity(image, instance, guestVmSubnet(accountId, region, instance)));
            newId = image.dockerPlatform() == null
                    ? lifecycleManager.create(spec)
                    : lifecycleManager.create(spec, image.dockerPlatform());
            dockerClient.stopContainerCmd(oldId)
                    .withTimeout("true".equals(labels.get(GUEST_VM_LABEL)) ? guestVmStopSeconds() : 30).exec();
            oldStopped = true;
            guestReboots.forget(instance);
            guestExits.forgetRestarts(instance);
            uncountNew = countRestart(newId);
            synchronized (instance) {
                instance.setDockerContainerId(newId);
            }
            swapped = true;
            Optional<TrustStore> trustStore = Optional.empty();
            if (image.guestVm()) {
                stageGuestVmTrustAnchor(newId, instanceId);
                stageGuestVmFiles(newId, instance);
            } else {
                trustStore = installTrustAnchors(newId, instanceId);
            }
            followUsage(instance, newId);
            lifecycleManager.startCreated(newId, spec);
            releaseNativeGuest(instance, newId);
            boolean running = false;
            for (int i = 0; i < 20 && !running; i++) {
                running = lifecycleManager.isContainerRunning(newId);
                if (!running) {
                    pause.pause(500);
                }
            }
            if (!running) {
                throw new IllegalStateException("the new guest did not reach running state");
            }
            refreshStartedContainerAddresses(instance, newId, protectedNamespace(instance));
            persist(instance);
            try {
                bootstrapReplacedGuest(instance, newId, image, publicKey, trustStore);
            } catch (RuntimeException e) {
                // The new root already runs; a bootstrap step that fails is the guest's, as at launch.
                LOG.warnv("Could not bootstrap the replaced guest of EC2 instance {0}: {1}", instanceId, e.getMessage());
            }
            replaced.run();
            watchAfterRestart(instance, newId, true, uncountNew);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            restoreOldGuest(instance, oldId, newId, name, parked, oldStopped, swapped, oldImageId, uncountOld);
            return "The root volume replacement was interrupted.";
        } catch (Exception e) {
            LOG.warnv("Could not replace the root volume of EC2 instance {0}: {1}", instanceId, e.getMessage());
            restoreOldGuest(instance, oldId, newId, name, parked, oldStopped, swapped, oldImageId, uncountOld);
            return "The root volume could not be replaced: " + e.getMessage();
        } finally {
            uncountNew.run();
        }
        try {
            if (!seededGuests.containsValue(oldId)) {
                lifecycleManager.removeIfExists(oldId);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the replaced guest {0} of EC2 instance {1}: {2}",
                    oldId, instanceId, e.getMessage());
        }
        LOG.infov("Replaced the root volume of EC2 instance {0}: container {1} runs {2}",
                instanceId, newId, image.dockerImage());
        return null;
    }

    /** A fresh root has none of what launch provisioned, so the guest gets it again, as at launch. */
    private void bootstrapReplacedGuest(Instance instance, String containerId, ResolvedAmiImage image,
                                        String publicKey, Optional<TrustStore> trustStore) {
        String instanceId = instance.getInstanceId();
        // A guest VM provisions itself, from its own kernel: nothing is run in its emulator's container.
        if (image.guestVm()) {
            return;
        }
        trustStore.ifPresent(store -> refreshTrustStore(containerId, instanceId, store));
        if (runsUserDataItself(image)) {
            return;
        }
        if (publicKey != null && !publicKey.isBlank()) {
            injectSshKey(containerId, publicKey);
        }
        if (!image.systemd()) {
            startSshd(containerId, instanceId);
        }
        String userData = instance.getUserData();
        if (userData != null && !userData.isBlank()) {
            executeUserData(containerId, instanceId, userData, instance.getRegion());
        }
    }

    /** Undoes a partial swap so the instance keeps running on its old root, as AWS leaves it after a failed task. */
    private void restoreOldGuest(Instance instance, String oldId, String newId, String name,
                                 boolean parked, boolean oldStopped, boolean swapped, String oldImageId,
                                 Runnable uncountOld) {
        if (swapped) {
            synchronized (instance) {
                if (Objects.equals(newId, instance.getDockerContainerId())) {
                    instance.setDockerContainerId(oldId);
                    instance.setImageId(oldImageId);
                }
            }
        }
        if (newId != null) {
            try {
                lifecycleManager.removeIfExists(newId);
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove the unused replacement guest {0}: {1}", newId, e.getMessage());
            }
        }
        if (parked) {
            try {
                dockerClient.renameContainerCmd(oldId).withName(name).exec();
            } catch (RuntimeException e) {
                LOG.warnv("Could not restore the name of EC2 guest {0}: {1}", oldId, e.getMessage());
            }
        }
        followUsage(instance, oldId);
        boolean started = lifecycleManager.isContainerRunning(oldId);
        if (oldStopped && !started) {
            try {
                dockerClient.startContainerCmd(oldId).exec();
                started = true;
                releaseNativeGuest(instance, oldId);
                refreshStartedContainerAddresses(instance, oldId, protectedNamespace(instance));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOG.warnv("Could not start EC2 guest {0} again after its root volume replacement failed: {1}",
                        oldId, e.getMessage());
            }
        }
        persist(instance);
        if (oldStopped) {
            watchAfterRestart(instance, oldId, started, uncountOld);
        }
    }

    public boolean isContainerRunning(Instance instance) {
        String containerId = instance.getDockerContainerId();
        return isContainerRunning(containerId);
    }

    private void releaseNativeGuest(Instance instance, String containerId) {
        try {
            if (systemdV1.release(instance, containerId)) {
                guestReboots.released(instance);
            }
        } catch (RuntimeException failure) {
            if (systemdV1.hasGuest(instance)) {
                guestReboots.failed(instance);
            }
            throw failure;
        }
    }

    private void restartNativeGuest(Instance instance) {
        String containerId = instance.getDockerContainerId();
        dockerClient.startContainerCmd(containerId).exec();
        releaseNativeGuest(instance, containerId);
        LOG.infov("Resumed native EC2 reboot in container {0}", containerId);
    }

    /** Signals that an instance's file system could not be captured as a Docker image. */
    public static class CaptureFailedException extends RuntimeException {
        public CaptureFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Captures an instance's file system as a new Docker image, so that an AMI created from it
     * carries what was provisioned rather than pointing back at the base image.
     *
     * <p>Returns the image reference, or null when the instance has no container to capture.
     * A commit that is attempted and fails throws instead of returning null: an AMI with no
     * captured file system launches its ancestor, so reporting the failure as "no capture" would
     * hand back an available AMI whose contents are silently not what was asked for.
     *
     * @param tag repository:tag to commit to, unique per AMI
     * @throws CaptureFailedException if the commit was attempted and did not succeed
     */
    public String commitInstance(Instance instance, String tag) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return null;
        }
        // A guest VM's disk is a file its emulator writes: the guest's file systems are frozen through its agent for
        // the capture, which flushes the guest's and the emulator's caches into it, and thawed whatever the capture did.
        boolean freezeAttempted = guestAgentFreezes(containerId);
        try {
            if (freezeAttempted) {
                freezeGuest(containerId, instance.getInstanceId());
            }
            // Docker pauses the container while it commits it, so nothing writes meanwhile, and lets it
            // go on afterwards. AWS reboots the instance for CreateImage, unless NoReboot is set.
            String imageId = statusChecks.capturing(containerId, () -> dockerClient.commitCmd(containerId)
                    .withRepository(tag.contains(":") ? tag.substring(0, tag.indexOf(':')) : tag)
                    .withTag(tag.contains(":") ? tag.substring(tag.indexOf(':') + 1) : "latest")
                    .exec());
            LOG.infov("Captured EC2 instance {0} as Docker image {1} ({2})",
                    instance.getInstanceId(), tag, imageId);
            return tag;
        } catch (Exception e) {
            LOG.warnv("Could not capture EC2 instance {0} as an image: {1}",
                    instance.getInstanceId(), e.getMessage());
            throw new CaptureFailedException("could not commit container " + containerId
                    + " of instance " + instance.getInstanceId() + ": " + e.getMessage(), e);
        } finally {
            if (freezeAttempted) {
                thawGuest(containerId, instance.getInstanceId());
            }
        }
    }

    /** The image label naming the guest agent a guest VM's emulator reaches, through {@link #GUEST_AGENT_CLIENT}. */
    static final String GUEST_AGENT_LABEL = "io.floci.ec2.guest-agent";
    static final String QEMU_GUEST_AGENT = "qemu-ga";
    /** The guest-agent client a guest VM image with {@link #GUEST_AGENT_LABEL} {@code qemu-ga} provides. */
    static final String GUEST_AGENT_CLIENT = "/usr/local/bin/floci-guest-exec";
    static final int GUEST_FSFREEZE_SECONDS = 30;
    private static final int GUEST_THAW_ATTEMPTS = 3;
    static final int DEFAULT_GUEST_VM_STOP_SECONDS = 120;

    /** Whether {@code containerId} is a guest VM whose image names a qemu-ga guest agent, which can freeze it. */
    private boolean guestAgentFreezes(String containerId) {
        Map<String, String> labels = containerLabels(containerId);
        return "true".equals(labels.get(GUEST_VM_LABEL)) && QEMU_GUEST_AGENT.equals(labels.get(GUEST_AGENT_LABEL));
    }

    static String[] guestFsfreezeCommand(String action) {
        return new String[]{GUEST_AGENT_CLIENT, "--timeout", String.valueOf(GUEST_FSFREEZE_SECONDS), "--fsfreeze",
                action};
    }

    /**
     * Freezes a guest VM's file systems for a capture. One that cannot be frozen is captured as it is, crash-consistent,
     * as an AMI created with NoReboot is on AWS; the thaw that follows is attempted either way, since a freeze that
     * failed part way can leave some frozen.
     */
    private void freezeGuest(String containerId, String instanceId) {
        ContainerExec.Result frozen = execInContainerForResult(containerId, guestFsfreezeCommand("freeze"),
                GUEST_FSFREEZE_SECONDS + 10);
        if (frozen.exitCode() != 0) {
            LOG.warnv("Could not freeze the file systems of guest VM {0}; capturing its disk crash-consistent: {1}",
                    instanceId, frozen.summary());
        }
    }

    private void thawGuest(String containerId, String instanceId) {
        ContainerExec.Result thawed = null;
        for (int attempt = 0; attempt < GUEST_THAW_ATTEMPTS; attempt++) {
            thawed = execInContainerForResult(containerId, guestFsfreezeCommand("thaw"), GUEST_FSFREEZE_SECONDS + 10);
            if (thawed.exitCode() == 0) {
                return;
            }
        }
        LOG.errorv("Could not thaw the file systems of guest VM {0} after its capture; its writes may stay suspended "
                + "until its guest agent thaws them: {1}", instanceId, thawed.summary());
    }

    /** A container's labels, or none when it cannot be read. */
    private Map<String, String> containerLabels(String containerId) {
        try {
            InspectContainerCmd command = dockerClient.inspectContainerCmd(containerId);
            InspectContainerResponse inspect = command == null ? null : command.exec();
            Map<String, String> labels = inspect == null || inspect.getConfig() == null
                    ? null : inspect.getConfig().getLabels();
            return labels == null ? Map.of() : labels;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /** The stop budget of an instance's container: a guest VM's is {@code guest-vm-stop-seconds}, any other 30 s. */
    private int stopTimeoutSeconds(String containerId) {
        return labelledGuestVm(containerId) ? guestVmStopSeconds() : 30;
    }

    /** Whether the label marks {@code containerId} a guest VM; one that cannot be read is taken as not one. */
    private boolean labelledGuestVm(String containerId) {
        return "true".equals(containerLabels(containerId).get(GUEST_VM_LABEL));
    }

    int guestVmStopSeconds() {
        int configured = config.services().ec2().guestVmStopSeconds();
        return configured > 0 ? configured : DEFAULT_GUEST_VM_STOP_SECONDS;
    }

    /**
     * Removes an image previously produced by {@link #commitInstance}. Called when the AMI that
     * owns it is deregistered, so captures do not accumulate on disk indefinitely. A {@link #seeded}
     * one stays, and the caller drops its reference all the same.
     *
     * @return true when the layer is known to be gone, either removed now or already absent;
     *         false when the daemon refused, in which case the caller must keep the reference
     *         so the layer can still be found and removed later
     */
    public boolean removeCommittedImage(String tag) {
        if (tag == null || seededImages.contains(tag)) {
            return true;
        }
        try {
            dockerClient.removeImageCmd(tag).withForce(true).exec();
            LOG.infov("Removed captured Docker image {0}", tag);
            return true;
        } catch (NotFoundException e) {
            // Already gone: deregistering twice, or the daemon was pruned. Not an error.
            LOG.debugv("Captured Docker image {0} was already absent", tag);
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not remove captured Docker image {0}: {1}", tag, e.getMessage());
            return false;
        }
    }

    /**
     * Adds to the guest's system trust store the CAs it needs for Floci, in its created container, before anything in
     * it runs. A process the guest's init or an agent on it starts has none of the variables that name the CA bundle
     * ({@link ContainerCaBundle#env}). It reads this store as on a real instance, often once and in its first second.
     *
     * <p>One is Floci's local CA, so the unmodified EC2 Instance Connect agent can verify the signer chain Floci serves
     * through IMDS. On EC2 that chain ends at a public root the AMI already trusts. The agent finds the root by its
     * common name, as {@code /etc/ssl/certs/<CN with underscores>.pem}, which is the name
     * {@code update-ca-certificates} gives a {@code <stem>.crt} it installs. {@code update-ca-trust} gives no such
     * name, so on Amazon Linux, RHEL and Fedora the root is also put there ({@code /etc/ssl/certs} is
     * {@code /etc/pki/tls/certs}). The others are those of {@code floci.tls.extra-ca-certs}, for the hosts they sign.
     *
     * <p>They go in the store's own directory, which its command reads, and in the bundle that this command made of the
     * image's CAs, which is what most programs read. {@link #refreshTrustStore} makes the store's other forms once the
     * guest runs. An image with neither trust store is left alone. A store that cannot take them fails the launch: its
     * guest would look healthy and refuse every connection to Floci.
     *
     * @return the guest's trust store, or empty when it has none or needs no CA
     */
    Optional<TrustStore> installTrustAnchors(String containerId, String instanceId) {
        try {
            Optional<InstanceConnectKeys> keys = metadataServer.instanceConnect();
            Map<String, String> anchors = new LinkedHashMap<>();
            keys.ifPresent(local -> anchors.put(local.trustAnchorFileStem(), local.trustAnchorPem()));
            List<String> extras = ContainerCaBundle.extraAnchors(config);
            for (int i = 0; i < extras.size(); i++) {
                anchors.put("Floci_Extra_CA_" + (i + 1), extras.get(i));
            }
            if (anchors.isEmpty()) {
                return Optional.empty();
            }
            Optional<TrustStore> withoutBundle = Optional.empty();
            for (TrustStore store : TrustStore.values()) {
                if (!copyCertificates(containerId, store.directory(), store.archive(anchors))) {
                    continue;
                }
                if (store.byNameDirectory() != null && keys.isPresent()) {
                    copyCertificates(containerId, store.byNameDirectory(), RetryingTarCopier.singleFileTar(
                            keys.get().trustAnchorFileStem() + ".pem",
                            keys.get().trustAnchorPem().getBytes(StandardCharsets.UTF_8), 0644));
                }
                if (lifecycleManager.appendToCaFile(containerId, store.bundleDirectory(), store.bundleName(),
                        String.join("\n", anchors.values()).getBytes(StandardCharsets.UTF_8))) {
                    return Optional.of(store);
                }
                // Its command has yet to make one, or the image has this directory beside the other kind of store.
                withoutBundle = withoutBundle.or(() -> Optional.of(store));
            }
            if (withoutBundle.isEmpty()) {
                LOG.debugv("EC2 instance {0} has no update-ca-certificates or update-ca-trust trust store; what its init "
                        + "or an agent starts trusts none of Floci''s CAs, and EC2 Instance Connect keys cannot be verified",
                        instanceId);
            }
            return withoutBundle;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            throw new IllegalStateException("EC2 instance " + instanceId
                    + " cannot start without Floci's CA certificates: " + e.getMessage(), e);
        }
    }

    /** Copies a tar of certificates to {@code directory} of a container. False when Docker says it has none there. */
    private boolean copyCertificates(String containerId, String directory, byte[] archive) {
        try {
            RetryingTarCopier.copyArchive(dockerClient, containerId, directory, "CA certificates", archive);
            return true;
        } catch (RuntimeException e) {
            if (e.getCause() instanceof NotFoundException) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Has the guest's own command make the other forms of its trust store, such as a JVM's, from what
     * {@link #installTrustAnchors} put there. Best effort, as what reads the store's bundle has the CAs already.
     */
    void refreshTrustStore(String containerId, String instanceId, TrustStore store) {
        try {
            ContainerExec.Result update = execInContainerForResult(containerId, store.update(), 60);
            if (update.exitCode() != 0) {
                LOG.warnv("Could not refresh the trust store of EC2 instance {0}: {1}", instanceId, update.summary());
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not refresh the trust store of EC2 instance {0}: {1}", instanceId, e.getMessage());
        }
    }

    /**
     * A guest's system trust store: where a CA certificate is installed, the command that takes it in and the bundle
     * that this makes. Debian and Ubuntu use {@code update-ca-certificates}; Amazon Linux, RHEL and Fedora use
     * {@code update-ca-trust}, which does not name a root {@code <CN>.pem} under {@code /etc/ssl/certs}, so it is also
     * put there directly.
     */
    enum TrustStore {
        DEBIAN("/usr/local/share/ca-certificates", ".crt", "update-ca-certificates", null,
                "/etc/ssl/certs", "ca-certificates.crt"),
        RED_HAT("/etc/pki/ca-trust/source/anchors", ".pem", "update-ca-trust", "/etc/pki/tls/certs",
                "/etc/pki/ca-trust/extracted/pem", "tls-ca-bundle.pem");

        private final String directory;
        private final String extension;
        private final String command;
        private final String byNameDirectory;
        private final String bundleDirectory;
        private final String bundleName;

        TrustStore(String directory, String extension, String command, String byNameDirectory, String bundleDirectory,
                   String bundleName) {
            this.directory = directory;
            this.extension = extension;
            this.command = command;
            this.byNameDirectory = byNameDirectory;
            this.bundleDirectory = bundleDirectory;
            this.bundleName = bundleName;
        }

        String bundleDirectory() {
            return bundleDirectory;
        }

        String bundleName() {
            return bundleName;
        }

        /** Where the root must also be put as {@code <stem>.pem} for the agent to find it, or null. */
        String byNameDirectory() {
            return byNameDirectory;
        }

        String directory() {
            return directory;
        }

        String extension() {
            return extension;
        }

        String[] update() {
            return RED_HAT == this ? new String[]{command, "extract"} : new String[]{command};
        }

        /** A tar of the certificates, each in a file of the name it has here: Debian's command takes one from each file. */
        byte[] archive(Map<String, String> pemByStem) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
                for (Map.Entry<String, String> certificate : pemByStem.entrySet()) {
                    RetryingTarCopier.putEntry(tar, certificate.getKey() + extension,
                            certificate.getValue().getBytes(StandardCharsets.UTF_8), 0644);
                }
            }
            return out.toByteArray();
        }
    }

    /** Where a guest VM container holds Floci's EC2 Instance Connect trust anchor for its launcher to hand the guest. */
    static final String GUEST_VM_TRUST_ANCHOR_DIRECTORY = "/var/lib/floci-vm";
    static final String GUEST_VM_TRUST_ANCHOR_PEM = "eic-trust-anchor.pem";
    static final String GUEST_VM_TRUST_ANCHOR_NAME = "eic-trust-anchor.name";

    /**
     * Gives a guest VM Floci's EC2 Instance Connect trust anchor before it boots: copied into its created container, where
     * its launcher hands it to the guest on a small read-only disk, which the guest installs in its own trust store
     * before sshd starts. Nothing runs in the container. Best effort, as for any other guest: without it the guest's
     * agent cannot verify the signer chain, and EC2 Instance Connect keys are refused.
     */
    private void stageGuestVmTrustAnchor(String containerId, String instanceId) {
        metadataServer.instanceConnect().ifPresent(keys -> {
            try {
                RetryingTarCopier.copyBytes(dockerClient, containerId, GUEST_VM_TRUST_ANCHOR_DIRECTORY,
                        GUEST_VM_TRUST_ANCHOR_PEM, keys.trustAnchorPem().getBytes(StandardCharsets.UTF_8), 0644);
                RetryingTarCopier.copyBytes(dockerClient, containerId, GUEST_VM_TRUST_ANCHOR_DIRECTORY,
                        GUEST_VM_TRUST_ANCHOR_NAME, keys.trustAnchorFileStem().getBytes(StandardCharsets.UTF_8), 0644);
            } catch (Exception e) {
                LOG.warnv("Could not stage the EC2 Instance Connect trust anchor for guest VM {0}: {1}",
                        instanceId, e.getMessage());
            }
        });
    }

    /** A file another service hands a guest: a plain name, none of Floci's own. */
    private static final Pattern GUEST_VM_FILE_NAME = Pattern.compile("[a-z0-9][a-z0-9.-]{0,63}");

    /**
     * Gives a guest VM the files other services have for it, as its trust anchor is given: copied into its created
     * container for its launcher. Best effort for a source whose files are optional: one that fails, or names a file it
     * may not, gives nothing. Files a source marks required, or cannot make ({@link GuestVmFileSource.Unavailable}),
     * fail the launch instead, as a guest without them would boot looking healthy without what it needs.
     */
    private void stageGuestVmFiles(String containerId, Instance instance) {
        for (GuestVmFileSource source : guestVmFileSources) {
            GuestVmFileSource.GuestVmFiles files;
            try {
                files = source.guestVmFiles(instance);
            } catch (GuestVmFileSource.Unavailable unavailable) {
                throw new IllegalStateException("Guest VM " + instance.getInstanceId()
                        + " cannot boot without the files it needs: " + unavailable.getMessage(), unavailable);
            } catch (RuntimeException e) {
                LOG.warnv("Could not stage guest files for guest VM {0}: {1}", instance.getInstanceId(),
                        e.getMessage());
                continue;
            }
            try {
                for (String name : files.files().keySet()) {
                    if (!GUEST_VM_FILE_NAME.matcher(name).matches() || GUEST_VM_TRUST_ANCHOR_PEM.equals(name)
                            || GUEST_VM_TRUST_ANCHOR_NAME.equals(name)) {
                        throw new IllegalArgumentException("a guest VM file may not be named " + name);
                    }
                }
                for (Map.Entry<String, byte[]> file : files.files().entrySet()) {
                    RetryingTarCopier.copyBytes(dockerClient, containerId, GUEST_VM_TRUST_ANCHOR_DIRECTORY,
                            file.getKey(), file.getValue(), 0644);
                }
            } catch (RuntimeException e) {
                if (files.required()) {
                    throw new IllegalStateException("Guest VM " + instance.getInstanceId()
                            + " could not be given the files it needs: " + e.getMessage(), e);
                }
                LOG.warnv("Could not stage guest files for guest VM {0}: {1}", instance.getInstanceId(),
                        e.getMessage());
            }
        }
    }

    private void injectSshKey(String containerId, String publicKey) {
        try {
            // Ensure .ssh directory exists with correct permissions
            execInContainer(containerId, new String[]{"sh", "-c",
                    "mkdir -p /root/.ssh && chmod 700 /root/.ssh"}, 10);

            // Copy authorized_keys via docker cp
            String keyContent = publicKey.trim() + "\n";
            RetryingTarCopier.copyBytes(dockerClient, containerId, "/root/.ssh",
                    "authorized_keys", keyContent.getBytes(StandardCharsets.UTF_8), 0600);

            execInContainer(containerId, new String[]{"chmod", "600", "/root/.ssh/authorized_keys"}, 5);
            LOG.infov("Injected SSH public key into container {0}", containerId);
        } catch (Exception e) {
            LOG.warnv("Could not inject SSH key into container {0}: {1}", containerId, e.getMessage());
        }
    }

    private void startSshd(String containerId, String instanceId) {
        try {
            // Exit 1 means sshd is absent and there is nothing to start; exit 2 means sshd is
            // there but the client package did not land. Only the first is fatal - see
            // sshdInstallProbeCommand() for why the probe distinguishes them.
            ContainerExec.Result install = execInContainerForResult(containerId, sshdInstallProbeCommand(), 120);
            if (install.exitCode() == SSH_CLIENT_MISSING_EXIT_CODE) {
                LOG.warnv("sshd is available on EC2 instance {0} but the OpenSSH client package is not:"
                        + " scp is missing, so provisioners that upload files over scp will fail: {1}",
                        instanceId, install.summary());
            } else if (install.exitCode() != 0) {
                LOG.warnv("Could not install openssh-server for EC2 instance {0}: {1}",
                        instanceId, install.summary());
                return;
            }
            // Generate host keys
            ContainerExec.Result keygen = execInContainerForResult(containerId, new String[]{"ssh-keygen", "-A"}, 10);
            if (keygen.exitCode() != 0) {
                LOG.warnv("Could not generate SSH host keys for EC2 instance {0}: {1}",
                        instanceId, keygen.summary());
                return;
            }
            // Modern OpenSSH refuses to start without its privilege-separation directory, and /run
            // is a fresh tmpfs in most container images, so /run/sshd genuinely isn't there yet.
            // It also refuses one that is group or world-writable, which is what mkdir alone leaves
            // when the exec runs with a umask of 0 (seen with rootless Docker 29.9, whose containerd
            // ran with that umask). chmod rather than mkdir -m, which would not repair a directory
            // an earlier launch created that way.
            ContainerExec.Result mkdir = execInContainerForResult(containerId,
                    new String[]{"sh", "-c", "mkdir -p /run/sshd && chmod 0755 /run/sshd"}, 5);
            if (mkdir.exitCode() != 0) {
                LOG.warnv("Could not create /run/sshd with mode 0755 for EC2 instance {0}: {1}",
                        instanceId, mkdir.summary());
                return;
            }
            // Start sshd without -D so it daemonizes itself and survives this exec session. Since sshd
            // requires execution with an absolute path, several paths are tried until it starts
            for (String sshdPath : ALLOWED_SSHD_PATHS) {
                ContainerExec.Result start = execInContainerForResult(containerId, new String[]{sshdPath}, 5);
                if (start.exitCode() != 0) {
                    LOG.warnv("Could not start sshd using path {0} for EC2 instance {1}: {2}", sshdPath, instanceId, start.summary());
                    continue;
                }
                LOG.infov("Started sshd in EC2 instance {0}", instanceId);
                return;
            }
        } catch (Exception e) {
            LOG.warnv("Could not start sshd in EC2 instance {0}: {1}", instanceId, e.getMessage());
        }
    }

    private void executeUserData(String containerId, String instanceId, String userData, String region) {
        String logGroup = "/aws/ec2/" + instanceId;
        String logStream = logStreamer != null ? logStreamer.generateLogStreamName("user-data") : null;

        Consumer<String> lineConsumer = line -> {
            if (logStreamer != null && logGroup != null && logStream != null && region != null) {
                logStreamer.streamToCloudWatchLogs(logGroup, logStream, region, line);
            }
        };

        UserDataPipeline.executeUserData(
                dockerClient, lifecycleManager.getStreamingDockerClient(), containerId, "EC2 instance " + instanceId,
                userData, userDataExecutionTimeout, lineConsumer, activeUserDataCallbacks,
                UserDataPipeline.CLOUD_INIT_OUTPUT_LOG_PATH);
    }

    private void closeActiveUserDataCallbacks() {
        activeUserDataCallbacks.forEach(callback -> closeUserDataCallback(callback, "active UserData"));
    }

    private void closeUserDataCallback(ResultCallback<Frame> callback, String context) {
        try {
            callback.close();
        } catch (IOException e) {
            LOG.warnv("Could not close Docker UserData callback for {0}: {1}", context, e.getMessage());
        }
    }

    static List<String> userDataShellScripts(String userData) {
        return UserDataPipeline.extractShellScripts(userData);
    }

    static String decodeUserDataPayload(String userData) {
        return UserDataPipeline.decodeUserDataPayload(userData);
    }

    static String[] userDataExecutionCommand() {
        return UserDataPipeline.executionCommand(UserDataPipeline.CLOUD_INIT_OUTPUT_LOG_PATH);
    }

    /**
     * The install-and-verify probe {@link #startSshd} execs in the guest. Extracted so tests can
     * assert against the string production actually issues rather than against a copy of it.
     *
     * <p>Installs openssh-server if absent. The trailing "command -v" checks make the script's own
     * exit code the source of truth for whether sshd is actually available afterward - without
     * them, a shell if/elif chain with no matching branch (no dnf/yum/apt-get/apk found) or whose
     * install command itself failed (e.g. no network yet, apt lock held) still exits 0 by bash
     * convention, so every later step in startSshd would silently no-op against a daemon that was
     * never installed while still logging success.
     *
     * <p>The client package is installed alongside the server because provisioning tools need scp
     * <em>on the instance</em>: Packer's default file transfer for a shell provisioner uploads the
     * script with scp, and real AMIs carry it. Installing only openssh-server leaves sftp-server
     * present but /usr/bin/scp absent, so the upload fails with "SCP failed to start. This usually
     * means that SCP is not properly installed on the remote system." The guard tests for scp too:
     * keying it on sshd alone would skip the install entirely on an image that already has the
     * server but no client. Package names differ - openssh-clients on rpm distributions,
     * openssh-client on Debian; apk's openssh already contains both.
     *
     * <p>The two failures are not equally fatal, so the script separates them: exit 1 means no sshd
     * and there is nothing to start, while exit 2 means sshd is there but the client package did
     * not land. A guest that can serve SSH but cannot scp is still worth starting - it just cannot
     * run a Packer shell provisioner - so that case warns and continues rather than leaving the
     * instance unreachable. Checking only sshd at the end would report that state as outright
     * success, which is the silent failure this probe exists to prevent.
     */
    static String[] sshdInstallProbeCommand() {
        return new String[]{"sh", "-c",
            // dnf and yum are Python programs: an image's PYTHONHOME or LD_LIBRARY_PATH made them
            // fail to start, so sshd was never installed.
            Ec2MetadataProxy.CLEAR_APPLICATION_PATHS + ";" +
            "if ! command -v sshd >/dev/null 2>&1 || ! command -v scp >/dev/null 2>&1; then" +
                    "  if command -v dnf >/dev/null 2>&1; then dnf install -y openssh-server openssh-clients >/dev/null 2>&1;" +
                    // yum is probed after dnf, and the order is load-bearing: Amazon Linux
                    // 2023 and modern Fedora/RHEL ship both, and there dnf is the supported
                    // front end while yum is only a compatibility shim over it. Amazon Linux
                    // 2 -- reached by explicitly requesting ami-amazonlinux2, not the default
                    // image -- ships only yum, so without this branch the chain falls through
                    // and sshd is never installed.
                    "  elif command -v yum >/dev/null 2>&1; then yum install -y openssh-server openssh-clients >/dev/null 2>&1;" +
                    "  elif command -v apt-get >/dev/null 2>&1; then DEBIAN_FRONTEND=noninteractive apt-get install -y openssh-server openssh-client >/dev/null 2>&1;" +
                    "  elif command -v apk >/dev/null 2>&1; then apk add --no-cache openssh >/dev/null 2>&1;" +
                    "  fi;" +
                    "fi;" +
                    "command -v sshd >/dev/null 2>&1 || exit 1;" +
                    "command -v scp >/dev/null 2>&1 || exit 2"};
    }

    static String[] metadataProxyInstallCommand() {
        return Ec2MetadataProxy.installEc2Command();
    }

    static String[] metadataProxyStartCommand(String flociHost, int imdsPort) {
        return Ec2MetadataProxy.startEc2Command(flociHost, imdsPort);
    }

    static String[] metadataRelayInstallCommand() {
        return Ec2MetadataProxy.installRelayCommand();
    }

    static String[] metadataRelayStartCommand(String flociHost, int imdsPort, boolean redirected) {
        return Ec2MetadataProxy.startRelayCommand(flociHost, imdsPort, redirected);
    }


    static List<String> localAwsEnvironment(String region, String serviceEndpoint) {
        return localAwsEnvironment(region, serviceEndpoint, false);
    }

    static List<String> localAwsEnvironment(String region, String serviceEndpoint, String imdsEndpoint) {
        return localAwsEnvironment(region, serviceEndpoint, imdsEndpoint, false);
    }

    static List<String> localAwsEnvironment(String region, String serviceEndpoint, String imdsEndpoint,
                                            boolean hasInstanceProfile) {
        return localAwsEnvironment(region, serviceEndpoint, hasInstanceProfile);
    }

    static List<String> localAwsEnvironment(String region, String serviceEndpoint, boolean hasInstanceProfile) {
        return localAwsEnvironment(region, serviceEndpoint, hasInstanceProfile, false);
    }

    /**
     * The instance's AWS environment. An instance without an instance profile gets Floci's placeholder keys, or with
     * IAM enforcement on no keys, so its SDK reaches the instance metadata, which has no role credentials for it.
     */
    static List<String> localAwsEnvironment(String region, String serviceEndpoint, boolean hasInstanceProfile,
                                            boolean iamEnforced) {
        List<String> environment = new ArrayList<>(List.of(
                "AWS_EC2_METADATA_SERVICE_ENDPOINT=http://169.254.169.254",
                "AWS_ENDPOINT_URL=" + serviceEndpoint,
                "AWS_DEFAULT_REGION=" + region,
                "AWS_REGION=" + region));
        if (!hasInstanceProfile) {
            // Floci answers its instance metadata, so it is not kept from asking for it.
            environment.addAll(LaunchedContainerAwsEnv.placeholderCredentials(iamEnforced, true,
                    "test-session-token"));
        }
        return environment;
    }

    static String summarizeUserDataOutput(UserDataPipeline.BoundedOutput output) {
        return UserDataPipeline.summarizeUserDataOutput(output);
    }

    static class BoundedOutput extends UserDataPipeline.BoundedOutput {
        BoundedOutput(int capacity) {
            super(capacity);
        }
    }

    private void prepareMetadataNamespace(String helperId, Instance instance, String flociHost, int imdsPort) {
        boolean enabled = instance.getMetadataOptions() == null
                || !"disabled".equals(instance.getMetadataOptions().getHttpEndpoint());
        ContainerExec.Result result = execInContainerForResult(helperId,
                Ec2MetadataProxy.ec2RoutingCommand(flociHost, imdsPort, enabled), 30);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot prepare EC2 metadata routing: " + result.summary());
        }
    }

    /**
     * Has the guest's own host name and its private DNS name lead to its private address, as on EC2. The guest shares
     * the hosts file of its network helper, and Docker names the helper's address on the bridge first there. A program
     * that tells its peers the address of its own name gave them one they can reach only past the security groups.
     */
    private void nameOwnAddress(String helperId, Instance instance, String privateAddress) {
        ContainerExec.Result result = execInContainerForResult(helperId,
                ownNameCommand(privateAddress, instance.getPrivateDnsName(), "/etc/hosts"), 30);
        if (result.exitCode() != 0) {
            LOG.warnv("The host name of EC2 instance {0} keeps leading to its address on Docker''s bridge: {1}",
                    instance.getInstanceId(), result.summary());
        }
    }

    /** Writes into the file, as Docker mounts it and it cannot be replaced. */
    static String[] ownNameCommand(String privateAddress, String privateDnsName, String hostsFile) {
        String script = String.join("\n",
                "set -eu",
                "name=$(cat /proc/sys/kernel/hostname)",
                // As text: awk reads a container id such as 41e981025755 as a number otherwise.
                "hosts=$(awk -v name=\"$name\" '{ for (i = 2; i <= NF; i++) if ($i \"\" == name \"\") next; print }' "
                        + "\"$3\")",
                "names=${2:+$2 ${2%%.*}}",
                // The host name is the private DNS name already where the helper was created with it.
                "[ \"$name\" = \"$2\" ] || names=\"${names:+$names }$name\"",
                "printf '%s\\n%s\\t%s\\n' \"$hosts\" \"$1\" \"$names\" > \"$3\"");
        return new String[] {"sh", "-c", script, "own-name", privateAddress,
                privateDnsName == null ? "" : privateDnsName, hostsFile};
    }

    /**
     * Has the guest complete a short name with the domain name of its VPC's DHCP options, as an instance on EC2 does
     * with the one its DHCP lease gives. The guest shares the resolver file of its network helper. Without security-group
     * enforcement that file is read-only on an internal network, as other containers there have the same one, and the
     * guest completes no short name.
     */
    private void searchVpcDomain(String helperId, Instance instance) {
        String domain = vpcDomainName.apply(instance);
        if (domain == null || domain.isBlank()) {
            return;
        }
        ContainerExec.Result result = execInContainerForResult(helperId,
                searchDomainCommand(domain, "/etc/resolv.conf"), 30);
        if (result.exitCode() != 0) {
            LOG.infov("EC2 instance {0} does not complete short names with {1}: {2}",
                    instance.getInstanceId(), domain, result.summary());
        }
    }

    /**
     * Docker's {@code ndots:0} goes, as an instance's file has none: with it, some resolvers never complete a name.
     * Written into the file, as Docker mounts it and it cannot be replaced.
     */
    static String[] searchDomainCommand(String domain, String resolverFile) {
        String script = String.join("\n",
                "set -eu",
                "kept=$(sed -e '/^search[[:space:]]/d' -e '/^domain[[:space:]]/d' "
                        + "-e '/^options[[:space:]]/s/[[:space:]]ndots:[0-9]*//' -e '/^options[[:space:]]*$/d' \"$2\")",
                "printf 'search %s\\n%s\\n' \"$1\" \"$kept\" > \"$2\"");
        return new String[] {"sh", "-c", script, "search-domain", domain.strip().replaceAll("\\s+", " "), resolverFile};
    }

    /** The primary interface when guest IPv6 is enabled and it holds an IPv6 address, else null. */
    private InstanceNetworkInterface guestIpv6(Instance instance) {
        if (!config.services().ec2().guestIpv6() || instance.getNetworkInterfaces() == null) {
            return null;
        }
        for (InstanceNetworkInterface eni : instance.getNetworkInterfaces()) {
            if (eni.getDeviceIndex() == 0 && !eni.getIpv6Addresses().isEmpty() && !eni.getVpcIpv6CidrBlocks().isEmpty()) {
                return eni;
            }
        }
        return null;
    }

    /**
     * Puts the primary interface's IPv6 address on the namespace's VPC interface (the one holding its private IPv4),
     * routes the VPC's IPv6 block on it with a default route to the VPC router's link-local fe80:ec2::1, and leaves
     * every other interface without IPv6, so IPv6 leaves the guest only through its VPC.
     */
    private void configureGuestIpv6(String helperId, Instance instance, String region, String vpcNetwork,
                                    String vpcAddress) {
        InstanceNetworkInterface eni = guestIpv6(instance);
        if (eni == null) {
            return;
        }
        ipv6Router.join(region, instance.getSubnetId(), vpcNetwork, eni.getVpcIpv6CidrBlocks().get(0));
        ContainerExec.Result result = execInContainerForResult(helperId,
                guestIpv6Command(vpcAddress, eni.getIpv6Addresses().get(0), eni.getVpcIpv6CidrBlocks().get(0)), 30);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Cannot configure guest IPv6 for " + instance.getInstanceId() + ": "
                    + result.summary());
        }
        LOG.infov("Configured IPv6 {0} for EC2 instance {1}", eni.getIpv6Addresses().get(0), instance.getInstanceId());
    }

    /** Lets guests with IPv6 reach a load balancer's node; see {@link Ec2Ipv6VpcRouter#serve}. */
    boolean serveIpv6Frontend(String region, String subnetId, String network, String helper, String privateAddress,
                              String ipv6Address) {
        return ipv6Router.serve(region, subnetId, network, helper, privateAddress, ipv6Address);
    }

    void withdrawIpv6Frontend(String helper) {
        ipv6Router.withdraw(helper);
    }

    /**
     * Gives a guest that starts again its IPv6 and its router back: a new Floci starts a router of its own, and a
     * helper that was stopped has lost the address. False when it has none then, as for one launched without IPv6.
     */
    private boolean restoreGuestIpv6(Instance instance, String region, ProtectedNamespace namespace) {
        if (guestIpv6(instance) == null) {
            return false;
        }
        try {
            String network = vpcNetworkManager.networkNameFor(instanceAccount(instance), region, instance.getVpcId())
                    .orElseThrow(() -> new IllegalStateException("No network of " + instance.getVpcId()));
            configureGuestIpv6(namespace.helperId(), instance, region, network, namespace.privateAddress());
            return true;
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "EC2 instance {0} goes on without IPv6", instance.getInstanceId());
            return false;
        }
    }

    static String[] guestIpv6Command(String vpcAddress, String ipv6Address, String vpcIpv6Block) {
        String script = String.join("\n",
                "set -eu",
                "vpc=$(ip -o -4 addr show | awk -v a=\"$1\" '{split($4, p, \"/\"); sub(/@.*/, \"\", $2); if (p[1] == a) print $2}' | head -n1)",
                "[ -n \"$vpc\" ] || { echo \"no interface holds $1\" >&2; exit 3; }",
                "[ \"$(sysctl -n \"net.ipv6.conf.$vpc.disable_ipv6\")\" = 0 ]"
                        + " || { echo \"IPv6 is not enabled on attached interface $vpc\" >&2; exit 4; }",
                // Set up already: nothing to do, and interfaces attached since then keep their addresses.
                "if [ -n \"$(ip -6 -o addr show dev \"$vpc\" to \"$2/128\")\" ]"
                        + " && ip -6 route show default dev \"$vpc\" | grep -q 'via fe80:ec2::1 '; then exit 0; fi",
                "for dev in $(ls /sys/class/net); do",
                "  [ \"$dev\" = lo ] && continue",
                "  [ \"$dev\" = \"$vpc\" ] && continue",
                "  ip link set dev \"$dev\" addrgenmode none 2>/dev/null || true",
                "  ip -6 addr flush dev \"$dev\" scope global 2>/dev/null || true",
                "  ip -6 addr flush dev \"$dev\" scope link 2>/dev/null || true",
                "done",
                "ip -6 addr replace \"$2/64\" dev \"$vpc\" nodad",
                "ip -6 route replace \"$3\" dev \"$vpc\"",
                "ip -6 route replace default via fe80:ec2::1 dev \"$vpc\"",
                // As on EC2's Linux AMIs, where ::1 is localhost6.
                SecurityGroupFirewallManager.LOCALHOST_ON_IPV4
                        + " || echo 'cannot keep localhost on 127.0.0.1 in /etc/hosts' >&2");
        return new String[] {"sh", "-c", script, "guest-ipv6", vpcAddress, ipv6Address, vpcIpv6Block};
    }

    private void configureLinkLocalMetadataEndpoint(String containerId, Instance instance, String flociHost, int imdsPort,
                                                    boolean protectedNamespace) {
        configureLinkLocalMetadataEndpoint(containerId, instance, flociHost, imdsPort, protectedNamespace, () -> true);
    }

    private void configureLinkLocalMetadataEndpoint(String containerId, Instance instance, String flociHost, int imdsPort,
                                                    boolean protectedNamespace, BooleanSupplier stillWanted) {
        if (!stillWanted.getAsBoolean()) {
            return;
        }
        if (!protectedNamespace && !runsPrivileged(containerId)) {
            configureUnprivilegedMetadataEndpoint(containerId, instance, flociHost, imdsPort, stillWanted);
            return;
        }
        String[] installCommand = protectedNamespace
                ? Ec2MetadataProxy.ec2NamespaceInstallCommand() : metadataProxyInstallCommand();
        ContainerExec.Result install = execInContainerForResult(containerId, installCommand, 180);
        if (install.exitCode() != 0) {
            throw new IllegalStateException("Cannot prepare EC2 metadata dependencies: " + install.summary());
        }

        if (!stillWanted.getAsBoolean()) {
            return;
        }
        boolean enabled = instance.getMetadataOptions() == null
                || !"disabled".equals(instance.getMetadataOptions().getHttpEndpoint());
        String[] startCommand = protectedNamespace
                ? Ec2MetadataProxy.ec2NamespaceStartCommand(flociHost, imdsPort, enabled)
                : Ec2MetadataProxy.startEc2Command(flociHost, imdsPort, enabled);
        ContainerExec.Result start = execInContainerForResult(containerId, startCommand, 30);
        if (start.exitCode() != 0) {
            throw new IllegalStateException("Cannot prepare EC2 metadata routing: " + start.summary());
        }

        LOG.infov("Configured link-local IMDS endpoint for EC2 instance {0}", instance.getInstanceId());
    }

    private void configureUnprivilegedMetadataEndpoint(String containerId, Instance instance, String flociHost,
                                                        int imdsPort, BooleanSupplier stillWanted) {
        if (!stillWanted.getAsBoolean()) {
            return;
        }
        if (firewallManager == null) {
            throw new IllegalStateException("No network helper can prepare the EC2 metadata endpoint");
        }
        boolean enabled = instance.getMetadataOptions() == null
                || !"disabled".equals(instance.getMetadataOptions().getHttpEndpoint());
        String[] command = Ec2MetadataProxy.ec2RoutingCommand(flociHost, imdsPort, enabled);
        ContainerExec.Result routed = firewallManager.runInNamespace(containerId, command[2], 60);
        if (routed.exitCode() != 0) {
            throw new IllegalStateException("Cannot prepare unprivileged EC2 metadata routing: " + routed.summary());
        }
    }

    private boolean runsPrivileged(String containerId) {
        try {
            HostConfig host = dockerClient.inspectContainerCmd(containerId).exec().getHostConfig();
            return host != null && Boolean.TRUE.equals(host.getPrivileged());
        } catch (RuntimeException failure) {
            LOG.debugv("Could not inspect privilege of EC2 container {0}: {1}", containerId, failure.getMessage());
            return false;
        }
    }

    /**
     * Whether {@code containerId} boots a guest VM, by the label Floci gives every guest VM container. Its processes are
     * the guest's emulator, so a command meant for the instance's operating system run there would answer from the wrong
     * kernel: callers refuse it, or route it to the guest's own agent. A container that is gone boots nothing; any other
     * failure to read it is the caller's, as its command would have failed too.
     */
    public boolean isGuestVmContainer(String containerId) {
        return isGuestVmContainer(dockerClient, containerId);
    }

    /** As {@link #isGuestVmContainer(String)}, through {@code dockerClient}, for the other owners of instance containers. */
    static boolean isGuestVmContainer(DockerClient dockerClient, String containerId) {
        if (containerId == null || containerId.isBlank()) {
            return false;
        }
        try {
            InspectContainerCmd command = dockerClient.inspectContainerCmd(containerId);
            InspectContainerResponse inspect = command == null ? null : command.exec();
            Map<String, String> labels = inspect == null || inspect.getConfig() == null
                    ? null : inspect.getConfig().getLabels();
            return labels != null && "true".equals(labels.get(GUEST_VM_LABEL));
        } catch (NotFoundException gone) {
            return false;
        }
    }

    private void execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        execInContainerForResult(containerId, cmd, timeoutSeconds);
    }

    private ContainerExec.Result execInContainerForResult(String containerId, String[] cmd, int timeoutSeconds) {
        BoundedOutput output = new BoundedOutput(UserDataPipeline.MAX_EXEC_OUTPUT_BYTES);
        ContainerExec.Result result;
        try {
            result = ContainerExec.run(dockerClient, containerId, cmd, timeoutSeconds, output, output);
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e;
            }
            return new ContainerExec.Result(-1, "", Objects.requireNonNullElse(e.getMessage(), e.toString()), false);
        }
        if (result.timedOut()) {
            return result;
        }
        return new ContainerExec.Result(result.exitCode(), summarizeUserDataOutput(output), "", false);
    }

    private String getContainerBridgeIp(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            if (inspect.getNetworkSettings() != null) {
                Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
                if (networks != null) {
                    Optional<String> preferredIp = preferredMetadataSourceIp(networks);
                    if (preferredIp.isPresent()) {
                        return preferredIp.get();
                    }
                }
                String ip = inspect.getNetworkSettings().getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
        } catch (Exception e) {
            LOG.warnv("Could not inspect container {0} for bridge IP: {1}", containerId, e.getMessage());
        }
        return null;
    }

    private String waitForContainerBridgeIp(String containerId, String instanceId) throws InterruptedException {
        return waitForContainerBridgeIp(containerId, instanceId, null);
    }

    private String waitForContainerBridgeIp(String containerId, String instanceId, Instance instance)
            throws InterruptedException {
        for (int i = 0; i < CONTAINER_BRIDGE_IP_ATTEMPTS; i++) {
            if (instance != null && isLaunchCancelled(instance)) {
                return null;
            }
            String containerIp = getContainerBridgeIp(containerId);
            if (containerIp != null && !containerIp.isBlank()) {
                return containerIp;
            }
            pause.pause(CONTAINER_BRIDGE_IP_POLL_MILLIS);
        }
        LOG.warnv("Timed out waiting for EC2 instance {0} container {1} bridge IP", instanceId, containerId);
        return null;
    }

    static Optional<String> preferredMetadataSourceIp(Map<String, ContainerNetwork> networks) {
        return Ec2MetadataProxy.preferredMetadataSourceIp(networks);
    }

    /**
     * The instance's SSH host public keys, read from its running container. AWS prints these to
     * the console log at first boot (cloud-init's "SSH HOST KEY KEYS" block), which is how a
     * client verifies the host it connects to.
     */
    /**
     * The last {@link #CONSOLE_OUTPUT_MAX_BYTES} of a guest VM's serial console: its container's standard output, where
     * its launcher sends the guest's serial port; the launcher's own messages go to standard error and are left out.
     */
    public String readGuestConsole(String containerId) {
        return readConsole(dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(false), containerId,
                frame -> frame.getStreamType() == StreamType.STDOUT);
    }

    /** The last {@link #CONSOLE_OUTPUT_MAX_BYTES} that the container of an instance that is no guest VM has written. */
    public String readConsole(String containerId) {
        return readConsole(dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true)
                .withTail(CONSOLE_OUTPUT_MAX_LINES), containerId, frame -> true);
    }

    private static String readConsole(LogContainerCmd log, String containerId, Predicate<Frame> shown) {
        ConsoleTail tail = new ConsoleTail(CONSOLE_OUTPUT_MAX_BYTES);
        try (ResultCallback.Adapter<Frame> callback = log.withTimestamps(false).withFollowStream(false)
                .exec(new ResultCallback.Adapter<>() {
                    @Override
                    public void onNext(Frame frame) {
                        if (shown.test(frame)) {
                            tail.append(frame.getPayload());
                        }
                    }
                })) {
            if (!callback.awaitCompletion(15, TimeUnit.SECONDS)) {
                LOG.debugv("Reading the console of container {0} timed out; returning what was read", containerId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            LOG.debugv("Could not close the console reader of container {0}: {1}", containerId, e.getMessage());
        }
        return tail.text();
    }

    /** The last {@code limit} bytes of a stream, kept as it arrives. */
    static final class ConsoleTail {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        ConsoleTail(int limit) {
            this.limit = limit;
        }

        synchronized void append(byte[] payload) {
            if (payload == null) {
                return;
            }
            bytes.writeBytes(payload);
            if (bytes.size() > 2 * limit) {
                byte[] kept = Arrays.copyOfRange(bytes.toByteArray(), bytes.size() - limit, bytes.size());
                bytes.reset();
                bytes.writeBytes(kept);
            }
        }

        synchronized String text() {
            byte[] all = bytes.toByteArray();
            int from = Math.max(0, all.length - limit);
            return new String(all, from, all.length - from, StandardCharsets.UTF_8);
        }
    }

    public String readSshHostKeys(String containerId) {
        if (isGuestVmContainer(containerId)) {
            // The keys are the guest's, in its own disk; the emulator's container has none of them.
            return "";
        }
        String[] cmd = {"sh", "-c", "for f in /etc/ssh/ssh_host_*_key.pub; do [ -f \"$f\" ] && cat \"$f\"; done"};
        // The files are the guest's to write, so capture no more than real host keys can take.
        UserDataPipeline.BoundedOutput stdout = new UserDataPipeline.BoundedOutput(SSH_HOST_KEYS_MAX_BYTES);
        UserDataPipeline.BoundedOutput stderr = new UserDataPipeline.BoundedOutput(SSH_HOST_KEYS_STDERR_BYTES);
        ContainerExec.Result result = ContainerExec.run(dockerClient, containerId, cmd, 15, stdout, stderr);
        if (result.exitCode() != 0) {
            return "";
        }
        if (stdout.truncated()) {
            LOG.warnv("Ignoring SSH host keys of container {0}: {1} bytes exceed the {2}-byte limit",
                    containerId, stdout.totalBytes(), SSH_HOST_KEYS_MAX_BYTES);
            return "";
        }
        return new String(stdout.toByteArray(), StandardCharsets.UTF_8);
    }

}
