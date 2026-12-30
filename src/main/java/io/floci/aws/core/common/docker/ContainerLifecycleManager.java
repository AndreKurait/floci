package io.floci.aws.core.common.docker;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.DockerObjectAccessor;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Ulimit;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.api.model.VolumeOptions;
import com.github.dockerjava.api.model.WaitContainerCondition;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerRetry;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Manages Docker container lifecycle operations including create, start, stop, and remove.
 * Consolidates common container management patterns used across Floci services.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class ContainerLifecycleManager implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(ContainerLifecycleManager.class);

    /**
     * Label carrying a fresh id per {@code create()} invocation, used to tell this call's own
     * replayed create apart from a genuinely concurrent caller's, see
     * {@link #createWithRecovery}.
     */
    static final String CREATE_ATTEMPT_LABEL = "floci_create_attempt_id";
    static final String EFS_ACCESS_POINT_ROOT_LABEL = "io.floci.efs.access-point-root";
    private static final String EFS_ACCESS_POINT_STATE_VOLUME = "efs-access-point-state";
    private static final Pattern EFS_ACCESS_POINT_GENERATION =
            Pattern.compile("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}");

    // Matches crun/runc's "join keyctl '<id>': Disk quota exceeded" error, which the OCI runtime
    // reports for the kernel session-keyring quota (kernel.keys.maxkeys), not actual disk space.
    // Under high concurrent container counts (podman machine's Fedora CoreOS default is 200 keys
    // per uid) this reads as a disk-space problem and sends operators looking in the wrong place.
    private static final Pattern KEYRING_QUOTA_PATTERN =
            Pattern.compile("join keyctl.*disk quota exceeded", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** Matches 3-4 octal digits (e.g. "0755", "755", "2775"), matching CreationInfo.Permissions. */
    public static final Pattern PERMISSIONS_PATTERN = Pattern.compile("^[0-7]{3,4}$");

    private static final long NANO_CPUS_PER_CPU = 1_000_000_000L;
    private static final String CONTAINER_NETWORK_MODE_PREFIX = "container:";

    private final DockerClient dockerClient;
    /** The subnets Floci's bridge-side listeners admit, which the networks it places containers on register in. */
    DockerNetworkSubnets networkSubnets = DockerNetworkSubnets.PROCESS;
    private final DockerClient streamingDockerClient;
    private final ImageProvider imageProvider;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final long archiveRetryBackoffMillis;
    private final RemovalWait removalWait;
    private final LongSupplier nanoTime;
    private final CreateWait createWait;
    private final ContainerInternalDns internalDns;
    private final GelfLogListener gelfLogListener;
    private final SshDockerEndpoint sshEndpoint;
    private final PublishedPortAddress publishedPortAddress;

    /** Volumes whose shared-ownership root has already been initialised this process (run-once guard). */
    private final ConcurrentHashMap<String, Boolean> initializedSharedVolumes = new ConcurrentHashMap<>();
    private record TrustSeed(String name, Map<String, String> labels) {}
    private static final String TRUST_VOLUME_LABEL = "io.floci.ca-trust-volume";
    private final Set<String> pendingTrustVolumeCleanup = ConcurrentHashMap.newKeySet();
    private final Set<TrustSeed> pendingTrustSeedCleanup = ConcurrentHashMap.newKeySet();

    private final StripedLocks accessPointVolumeLocks = new StripedLocks(64);
    private final Map<String, String> initializedAccessPointVolumes = new ConcurrentHashMap<>();
    /** Whether this process created the volume {@link #removeCreatedAccessPointState} removes. */
    private volatile boolean accessPointStateCreated;

    /** The volumes that a container being created may fill, see {@link #inTurn}. */
    private final KeyedWriteLocks<String> fillingVolumes = new KeyedWriteLocks<>();

    /** Daemon CPU count, resolved on first use. Null until then, so that empty can mean "unknown". */
    private final AtomicReference<Info> daemonCpuInfo = new AtomicReference<>();

    /** Whether the daemon is Docker Desktop, resolved on first use and kept. Null until then. */
    private final AtomicReference<Boolean> dockerDesktop = new AtomicReference<>();

    public ContainerLifecycleManager(DockerClient dockerClient,
                                     DockerClient streamingDockerClient,
                                     ImageProvider imageProvider,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config,
                                     GelfLogListener gelfLogListener,
                                     SshDockerEndpoint sshEndpoint) {
        this(dockerClient, streamingDockerClient, imageProvider, containerDetector, config,
                gelfLogListener, sshEndpoint, PublishedPortAddress.everyInterface());
    }

    @Inject
    public ContainerLifecycleManager(DockerClient dockerClient,
                                     @StreamingDocker DockerClient streamingDockerClient,
                                     ImageProvider imageProvider,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config,
                                     GelfLogListener gelfLogListener,
                                     SshDockerEndpoint sshEndpoint,
                                     PublishedPortAddress publishedPortAddress) {
        this(dockerClient, streamingDockerClient, imageProvider, containerDetector, config,
                RetryingTarCopier.DEFAULT_BACKOFF_MS, WaitContainerResultCallback::awaitCompletion,
                System::nanoTime, TimeUnit.NANOSECONDS::sleep, gelfLogListener, sshEndpoint, publishedPortAddress);
    }

    public ContainerLifecycleManager(DockerClient dockerClient,
                                     DockerClient streamingDockerClient,
                                     ImageProvider imageProvider,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config) {
        this(dockerClient, streamingDockerClient, imageProvider, containerDetector, config,
                GelfLogListener.disabled(), SshDockerEndpoint.none(), PublishedPortAddress.everyInterface());
    }

    public ContainerLifecycleManager(DockerClient dockerClient,
                                     DockerClient streamingDockerClient,
                                     ImageProvider imageProvider,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config,
                                     GelfLogListener gelfLogListener) {
        this(dockerClient, streamingDockerClient, imageProvider, containerDetector, config,
                gelfLogListener, SshDockerEndpoint.none());
    }

    public ContainerLifecycleManager(DockerClient dockerClient,
                                     ImageProvider imageProvider,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config) {
        this(dockerClient, dockerClient, imageProvider, containerDetector, config, GelfLogListener.disabled());
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              GelfLogListener gelfLogListener) {
        this(dockerClient, dockerClient, imageProvider, containerDetector, config, gelfLogListener);
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              long archiveRetryBackoffMillis) {
        this(dockerClient, imageProvider, containerDetector, config, archiveRetryBackoffMillis,
                WaitContainerResultCallback::awaitCompletion);
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              long archiveRetryBackoffMillis,
                              LongSupplier nanoTime,
                              CreateWait createWait) {
        this(dockerClient, imageProvider, containerDetector, config, archiveRetryBackoffMillis,
                WaitContainerResultCallback::awaitCompletion, nanoTime, createWait);
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              long archiveRetryBackoffMillis,
                              RemovalWait removalWait) {
        this(dockerClient, imageProvider, containerDetector, config, archiveRetryBackoffMillis,
                removalWait, System::nanoTime, TimeUnit.NANOSECONDS::sleep);
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              long archiveRetryBackoffMillis,
                              RemovalWait removalWait,
                              LongSupplier nanoTime,
                              CreateWait createWait) {
        this(dockerClient, dockerClient, imageProvider, containerDetector, config, archiveRetryBackoffMillis,
                removalWait, nanoTime, createWait, GelfLogListener.disabled(), SshDockerEndpoint.none(),
                PublishedPortAddress.everyInterface());
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              GelfLogListener gelfLogListener,
                              PublishedPortAddress publishedPortAddress) {
        this(dockerClient, dockerClient, imageProvider, containerDetector, config,
                RetryingTarCopier.DEFAULT_BACKOFF_MS, WaitContainerResultCallback::awaitCompletion,
                System::nanoTime, TimeUnit.NANOSECONDS::sleep, gelfLogListener,
                SshDockerEndpoint.none(), publishedPortAddress);
    }

    private ContainerLifecycleManager(DockerClient dockerClient,
                                      DockerClient streamingDockerClient,
                                      ImageProvider imageProvider,
                                      ContainerDetector containerDetector,
                                      EmulatorConfig config,
                                      long archiveRetryBackoffMillis,
                                      RemovalWait removalWait,
                                      LongSupplier nanoTime,
                                      CreateWait createWait,
                                      GelfLogListener gelfLogListener,
                                      SshDockerEndpoint sshEndpoint,
                                      PublishedPortAddress publishedPortAddress) {
        this.gelfLogListener = gelfLogListener;
        this.sshEndpoint = sshEndpoint;
        this.publishedPortAddress = publishedPortAddress;
        this.dockerClient = dockerClient;
        this.streamingDockerClient = streamingDockerClient;
        this.imageProvider = imageProvider;
        this.containerDetector = containerDetector;
        this.config = config;
        this.archiveRetryBackoffMillis = archiveRetryBackoffMillis;
        this.removalWait = removalWait;
        this.nanoTime = nanoTime;
        this.createWait = createWait;
        this.internalDns = new ContainerInternalDns(dockerClient, config, archiveRetryBackoffMillis);
    }

    // A container created in the log-driver mode dials the listener as it starts, a stopped one adopted
    // after a restart of Floci included, and the start fails when nothing listens there.
    private void startLogListener() {
        if (!gelfLogListener.enabled()) {
            return;
        }
        try {
            gelfLogListener.ensureStarted();
        } catch (IllegalStateException e) {
            LOG.warnv("{0}: a container that sends its log there will not start: {1}", e.getMessage(),
                    e.getCause() == null ? "" : e.getCause().getMessage());
        }
    }

    /** Pause between creation checks; tests advance the monotonic clock instead of sleeping. */
    @FunctionalInterface
    interface CreateWait {
        void sleep(long nanos) throws InterruptedException;
    }

    /**
     * The bounded wait for a removal the daemon already has in progress. Production blocks on the
     * Docker wait callback for the real duration; a test ends the wait from a timeline it moves.
     */
    @FunctionalInterface
    interface RemovalWait {
        /** Whether the wait completed within the timeout. */
        boolean await(WaitContainerResultCallback callback, long timeout, TimeUnit unit) throws InterruptedException;
    }

    @Override
    public int teardownOrder() {
        return 100;
    }

    @Override
    public void stopManagedContainers() {
        removeNeverStartedContainers();
        internalDns.removeUnusedVolumes();
    }

    /**
     * Removes the volume that records which access points' roots are initialized. Nothing else would, as it has no label
     * to be found by. One that was there before is kept: another Floci on the same daemon may use it.
     */
    public void removeCreatedAccessPointState() {
        if (accessPointStateCreated) {
            accessPointStateCreated = !removeVolume(
                    ContainerStorageHelper.dockerName(config, EFS_ACCESS_POINT_STATE_VOLUME));
        }
    }

    /**
     * Removes the containers this Floci created and never started. Runs after every service's own teardown (this
     * manager's order comes behind theirs), so no launch is still creating one: a container in the {@code created}
     * state can never run again, and a launch interrupted between Docker creating it and the caller learning its id
     * leaves one that no service holds a handle for. Only a container Docker reports as {@code created}, carrying
     * Floci's label and this deployment's owner, goes; any other state belongs to the service that keeps it.
     */
    void removeNeverStartedContainers() {
        List<Container> created;
        try {
            created = dockerClient.listContainersCmd().withShowAll(true).withStatusFilter(List.of("created")).exec();
        } catch (Exception e) {
            LOG.warnv("Could not list the containers never started: {0}", e.getMessage());
            return;
        }
        for (Container container : created) {
            Map<String, String> labels = container.getLabels();
            if (labels == null || !"true".equals(labels.get("floci"))
                    || !FlociOwnership.owns(config, labels)) {
                continue;
            }
            try {
                uninterrupted(() -> dockerClient.removeContainerCmd(container.getId()).withForce(true)
                        .withRemoveVolumes(true).exec());
                LOG.infov("Removed container {0}, which was created and never started", container.getId());
            } catch (NotFoundException gone) {
                // Removed meanwhile.
            } catch (Exception e) {
                LOG.warnv("Could not remove container {0}, created and never started: {1}", container.getId(),
                        e.getMessage());
            }
        }
    }

    /**
     * Runs a Docker call with the thread's interrupt flag cleared and restored after. A launch cancelled at shutdown
     * is interrupted, and an interrupted thread's next Docker call fails at once with {@code InterruptedIOException},
     * so the cleanup of the container it had just created would otherwise fail the same way and leave it behind.
     */
    static void uninterrupted(Runnable call) {
        boolean interrupted = Thread.interrupted();
        try {
            call.run();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Creates and immediately starts a container. Delegates to
     * {@link #create} and {@link #startCreated}. Suitable when no
     * filesystem modifications are needed between creation and start.
     *
     * @param spec the container specification
     * @return information about the created container including resolved endpoints and published ports
     */
    public ContainerInfo createAndStart(ContainerSpec spec) {
        return createAndStart(spec, false);
    }

    /**
     * Creates and starts a container whose image a registry credential source authorizes the pull of, resolved after
     * the pull is admitted and again before every attempt; the caller owns the source and ends its leases. With none
     * this is {@link #createAndStart(ContainerSpec)}.
     */
    public ContainerInfo createAndStartWithCredentials(ContainerSpec spec, Supplier<AuthConfig> credentials) {
        if (credentials == null) {
            return createAndStart(spec);
        }
        String resolvedImage = imageProvider.ensureImageExistsWithCredentials(spec.image(), null, credentials);
        return createAndStart(spec, resolvedImage, null, false, null);
    }

    /**
     * Creates and starts a container for a specific Docker platform.
     *
     * @param platform Docker platform, such as {@code linux/arm64}, or null for the daemon's own
     */
    public ContainerInfo createAndStart(ContainerSpec spec, String platform) {
        return createAndStart(spec, platform, false);
    }

    /**
     * Creates a container, runs {@code beforeStart} against its id, then starts it, for a launch
     * that must put files into the container before the process inside it runs. The container is
     * removed again if the setup or the start fails.
     */
    public ContainerInfo createAndStart(ContainerSpec spec, Consumer<String> beforeStart) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return createAndStart(spec, resolvedImage, null, false, beforeStart);
    }

    /** Starts a disposable container, reclaiming its anonymous volumes if startup fails. */
    public ContainerInfo createAndStartEphemeral(ContainerSpec spec) {
        return createAndStart(spec, null, true, containerId -> { });
    }

    /**
     * Starts a disposable container for a specific Docker platform, reclaiming its anonymous
     * volumes if startup fails.
     *
     * @param platform Docker platform, such as {@code linux/amd64}, or null for the daemon's own
     */
    public ContainerInfo createAndStartEphemeral(ContainerSpec spec, String platform) {
        return createAndStart(spec, platform, true, containerId -> { });
    }

    /**
     * {@link #createAndStartEphemeral(ContainerSpec, String)} that runs {@code beforeStart} on the
     * created container before it starts, e.g. to join it to additional networks. A failure there
     * removes the container as a failed start does.
     */
    public ContainerInfo createAndStartEphemeral(ContainerSpec spec, String platform,
                                                 Consumer<String> beforeStart) {
        return createAndStart(spec, platform, true, beforeStart);
    }

    private ContainerInfo createAndStart(ContainerSpec spec, boolean removeAnonymousVolumes) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return createAndStart(spec, resolvedImage, null, removeAnonymousVolumes, null);
    }

    private ContainerInfo createAndStart(ContainerSpec spec, String platform, boolean removeAnonymousVolumes) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image(), platform);
        return createAndStart(spec, resolvedImage, platform, removeAnonymousVolumes, null);
    }

    private ContainerInfo createAndStart(ContainerSpec spec, String platform, boolean removeAnonymousVolumes,
                                         Consumer<String> beforeStart) {
        String resolvedImage = platform == null
                ? imageProvider.ensureImageExists(spec.image())
                : imageProvider.ensureImageExists(spec.image(), platform);
        return createAndStart(spec, resolvedImage, platform, removeAnonymousVolumes, beforeStart);
    }

    private ContainerInfo createAndStart(ContainerSpec spec, String resolvedImage, String platform,
                                         boolean removeAnonymousVolumes, Consumer<String> beforeStart) {
        String containerId = create(spec, resolvedImage, platform, removeAnonymousVolumes);
        try {
            if (beforeStart != null) {
                beforeStart.accept(containerId);
            }
            return withPublishedHostPorts(startCreated(containerId, spec), spec);
        } catch (RuntimeException failure) {
            removeFailedContainer(containerId, failure, removeVolumesOnFailure(spec, removeAnonymousVolumes));
            throw failure;
        }
    }

    private static boolean removeVolumesOnFailure(ContainerSpec spec, boolean removeAnonymousVolumes) {
        return removeAnonymousVolumes || spec.readonlyRootfs();
    }

    private void removeFailedContainer(String containerId, RuntimeException failure, boolean removeAnonymousVolumes) {
        // The failure may be this thread's own interruption, which would fail the cleanup the same way.
        uninterrupted(() -> {
            if (!removeAnonymousVolumes) {
                removeIfExists(containerId);
                return;
            }
            try {
                removeIfExistsStrict(containerId, true);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        });
    }

    /**
     * Resolves the image a container launch is about to run, pulling it as {@code policy} says.
     * A spec built from the returned image id runs exactly that image,
     * whatever a later pull of the same reference moves its tag to.
     *
     * @param platform the Docker platform the container runs, such as {@code linux/amd64}, or null
     *        for the daemon's own
     */
    public LaunchImage resolveImageForLaunch(String image, ImagePullPolicy policy, String platform) {
        return imageProvider.resolveForLaunch(image, policy, platform);
    }

    public LaunchImage resolveImageForLaunch(String image, ImagePullPolicy policy, String platform,
                                             AuthConfig credentials) {
        return imageProvider.resolveForLaunch(image, policy, platform, credentials);
    }

    public LaunchImage resolveImageForLaunchWithCredentials(String image, ImagePullPolicy policy, String platform,
                                                            Supplier<AuthConfig> credentials) {
        return imageProvider.resolveForLaunchWithCredentials(image, policy, platform, credentials);
    }

    /**
     * Creates a container without starting it. Use {@link #startCreated} to
     * start it after any pre-start setup (e.g. copying files into the
     * container filesystem).
     *
     * @param spec the container specification
     * @return the container ID
     */
    public String create(ContainerSpec spec) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return create(spec, resolvedImage, null, false);
    }

    /** Creates a container Docker removes as soon as its process exits. */
    public String createAutoRemoving(ContainerSpec spec) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return create(spec, resolvedImage, null, true, true);
    }

    /**
     * Creates a container for a specific Docker platform.
     *
     * @param spec the container specification
     * @param platform Docker platform, such as {@code linux/arm64}
     * @return the container ID
     */
    public String create(ContainerSpec spec, String platform) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image(), platform);
        return create(spec, resolvedImage, platform);
    }

    public String create(ContainerSpec spec, String platform, AuthConfig credentials) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image(), platform, credentials);
        return create(spec, resolvedImage, platform);
    }

    public String createWithCredentials(ContainerSpec spec, String platform, Supplier<AuthConfig> credentials) {
        String resolvedImage = imageProvider.ensureImageExistsWithCredentials(spec.image(), platform, credentials);
        return create(spec, resolvedImage, platform);
    }

    private String create(ContainerSpec spec, String resolvedImage, String platform) {
        return create(spec, resolvedImage, platform, false);
    }

    private String create(ContainerSpec spec, String resolvedImage, String platform, boolean removeAnonymousVolumes) {
        return create(spec, resolvedImage, platform, removeAnonymousVolumes, false);
    }

    private String create(ContainerSpec spec, String resolvedImage, String platform, boolean removeAnonymousVolumes,
                          boolean autoRemove) {
        // A service's docker-network key names the network, so a backend network is refused here for any other.
        String described = spec.name() != null ? "container " + spec.name() : "a container of image " + spec.image();
        BackendNetworks.requireMayJoin(dockerClient, spec.networkMode(), spec::labels, described);
        for (String network : spec.joinedNetworks()) {
            BackendNetworks.requireMayJoin(dockerClient, network, spec::labels, described);
        }
        String containerId = createWithCaBundle(spec, resolvedImage, platform, removeAnonymousVolumes, autoRemove);
        if (spec.hasNetworkConfiguration()) {
            try {
                attachNetworkBeforeStart(containerId, spec);
            } catch (RuntimeException e) {
                removeFailedContainer(containerId, e, removeVolumesOnFailure(spec, removeAnonymousVolumes));
                throw new IllegalStateException(
                        "Failed to attach pre-start network configuration for container " + containerId, e);
            }
        }
        for (String network : spec.joinedNetworks()) {
            try {
                dockerClient.connectToNetworkCmd().withContainerId(containerId).withNetworkId(network).exec();
            } catch (RuntimeException e) {
                removeFailedContainer(containerId, e, removeVolumesOnFailure(spec, removeAnonymousVolumes));
                throw new IllegalStateException("Could not connect container " + containerId + " to Docker network "
                        + network + ": " + e.getMessage(), e);
            }
        }
        return containerId;
    }

    private String createWithCaBundle(ContainerSpec spec, String resolvedImage, String platform,
                                      boolean removeAnonymousVolumes, boolean autoRemove) {
        LOG.debugv("Creating container from spec: image={0}, name={1}", spec.image(), spec.name());

        // Built once: a dynamic port binding allocates its host port here.
        HostConfig hostConfig = buildHostConfig(spec);
        if (autoRemove) {
            hostConfig.withAutoRemove(true);
        }
        try (ContainerInternalDns.Lease lease = internalDns.configure(spec, resolvedImage, hostConfig)) {
            return createWithCaBundle(spec, resolvedImage, platform, removeAnonymousVolumes, hostConfig);
        }
    }

    private String createWithCaBundle(ContainerSpec spec, String resolvedImage, String platform,
                                     boolean removeAnonymousVolumes, HostConfig hostConfig) {
        Optional<Path> caBundle = ContainerCaBundle.hostPath(config);
        if (caBundle.isEmpty()) {
            return createContainer(spec, resolvedImage, platform, hostConfig, spec.env());
        }
        String volume = spec.readonlyRootfs() ? trustVolumeName(spec.name()) : null;
        String trustDirectory = volume != null ? "/floci-trust-" + UUID.randomUUID() : ContainerCaBundle.CONTAINER_DIR;
        List<String> env = ContainerCaBundle.appendEnv(spec.env(), trustDirectory);
        Path javaTrustStore = null;
        List<String> jvmImageEnv = List.of();
        if (spec.javaTrustStore()) {
            Optional<Path> trustStore = ContainerCaBundle.javaTrustStoreHostPath(config);
            Optional<List<String>> imageEnv = trustStore.isPresent() ? imageEnv(resolvedImage) : Optional.empty();
            if (imageEnv.isPresent()) {
                javaTrustStore = trustStore.get();
                jvmImageEnv = imageEnv.get();
                env = config.tls().javaTrustOverridesCommandLine()
                        ? ContainerCaBundle.appendOverridingJavaTrustEnv(env, jvmImageEnv, trustDirectory)
                        : ContainerCaBundle.appendJavaTrustEnv(env, jvmImageEnv, trustDirectory);
            }
        }
        if (spec.httpsFlociEndpoint() != null && (!spec.javaTrustStore() || javaTrustStore != null)
                && !ContainerCaBundle.namesOwnTrustStore(spec.env(), jvmImageEnv)) {
            env = withHttpsFlociEndpoint(env, spec.httpsFlociEndpoint());
        }
        List<Mount> originalMounts = hostConfig.getMounts();
        if (spec.readonlyRootfs()) {
            // Docker 28 requires a source name for a read-only volume mount. ECS owns its lifetime.
            List<Mount> mounts = originalMounts == null ? new ArrayList<>() : new ArrayList<>(originalMounts);
            Map<String, String> labels = mergedLabels(spec.labels());
            labels.put(TRUST_VOLUME_LABEL, "true");
            mounts.add(new Mount().withType(MountType.VOLUME).withSource(volume).withTarget(trustDirectory).withReadOnly(true)
                    .withVolumeOptions(new VolumeOptions().withNoCopy(true).withLabels(labels)));
            hostConfig.withMounts(mounts);
        }
        String containerId;
        try {
            containerId = createContainer(spec, resolvedImage, platform, hostConfig, env);
        } finally {
            // Even a create whose response was lost may have allocated the named mount.
            if (volume != null) {
                pendingTrustVolumeCleanup.add(volume);
            }
        }
        boolean copied = spec.readonlyRootfs()
                ? populateReadOnlyTrustVolume(spec, containerId, volume, resolvedImage, platform,
                        caBundle.get(), javaTrustStore)
                : copyCaBundle(containerId, caBundle.get(), javaTrustStore);
        if (copied) {
            if (!spec.readonlyRootfs() && spec.labels() != null
                    && "true".equals(spec.labels().get(ContainerCaBundle.SYSTEM_TRUST_LABEL))) {
                installSystemTrust(containerId);
            }
            return containerId;
        }
        // SSL_CERT_FILE and friends replace the image's trust store, and so does JAVA_TOOL_OPTIONS
        // the JVM's, so they must never name a file that is not there. Start over without them: the
        // container keeps its own trust, and the spec's own environment names Floci over http.
        if (removeVolumesOnFailure(spec, removeAnonymousVolumes)) {
            removeIfExistsStrict(containerId, true);
        } else {
            removeWithVolumes(dockerClient, containerId);
        }
        if (volume != null) {
            // The CA-bundle volume this call made for the container, named for a random id: no volume of another owner
            // can hold the name.
            removeVolume(volume);
        }
        hostConfig.withMounts(originalMounts);
        return createContainer(spec, resolvedImage, platform, hostConfig, spec.env());
    }

    /** The private volume owned by a read-only task container, also derivable when recovering its task handle. */
    public static String trustVolumeName(String containerName) {
        return "floci-trust-" + (containerName == null ? UUID.randomUUID()
                : Digests.sha256Hex(containerName));
    }

    // Seed just the target's trust volume through the Docker API. This also works with a remote daemon:
    // neither a host bind path nor a writable task root filesystem is needed. The helper never starts.
    private boolean populateReadOnlyTrustVolume(ContainerSpec spec, String containerId, String volume, String image,
                                                String platform, Path bundle, Path javaTrustStore) {
        try {
            Mount writable = new Mount().withType(MountType.VOLUME).withSource(volume)
                    .withTarget(ContainerCaBundle.CONTAINER_DIR).withVolumeOptions(new VolumeOptions().withNoCopy(true));
            String attempt = UUID.randomUUID().toString();
            String helperName = "floci-trust-seed-" + attempt;
            Map<String, String> labels = mergedLabels(spec.labels());
            labels.put(CREATE_ATTEMPT_LABEL, attempt);
            CreateContainerCmd create = dockerClient.createContainerCmd(image).withName(helperName).withLabels(labels)
                    .withEntrypoint("/unused").withHostConfig(HostConfig.newHostConfig().withNetworkMode("none")
                            .withMounts(List.of(writable)));
            if (platform != null) {
                create.withPlatform(platform);
            }
            String helperId;
            try {
                helperId = createWithRecovery(create, helperName, labels);
            } catch (RuntimeException failure) {
                if (mayHaveCreatedContainer(failure)) {
                    // A delayed response or an unreadable inventory may have exhausted the recovery budget.
                    pendingTrustSeedCleanup.add(new TrustSeed(helperName, labels));
                }
                throw failure;
            }
            try {
                return copyCaBundle(helperId, bundle, javaTrustStore);
            } finally {
                try {
                    removeIfExistsStrict(helperId, true);
                } catch (RuntimeException cleanupFailure) {
                    pendingTrustSeedCleanup.add(new TrustSeed(helperName, labels));
                    LOG.warnv(cleanupFailure, "Will retry removing CA seed helper {0}", helperId);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not prepare the CA volume for read-only container {0}", containerId);
            return false;
        }
    }

    /** Retries seed cleanup after transient daemon errors, including when the task was removed first. */
    public void retryTrustSeedCleanup() {
        for (TrustSeed seed : pendingTrustSeedCleanup) {
            try {
                findByNameStrict(seed.name()).filter(container -> matchesSpec(container, seed.labels()))
                        .ifPresent(container -> removeIfExistsStrict(container.getId(), true));
                pendingTrustSeedCleanup.remove(seed);
            } catch (RuntimeException failure) {
                LOG.debugv(failure, "CA seed cleanup pending for {0}", seed.name());
            }
        }
        Set<String> unused = new HashSet<>(pendingTrustVolumeCleanup);
        if (!unused.isEmpty()) {
            // One inventory for all outstanding volumes, including callers without an ECS task handle.
            // Docker also refuses removal if a mount was attached after the inventory was read.
            ListVolumesResponse inUse = dockerClient.listVolumesCmd().withDanglingFilter(false)
                    .withFilter("label", List.of(TRUST_VOLUME_LABEL + "=true")).exec();
            for (InspectVolumeResponse volume : inUse.getVolumes()) {
                unused.remove(volume.getName());
            }
            // Names this process queued itself for CA-bundle volumes it made, labelled as trust volumes: not another
            // owner's.
            unused.forEach(this::removeVolume);
        }
    }

    /**
     * {@code env} with Floci's own {@code AWS_ENDPOINT_URL} and {@code FLOCI_ENDPOINT} naming {@code httpsEndpoint}
     * where they name the same host and port over http. Floci's entry for each is the first: a launcher puts the
     * workload's own entries after Floci's, and Docker gives the container the last. So a value the workload set
     * itself is kept, even one naming Floci over http.
     */
    static List<String> withHttpsFlociEndpoint(List<String> env, String httpsEndpoint) {
        String httpEndpoint = "http://" + httpsEndpoint.substring("https://".length());
        Set<String> seen = new HashSet<>();
        List<String> upgraded = new ArrayList<>(env.size());
        for (String entry : env) {
            int separator = entry.indexOf('=');
            String key = separator < 0 ? entry : entry.substring(0, separator);
            boolean floci = seen.add(key) && (key.equals("AWS_ENDPOINT_URL") || key.equals("FLOCI_ENDPOINT"));
            upgraded.add(floci && entry.equals(key + "=" + httpEndpoint) ? key + "=" + httpsEndpoint : entry);
        }
        return upgraded;
    }

    private String createContainer(ContainerSpec spec, String resolvedImage, String platform,
                                   HostConfig hostConfig, List<String> env) {
        // Its first datagrams to Floci's bridge-side listeners, its first DNS query among them, need no read of Docker's
        // networks to be admitted.
        for (String network : placementNetworks(spec)) {
            networkSubnets.registerPlacement(dockerClient, network);
        }
        CreateContainerCmd createCmd = dockerClient.createContainerCmd(resolvedImage)
                .withHostConfig(hostConfig);

        if (platform != null && !platform.isBlank()) {
            createCmd.withPlatform(platform);
        }

        if (spec.name() != null) {
            createCmd.withName(spec.name());
        }
        if (spec.user() != null && !spec.user().isBlank()) {
            createCmd.withUser(spec.user());
        }
        if (spec.dnsName() != null) {
            createCmd.withHostName(spec.dnsName()).withAliases(spec.dnsName());
        }
        if (env != null && !env.isEmpty()) {
            createCmd.withEnv(env);
        }
        if (spec.cmd() != null && !spec.cmd().isEmpty()) {
            createCmd.withCmd(spec.cmd());
        }
        if (spec.entrypoint() != null && !spec.entrypoint().isEmpty()) {
            createCmd.withEntrypoint(spec.entrypoint());
        }
        if (spec.linuxOptions().stopSignal() != null) {
            createCmd.withStopSignal(spec.linuxOptions().stopSignal());
        }
        if (spec.workingDir() != null && !spec.workingDir().isBlank()) {
            createCmd.withWorkingDir(spec.workingDir());
        }
        if (spec.healthCheck() != null) {
            createCmd.withHealthcheck(spec.healthCheck());
        }
        // A container sharing a network namespace (host, none, container:<id>) has no endpoint
        // of its own for Docker to expose a port on, and the daemon refuses an exposed port
        // together with container:<id> ("conflicting options: port exposing and the container
        // type network mode"). The spec keeps the ports: resolveEndpoints still answers them
        // through the namespace's owner.
        if (spec.exposedPorts() != null && !spec.exposedPorts().isEmpty() && !spec.sharesNetworkNamespace()) {
            ExposedPort[] exposed = spec.exposedPorts().stream()
                    .map(ExposedPort::tcp)
                    .toArray(ExposedPort[]::new);
            createCmd.withExposedPorts(exposed);
        }
        // A fresh id per create() call, not per spec: two calls can carry identical image, name,
        // and labels (a second, genuinely concurrent caller racing on the same fixed name), and
        // matchesSpec must be able to tell that apart from a replay of THIS call's own create
        // hitting a lost-response conflict, see createWithRecovery.
        String createAttemptId = UUID.randomUUID().toString();
        Map<String, String> labels = mergedLabels(spec.labels());
        labels.put(CREATE_ATTEMPT_LABEL, createAttemptId);
        // Always set, so a label of the image's own is never taken for Floci's.
        labels.putIfAbsent(WorkloadVpcLabel.KEY, WorkloadVpcLabel.UNTOLD);
        createCmd.withLabels(labels);

        String budgetedService = serviceBudget(labels);
        if (budgetedService != null) {
            DockerServiceBudget.reserve(budgetedService, config.docker().serviceMaxContainers().get(budgetedService));
        }
        String containerId;
        try {
            containerId = inTurn(hostConfig, () -> createWithRecovery(createCmd, spec.name(), labels));
            DockerContainerServices.record(containerId, spec.name(), labels);
        } catch (DockerException e) {
            if (ContainerRejectedException.isRejection(e)) {
                throw new ContainerRejectedException(e);
            }
            throw e;
        } finally {
            if (budgetedService != null) {
                DockerServiceBudget.release(budgetedService);
            }
        }
        LOG.infov("Created container {0} (name={1}, not yet started)", containerId, spec.name());
        return containerId;
    }

    /**
     * Runs {@code create} while no other create has a named volume of this one's. As part of a create, Docker copies
     * what the image has at a mount's path into the volume if that is empty. Two creates at once would fill it
     * together, and one fails with "failed to mkdir ...: file exists". Creates that share no volume, or mount it with
     * {@code NoCopy}, don't wait for each other.
     */
    private String inTurn(HostConfig hostConfig, Supplier<String> create) {
        // In one order for all, so that two creates that share several volumes never wait for each other's.
        List<String> volumes = volumesToFill(hostConfig).distinct().sorted().toList();
        int taken = 0;
        try {
            for (String volume : volumes) {
                // Tried first, as acquire refuses an interrupted thread even where it need not wait.
                if (!fillingVolumes.tryAcquire(volume)) {
                    fillingVolumes.acquire(volume);
                }
                taken++;
            }
            return create.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while another container was created on volume "
                    + volumes.get(taken), e);
        } finally {
            volumes.subList(0, taken).forEach(fillingVolumes::release);
        }
    }

    /** The named volumes that Docker copies the image's files into where they are empty. */
    private static Stream<String> volumesToFill(HostConfig hostConfig) {
        Stream<String> mounted = Objects.requireNonNullElse(hostConfig.getMounts(), List.<Mount>of()).stream()
                .filter(mount -> mount.getType() == MountType.VOLUME && mount.getSource() != null)
                .filter(mount -> mount.getVolumeOptions() == null
                        || !Boolean.TRUE.equals(mount.getVolumeOptions().getNoCopy()))
                .map(Mount::getSource);
        // A bind can name a volume in place of a host path, as in a --volume of the configured Docker flags.
        Stream<String> bound = Arrays.stream(hostConfig.getBinds())
                .filter(bind -> !Boolean.TRUE.equals(bind.getNoCopy()))
                .map(Bind::getPath)
                .filter(source -> !source.contains("/") && !source.contains("\\"));
        return Stream.concat(mounted, bound);
    }

    /** The service of a container to create when {@code floci.docker.service-max-containers} gives it a budget. */
    private String serviceBudget(Map<String, String> labels) {
        if (config == null || config.docker() == null) {
            return null;
        }
        Map<String, Integer> budgets = config.docker().serviceMaxContainers();
        if (budgets == null || budgets.isEmpty()) {
            return null;
        }
        String service = ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.SERVICE_LABEL);
        return service != null && budgets.containsKey(service) ? service : null;
    }

    /**
     * Executes the create, recovering its own container after a transient response loss or a replay conflict.
     *
     * <p>{@link RetryingDockerHttpClient} replays {@code POST /containers/create}, it has a
     * {@code bodyBytes} body, no hijacked input, and no {@code /exec} in its path, so it is
     * replayable by that decorator's rules. That replay is what makes this recovery necessary: a
     * create is not idempotent, so if the daemon accepts a named create but the response is lost to
     * a transient socket drop, the replay hits a 409 name conflict instead of the transient error
     * the retry exists to absorb. {@code DockerRetry} correctly classifies that 409 as
     * non-transient and rethrows it immediately, so without this it surfaces as a spurious build
     * failure, and leaks the container the first attempt actually created, untracked.
     *
     * <p>Docker can reserve the name before the original create becomes visible to list or inspect.
     * Successful empty lookups may be retried for one additional configured Docker API timeout,
     * using monotonic elapsed time. Each lookup retains the transport's own timeout and retries;
     * this budget bounds polling, not an already running lookup.
     *
     * <p>A read timeout can lose the original response without a transport replay or a name conflict.
     * Reconcile that uncertain result through the same ownership checks and bounded readbacks.
     * Recovery never issues another create.
     *
     * <p>Recovery only fires for a named spec, and only adopts a candidate whose labels and
     * this exact call's {@link #CREATE_ATTEMPT_LABEL} all match. Image and spec labels alone cannot tell
     * this call's own lost-response replay apart from a second, genuinely concurrent
     * {@code create()} racing on the same fixed name/image/labels, which would otherwise be adopted
     * as if it were this invocation's container.
     */
    private String createWithRecovery(CreateContainerCmd createCmd, String name,
                                      Map<String, String> expectedLabels) {
        try {
            return createCmd.exec().getId();
        } catch (RuntimeException e) {
            if (name == null || !mayHaveCreatedContainer(e)) {
                throw e;
            }
            long started = nanoTime.getAsLong();
            long budget = config.docker().apiTimeout().toNanos();
            int attempt = 0;
            while (!Thread.currentThread().isInterrupted()) {
                if (attempt > 0 && nanoTime.getAsLong() - started >= budget) {
                    break;
                }
                Optional<Container> existing;
                try {
                    existing = findByNameStrict(name);
                } catch (RuntimeException lookupFailure) {
                    // An unreadable inventory is not evidence that creation is still pending. The
                    // stall that lost the create response can make the full list fail while the one
                    // name still inspects, so adopt this call's own container if the name shows it.
                    e.addSuppressed(lookupFailure);
                    Optional<String> own = ownContainerNamed(name, expectedLabels);
                    if (own.isPresent() && !Thread.currentThread().isInterrupted()) {
                        LOG.infov("Create for {0} lost its response and listing containers failed; "
                                + "inspecting the name found this call''s container, adopting {1}",
                                name, own.get());
                        return own.get();
                    }
                    throw e;
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (existing.isPresent()) {
                    if (matchesSpec(existing.get(), expectedLabels)) {
                        LOG.infov("Recovered container {0} after losing the create response for {1}",
                                existing.get().getId(), name);
                        return existing.get().getId();
                    }
                    break;
                }
                long remaining = budget - (nanoTime.getAsLong() - started);
                if (remaining <= 0) {
                    break;
                }
                if (attempt == 0) {
                    LOG.infov("Waiting for container {0} after losing its create response", name);
                }
                attempt++;
                long delay = TimeUnit.MILLISECONDS.toNanos(DockerRetry.backoffDelay(
                        attempt, RetryingDockerHttpClient.BACKOFF_MS, DockerRetry.BACKOFF_CAP_MS));
                try {
                    createWait.sleep(Math.min(remaining, delay));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    e.addSuppressed(interrupted);
                    break;
                }
            }
            throw e;
        }
    }

    private static boolean mayHaveCreatedContainer(RuntimeException failure) {
        if (failure instanceof DockerException response && response.getHttpStatus() > 0) {
            return response instanceof ConflictException;
        }
        return DockerRetry.isTransientIo(failure);
    }

    /**
     * Applies endpoint IPAM while the container is still in CREATED state. docker-java does not
     * expose Docker's {@code NetworkingConfig} on create, but it does expose the equivalent
     * network-connect endpoint, so the container is reconnected before it starts, with the alias
     * of its {@code dnsName} it was created with, which the endpoint it left took with it.
     */
    private void attachNetworkBeforeStart(String containerId, ContainerSpec spec) {
        if (!connectsAfterStart(spec)) {
            dockerClient.disconnectFromNetworkCmd()
                    .withContainerId(containerId)
                    .withNetworkId(spec.networkMode())
                    .exec();
        }
        ContainerNetwork.Ipam ipam = new LinkLocalIpam(spec.linkLocalIps() == null ? List.of() : spec.linkLocalIps());
        if (spec.endpointIpv4Address() != null) {
            ipam.withIpv4Address(spec.endpointIpv4Address());
        }
        ContainerNetwork endpoint = new ContainerNetwork().withIpamConfig(ipam);
        if (spec.dnsName() != null) {
            endpoint.withAliases(spec.dnsName());
        }
        if (spec.hasEndpointSysctls()) {
            DockerObjectAccessor.overrideRawValue(endpoint, "DriverOpts",
                    Map.of(ENDPOINT_SYSCTLS_OPTION, endpointSysctls(spec.linuxOptions().endpointSysctls())));
        }
        dockerClient.connectToNetworkCmd()
                .withContainerId(containerId)
                .withNetworkId(spec.networkMode())
                .withContainerNetwork(endpoint)
                .exec();
    }

    /** Docker's endpoint option for the interface's own sysctls, applied as the interface is created. */
    static final String ENDPOINT_SYSCTLS_OPTION = "com.docker.network.endpoint.sysctls";

    /** Docker's comma-separated {@code name=value} list, in a stable order. */
    static String endpointSysctls(Map<String, String> sysctls) {
        return sysctls.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining(","));
    }

    /**
     * Docker Engine accepts LinkLocalIPs, but docker-java omits the model property. Registered for
     * reflection because Jackson finds the added getter reflectively in a native image.
     */
    @RegisterForReflection
    private static final class LinkLocalIpam extends ContainerNetwork.Ipam {
        private final List<String> linkLocalIps;

        private LinkLocalIpam(List<String> linkLocalIps) {
            this.linkLocalIps = List.copyOf(linkLocalIps);
        }

        @JsonProperty("LinkLocalIPs")
        public List<String> getLinkLocalIps() {
            return linkLocalIps;
        }
    }

    /**
     * Copies the CA bundle into the created, not yet started, container so runtimes that read
     * {@code SSL_CERT_FILE} and friends at init find it, and beside it the Java trust store, when
     * {@code javaTrustStore} is not null, for the JVMs {@code JAVA_TOOL_OPTIONS} points at it. A copy
     * rather than a bind mount because when Floci itself runs in Docker its persistent path is not a
     * host path the daemon can mount. Returns false, after logging why, when a copy failed; an image
     * without {@code /etc} is the expected reason, and the caller then recreates the container
     * without the trust variables.
     */
    private boolean copyCaBundle(String containerId, Path bundle, Path javaTrustStore) {
        try {
            copyIntoContainerDir(containerId, bundle, ContainerCaBundle.FILE_NAME);
            LOG.debugv("Copied the CA bundle into container {0} at {1}", containerId, ContainerCaBundle.CONTAINER_PATH);
            if (javaTrustStore != null) {
                copyIntoContainerDir(containerId, javaTrustStore, ContainerCaBundle.JAVA_TRUST_STORE_FILE_NAME);
            }
            return true;
        } catch (Exception e) {
            LOG.warnv(e, "Could not copy the CA bundle or its Java trust store into container {0}; creating it"
                    + " again without the trust variables, so it keeps its own trust store and will not trust"
                    + " Floci HTTPS: {1}",
                    containerId, e.getMessage());
            return false;
        }
    }

    /** The system CA files common images read, as a directory and the file name in it. */
    private static final List<List<String>> SYSTEM_TRUST_FILES = List.of(
            List.of("/etc/pki/ca-trust/extracted/pem", "tls-ca-bundle.pem"),
            List.of("/etc/ssl/certs", "ca-certificates.crt"));

    /**
     * Replaces the system CA files {@code containerId}'s image has with Floci's CA bundle, which holds the public
     * roots as well, for a client that reads them and neither {@code SSL_CERT_FILE} nor {@code AWS_CA_BUNDLE},
     * such as Fluent Bit. A file whose directory the image lacks, or that a read-only root cannot take, is left
     * alone. Returns how many files were replaced; none when TLS is off.
     */
    public int installSystemTrust(String containerId) {
        Optional<Path> bundle = ContainerCaBundle.hostPath(config);
        if (bundle.isEmpty()) {
            return 0;
        }
        byte[] content;
        try {
            content = Files.readAllBytes(bundle.get());
        } catch (IOException e) {
            LOG.warnv("Cannot read the CA bundle to install it as the system trust of container {0}: {1}",
                    containerId, e.getMessage());
            return 0;
        }
        int installed = 0;
        for (List<String> file : SYSTEM_TRUST_FILES) {
            try {
                byte[] original = readFromContainer(containerId, file.get(0) + "/" + file.get(1));
                if (original == null) {
                    continue;
                }
                if (endsWith(original, content)) {
                    installed++; // in a volume that a container before this one shares
                    continue;
                }
                byte[] combined = appendBundle(original, content);
                RetryingTarCopier.copyBytes(dockerClient, containerId, file.get(0), file.get(1), combined, 0644, 1, 0);
                installed++;
            } catch (RuntimeException e) {
                LOG.debugv("Container {0} has no {1}/{2} to extend: {3}", containerId, file.get(0), file.get(1),
                        e.getMessage());
            }
        }
        return installed;
    }

    /**
     * Appends {@code certificates} to the file of CA certificates {@code name} in {@code directory} of a container,
     * started or not, so what its image trusted it still trusts. Returns false when it has no such file with
     * certificates; a link to another file is not followed, and counts as none.
     */
    public boolean appendToCaFile(String containerId, String directory, String name, byte[] certificates) {
        byte[] original = readFromContainer(containerId, directory + "/" + name);
        if (original == null || original.length == 0) {
            return false;
        }
        RetryingTarCopier.copyBytes(dockerClient, containerId, directory, name, appendBundle(original, certificates),
                0644, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, archiveRetryBackoffMillis);
        return true;
    }

    private static boolean endsWith(byte[] file, byte[] end) {
        return file.length >= end.length
                && Arrays.equals(file, file.length - end.length, file.length, end, 0, end.length);
    }

    /** The image's own file followed by Floci's bundle, so what the image trusted it still trusts. */
    static byte[] appendBundle(byte[] original, byte[] bundle) {
        ByteArrayOutputStream combined = new ByteArrayOutputStream(original.length + bundle.length + 1);
        combined.writeBytes(original);
        if (original.length > 0 && original[original.length - 1] != '\n') {
            combined.write('\n');
        }
        combined.writeBytes(bundle);
        return combined.toByteArray();
    }

    /** The content of a regular file of the container, or null when it has none there. */
    private byte[] readFromContainer(String containerId, String path) {
        try (InputStream stream = dockerClient.copyArchiveFromContainerCmd(containerId, path).exec();
             TarArchiveInputStream tar = new TarArchiveInputStream(stream)) {
            TarArchiveEntry entry = tar.getNextEntry();
            return entry == null || !entry.isFile() ? null : tar.readAllBytes();
        } catch (NotFoundException e) {
            return null;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Copies the CA bundle's Java trust store into {@code containerId} at
     * {@link ContainerCaBundle#JAVA_TRUST_STORE_PATH}, for a container whose JVMs are then pointed at
     * it, as {@link ContainerCaBundle#JAVA_TRUST_SHELL_LINE} does, and whose spec does not ask for it,
     * as {@link ContainerBuilder.Builder#withJavaTrustStore} does. Returns whether it is there: false
     * when TLS is off, the boot wrote no trust store, or the copy failed, which is logged; the JVMs then
     * keep the image's trust store.
     */
    public boolean copyJavaTrustStore(String containerId) {
        Optional<Path> trustStore = ContainerCaBundle.javaTrustStoreHostPath(config);
        if (trustStore.isEmpty()) {
            return false;
        }
        try {
            copyIntoContainerDir(containerId, trustStore.get(), ContainerCaBundle.JAVA_TRUST_STORE_FILE_NAME);
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not copy the Java trust store into container {0}, whose JVMs keep the image''s trust"
                    + " store and will not trust Floci HTTPS: {1}", containerId, e.getMessage());
            return false;
        }
    }

    // Copies a file of the CA bundle's to the container's ContainerCaBundle.CONTAINER_DIR as name, readable by
    // any user, so a non-root USER can read it.
    private void copyIntoContainerDir(String containerId, Path file, String name) throws IOException {
        RetryingTarCopier.copyBytes(dockerClient, containerId, ContainerCaBundle.CONTAINER_DIR, name,
                Files.readAllBytes(file), 0644, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, archiveRetryBackoffMillis);
    }

    /**
     * Confirms a name-conflicting container is the one THIS create() call produced, not a stale or
     * differently-owned container, and not one from a genuinely concurrent create() sharing the same
     * fixed name, image, and spec labels. It must carry every label this call would have applied,
     * including a {@link #CREATE_ATTEMPT_LABEL} equal to this call's {@code createAttemptId}: the
     * one part of the label set a different concurrent call could never coincidentally reproduce,
     * and on its own sufficient proof of ownership.
     *
     * <p>Deliberately does NOT compare the image. Docker reports a container's image as an image
     * ID/digest rather than the tag once that tag has been re-pulled, retagged, or removed, so
     * a tag comparison would reject this call's own container and leak it untracked, the failure
     * this recovery exists to prevent, arising precisely under the daemon churn that makes a lost
     * create response likely. The attempt-id match already excludes every foreign container.
     */
    private static boolean matchesSpec(Container existing, Map<String, String> expectedLabels) {
        return matchesSpec(existing.getLabels(), expectedLabels);
    }

    private static boolean matchesSpec(Map<String, String> actualLabels, Map<String, String> expectedLabels) {
        return actualLabels != null && actualLabels.entrySet().containsAll(expectedLabels.entrySet());
    }

    /**
     * The id of this call's own container under {@code name}, found by inspecting the name itself:
     * one read that the transport replays like any other, so it can still answer when listing every
     * container fails. Empty when the name is absent, foreign or cannot be inspected; an inspect
     * failure is logged rather than suppressed, because the list failure already explains the conflict.
     */
    private Optional<String> ownContainerNamed(String name, Map<String, String> expectedLabels) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(name).exec();
            ContainerConfig containerConfig = inspect.getConfig();
            Map<String, String> labels = containerConfig == null ? null : containerConfig.getLabels();
            return matchesSpec(labels, expectedLabels) ? Optional.ofNullable(inspect.getId()) : Optional.empty();
        } catch (NotFoundException e) {
            return Optional.empty();
        } catch (RuntimeException e) {
            LOG.warnv("Create for {0} could not be reconciled, and inspecting that name failed: {1}",
                    name, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Starts a previously created container and resolves its endpoints.
     *
     * @param containerId the container ID returned by {@link #create}
     * @param spec the original spec (needed for network and endpoint resolution)
     * @return information about the running container including resolved endpoints
     */
    public ContainerInfo startCreated(String containerId, ContainerSpec spec) {
        startContainer(containerId);
        LOG.infov("Started container {0}", containerId);


        if (spec.networkMode() != null && !spec.networkMode().isBlank()
                && connectsAfterStart(spec) && !spec.hasNetworkConfiguration()) {
            try {
                dockerClient.connectToNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(spec.networkMode())
                        .exec();
                LOG.debugv("Connected container {0} to network {1}", containerId, spec.networkMode());
            } catch (NotFoundException e) {
                // Docker answers 404 when the network does not exist, which fails a container that
                // joins at creation, or when the container is already gone. Either way it cannot
                // reach its network, so fail the start instead of leaving it on the default bridge.
                // Docker's message says which of the two was missing.
                throw new IllegalStateException("Could not connect container " + containerId
                        + " to Docker network " + spec.networkMode() + ": " + e.getMessage(), e);
            } catch (Exception e) {
                LOG.warnv("Could not connect container {0} to network {1}: {2}",
                        containerId, spec.networkMode(), e.getMessage());
            }
        }

        return resolveEndpoints(containerId, spec);
    }

    private ContainerInfo withPublishedHostPorts(ContainerInfo info, ContainerSpec spec) {
        if (!spec.publishesPorts()) {
            return info;
        }

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(info.containerId()).exec();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (Integer containerPort : spec.portBindings().keySet()) {
            OptionalInt published = readPublishedHostPort(inspect, containerPort);
            if (published.isPresent()) {
                publishedHostPorts.put(containerPort, published.getAsInt());
            }
        }
        return new ContainerInfo(info.containerId(), info.endpoints(), publishedHostPorts, info.unboundPorts());
    }

    /**
     * Starts {@code containerId}, treating "already running" as success and translating
     * crun/runc's kernel-keyring-quota error into a message that names the actual cause and a fix,
     * instead of the misleading "Disk quota exceeded" the OCI runtime reports. Transient socket
     * blips are retried below this call, at the transport seam
     * ({@link RetryingDockerHttpClient}); no retry may live here, where it would compound backoff
     * on the transport's already-exhausted budget.
     *
     * <p>The 304 handling is what makes the transport's replay safe: when the daemon honoured a
     * start whose response was lost to a broken pipe, the replayed start meets HTTP 304, a
     * successful response at transport level, which docker-java converts to
     * {@link NotModifiedException} above it. That reports the outcome we wanted and is swallowed.
     * Letting it escape would turn a recovered blip into a hard launch failure, the exact bug
     * the retry exists to remove.
     *
     * <p>Not private, so tests can verify a given call site routes through this translation rather
     * than a raw {@code dockerClient.startContainerCmd(...)} call, and so a container that exited
     * can be started again.
     */
    public void startContainer(String containerId) {
        startLogListener();
        try {
            dockerClient.startContainerCmd(containerId).exec();
        } catch (NotModifiedException alreadyRunning) {
            LOG.debugv("Container {0} was already running (304), treating start as done",
                    containerId);
        } catch (DockerException e) {
            String message = e.getMessage();
            if (message != null && KEYRING_QUOTA_PATTERN.matcher(message).find()) {
                throw new IllegalStateException(
                        "Container start failed: the container runtime's kernel session-keyring is "
                                + "out of quota (kernel.keys.maxkeys), not disk space. This is common "
                                + "under many concurrent containers on podman machine's default Fedora "
                                + "CoreOS sysctls (200 keys per uid). Raise the limit in the VM, e.g.: "
                                + "podman machine ssh \"sudo sysctl -w kernel.keys.maxkeys=20000 "
                                + "kernel.keys.maxbytes=2000000\". Original error: " + message, e);
            }
            throw e;
        }
    }

    /**
     * Stops and removes a container, closing any associated log stream.
     *
     * @param containerId the container ID to stop and remove
     * @param logStream optional log stream to close (may be null)
     */
    public void stopAndRemove(String containerId, Closeable logStream) {
        stopAndRemove(containerId, logStream, 5);
    }

    /**
     * Stops and removes a container, closing any associated log stream.
     *
     * @param containerId the container ID to stop and remove
     * @param logStream optional log stream to close (may be null)
     * @param stopTimeoutSeconds seconds to wait for the container to stop cleanly after
     *        SIGTERM before Docker sends SIGKILL. Must be a non-negative integer.
     */
    public void stopAndRemove(String containerId, Closeable logStream, int stopTimeoutSeconds) {
        stopAndRemoveAdmitted(containerId, logStream, stopTimeoutSeconds);
    }

    private void stopAndRemoveAdmitted(String containerId, Closeable logStream, int stopTimeoutSeconds) {
        boolean stoppedOrMissing = stopAdmitted(containerId, stopTimeoutSeconds);
        readLastLogLines(logStream);

        // Force removal is the recovery path when Docker could not stop the container cleanly. It also
        // terminates the follow-log transport, allowing its terminal callback to drain the final tail.
        boolean removedOrMissing = false;
        try {
            removeWithVolumes(dockerClient, containerId);
            removedOrMissing = true;
            LOG.debugv("Removed container {0}", containerId);
        } catch (NotFoundException e) {
            // Already gone
            removedOrMissing = true;
        } catch (Exception e) {
            LOG.warnv("Error removing container {0}: {1}", containerId, e.getMessage());
        }

        if (logStream != null && (stoppedOrMissing || removedOrMissing)) {
            closeLogStreamAfterContainerStop(logStream);
        }
    }

    /**
     * A log read on a timer ({@link ContainerLogStreamer#attachPolled}) has not seen what the container
     * wrote since its last read, and cannot once the container is removed, so read it between the stop
     * and the removal. A follow stream needs nothing: the removal ends it and it drains its own tail.
     */
    private static void readLastLogLines(Closeable logStream) {
        if (logStream instanceof PolledLogHandle polled) {
            polled.drainBeforeRemove();
        }
    }

    /**
     * Reads what a polled log has not seen yet, for a caller that force-removes its container itself
     * instead of going through {@link #stopAndRemove}: once the container is gone its log cannot be read.
     */
    public void readLogBeforeRemoval(Closeable logStream) {
        readLastLogLines(logStream);
    }

    /**
     * Stops a container and leaves it in place, for its output to be read before it is removed: one that
     * had already exited, or is gone, counts as stopped.
     *
     * @param stopTimeoutSeconds seconds to wait for the container to stop cleanly after
     *        SIGTERM before Docker sends SIGKILL. Must be a non-negative integer.
     * @return whether the container is stopped or already missing
     */
    public boolean stop(String containerId, int stopTimeoutSeconds) {
        return stopAdmitted(containerId, stopTimeoutSeconds);
    }

    private boolean stopAdmitted(String containerId, int stopTimeoutSeconds) {
        LOG.infov("Stopping container {0}", containerId);
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(stopTimeoutSeconds).exec();
            return true;
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
            return true;
        } catch (NotModifiedException e) {
            // HTTP 304: the container had already exited, which is the outcome the stop wanted.
            LOG.debugv("Container {0} had already stopped", containerId);
            return true;
        } catch (Exception e) {
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /**
     * Releases lifecycle ownership of a log stream after its container has stopped. Docker's terminal
     * callback normally flushes the final tail; a bounded fallback handles a broken transport.
     */
    public void closeLogStreamAfterContainerStop(Closeable logStream) {
        try {
            logStream.close();
        } catch (Exception e) {
            LOG.debugv("Error closing log stream: {0}", e.getMessage());
        }
    }

    /**
     * Stops and removes a container, failing when Docker cannot confirm removal.
     *
     * <p>Most emulator shutdown paths intentionally use best-effort cleanup through
     * {@link #stopAndRemove(String, Closeable)}. Resource-deletion paths that must retain their
     * persisted record for a retry use this stricter variant instead. The log stream is closed
     * only once the container is gone; when removal fails it is left open for the retry.
     * A concurrent Docker removal is given up to five seconds to finish, followed by an
     * independent absence check before cleanup succeeds.
     */
    public void stopAndRemoveStrict(String containerId, Closeable logStream) {
        stopAndRemoveStrict(containerId, logStream, 5);
    }

    public void stopAndRemoveStrict(String containerId, Closeable logStream, int stopTimeoutSeconds) {
        stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, true);
    }

    /**
     * Stops and removes a container, reporting whether Docker confirmed it gone, for a caller that
     * holds something of the container's, such as a link-local address, that must not be handed on
     * while the container survives. A failure is logged rather than thrown, and the log stream is
     * left open, as {@link #stopAndRemoveStrict(String, Closeable)} leaves it.
     */
    public boolean stopAndConfirmRemoved(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                         boolean removeAnonymousVolumes) {
        try {
            stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, removeAnonymousVolumes);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Container {0} was not confirmed removed: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /** Reports a confirmed stop before removal or log draining can block. */
    public boolean stopAndConfirmRemoved(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                         boolean removeAnonymousVolumes, Runnable onStopped) {
        try {
            stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, removeAnonymousVolumes, onStopped);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Container {0} was not confirmed removed: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /**
     * Removes a container at once, with the anonymous volumes that the {@code VOLUME} lines of its image gave it. They have
     * no name to find them by, so what stays behind here nothing removes later. Docker never takes a named volume along.
     */
    public static void removeWithVolumes(DockerClient docker, String container) {
        RemoveContainerCmd remove = docker.removeContainerCmd(container).withForce(true);
        remove.withRemoveVolumes(true);
        remove.exec();
    }

    /** Strict teardown that can also reclaim the container's anonymous volumes. */
    public void stopAndRemoveStrict(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                     boolean removeAnonymousVolumes) {
        stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, removeAnonymousVolumes, () -> { });
    }

    /** Strict teardown with a notification as soon as the container cannot send more traffic. */
    public void stopAndRemoveStrict(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                    boolean removeAnonymousVolumes, Runnable onStopped) {
        LOG.infov("Stopping container {0}", containerId);

        Exception stopFailure = null;
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(stopTimeoutSeconds).exec();
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
            onStopped.run();
            closeLogStreamIfPresent(logStream);
            return;
        } catch (NotModifiedException e) {
            // HTTP 304: the container had already exited, which is the outcome the stop wanted.
            LOG.debugv("Container {0} had already stopped", containerId);
        } catch (Exception e) {
            stopFailure = e;
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
        }
        if (stopFailure == null) {
            onStopped.run();
        }
        readLastLogLines(logStream);

        try {
            RemoveContainerCmd remove = dockerClient.removeContainerCmd(containerId).withForce(true);
            if (removeAnonymousVolumes) {
                remove.withRemoveVolumes(true);
            }
            remove.exec();
            LOG.debugv("Removed container {0}", containerId);
        } catch (NotFoundException e) {
            // Already gone, so cleanup succeeded.
        } catch (Exception e) {
            // Daemon AutoRemove may finish despite an explicit remove error. Only an
            // authoritative absence permits the caller to retire runtime credentials.
            boolean absent = presenceOf(containerId) == ContainerPresence.ABSENT;
            if (!absent && e instanceof ConflictException) {
                absent = awaitConcurrentRemoval(containerId);
            }
            if (!absent) {
                IllegalStateException cleanupFailure = new IllegalStateException(
                        "Failed to remove container " + containerId, e);
                if (stopFailure != null) {
                    cleanupFailure.addSuppressed(stopFailure);
                }
                // Retain the stream and original failure for the caller's retry.
                throw cleanupFailure;
            }
            LOG.debugv("Container {0} is absent after its removal response failed", containerId);
        }
        if (stopFailure != null) {
            onStopped.run();
        }
        // Closed only once the container is stopped and gone, as in stopAndRemove, so the follower
        // can drain the final tail.
        closeLogStreamIfPresent(logStream);
    }

    private boolean awaitConcurrentRemoval(String containerId) {
        try (WaitContainerResultCallback callback = new WaitContainerResultCallback() {
            @Override
            public void onError(Throwable failure) {
                if (failure instanceof NotFoundException) {
                    // Gone before Docker got the request. docker-java would log that as an error.
                    onComplete();
                } else {
                    super.onError(failure);
                }
            }
        }) {
            dockerClient.waitContainerCmd(containerId).withCondition(WaitContainerCondition.REMOVED).exec(callback);
            removalWait.await(callback, 5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.debugv("Interrupted waiting for container {0} removal", containerId);
            return false;
        } catch (Exception e) {
            // AutoRemove can finish before the wait registers, or the wait transport can fail.
            // In either case, inspect still has to confirm absence before ownership is released.
            LOG.debugv("Could not await container {0} removal: {1}", containerId, e.getMessage());
        }
        return presenceOf(containerId) == ContainerPresence.ABSENT;
    }

    private void closeLogStreamIfPresent(Closeable logStream) {
        if (logStream != null) {
            closeLogStreamAfterContainerStop(logStream);
        }
    }

    /**
     * Creates a named volume if it does not already exist. Idempotent — safe to call on every
     * container start. Labels the volume {@code floci=true} and
     * {@code floci_emulator=floci-aws} (plus {@code floci_namespace} when configured) so both
     * {@code docker volume prune --filter label=floci=true} (all emulators) and
     * {@code --filter label=floci_emulator=floci-aws} (this emulator only) work.
     *
     * <p>Transient socket blips on both daemon calls here, the existence check and the create,
     * are retried at the transport seam ({@link RetryingDockerHttpClient}). The existence guard
     * is what keeps the transport's replay safe: {@code POST /volumes/create} with the same name
     * is itself idempotent, and when the daemon created the volume but the response was lost to
     * a broken pipe, the replayed create finds it already there while later calls see it exists
     * and do nothing, the volume analogue of start treating an HTTP 304 as success.
     */
    public void ensureVolume(String volumeName) {
        ensureVolume(volumeName, ContainerStorageHelper.defaultLabels(config));
    }

    /**
     * Creates a named volume without Floci's cleanup labels. The caller owns its lifecycle.
     * This excludes the volume from a Floci-scoped {@code docker volume prune} and from a
     * testcontainers module reaping a run's labelled child resources through labels injected
     * into {@code floci.docker.extra-labels}.
     *
     * @return whether it was created
     */
    public boolean ensureUnmanagedVolume(String volumeName) {
        if (volumeExists(volumeName)) {
            return false;
        }
        dockerClient.createVolumeCmd()
                .withName(volumeName)
                // An explicit empty map, never mergedLabels: the caller-owned volume
                // carries no Floci label, so no label-based sweep collects it.
                .withLabels(Map.of())
                .exec();
        LOG.debugv("Created unmanaged volume {0}", volumeName);
        return true;
    }

    /** Creates a volume with resource ownership labels for recoverable cleanup. */
    public void ensureVolume(String volumeName, Map<String, String> labels) {
        String namespace = ContainerStorageHelper.resourceNamespace(config);
        if (namespace.isEmpty()) {
            createVolumeIfAbsent(volumeName, labels);
            return;
        }
        Map<String, String> ownedLabels = mergedLabels(labels);
        if (!namespace.equals(ownedLabels.get(FlociLabels.RESOURCE_NAMESPACE))) {
            throw new IllegalArgumentException("Managed volume labels must retain this resource namespace");
        }
        InspectVolumeResponse volume;
        try {
            volume = dockerClient.inspectVolumeCmd(volumeName).exec();
        } catch (NotFoundException missing) {
            dockerClient.createVolumeCmd().withName(volumeName).withLabels(ownedLabels).exec();
            // A concurrent create can return a volume that already existed. Inspect the actual
            // stored ownership before allowing a container to mount it.
            volume = dockerClient.inspectVolumeCmd(volumeName).exec();
        }
        if (volume == null || !volumeName.equals(volume.getName()) || volume.getLabels() == null
                || !namespace.equals(volume.getLabels().get(FlociLabels.RESOURCE_NAMESPACE))) {
            throw new IllegalStateException("Managed volume does not belong to this resource namespace: "
                    + volumeName);
        }
    }
    /**
     * Mounts-ready check of an engine's data volume: a missing one is created with {@code labels}, Floci's own
     * labels and {@link ContainerStorageHelper#OWNER_LABEL}; an existing one is used only when this Floci created
     * it ({@link ContainerStorageHelper#volumeCreatedByThisFloci}). Anything else under the name fails and is
     * kept, so a data volume Floci did not create is never mounted, written to or removed.
     */
    public void ensureOwnedVolume(String volumeName, Map<String, String> labels) {
        Map<String, String> wanted = new LinkedHashMap<>(labels == null ? Map.of() : labels);
        wanted.putAll(FlociOwnership.labels(config));
        InspectVolumeResponse volume;
        try {
            volume = dockerClient.inspectVolumeCmd(volumeName).exec();
        } catch (NotFoundException missing) {
            dockerClient.createVolumeCmd().withName(volumeName).withLabels(mergedLabels(wanted)).exec();
            // A concurrent create can return a volume that already existed: check what is stored.
            volume = dockerClient.inspectVolumeCmd(volumeName).exec();
        }
        if (volume == null || !volumeName.equals(volume.getName()) || !ownedVolume(volumeName, volume, "mounted")) {
            throw new ForeignVolumeException("Volume " + volumeName + " is held by a volume Floci did not create; it is"
                    + " kept. Remove or rename it if it is not needed, or set floci.docker.resource-namespace so"
                    + " this Floci uses names of its own", hasNoFlociLabel(volumeName, volume));
        }
    }

    /** Whether {@code volume}, the one inspected under {@code volumeName}, has none of the label keys Floci reserves, aliases included. */
    private static boolean hasNoFlociLabel(String volumeName, InspectVolumeResponse volume) {
        if (volume == null || !volumeName.equals(volume.getName())) {
            return false;
        }
        return !ContainerStorageHelper.hasReservedLabel(volume.getLabels());
    }

    /** Creates the named volume when it is missing; returns whether it was created. */
    private boolean createVolumeIfAbsent(String volumeName, Map<String, String> labels) {
        if (volumeExists(volumeName)) {
            return false;
        }
        dockerClient.createVolumeCmd()
                .withName(volumeName)
                .withLabels(mergedLabels(labels))
                .exec();
        LOG.debugv("Created volume {0}", volumeName);
        return true;
    }

    /**
     * Default emulator labels overlaid with the spec's labels; a per-spec label
     * wins on key conflicts. What names an owner names the state directory too
     * ({@link FlociOwnership}). Each new key with a legacy alias also gets that alias, with the
     * same value (see {@link ContainerStorageHelper#CONTAINER_LABEL_ALIASES}).
     */
    private Map<String, String> mergedLabels(Map<String, String> specLabels) {
        Map<String, String> labels = ContainerStorageHelper.defaultLabels(config);
        if (specLabels != null) {
            labels.putAll(specLabels);
        }
        if (labels.containsKey(ContainerStorageHelper.OWNER_LABEL)) {
            FlociOwnership.labels(config).forEach(labels::putIfAbsent);
        }
        return ContainerStorageHelper.CONTAINER_LABEL_ALIASES.withLegacyAliases(labels);
    }

    /**
     * Ensures the named volume exists (see {@link #ensureVolume}) and, when POSIX ownership is
     * requested, initialises the volume root once to emulate an Amazon EFS access point's
     * {@code RootDirectory.CreationInfo}. A Docker named volume is created {@code root:root 0755},
     * so a container whose image runs as a non-root {@code USER} (as ECS tasks and
     * access-point-mounted workloads typically do) cannot create files on it. This chowns/chmods
     * the mount root inside a short-lived helper container. A 4-digit octal
     * {@code rootPermissions} (e.g. {@code "2775"}) carries the setgid bit, so subdirectories
     * inherit the owner gid — matching {@code CreationInfo.Permissions} exactly.
     *
     * <p>The initialisation runs at most once per volume name per process. When no ownership is
     * configured (all of {@code ownerUid}/{@code ownerGid}/{@code rootPermissions} empty) this
     * degrades to a plain {@link #ensureVolume}, so the default behaviour is unchanged.
     *
     * @param volumeName      the named volume
     * @param ownerUid        owner uid for the volume root (EFS {@code CreationInfo.OwnerUid})
     * @param ownerGid        owner gid for the volume root (EFS {@code CreationInfo.OwnerGid})
     * @param rootPermissions octal permissions for the volume root (e.g. {@code "0777"}); empty skips init
     * @param initImage       lightweight image used for the one-off chown/chmod helper
     */
    public void ensureSharedVolume(String volumeName, OptionalInt ownerUid, OptionalInt ownerGid,
                                   Optional<String> rootPermissions, String initImage) {
        ensureSharedVolumeRoot(volumeName,
                ownerUid.isPresent() ? OptionalLong.of(ownerUid.getAsInt()) : OptionalLong.empty(),
                ownerGid.isPresent() ? OptionalLong.of(ownerGid.getAsInt()) : OptionalLong.empty(),
                rootPermissions, initImage);
    }

    /**
     * {@link #ensureSharedVolume} for a volume that holds an engine's data (a Flink application's savepoints): it is
     * created with this Floci's owner label, or must already be one this Floci created ({@link #ensureOwnedVolume}),
     * and only then is its root chowned. A volume of another owner, or with no Floci labels, under the name fails and
     * is kept, and the helper that would change its root never runs.
     */
    public void ensureOwnedSharedVolume(String volumeName, OptionalInt ownerUid, OptionalInt ownerGid,
                                        Optional<String> rootPermissions, String initImage) {
        boolean existed = volumeExists(volumeName);
        ensureOwnedVolume(volumeName, Map.of());
        if (!existed) {
            // A volume created now is root:root again, so a memo of a volume of the same name removed since is stale.
            initializedSharedVolumes.remove(volumeName);
        }
        ensureSharedVolume(volumeName, ownerUid, ownerGid, rootPermissions, initImage);
    }

    /** True when {@code permissions} is 3 to 4 octal digits (e.g. "0755", "755", "2775"). */
    public static boolean isValidPermissions(String permissions) {
        return permissions != null && PERMISSIONS_PATTERN.matcher(permissions).matches();
    }

    /** Initialises an access point's root without narrowing AWS's unsigned 32-bit POSIX ids. */
    public void ensureSharedVolume(String volumeName, long ownerUid, long ownerGid,
                                   String rootPermissions, String initImage) {
        ensureSharedVolumeRoot(volumeName, OptionalLong.of(ownerUid), OptionalLong.of(ownerGid),
                Optional.of(rootPermissions), initImage);
    }

    /**
     * Initializes new Lambda access-point volumes before launch. The Docker label identifies a
     * volume generation, and the private state volume records success across emulator restarts.
     * A failed helper leaves the volume eligible for retry.
     */
    public void ensureAccessPointVolume(String volumeName, long ownerUid, long ownerGid,
                                        String rootPermissions, String initImage) {
        if (!isValidPermissions(rootPermissions)) {
            throw new IllegalArgumentException("Access-point root permissions must be 3-4 octal digits");
        }
        synchronized (accessPointVolumeLocks.lockFor(volumeName)) {
            createVolumeIfAbsent(volumeName, Map.of(EFS_ACCESS_POINT_ROOT_LABEL, UUID.randomUUID().toString()));
            Map<String, String> labels = tryVolumeLabels(volumeName).orElseThrow(
                    () -> new IllegalStateException("Could not read access-point volume labels: " + volumeName));
            String generation = labels.get(EFS_ACCESS_POINT_ROOT_LABEL);
            if (generation != null && EFS_ACCESS_POINT_GENERATION.matcher(generation).matches()
                    && !generation.equals(initializedAccessPointVolumes.get(volumeName))) {
                initSharedVolumeRoot(volumeName, OptionalLong.of(ownerUid), OptionalLong.of(ownerGid),
                        Optional.of(rootPermissions), initImage, generation);
                initializedAccessPointVolumes.put(volumeName, generation);
            }
        }
    }

    private void ensureSharedVolumeRoot(String volumeName, OptionalLong ownerUid, OptionalLong ownerGid,
                                        Optional<String> rootPermissions, String initImage) {
        // A volume created now is root:root 0755 again, so a memo left by a volume of the same name
        // that was removed since (e.g. DeleteApplication, docker volume rm) is stale.
        if (createVolumeIfAbsent(volumeName, ContainerStorageHelper.defaultLabels(config))) {
            initializedSharedVolumes.remove(volumeName);
        }
        if (rootPermissions.isEmpty() && ownerUid.isEmpty() && ownerGid.isEmpty()) {
            return;
        }
        // An EFS access point's CreationInfo requires OwnerUid and OwnerGid together; reject a
        // partial ownership config rather than emitting a malformed `chown uid:` (whose trailing
        // colon makes chown resolve the login group and fail in busybox for an unknown uid).
        if (ownerUid.isPresent() != ownerGid.isPresent()) {
            throw new IllegalArgumentException(
                    "floci.storage.efs owner-uid and owner-gid must be set together");
        }
        // Validate before splicing into the helper's `sh -c`, matching CreationInfo.Permissions
        // (^[0-7]{3,4}$), so a typo can't produce a mangled script that soft-fails.
        rootPermissions.ifPresent(p -> {
            if (!isValidPermissions(p)) {
                throw new IllegalArgumentException(
                        "floci.storage.efs root-permissions must be 3-4 octal digits (e.g. \"0777\","
                                + " or \"2775\" for setgid): " + p);
            }
        });
        // computeIfAbsent runs the one-off init under a per-volume lock, so a concurrent launch for
        // the same volume waits for it to finish rather than mounting a still root:root 0755 root.
        // Returning null on failure leaves the volume unmemoised, so the next launch retries.
        initializedSharedVolumes.computeIfAbsent(volumeName, k -> {
            try {
                initSharedVolumeRoot(volumeName, ownerUid, ownerGid, rootPermissions, initImage, null);
                return Boolean.TRUE;
            } catch (RuntimeException e) {
                LOG.warnv("Failed to initialise shared volume {0} ownership: {1}", volumeName, e.getMessage());
                return null;
            }
        });
    }

    private void initSharedVolumeRoot(String volumeName, OptionalLong ownerUid, OptionalLong ownerGid,
                                      Optional<String> rootPermissions, String initImage, String generation) {
        String mount = "/floci-shared-volume";
        String stateMount = "/floci-efs-state";
        String marker = stateMount + "/" + generation;
        StringBuilder script = new StringBuilder();
        List<Mount> mounts = new ArrayList<>();
        Mount rootMount = new Mount().withType(MountType.VOLUME).withSource(volumeName).withTarget(mount);
        mounts.add(rootMount);
        if (generation != null) {
            String stateVolume = ContainerStorageHelper.dockerName(config, EFS_ACCESS_POINT_STATE_VOLUME);
            // The helper releases this volume between launches. A Floci-labelled prune must
            // preserve its records even when it skips data volumes still mounted by functions.
            if (ensureUnmanagedVolume(stateVolume)) {
                accessPointStateCreated = true;
            }
            rootMount.withVolumeOptions(new VolumeOptions().withNoCopy(true));
            mounts.add(new Mount().withType(MountType.VOLUME).withSource(stateVolume).withTarget(stateMount)
                    .withVolumeOptions(new VolumeOptions().withNoCopy(true)));
            script.append("if [ -d ").append(marker).append(" ]; then exit 0; fi; ");
        }
        // ownerUid and ownerGid are validated to be present together by the caller, so the chown
        // always has both operands (no trailing colon). setgid is expressed via a 4-digit octal
        // rootPermissions (e.g. "2775"), matching CreationInfo.Permissions.
        if (ownerUid.isPresent() && ownerGid.isPresent()) {
            script.append("chown ").append(ownerUid.getAsLong()).append(':').append(ownerGid.getAsLong())
                    .append(' ').append(mount).append(" && ");
        }
        rootPermissions.ifPresent(p -> script.append("chmod ").append(p).append(' ').append(mount).append(" && "));
        if (generation != null) {
            script.append("mkdir -m 0700 ").append(marker);
        } else {
            script.append("true");
        }

        String image = imageProvider.ensureImageExists((initImage != null && !initImage.isBlank())
                ? initImage : EmulatorConfig.EfsSharingConfig.DEFAULT_INIT_IMAGE);

        HostConfig hostConfig = HostConfig.newHostConfig().withMounts(mounts);
        CreateContainerCmd command = dockerClient.createContainerCmd(image)
                .withHostConfig(hostConfig)
                .withCmd("sh", "-c", script.toString());
        if (generation != null) {
            command.withUser("0");
        }
        runStorageInitHelper(command, "shared volume " + volumeName);
        LOG.infov("Initialised shared volume {0} root (cmd: {1})", volumeName, script);
    }

    /**
     * Makes a bind directory writable by the owner of the image's data directory. The
     * helper runs on the Docker daemon's host, using the workload image so custom image
     * ownership is respected. Only the mount root is changed; existing files are untouched.
     * Unlike shared-volume initialisation, failure propagates and every launch checks the root.
     */
    public void ensureBindDirectory(String hostPath, String image, String imageDataPath) {
        String imageId = imageProvider.ensureImageExists(image);
        String mount = "/floci-bind-directory";
        String script = "ownership=$(stat -c '%u:%g' \"$1\") && "
                + "chown \"$ownership\" \"$2\" && chmod u+rwx \"$2\"";
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withBinds(new Bind(hostPath, new Volume(mount)));
        CreateContainerCmd command = dockerClient.createContainerCmd(imageId)
                .withHostConfig(hostConfig)
                .withUser("0")
                .withEntrypoint("sh")
                .withCmd("-c", script, "floci-bind-init", imageDataPath, mount);
        runStorageInitHelper(command, "bind directory " + hostPath);
        LOG.infov("Initialised bind directory {0} using ownership from {1}:{2}", hostPath, image, imageDataPath);
    }

    private void runStorageInitHelper(CreateContainerCmd command, String description) {
        runHelper(command.withLabels(ContainerStorageHelper.defaultLabels(config)), "Storage init for " + description,
                Duration.ofSeconds(60), helperId -> { }, helperId -> { });
    }

    /**
     * Runs the container {@code command} makes to its end, then removes it: {@code beforeStart} gets its id first, to
     * copy what it reads into it, and {@code afterExit} once it has ended with status 0 within {@code timeout}, to copy
     * what it wrote out of it. One that ends with another status fails, its message starting with {@code description}.
     */
    public void runHelper(CreateContainerCmd command, String description, Duration timeout,
                          Consumer<String> beforeStart, Consumer<String> afterExit) {
        String helperId = command.exec().getId();
        try {
            beforeStart.accept(helperId);
            startContainer(helperId);
            Integer status = dockerClient.waitContainerCmd(helperId)
                    .exec(new WaitContainerResultCallback())
                    .awaitStatusCode(timeout.toSeconds(), TimeUnit.SECONDS);
            if (status == null || status != 0) {
                throw new IllegalStateException(description + " exited with status " + status);
            }
            afterExit.accept(helperId);
        } finally {
            try {
                removeWithVolumes(dockerClient, helperId);
            } catch (Exception e) {
                LOG.warnv("Failed to remove helper container {0} ({1}): {2}", helperId, description, e.getMessage());
            }
        }
    }

    /**
     * Removes a named Docker volume, ignoring errors if it does not exist or is still in use.
     * Returns whether the volume is confirmed gone: true if it was removed or was already absent,
     * false if Docker refused (e.g. still in use by a container) or the attempt failed for some
     * other reason (e.g. a transient daemon error). Callers that need to retry a removal should
     * treat false as "unconfirmed, try again later" rather than "definitely still there" - a single
     * boolean here can't always distinguish those two cases from the daemon's response alone.
     */
    public boolean removeVolume(String volumeName) {
        try {
            dockerClient.removeVolumeCmd(volumeName).exec();
            LOG.debugv("Removed volume {0}", volumeName);
            pendingTrustVolumeCleanup.remove(volumeName);
            return true;
        } catch (NotFoundException e) {
            // Already gone, which satisfies the caller's goal just as much as removing it would.
            pendingTrustVolumeCleanup.remove(volumeName);
            return true;
        } catch (Exception e) {
            LOG.warnv("Error removing volume {0}: {1}", volumeName, e.getMessage());
            return false;
        }
    }

    /** Removes a named Docker volume and propagates failures so callers can retry safely. */
    public void removeVolumeStrict(String volumeName) {
        try {
            dockerClient.removeVolumeCmd(volumeName).exec();
            LOG.debugv("Removed volume {0}", volumeName);
        } catch (NotFoundException e) {
            // Already gone — nothing to do.
        } catch (Exception e) {
            throw new IllegalStateException("Failed to remove volume " + volumeName, e);
        }
    }

    /**
     * {@link #removeVolumeStrict} for an engine's data volume, by the rule of {@link #ensureOwnedVolume}: the volume
     * goes only when its labels show this Floci created it ({@link ContainerStorageHelper#volumeCreatedByThisFloci}).
     * A missing one is already gone; anything else under the name, or a volume whose labels cannot be read, fails
     * and is kept.
     */
    public void removeOwnedVolumeStrict(String volumeName) {
        InspectVolumeResponse volume;
        try {
            volume = dockerClient.inspectVolumeCmd(volumeName).exec();
        } catch (NotFoundException missing) {
            LOG.debugv("Volume {0} is already gone", volumeName);
            return;
        } catch (RuntimeException e) {
            throw new IllegalStateException("Failed to inspect volume " + volumeName + "; it is kept", e);
        }
        if (volume == null || !volumeName.equals(volume.getName()) || !ownedVolume(volumeName, volume, "removed")) {
            throw new IllegalStateException("Volume " + volumeName + " was not created by this Floci; it is kept."
                    + " Remove it yourself if it is not needed: docker volume rm " + volumeName);
        }
        removeVolumeStrict(volumeName);
    }

    /**
     * Whether an engine's data volume counts as this Floci's, for {@link #ensureOwnedVolume},
     * {@link #removeOwnedVolumeStrict} and {@link #removeOwnedVolumeOutcome} alike:
     * {@link ContainerStorageHelper#volumeCreatedByThisFloci}, or an upstream 1.5.x volume under LEGACY-15
     * ({@link ContainerStorageHelper#legacy15Volume}), which is used as it is and logged once per use.
     */
    private boolean ownedVolume(String volumeName, InspectVolumeResponse volume, String use) {
        if (ContainerStorageHelper.volumeCreatedByThisFloci(config, volume.getLabels())) {
            return true;
        }
        if (ContainerStorageHelper.legacy15Volume(config, volumeName, volume.getLabels())) {
            LOG.infov("Volume {0} is {1} under LEGACY-15: an upstream Floci 1.5.14 to 1.6.0 data volume, labelled "
                    + "floci=true alone, used as it is with no resource namespace configured", volumeName, use);
            return true;
        }
        return false;
    }

    /** What {@link #removeOwnedVolumeOutcome} did with a volume, which a caller that retries reads to know whether to. */
    public enum VolumeRemoval {
        /** The volume is gone: removed now, or already absent. */
        REMOVED,
        /** The name is held by a volume this Floci did not create: kept, and final, so retrying cannot change it. */
        KEPT_FOREIGN,
        /** Docker failed to inspect or remove it, or it is in use: it may still be there, and trying again may work. */
        FAILED
    }

    /**
     * {@link #removeOwnedVolumeStrict}, saying what became of the volume. A volume of another owner is logged once, with the
     * {@code docker volume rm} remedy, and reported {@link VolumeRemoval#KEPT_FOREIGN}; a failure of Docker is
     * {@link VolumeRemoval#FAILED}.
     */
    public VolumeRemoval removeOwnedVolumeOutcome(String volumeName) {
        InspectVolumeResponse volume;
        try {
            volume = dockerClient.inspectVolumeCmd(volumeName).exec();
        } catch (NotFoundException missing) {
            LOG.debugv("Volume {0} is already gone", volumeName);
            return VolumeRemoval.REMOVED;
        } catch (RuntimeException e) {
            LOG.warnv("Volume {0} was not removed: could not inspect it: {1}", volumeName, e.getMessage());
            return VolumeRemoval.FAILED;
        }
        if (volume == null || !volumeName.equals(volume.getName()) || !ownedVolume(volumeName, volume, "removed")) {
            LOG.warnv("Volume {0} was not created by this Floci; it is kept. Remove it yourself if it is not needed:"
                    + " docker volume rm {0}", volumeName);
            return VolumeRemoval.KEPT_FOREIGN;
        }
        try {
            removeVolumeStrict(volumeName);
            return VolumeRemoval.REMOVED;
        } catch (RuntimeException e) {
            LOG.warnv("Volume {0} was not removed: {1}", volumeName, e.getMessage());
            return VolumeRemoval.FAILED;
        }
    }

    /**
     * {@link #removeOwnedVolumeStrict} reporting, as {@link #removeVolume} does, whether the volume is confirmed
     * gone: false when it was kept or Docker failed. A caller that retries uses {@link #removeOwnedVolumeOutcome}.
     */
    public boolean removeOwnedVolume(String volumeName) {
        return removeOwnedVolumeOutcome(volumeName) == VolumeRemoval.REMOVED;
    }

    /**
     * Creates the bridge network {@code networkName} with {@code labels}, as {@link #ensureVolume(String, Map)} does a
     * volume, when Docker has no network of that name, and uses one that exists as it is. Docker refuses to make a
     * network twice, so when another caller makes it between this one's look and its create, the conflict is checked
     * again and the network the other caller made is used. Containers on it reach each other, and containers on no
     * other network reach them through it.
     */
    public void ensureNetwork(String networkName, Map<String, String> labels) {
        if (networkExists(networkName)) {
            return;
        }
        try {
            dockerClient.createNetworkCmd()
                    .withName(networkName)
                    .withDriver("bridge")
                    .withLabels(mergedLabels(labels))
                    .exec();
        } catch (ConflictException e) {
            if (!networkExists(networkName)) {
                throw e;
            }
            LOG.debugv("Network {0} was made by another caller as this one made it", networkName);
            return;
        }
        // Its containers' first connections to Floci's bridge-side listeners need no read of Docker's networks.
        networkSubnets.registerCreated(dockerClient, networkName);
        LOG.debugv("Created network {0}", networkName);
    }

    private boolean networkExists(String networkName) {
        try {
            Network existing = dockerClient.inspectNetworkCmd().withNetworkId(networkName).exec();
            if (existing != null) {
                networkSubnets.register(BridgeGatewayRelay.subnetsOf(List.of(existing)));
            }
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /** Connects the created container {@code containerId} to {@code networkName} too, before it starts. */
    public void connectToNetwork(String containerId, String networkName) {
        connectToNetwork(containerId, networkName, null);
    }

    /** Connects {@code containerId} to {@code networkName}, with {@code linkLocalIp} there too unless it is null. */
    public void connectToNetwork(String containerId, String networkName, String linkLocalIp) {
        connect(containerId, networkName, null, linkLocalIp);
    }

    /**
     * Connects the running container {@code containerId} to {@code networkName}, where its other containers reach it
     * as {@code alias}, unless it is on it already.
     */
    public void ensureConnected(String containerId, String networkName, String alias) {
        ensureConnected(containerId, networkName, alias, null);
    }

    /** As {@link #ensureConnected(String, String, String)}, with {@code linkLocalIp} there too unless it is null. */
    public void ensureConnected(String containerId, String networkName, String alias, String linkLocalIp) {
        if (networksOf(containerId).containsKey(networkName)) {
            return;
        }
        connect(containerId, networkName, new ContainerNetwork().withAliases(alias), linkLocalIp);
        LOG.debugv("Connected {0} to network {1} as {2}", containerId, networkName, alias);
    }

    // Connects containerId to networkName, at endpoint unless it is null, with linkLocalIp there too unless it is null.
    private void connect(String containerId, String networkName, ContainerNetwork endpoint, String linkLocalIp) {
        BackendNetworks.requireMayJoin(dockerClient, networkName, () -> {
            InspectContainerResponse joining = dockerClient.inspectContainerCmd(containerId).exec();
            return joining.getConfig() == null ? null : joining.getConfig().getLabels();
        }, "container " + containerId);
        ContainerNetwork at = linkLocalIp == null ? endpoint
                : (endpoint != null ? endpoint : new ContainerNetwork())
                        .withIpamConfig(new LinkLocalIpam(List.of(linkLocalIp)));
        ConnectToNetworkCmd connect = dockerClient.connectToNetworkCmd()
                .withContainerId(containerId)
                .withNetworkId(networkName);
        if (at != null) {
            connect.withContainerNetwork(at);
        }
        connect.exec();
    }

    /**
     * The last {@code lines} lines the container {@code containerId} wrote, standard output and error together, or as
     * much of them as Docker gave within {@code timeout}; empty when it gave none. For the message of a container that
     * failed, which a failure to read them should not replace, so that is only logged.
     */
    public String lastLogLines(String containerId, int lines, Duration timeout) {
        StringBuffer output = new StringBuffer();
        ResultCallback.Adapter<Frame> reader = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
            }
        };
        try (reader) {
            dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true).withTail(lines).exec(reader)
                    .awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            LOG.debugv(e, "Could not read the log of container {0}: {1}", containerId, e.getMessage());
        }
        return output.toString().strip();
    }

    /**
     * Disconnects the container {@code containerId} from {@code networkName} when it is on it: true once it is not,
     * false when Docker kept it there.
     */
    public boolean disconnectFromNetwork(String containerId, String networkName) {
        try {
            if (networksOf(containerId).containsKey(networkName)) {
                dockerClient.disconnectFromNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(networkName)
                        .withForce(true)
                        .exec();
                LOG.debugv("Disconnected {0} from network {1}", containerId, networkName);
            }
            return true;
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Error disconnecting {0} from network {1}: {2}", containerId, networkName, e.getMessage());
            return false;
        }
    }

    /** The networks the container {@code containerId} is on, by name; empty when Docker reports none. */
    public Map<String, ContainerNetwork> networksOf(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings() != null
                ? inspect.getNetworkSettings().getNetworks() : null;
        return networks != null ? networks : Map.of();
    }

    /**
     * Removes the network {@code networkName}: true once it is gone, false when Docker kept it, as
     * {@link #removeVolume} says of a volume.
     */
    public boolean removeNetwork(String networkName) {
        try {
            dockerClient.removeNetworkCmd(networkName).exec();
            LOG.debugv("Removed network {0}", networkName);
            return true;
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Error removing network {0}: {1}", networkName, e.getMessage());
            return false;
        }
    }

    /** Gives a container another name; it keeps running. One that is gone has no name to change. */
    public void rename(String containerId, String name) {
        try {
            // Docker refuses to give a container the name it has.
            if (!("/" + name).equals(dockerClient.inspectContainerCmd(containerId).exec().getName())) {
                dockerClient.renameContainerCmd(containerId).withName(name).exec();
            }
        } catch (NotFoundException gone) {
            LOG.debugv("Container {0} is gone, so it does not take the name {1}", containerId, name);
        }
    }

    /**
     * Finds an existing container by name.
     *
     * @param name the container name to search for
     * @return the container if found
     */
    public Optional<Container> findByName(String name) {
        try {
            return findByNameStrict(name);
        } catch (Exception e) {
            LOG.debugv("Error searching for container {0}: {1}", name, e.getMessage());
        }
        return Optional.empty();
    }

    private Optional<Container> findByNameStrict(String name) {
        List<Container> containers = dockerClient.listContainersCmd()
                .withShowAll(true)
                .exec();
        for (Container c : containers) {
            String[] names = c.getNames();
            if (names == null) {
                continue;
            }
            for (String n : names) {
                // Docker prefixes names with /
                if (n.equals("/" + name) || n.equals(name)) {
                    return Optional.of(c);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Reads the environment a container was created with. The {@link Container} summaries
     * returned by {@link #findByName} carry no environment, so callers that must compare an
     * adoption candidate's baked-in configuration against current settings have to inspect it.
     *
     * <p>An unreadable container is reported as {@link Optional#empty()} rather than as an empty
     * environment: callers act destructively on what they find here, and "the container declares
     * no variables" and "the runtime would not tell me" must not lead to the same decision.
     *
     * @param containerId the container ID to inspect
     * @return the container's environment as {@code KEY=value} entries, or empty if it could
     *     not be read at all
     */
    public Optional<List<String>> containerEnv(String containerId) {
        try {
            String[] env = dockerClient.inspectContainerCmd(containerId).exec().getConfig().getEnv();
            return Optional.of(env == null ? List.of() : List.of(env));
        } catch (Exception e) {
            LOG.debugv("Could not read environment of container {0}: {1}", containerId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The environment {@code resolvedImage} gives its containers, empty, after logging why, when it could
     * not be read.
     */
    private Optional<List<String>> imageEnv(String resolvedImage) {
        try {
            ContainerConfig imageConfig = dockerClient.inspectImageCmd(resolvedImage).exec().getConfig();
            String[] env = imageConfig == null ? null : imageConfig.getEnv();
            return Optional.of(env == null ? List.of() : List.of(env));
        } catch (Exception e) {
            LOG.warnv("Could not read the environment of image {0}, so the JVMs in its container keep the image''s"
                    + " trust store and will not trust Floci HTTPS: {1}", resolvedImage, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Labels declared on an image, empty when they could not be read.
     *
     * <p>Ensures the image is present first, so the labels of an image that has never been pulled
     * are still readable. A failure is reported as empty rather than thrown: labels are advisory
     * metadata, and a caller that cannot read them must fall back to its own defaults rather than
     * fail the start it was preparing.
     */
    public Optional<Map<String, String>> imageLabels(String image) {
        try {
            String resolved = imageProvider.ensureImageExists(image);
            Map<String, String> labels = dockerClient.inspectImageCmd(resolved).exec().getConfig().getLabels();
            return Optional.of(labels == null ? Map.of() : Map.copyOf(labels));
        } catch (Exception e) {
            LOG.debugv("Could not read labels of image {0}: {1}", image, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Commits {@code containerId}, stopped or running, as the image {@code repository}:{@code tag}, run as
     * {@code user} and labelled {@code labels}, and returns its id. The image takes the container's own
     * configuration wherever the commit sets none, its environment, entrypoint and command among them.
     */
    public String commit(String containerId, String repository, String tag, String user, Map<String, String> labels) {
        return dockerClient.commitCmd(containerId)
                .withRepository(repository)
                .withTag(tag)
                .withUser(user)
                .withLabels(labels)
                .exec();
    }

    /**
     * Removes {@code image}, forcibly. True when it is gone, removed now or already absent; false when the
     * daemon refused, which is logged, so a caller that must find it again keeps its reference.
     */
    public boolean removeImage(String image) {
        try {
            dockerClient.removeImageCmd(image).withForce(true).exec();
            LOG.infov("Removed Docker image {0}", image);
            return true;
        } catch (NotFoundException e) {
            LOG.debugv("Docker image {0} was already absent", image);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove Docker image {0}: {1}", image, e.getMessage());
            return false;
        }
    }

    /** Whether a container exists and is running — distinguishing "gone" from "cannot tell". */
    public enum ContainerPresence {
        /** The container exists and is running. */
        RUNNING,
        /** The container exists but has exited or has not been started. */
        STOPPED,
        /** The container no longer exists. */
        ABSENT,
        /** The container runtime could not be reached, so its state is unknown. */
        UNKNOWN
    }

    /**
     * Probes whether a container is still there. Callers use this to tell a sidecar that has
     * genuinely vanished from one that is merely slow, so that recovery is triggered by the
     * former and never by the latter.
     *
     * @param containerId the container ID to probe, may be null
     * @return the container's presence, {@link ContainerPresence#UNKNOWN} if it could not be probed
     */
    public ContainerPresence presenceOf(String containerId) {
        if (containerId == null) {
            return ContainerPresence.ABSENT;
        }
        try {
            InspectContainerResponse.ContainerState state =
                    dockerClient.inspectContainerCmd(containerId).exec().getState();
            Boolean running = state != null ? state.getRunning() : null;
            if (running == null) {
                return ContainerPresence.UNKNOWN;
            }
            return running ? ContainerPresence.RUNNING : ContainerPresence.STOPPED;
        } catch (NotFoundException e) {
            return ContainerPresence.ABSENT;
        } catch (Exception e) {
            LOG.debugv("Could not probe container {0}: {1}", containerId, e.getMessage());
            return ContainerPresence.UNKNOWN;
        }
    }

    /**
     * Adopts an existing container, starting it if stopped.
     * Useful for services like ECR that reuse containers across restarts.
     *
     * @param containerId the container ID to adopt
     * @param ports the container ports to resolve endpoints for
     * @return information about the adopted container
     */
    public ContainerInfo adopt(String containerId, List<Integer> ports) {
        return adopt(containerId, ports, Optional.empty());
    }

    /**
     * Adopts a container and resolves its endpoints on {@code preferredNetwork} when it is attached
     * there, as {@link #createAndStart} does with the spec's network. A container that is on the
     * default bridge as well as that network is otherwise reached at whichever address comes first.
     */
    public ContainerInfo adopt(String containerId, List<Integer> ports, Optional<String> preferredNetwork) {
        LOG.infov("Adopting existing container {0}", containerId);

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        boolean running = Boolean.TRUE.equals(inspect.getState().getRunning());

        if (!running) {
            startContainer(containerId);
            LOG.infov("Started adopted container {0}", containerId);
            inspect = dockerClient.inspectContainerCmd(containerId).exec();
        }

        Map<Integer, EndpointInfo> endpoints = new HashMap<>();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (int port : ports) {
            endpoints.put(port, resolveEndpoint(inspect, port, preferredNetwork.orElse(null)));
            OptionalInt published = readPublishedHostPort(inspect, port);
            if (published.isPresent()) {
                publishedHostPorts.put(port, published.getAsInt());
            }
        }

        return new ContainerInfo(containerId, endpoints, publishedHostPorts);
    }

    /**
     * Reads the host port a container's internal port is published on, independent of
     * whether Floci itself runs inside a container. Unlike {@link #resolveEndpoint} —
     * which switches to container-IP + internal port in container mode — this always
     * reads the port binding, for URIs consumed by the host-side Docker daemon.
     */
    private static OptionalInt readPublishedHostPort(InspectContainerResponse inspect, int containerPort) {
        Ports ports = inspect.getNetworkSettings().getPorts();
        if (ports != null) {
            Ports.Binding[] binding = ports.getBindings().get(ExposedPort.tcp(containerPort));
            if (binding != null && binding.length > 0) {
                try {
                    return OptionalInt.of(Integer.parseInt(binding[0].getHostPortSpec()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return OptionalInt.empty();
    }

    /**
     * Removes a container by name if it exists, with its anonymous volumes. Useful for cleaning up stale
     * containers from previous runs before creating a new one.
     *
     * @param name the container name to remove
     */
    public void removeIfExists(String name) {
        try {
            removeWithVolumes(dockerClient, name);
            LOG.infov("Removed stale container {0}", name);
        } catch (NotFoundException e) {
            // Not found - normal case
        } catch (Exception e) {
            LOG.debugv("Could not remove container {0}: {1}", name, e.getMessage());
        }
    }

    /**
     * Removes a container by name, failing when Docker cannot confirm removal.
     *
     * <p>Callers that are about to reuse a fixed container name must use this variant so a
     * daemon failure cannot be mistaken for successful stale-container cleanup.
     *
     * @param name the container name to remove
     */
    public void removeIfExistsStrict(String name) {
        removeIfExistsStrict(name, true);
    }

    /** Removes a container, optionally reclaiming anonymous volumes that are no longer in use. */
    public void removeIfExistsStrict(String name, boolean removeAnonymousVolumes) {
        try {
            RemoveContainerCmd remove = dockerClient.removeContainerCmd(name).withForce(true);
            if (removeAnonymousVolumes) {
                remove.withRemoveVolumes(true);
            }
            remove.exec();
            LOG.infov("Removed stale container {0}", name);
        } catch (NotFoundException e) {
            // Not found means the fixed name is available.
        } catch (Exception e) {
            throw new IllegalStateException("Failed to remove stale container " + name, e);
        }
    }

    /** Confirms namespace ownership and removes the inspected container by its immutable ID. */
    public void removeIfOwnedExistsStrict(String name, boolean removeAnonymousVolumes, String namespace) {
        if (namespace == null || namespace.isBlank()) {
            throw new IllegalArgumentException("Owned stale-container cleanup requires a resource namespace");
        }
        removeInspectedStrict(name, removeAnonymousVolumes,
                labels -> namespace.equals(labels.get(FlociLabels.RESOURCE_NAMESPACE)),
                labels -> "Stale container " + name + " does not belong to namespace " + namespace);
    }

    /**
     * Removes the container holding a fixed name, by its inspected immutable ID, only when
     * {@code createdByFloci} accepts its labels. Any other holder fails the caller and is kept,
     * so a container Floci did not create is never deleted for its name.
     */
    public void removeIfFlociCreatedExistsStrict(String name, boolean removeAnonymousVolumes,
                                                 Predicate<Map<String, String>> createdByFloci) {
        removeInspectedStrict(name, removeAnonymousVolumes, createdByFloci,
                labels -> notCreatedByFlociMessage(name, labels));
    }

    /**
     * Why a name stays held. A container with Floci's service label but no owner label comes from a Floci that
     * predates owner labels, so the message says so and names the remedy.
     */
    static String notCreatedByFlociMessage(String name, Map<String, String> labels) {
        String message = "Stale container " + name + ": name held by a container Floci did not create";
        String service = labels == null ? null : labels.get(ContainerStorageHelper.SERVICE_LABEL);
        if (service == null || service.isBlank()) {
            return message;
        }
        String owner = ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.OWNER_LABEL);
        if (owner == null) {
            return message + "; it carries Floci's service label but predates owner labels, so Floci cannot tell"
                    + " whether this deployment created it. Remove it (docker rm " + name + ") if it is a leftover of"
                    + " this deployment, or set floci.docker.resource-namespace so this Floci uses its own names";
        }
        return message + "; it carries the owner label " + owner + (labels.get(ContainerStorageHelper.STATE_LABEL) == null
                ? ". Set floci.docker.resource-namespace so this Floci uses its own names"
                : FlociOwnership.usedAgain(labels, "docker rm -f -v " + name));
    }

    /**
     * Stops (waiting {@code stopTimeoutSeconds} for a clean exit) and removes the container holding a fixed
     * name, by its inspected immutable ID, only when {@code createdByFloci} accepts its labels; any other
     * holder fails the caller and is kept. For an engine that must flush its data on a clean stop. With
     * {@code removeAnonymousVolumes} the container's anonymous volumes go with it. A removal Docker refuses fails
     * the caller ({@link #stopAndRemoveStrict}), so a start never proceeds past a container still under the name.
     */
    public void stopAndRemoveIfFlociCreatedExistsStrict(String name, int stopTimeoutSeconds,
                                                        boolean removeAnonymousVolumes,
                                                        Predicate<Map<String, String>> createdByFloci) {
        String containerId = inspectAcceptedId(name, createdByFloci, labels -> notCreatedByFlociMessage(name, labels));
        if (containerId != null) {
            stopAndRemoveStrict(containerId, null, stopTimeoutSeconds, removeAnonymousVolumes);
        }
    }

    /**
     * The immutable ID of the container holding a fixed name, when {@code createdByFloci} accepts its labels;
     * empty when nothing holds the name. Any other holder fails the caller, so a caller that stops or adopts
     * by the returned ID never acts on a container Floci did not create.
     */
    public Optional<String> flociCreatedContainerId(String name, Predicate<Map<String, String>> createdByFloci) {
        return Optional.ofNullable(inspectAcceptedId(name, createdByFloci, labels -> notCreatedByFlociMessage(name, labels)));
    }

    /**
     * As {@link #flociCreatedContainerId}, for a removal: a container {@code createdByFloci} does not accept, such as
     * one of another Floci on the same Docker daemon, is logged and left alone, as nothing of this Floci's holds the
     * name then. While Docker does not say what holds it, the caller still fails.
     */
    public Optional<String> ownContainerId(String name, Predicate<Map<String, String>> createdByFloci) {
        return Optional.ofNullable(inspectHolderId(name, createdByFloci,
                labels -> LOG.infov("Left the container {0} alone. {1}", name,
                        notCreatedByFlociMessage(name, labels))));
    }

    private void removeInspectedStrict(String name, boolean removeAnonymousVolumes,
                                       Predicate<Map<String, String>> accepted,
                                       Function<Map<String, String>, String> refusal) {
        String containerId = inspectAcceptedId(name, accepted, refusal);
        if (containerId != null) {
            removeIfExistsStrict(containerId, removeAnonymousVolumes);
        }
    }

    /** The ID of the container holding {@code name} when {@code accepted} takes its labels; null when none does. */
    private String inspectAcceptedId(String name, Predicate<Map<String, String>> accepted,
                                     Function<Map<String, String>, String> refusal) {
        return inspectHolderId(name, accepted, labels -> {
            throw new IllegalStateException(refusal.apply(labels));
        });
    }

    /** As {@link #inspectAcceptedId}, but a refused container goes to {@code onAnother}: null unless that throws. */
    private String inspectHolderId(String name, Predicate<Map<String, String>> accepted,
                                   Consumer<Map<String, String>> onAnother) {
        InspectContainerResponse inspected;
        try {
            inspected = dockerClient.inspectContainerCmd(name).exec();
        } catch (NotFoundException expected) {
            // No stale container holds the fixed name, so no mutation is needed.
            return null;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to inspect stale container " + name, e);
        }
        if (inspected == null || inspected.getConfig() == null) {
            throw new IllegalStateException("Docker does not say what the container " + name + " is");
        }
        Map<String, String> labels = inspected.getConfig().getLabels();
        if (labels == null || !accepted.test(labels)) {
            onAnother.accept(labels);
            return null;
        }
        String containerId = inspected.getId();
        if (containerId == null || containerId.isBlank()) {
            throw new IllegalStateException("Stale container " + name + " has no immutable ID");
        }
        return containerId;
    }

    /**
     * Returns whether the container is currently running. A missing container is treated as
     * not-running; any other Docker error (e.g. an inspect timeout under daemon overload) is also
     * treated as not-running, so a hung/dead container is not reused from the warm pool. A false
     * negative merely triggers a clean cold-start, which is far cheaper than blocking until the
     * function timeout. Callers that must not act on a failed probe use {@link #probeContainer}.
     *
     * @param containerId the container ID to inspect
     * @return true only if the container exists and is reported as running; false on any error
     */
    public boolean isContainerRunning(String containerId) {
        return probeContainer(containerId) == ContainerLiveness.RUNNING;
    }

    /**
     * Probes the container and tells a definite answer from a failed probe.
     *
     * @param containerId the container ID to inspect
     * @return RUNNING or NOT_RUNNING when Docker answered (a missing container is NOT_RUNNING),
     *         UNKNOWN when the inspect call itself failed
     */
    public ContainerLiveness probeContainer(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            return Boolean.TRUE.equals(inspect.getState().getRunning())
                    ? ContainerLiveness.RUNNING
                    : ContainerLiveness.NOT_RUNNING;
        } catch (NotFoundException e) {
            return ContainerLiveness.NOT_RUNNING;
        } catch (Exception e) {
            LOG.warnv("Liveness check failed for container {0}; state unknown: {1}",
                    containerId, e.getMessage());
            return ContainerLiveness.UNKNOWN;
        }
    }

    /**
     * Resolves the endpoint (host and port) to connect to a specific container port.
     *
     * @param containerId the container ID
     * @param containerPort the container port to resolve
     * @return the endpoint information
     */
    public EndpointInfo resolveEndpoint(String containerId, int containerPort) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveEndpoint(inspect, containerPort, null, true);
    }

    /**
     * Like {@link #resolveEndpoint(String, int)}, but prefers the container's address on
     * {@code preferredNetwork}, as {@link #createAndStart} does with the spec's network. A
     * container attached to several networks must be reached through its service network,
     * rather than whichever address Docker happens to list first.
     */
    public EndpointInfo resolveEndpoint(String containerId, int containerPort, String preferredNetwork) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveEndpoint(inspect, containerPort, preferredNetwork, true);
    }

    /**
     * Resolves the container's IP on its Docker network, independent of whether Floci runs
     * natively or in a container. Used for addresses that sibling containers (not Floci itself)
     * must dial — e.g. ElastiCache cluster-bus peering between Valkey nodes.
     */
    public String resolveContainerNetworkIp(String containerId, String preferredNetwork) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveContainerIp(inspect, preferredNetwork);
    }

    /**
     * Whether starting a container from the image first downloads it, which can outlast the request that starts it.
     * False when the daemon cannot say, as the start itself then reports what is wrong.
     */
    public boolean needsImagePull(String image) {
        try {
            return imageProvider.needsPull(image);
        } catch (RuntimeException e) {
            LOG.debugv("Could not look up image {0}: {1}", image, e.getMessage());
            return false;
        }
    }

    /** Downloads the image unless the daemon has it. */
    public void pullImage(String image) {
        imageProvider.ensureImageExists(image);
    }

    /**
     * Whether the Docker daemon answers a ping, which is how a missing daemon is told apart from a
     * container that failed for its own reasons. The one probe the container-backed services share.
     */
    public boolean isDockerReachable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (RuntimeException e) {
            LOG.debugv("Docker daemon is not reachable: {0}", e.getMessage());
            return false;
        }
    }

    /**
     * Whether a reset goes on without looking for the container {@code name}, which it logs: only when this process
     * does not hold it, and no Docker daemon answers that could say whether it is there. One stored record would
     * otherwise fail the reset of every service for good where Docker is gone.
     */
    public boolean givesUpForReset(String name, boolean held) {
        if (held || isDockerReachable()) {
            return false;
        }
        LOG.warnv("No Docker daemon answers, so the reset did not look for the container {0}", name);
        return true;
    }

    /**
     * Returns the underlying control-plane DockerClient for operations not covered by this
     * manager. Prefer using manager methods when available. A stream that stays open for a
     * container's lifetime belongs on the {@link StreamingDocker} client instead.
     */
    public DockerClient getDockerClient() {
        return dockerClient;
    }

    /**
     * Returns the {@link StreamingDocker} client, for a request that holds its connection for as long
     * as what it follows, so it never takes a control-plane lease: an exec start whose output may run
     * long, a container wait, or a followed log. Only those belong here: the streaming transport
     * replays nothing but a container wait after a dropped connection, while the control-plane one
     * also replays reads.
     */
    public DockerClient getStreamingDockerClient() {
        return streamingDockerClient;
    }

    /**
     * Returns {@code true} if the container runtime (Docker, Moby, or Podman) has a volume
     * with the given name. The volume does not need to be attached to the current container.
     * <p>
     * This method uses the Docker Engine API ({@code /volumes/{name}}) which is supported
     * by Docker, Moby, and Podman runtimes on all operating systems.
     *
     * @param name the volume name to look up
     * @return {@code true} if the volume exists, {@code false} otherwise
     */
    public boolean volumeExists(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        // Is a Unix absolute or relative path (e.g. "/var/lib/data", "./data", "../data")
        if (name.startsWith("/") || name.startsWith(".")) {
            return false;
        }
        // Is a Windows absolute path (e.g. "C:\Users\data", "D:/sources/data")
        if (name.length() >= 3 && Character.isLetter(name.charAt(0))
                && name.charAt(1) == ':' && (name.charAt(2) == '\\' || name.charAt(2) == '/')) {
            return false;
        }
        try {
            dockerClient.inspectVolumeCmd(name).exec();
            LOG.debugv("Volume ''{0}'' exists in the container runtime", name);
            return true;
        } catch (NotFoundException e) {
            LOG.debugv("Volume ''{0}'' not found in the container runtime", name);
            return false;
        } catch (DockerException e) {
            LOG.warnv("Failed to inspect volume ''{0}'': {1}", name, e.getMessage());
            return false;
        }
    }

    /**
     * The labels on a named volume, or empty when it does not exist or the runtime cannot be
     * queried, so a caller deciding whether a volume is its own can fail closed.
     */
    public Optional<Map<String, String>> tryVolumeLabels(String name) {
        try {
            Map<String, String> labels = dockerClient.inspectVolumeCmd(name).exec().getLabels();
            return Optional.of(labels == null ? Map.of() : labels);
        } catch (NotFoundException e) {
            LOG.debugv("Volume ''{0}'' not found while reading its labels", name);
            return Optional.empty();
        } catch (DockerException e) {
            LOG.warnv("Failed to read labels of volume ''{0}'': {1}", name, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The labels on a named volume, none when it does not exist. Throws when the runtime does not say, so that a caller
     * which would remove the volume keeps it.
     */
    public Map<String, String> volumeLabelsStrict(String name) {
        try {
            Map<String, String> labels = dockerClient.inspectVolumeCmd(name).exec().getLabels();
            return labels == null ? Map.of() : labels;
        } catch (NotFoundException missing) {
            return Map.of();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Failed to read the labels of volume " + name + "; it is kept", e);
        }
    }

    /** As {@link #volumeLabelsStrict}, of a container by its name or ID. */
    public Map<String, String> containerLabelsStrict(String nameOrId) {
        InspectContainerResponse inspected;
        try {
            inspected = dockerClient.inspectContainerCmd(nameOrId).exec();
        } catch (NotFoundException missing) {
            return Map.of();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Failed to read the labels of container " + nameOrId + "; it is kept", e);
        }
        if (inspected == null || inspected.getConfig() == null) {
            throw new IllegalStateException("Docker does not say what the container " + nameOrId + " is");
        }
        Map<String, String> labels = inspected.getConfig().getLabels();
        return labels == null ? Map.of() : labels;
    }

    /**
     * Whether a named volume exists, asked of that one name: {@code false} only when the runtime answers that it does
     * not, and empty when the runtime cannot be queried, so a caller acting on absence fails closed. It reads nothing
     * about any other volume on the daemon.
     */
    public Optional<Boolean> tryVolumePresent(String name) {
        try {
            dockerClient.inspectVolumeCmd(name).exec();
            return Optional.of(true);
        } catch (NotFoundException e) {
            return Optional.of(false);
        } catch (RuntimeException e) {
            LOG.warnv("Failed to inspect volume ''{0}'': {1}", name, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Capability names as a task definition or a caller gives them, with or without the
     * {@code CAP_} prefix and in any case. A name Docker does not know fails the create, as
     * {@code docker run --cap-add} does.
     */
    private static List<Capability> capabilities(List<String> names) {
        List<Capability> result = new ArrayList<>();
        for (String name : names) {
            String normalized = name.trim().toUpperCase(Locale.ROOT);
            if (normalized.startsWith("CAP_")) {
                normalized = normalized.substring("CAP_".length());
            }
            try {
                Capability capability = Capability.valueOf(normalized);
                if (!result.contains(capability)) {
                    result.add(capability);
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Unknown Linux capability: " + name, e);
            }
        }
        return result;
    }

    private HostConfig buildHostConfig(ContainerSpec spec) {
        boolean securityGroupWorkload = "true".equals(ContainerStorageHelper.labelValue(
                spec.labels(), ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL));
        if (securityGroupWorkload && spec.privileged()) {
            // The services refuse one first, naming their setting; this holds for any other caller.
            throw new IllegalStateException("Security groups cannot bind a privileged container: Docker would drop"
                    + " none of its capabilities, so it could change its namespace's firewall");
        }
        // Lambda output and exit streams are registered before start; the daemon can therefore
        // finish removing their captured runtime IDs even after Floci's shutdown budget expires.
        // EC2, other services, and the unlabelled code-volume helpers keep their containers.
        HostConfig hostConfig = HostConfig.newHostConfig().withAutoRemove(
                "lambda".equals(ContainerStorageHelper.labelValue(spec.labels(), ContainerStorageHelper.SERVICE_LABEL)));

        // Privileged mode (required for e.g. k3s containers)
        if (spec.privileged()) {
            hostConfig.withPrivileged(true);
        }
        LinuxOptions linux = spec.linuxOptions();
        if (linux.pidsLimit() != null) {
            hostConfig.withPidsLimit(linux.pidsLimit());
        }
        List<String> securityOptions = new ArrayList<>();
        if (linux.apparmorProfile() != null) {
            securityOptions.add("apparmor=" + linux.apparmorProfile());
        }
        if (linux.runtime() != null) {
            hostConfig.withRuntime(linux.runtime());
        }
        if (linux.noNewPrivileges()) {
            securityOptions.add("no-new-privileges:true");
        }
        if (!securityOptions.isEmpty()) {
            hostConfig.withSecurityOpts(securityOptions);
        }

        if (linux.pidMode() != null && !linux.pidMode().isBlank()) {
            hostConfig.withPidMode(linux.pidMode());
        }
        if (!linux.networkSysctls().isEmpty()) {
            hostConfig.withSysctls(linux.networkSysctls());
        }
        List<Capability> capDrop = new ArrayList<>();
        List<Capability> capAdd = capabilities(linux.capAdd());
        if (securityGroupWorkload) {
            // The security group is enforced inside the namespace the workload shares, so the
            // workload must not be able to rewrite it, whatever capabilities it adds. Docker
            // applies a named add over a drop, so the two are taken out of the adds as well; ALL
            // among the adds is every capability but the dropped ones, so it can stay. Docker
            // drops nothing from a privileged container, which is why one is refused above.
            capDrop.add(Capability.NET_ADMIN);
            capDrop.add(Capability.NET_RAW);
            capAdd.removeAll(capDrop);
        }
        for (Capability capability : capabilities(linux.capDrop())) {
            if (!capDrop.contains(capability)) {
                capDrop.add(capability);
            }
        }
        // The firewall helper only has to program nftables in the namespace it already owns,
        // which needs CAP_NET_ADMIN and nothing else that privileged mode would also grant.
        if ("true".equals(ContainerStorageHelper.labelValue(
                spec.labels(), ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL))
                && !capAdd.contains(Capability.NET_ADMIN)) {
            capAdd.add(Capability.NET_ADMIN);
        }
        if (!capDrop.isEmpty()) {
            hostConfig.withCapDrop(capDrop.toArray(new Capability[0]));
        }
        if (!capAdd.isEmpty()) {
            hostConfig.withCapAdd(capAdd.toArray(new Capability[0]));
        }
        if (!linux.devices().isEmpty()) {
            hostConfig.withDevices(linux.devices());
        }
        if (linux.shmSizeBytes() != null) {
            hostConfig.withShmSize(linux.shmSizeBytes());
        }
        if (!linux.tmpfs().isEmpty()) {
            hostConfig.withTmpFs(linux.tmpfs());
        }
        if (!linux.storageOpts().isEmpty()) {
            hostConfig.withStorageOpt(linux.storageOpts());
        }

        if (spec.cgroupnsMode() != null && !spec.cgroupnsMode().isBlank()) {
            hostConfig.withCgroupnsMode(spec.cgroupnsMode());
        }

        // Supplementary groups (Docker --group-add), e.g. to give a process access to a
        // group-shared volume without changing its primary uid/gid.
        if (spec.groupAdd() != null && !spec.groupAdd().isEmpty()) {
            hostConfig.withGroupAdd(spec.groupAdd());
        }

        // Memory limit
        if (spec.hasMemoryLimit()) {
            hostConfig.withMemory(spec.memoryBytes());
        } else {
            ContainerStorageHelper.applyServiceMemory(config, spec.labels(), hostConfig);
        }
        Map<String, Ulimit> resourceLimits = new TreeMap<>();
        for (Ulimit limit : linux.ulimits()) {
            resourceLimits.put(limit.getName(), limit);
        }
        spec.ulimits().forEach((name, limit) ->
                resourceLimits.put(name, new Ulimit(name, limit.soft(), limit.hard())));
        if (!resourceLimits.isEmpty()) {
            hostConfig.withUlimits(resourceLimits.values().toArray(Ulimit[]::new));
        }
        if (linux.memorySwapBytes() != null) {
            hostConfig.withMemorySwap(linux.memorySwapBytes());
        }
        if (linux.memorySwappiness() != null) {
            hostConfig.withMemorySwappiness(linux.memorySwappiness());
        }
        if (linux.oomScoreAdj() != null) {
            hostConfig.withOomScoreAdj(linux.oomScoreAdj());
        }


        // CPU quota and weight
        if (spec.nanoCpus() != null && spec.nanoCpus() > 0) {
            hostConfig.withNanoCPUs(clampToHostCpus(spec.nanoCpus()));
        }
        if (spec.cpuShares() != null && spec.cpuShares() > 0) {
            hostConfig.withCpuShares(spec.cpuShares());
        }
        if (spec.readonlyRootfs()) {
            hostConfig.withReadonlyRootfs(true);
        }
        if (spec.init()) {
            hostConfig.withInit(true);
        }

        // Port bindings — services decide whether to request them based on their
        // own in-container-vs-native logic. When Floci runs inside Docker, most
        // backends are reached via the docker network IP, so services omit the
        // binding. ECR's sibling registry is the exception: it always publishes
        // its port because host-side docker clients (and CDK in compat tests)
        // connect via localhost:<hostPort>.
        if (spec.publishesPorts()) {
            Ports ports = new Ports();
            for (Map.Entry<Integer, Integer> entry : spec.portBindings().entrySet()) {
                int containerPort = entry.getKey();
                int hostPort = entry.getValue();
                ports.bind(ExposedPort.tcp(containerPort), bindingFor(spec, containerPort, hostPort));
                LOG.debugv("Port binding: {0} -> {1}", String.valueOf(containerPort),
                        hostPort == 0 ? "dynamic" : String.valueOf(hostPort));
            }
            hostConfig.withPortBindings(ports);
        } else if (spec.hasPortBindings()) {
            LOG.infov("Container {0} joins network {1}, which publishes no host ports; it serves {2} directly there",
                    spec.name(), spec.networkMode(), spec.portBindings().keySet());
        }

        // Network mode: set during creation unless the container connects after start (see
        // connectsAfterStart). host, none and container:<id> publish nothing and cannot be
        // connected after creation, so they always go on the HostConfig.
        if (spec.networkMode() != null && !spec.networkMode().isBlank() && !connectsAfterStart(spec)) {
            hostConfig.withNetworkMode(spec.networkMode());
        }

        // Mounts (named volumes, bind mounts)
        if (spec.mounts() != null && !spec.mounts().isEmpty()) {
            hostConfig.withMounts(spec.mounts());
        }

        // Legacy binds
        if (spec.binds() != null && !spec.binds().isEmpty()) {
            hostConfig.withBinds(spec.binds().toArray(new Bind[0]));
        }

        if (spec.volumesFrom() != null && !spec.volumesFrom().isEmpty()) {
            hostConfig.withVolumesFrom(spec.volumesFrom());
        }

        // Docker rejects extra_hosts together with container:<id> network mode. Containers
        // sharing another container's network namespace already inherit its network path.
        if (spec.extraHosts() != null && !spec.extraHosts().isEmpty()
                && !isContainerNetworkMode(spec.networkMode())) {
            hostConfig.withExtraHosts(spec.extraHosts().toArray(new String[0]));
        }

        // Log configuration (log rotation)
        if (spec.hasLogConfig()) {
            hostConfig.withLogConfig(spec.logConfig());
        }

        // DNS servers — used to inject Floci's embedded DNS so spawned containers
        // can resolve *.localhost.floci.io to Floci's Docker network IP. Docker rejects them
        // together with container:<id> network mode, where the resolver comes from that container.
        if (spec.dnsServers() != null && !spec.dnsServers().isEmpty()
                && !isContainerNetworkMode(spec.networkMode())) {
            hostConfig.withDns(spec.dnsServers().toArray(new String[0]));
        }

        // Device requests (GPUs). Only set when a caller asked: a daemon configured with an
        // accelerator runtime as its default must not start handing devices to every
        // container Floci launches.
        if (spec.hasDeviceRequests()) {
            hostConfig.withDeviceRequests(spec.deviceRequests());
        }

        return hostConfig;
    }

    /**
     * The host address a container port this manager publishes binds when its caller names none:
     * {@link PublishedPortAddress#LOOPBACK} or a configured address, or null for every interface.
     * A caller that publishes with an explicit address for a reason of its own (an address family,
     * say) uses it to keep that choice as narrow as the default.
     */
    public String defaultPublishedHostIp() {
        return publishedPortAddress.defaultHostIp();
    }

    /**
     * The host interface a published port binds to.
     *
     * <p>An explicit address from {@code portBindingHostIps} wins, so a caller that reads the
     * address from configuration keeps control of it. {@code loopbackPortBindings} is the fixed
     * form of the same decision, for a port that is an implementation detail and must never leave
     * the host. A port in neither binds {@link PublishedPortAddress}'s address, which follows Floci's
     * own listener: loopback when Floci is reachable on loopback only, every interface (Docker's own
     * default) otherwise.
     *
     * <p>A host port of 0 leaves the port to the daemon, and the endpoint is read back from
     * inspect after start. A port Floci picked itself would be probed where Floci runs, not where
     * the daemon binds it: on Docker Desktop that is the VM, whose ephemeral range lies inside the
     * Mac's, so a VM socket on the same number fails the start with "address already in use".
     */
    private Ports.Binding bindingFor(ContainerSpec spec, int containerPort, int hostPort) {
        String hostIp = spec.portBindingHostIps() == null
                ? null
                : spec.portBindingHostIps().get(containerPort);
        if (hostIp == null || hostIp.isBlank()) {
            hostIp = spec.loopbackPortBindings().contains(containerPort)
                    ? PublishedPortAddress.LOOPBACK
                    : publishedPortAddress.defaultHostIp();
        }
        return new Ports.Binding(hostIp, hostPort == 0 ? null : String.valueOf(hostPort));
    }

    /**
     * Holds a CPU quota to what the daemon will accept. Docker rejects a NanoCpus above the
     * host's CPU count ("range of CPUs is from 0.01 to 8.00, as there are only 8 CPUs
     * available"), while ECS accepts a task cpu of up to 196608 units, so a 16 vCPU task
     * asked for verbatim would simply fail to start on a smaller machine. Emulating the
     * larger task on fewer CPUs is closer to the caller's intent than refusing to run it.
     */
    /**
     * The NanoCpus a container created now gets for {@code nanoCpus}, held to the daemon's CPU count exactly as
     * {@code buildHostConfig} holds it, from the same cached daemon information. Empty when that information
     * cannot be read, so a caller comparing an existing container does not mistake a transient /info failure
     * for a different limit.
     */
    public Optional<Long> createdNanoCpus(long nanoCpus) {
        Info info = daemonCpuInfo();
        return info == null ? Optional.empty() : Optional.of(clampToHostCpus(nanoCpus));
    }

    private long clampToHostCpus(long nanoCpus) {
        Info info = daemonCpuInfo();
        Integer cpus = info == null ? null : info.getNCPU();
        if (cpus == null || cpus <= 0) {
            return nanoCpus;
        }
        long ceiling = cpus * NANO_CPUS_PER_CPU;
        if (nanoCpus <= ceiling) {
            return nanoCpus;
        }
        LOG.warnv("Requested {0} nanoCPUs but the Docker daemon reports {1} CPUs; clamping to {2}",
                nanoCpus, cpus, ceiling);
        return ceiling;
    }

    /** Whether an optional quota should be skipped for this launch. */
    public boolean cpuQuotaUnavailable() {
        Info info = daemonCpuInfo();
        return info == null || Boolean.FALSE.equals(info.getCpuCfsQuota());
    }

    /** Cache successful discovery only so a transient error can be retried on a later launch. */
    private Info daemonCpuInfo() {
        Info cached = daemonCpuInfo.get();
        if (cached != null) {
            return cached;
        }
        try {
            Info info = dockerClient.infoCmd().exec();
            daemonCpuInfo.compareAndSet(null, info);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read the Docker daemon's CPU information");
        }
        return daemonCpuInfo.get();
    }

    /**
     * Whether a container joins its network only after it starts. On Docker Desktop, naming the
     * network at creation together with port bindings suppresses the published ports, so a
     * container that publishes ports is created on the default bridge and connected afterwards.
     * Any other daemon publishes them on the named network, so the container is created there and
     * joins it alone. A daemon that cannot be asked is treated as Docker Desktop, and the answer is
     * kept either way, so a container's create and its start always take the same path.
     * A protected native namespace must start on its declared network.
     */
    private boolean connectsAfterStart(ContainerSpec spec) {
        if (!spec.publishesPorts()) {
            return false;
        }
        EmulatorConfig.NetworkConfig network = config.network();
        boolean nativeRouting = network != null && network.vpcRouting() != null && network.vpcRouting().enabled();
        boolean protectedNamespace = "true".equals(ContainerStorageHelper.labelValue(spec.labels(),
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL)) || !spec.linuxOptions().networkSysctls().isEmpty();
        return !(nativeRouting && protectedNamespace) && isDockerDesktop();
    }

    /**
     * Whether the daemon is Docker Desktop, where a container that publishes ports is created on the default bridge
     * ({@code connectsAfterStart}). A daemon that cannot be asked counts as Docker Desktop; the first answer is kept.
     */
    public boolean isDockerDesktop() {
        Boolean known = dockerDesktop.get();
        if (known != null) {
            return known;
        }
        boolean desktop = DockerDaemon.operatingSystem(dockerClient).map(DockerDaemon::isDockerDesktop).orElse(true);
        return dockerDesktop.compareAndSet(null, desktop) ? desktop : dockerDesktop.get();
    }

    /**
     * The networks the container is placed on: Docker's default bridge when it names no network, or names the bridge,
     * or publishes ports on Docker Desktop and so starts there ({@link #connectsAfterStart}) before it joins its own;
     * the network it names otherwise. None for {@code host}, {@code none} or another container's namespace.
     */
    private List<String> placementNetworks(ContainerSpec spec) {
        String mode = spec.networkMode();
        boolean named = mode != null && !mode.isBlank() && !"bridge".equals(mode) && !"default".equals(mode);
        if (named && (isContainerNetworkMode(mode) || "host".equals(mode) || "none".equals(mode))) {
            return List.of();
        }
        if (!named) {
            return List.of(DockerNetworkSubnets.DEFAULT_BRIDGE);
        }
        return connectsAfterStart(spec) ? List.of(DockerNetworkSubnets.DEFAULT_BRIDGE, mode) : List.of(mode);
    }

    private static boolean isContainerNetworkMode(String networkMode) {
        return networkMode != null && networkMode.startsWith(CONTAINER_NETWORK_MODE_PREFIX);
    }

    private static boolean isHostNetworkMode(InspectContainerResponse inspect) {
        HostConfig hostConfig = inspect.getHostConfig();
        return hostConfig != null && "host".equals(hostConfig.getNetworkMode());
    }

    private static String networkNamespaceOwner(InspectContainerResponse inspect) {
        HostConfig hostConfig = inspect.getHostConfig();
        String networkMode = hostConfig == null ? null : hostConfig.getNetworkMode();
        return isContainerNetworkMode(networkMode)
                ? networkMode.substring(CONTAINER_NETWORK_MODE_PREFIX.length())
                : null;
    }

    private ContainerInfo resolveEndpoints(String containerId, ContainerSpec spec) {
        if (spec.exposedPorts() == null || spec.exposedPorts().isEmpty()) {
            return new ContainerInfo(containerId, Map.of());
        }

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<Integer, EndpointInfo> endpoints = new HashMap<>();
        Set<Integer> unbound = new HashSet<>();

        for (int containerPort : spec.exposedPorts()) {
            if (publishedWithoutBinding(inspect, spec, containerPort)) {
                LOG.warnv("Container {0} has no published binding for port {1}; it may have exited already",
                        containerId, containerPort);
                unbound.add(containerPort);
            } else {
                endpoints.put(containerPort, resolveEndpoint(inspect, containerPort, spec.networkMode()));
            }
        }

        return new ContainerInfo(containerId, endpoints, Map.of(), unbound);
    }

    /**
     * Whether a port the spec publishes has no binding on the daemon's host, as with a container that exited
     * before it bound the port. Answering such a port with {@code localhost} and its container port would point
     * at whatever other server listens there, so the caller is refused that endpoint instead, as
     * {@link ContainerInfo#getEndpoint} does. Only a native Floci reads a published port; one in a container
     * dials the container's own address.
     */
    private boolean publishedWithoutBinding(InspectContainerResponse inspect, ContainerSpec spec, int containerPort) {
        return !containerDetector.isRunningInContainer()
                && spec.publishesPorts()
                && spec.portBindings().containsKey(containerPort)
                && nativeBinding(inspect, containerPort) == null;
    }

    private static Ports.Binding[] nativeBinding(InspectContainerResponse inspect, int containerPort) {
        Ports published = inspect.getNetworkSettings().getPorts();
        Ports.Binding[] binding = published == null ? null : published.getBindings().get(ExposedPort.tcp(containerPort));
        return binding == null || binding.length == 0 ? null : binding;
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort) {
        return resolveEndpoint(inspect, containerPort, null);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort,
                                         String preferredNetwork) {
        return resolveEndpoint(inspect, containerPort, preferredNetwork, false);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort,
                                         String preferredNetwork, boolean requireReachable) {
        if (!containerDetector.isRunningInContainer()) {
            // Native mode: the bound host port, on the daemon's host
            Ports.Binding[] binding = nativeBinding(inspect, containerPort);

            if (binding != null) {
                int hostPort = Integer.parseInt(binding[0].getHostPortSpec());
                return new EndpointInfo(nativeDialHost(binding[0].getHostIp()), hostPort);
            }
            if (requireReachable) {
                throw new IllegalStateException(
                        "Container " + inspect.getId() + " has no published binding for port " + containerPort);
            }
            // Creation can still expose an internal-only port to another container.
            return new EndpointInfo("localhost", containerPort);
        }
        String host = resolveReachableHost(inspect, preferredNetwork);
        if (requireReachable && (host == null || host.isBlank())) {
            throw new IllegalStateException(
                    "Container " + inspect.getId() + " has no reachable address for port " + containerPort);
        }
        return new EndpointInfo(host, containerPort);
    }

    /**
     * Whether a port published on loopback only ({@link ContainerBuilder.Builder#withLoopbackPortBinding}) is out of
     * Floci's reach: Floci runs natively and its Docker daemon is reached over SSH, so the port is bound on the remote
     * host's loopback, where no connection from Floci's host arrives.
     */
    public boolean loopbackPortsOutOfReach() {
        return !containerDetector.isRunningInContainer() && sshEndpoint.isRemote();
    }

    /**
     * The host a natively running Floci dials a binding published on {@code hostIp} on: the daemon's host for every
     * interface or {@code 127.0.0.1}, otherwise the address itself, bracketed when IPv6, since a port bound on one
     * specific address answers there only.
     */
    String nativeDialHost(String hostIp) {
        return PublishedPortAddress.specificHost(hostIp).orElseGet(sshEndpoint::publishedPortHost);
    }

    private String resolveReachableHost(InspectContainerResponse inspect, String preferredNetwork) {
        if (isHostNetworkMode(inspect)) {
            return "localhost";
        }
        String owner = networkNamespaceOwner(inspect);
        if (owner != null) {
            return resolveReachableHost(dockerClient.inspectContainerCmd(owner).exec(), preferredNetwork);
        }
        return resolveContainerIp(inspect, preferredNetwork);
    }

    private String resolveContainerIp(InspectContainerResponse inspect, String preferredNetwork) {
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks != null) {
            // Prefer the configured network so that when the container is on both
            // bridge (default) and the service network, we return the right IP.
            if (preferredNetwork != null) {
                for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
                    ContainerNetwork network = entry.getValue();
                    if (network != null && (preferredNetwork.equals(entry.getKey())
                            || preferredNetwork.equals(network.getNetworkID()))) {
                        String ip = network.getIpAddress();
                        if (ip != null && !ip.isBlank()) {
                            return ip;
                        }
                    }
                }
            }
            // Fall back to any network
            for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
                String ip = entry.getValue().getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
        }
        // Fallback to the global IP
        return inspect.getNetworkSettings().getIpAddress();
    }

    /**
     * Information about a created or adopted container.
     *
     * @param containerId the Docker container ID
     * @param endpoints map of container port to resolved endpoint (host:port for connection)
     * @param publishedHostPorts map of container port to the host port it is published on;
     *                           a port without a binding is absent
     * @param unboundPorts container ports the spec published that the daemon holds no binding for,
     *                     as with a container that exited before it bound them; they have no endpoint
     */
    public record ContainerInfo(
            String containerId,
            Map<Integer, EndpointInfo> endpoints,
            Map<Integer, Integer> publishedHostPorts,
            Set<Integer> unboundPorts
    ) {
        public ContainerInfo(String containerId, Map<Integer, EndpointInfo> endpoints,
                             Map<Integer, Integer> publishedHostPorts) {
            this(containerId, endpoints, publishedHostPorts, Set.of());
        }

        public ContainerInfo(String containerId, Map<Integer, EndpointInfo> endpoints) {
            this(containerId, endpoints, Map.of());
        }

        /**
         * Gets the endpoint for a specific container port.
         *
         * @throws IllegalStateException when the spec published the port and the daemon holds no binding for it:
         *         the container's server never listened there, and the container port on {@code localhost} may be
         *         another server's
         */
        public EndpointInfo getEndpoint(int containerPort) {
            if (unboundPorts.contains(containerPort)) {
                throw new IllegalStateException(
                        "Container " + containerId + " has no published binding for port " + containerPort);
            }
            return endpoints.get(containerPort);
        }

        /**
         * Gets the host port a container port is published on, regardless of whether
         * Floci itself runs inside a container. Empty when the port has no binding.
         */
        public OptionalInt publishedHostPort(int containerPort) {
            Integer published = publishedHostPorts.get(containerPort);
            return published != null ? OptionalInt.of(published) : OptionalInt.empty();
        }
    }

    /**
     * Network endpoint information for connecting to a container.
     *
     * @param host the host to connect to (localhost in native mode, container IP in Docker mode)
     * @param port the port to connect to
     */
    public record EndpointInfo(String host, int port) {
        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
