package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.transport.DockerHttpClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.AdditionalDockerNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.core.common.docker.DockerDaemon;
import io.floci.aws.core.common.docker.DockerExitEvents;
import io.floci.aws.core.common.docker.DockerFlags;
import io.floci.aws.core.common.docker.DockerPlatforms;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.core.common.docker.StreamingDocker;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.common.container.WorkloadEndpointEnvironment;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.EfsVolumeMount;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.AwsManagedLayers;
import io.floci.aws.services.lambda.HotReloadPathPolicy;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaLogDestinations;
import io.floci.aws.services.lambda.launcher.ExtensionShutdownWait.ExtensionExec;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFileSystemConfig;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.runtime.RuntimeApiPeers;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.services.lambda.runtime.RuntimeApiServerFactory;
import io.floci.core.docker.DockerHostResolver;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Starts and stops Docker containers for Lambda function execution.
 * Always starts the RuntimeApiServer before the container so the runtime
 * can connect immediately when the container boots.
 *
 * Code is injected into the container via the Docker API tar-copy endpoint
 * rather than a bind mount, so it works when Floci itself runs inside Docker.
 */
@ApplicationScoped
@Typed(ContainerLauncher.class)
public class ContainerLauncher implements LambdaRuntimeLauncher {

    private static final Logger LOG = Logger.getLogger(ContainerLauncher.class);
    private static final int MEMORY_MB_PER_VCPU = 1769;
    private static final String TASK_DIR = "/var/task";
    private static final String RUNTIME_DIR = "/var/runtime";

    /**
     * Default base prefix for the containers and code volumes Lambda spawns: the prefix this
     * emulator owns, so it cannot collide with a sibling Floci emulator on the same daemon.
     * A user-configured prefix still replaces it wholesale.
     */
    static final String DEFAULT_NAME_PREFIX = ContainerStorageHelper.NAME_PREFIX;
    /** A prefix must be a legal Docker name on its own: names must start alphanumeric. */
    private static final Pattern SAFE_NAME_PREFIX =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]*$");

    /**
     * The base name prefix for Lambda containers and code volumes:
     * {@code floci.services.lambda.container-name-prefix} when set and Docker-safe,
     * otherwise {@link #DEFAULT_NAME_PREFIX}.
     */
    static String resolveContainerNamePrefix(EmulatorConfig config) {
        String configured = config.services().lambda().containerNamePrefix()
                .map(String::trim).orElse("");
        if (configured.isEmpty()) {
            return DEFAULT_NAME_PREFIX;
        }
        if (!SAFE_NAME_PREFIX.matcher(configured).matches()) {
            LOG.warnv("Ignoring floci.services.lambda.container-name-prefix \"{0}\": not a valid "
                    + "Docker name prefix ([A-Za-z0-9][A-Za-z0-9_.-]*); using \"{1}\"",
                    configured, DEFAULT_NAME_PREFIX);
            return DEFAULT_NAME_PREFIX;
        }
        return configured;
    }

    private static final DateTimeFormatter LOG_STREAM_DATE_FMT = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final DockerClient streamingDocker;
    private final DockerHttpClient controlPlaneHttp;
    private final LambdaDnsResolver dnsResolver;
    private final ContainerLogStreamer logStreamer;
    private final ImageResolver imageResolver;
    private final RuntimeApiServerFactory runtimeApiServerFactory;
    private final DockerHostResolver dockerHostResolver;
    /** Whether the daemon delivers containers' connections through loopback; null until read. */
    private volatile Boolean throughLoopback;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final EcrRegistryManager ecrRegistryManager;
    private final LambdaLayerService layerService;
    private final LaunchedContainerAwsEnv awsEnv;
    private final LambdaExecutionRoleCredentials executionRoleCredentials;
    private final Ec2Service ec2Service;
    private final EfsService efsService;
    /** When off, each container's exit is watched with its own wait stream (ContainerExitWatcher). */
    private final DockerExitEvents exitEvents;
    private final LambdaContainerReconciler containerReconciler;
    /** The VPC address each VpcConfig function's container holds, returned once it is removed. */
    private final Map<String, VpcLease> vpcLeases = new ConcurrentHashMap<>();
    private final LambdaImagePullService imagePulls;
    private final LambdaFunctionStore functionStore;
    private final LambdaVpcNetworkManager vpcNetworkManager;
    /** Monotonic nanoseconds: every elapsed-time measurement in this class reads it. */
    private final LongSupplier nanoTime;
    private final Duration extensionShutdownBudget;

    /** How long a stop waits for SHUTDOWN-subscribed extensions, matching AWS's 2000 ms budget. */
    static final Duration EXTENSION_SHUTDOWN_BUDGET = Duration.ofSeconds(2);
    /** The SIGTERM window the runtime always gets after the extensions, in Docker's whole seconds. */
    private static final int RUNTIME_SHUTDOWN_GRACE_SECONDS = 1;

    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials) {
        this(containerBuilder, lifecycleManager, logStreamer, imageResolver, runtimeApiServerFactory,
                dockerHostResolver, config, ecrRegistryManager, layerService, awsEnv,
                executionRoleCredentials, null);
    }

    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             LambdaFunctionStore functionStore) {
        this(containerBuilder, lifecycleManager, logStreamer, imageResolver, runtimeApiServerFactory,
                dockerHostResolver, config, ecrRegistryManager, layerService, awsEnv,
                executionRoleCredentials, functionStore, null);
    }

    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             LambdaFunctionStore functionStore,
                             LambdaVpcNetworkManager vpcNetworkManager) {
        this(containerBuilder, lifecycleManager, logStreamer, imageResolver, runtimeApiServerFactory,
                dockerHostResolver, config, ecrRegistryManager, layerService, awsEnv,
                executionRoleCredentials, functionStore, vpcNetworkManager, System::nanoTime, null);
    }

    ContainerLauncher(ContainerBuilder containerBuilder,
                      ContainerLifecycleManager lifecycleManager,
                      ContainerLogStreamer logStreamer,
                      ImageResolver imageResolver,
                      RuntimeApiServerFactory runtimeApiServerFactory,
                      DockerHostResolver dockerHostResolver,
                      EmulatorConfig config,
                      EcrRegistryManager ecrRegistryManager,
                      LambdaLayerService layerService,
                      LaunchedContainerAwsEnv awsEnv,
                      LambdaExecutionRoleCredentials executionRoleCredentials,
                      LambdaFunctionStore functionStore,
                      LambdaVpcNetworkManager vpcNetworkManager,
                      LongSupplier nanoTime) {
        this(containerBuilder, lifecycleManager, logStreamer, imageResolver, runtimeApiServerFactory,
                dockerHostResolver, config, ecrRegistryManager, layerService, awsEnv,
                executionRoleCredentials, functionStore, vpcNetworkManager, nanoTime, null);
    }

    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             DockerClient streamingDocker,
                             DockerHttpClient controlPlaneHttp,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             Ec2Service ec2Service,
                             DockerExitEvents exitEvents) {
        this(containerBuilder, lifecycleManager, streamingDocker, controlPlaneHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, exitEvents,
                null, null, null, System::nanoTime);
    }

    @Inject
    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             @StreamingDocker DockerClient streamingDocker,
                             DockerHttpClient controlPlaneHttp,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             Ec2Service ec2Service,
                             DockerExitEvents exitEvents,
                             LambdaFunctionStore functionStore,
                             LambdaVpcNetworkManager vpcNetworkManager,
                             LambdaImagePullService imagePulls, EfsService efsService) {
        this(containerBuilder, lifecycleManager, streamingDocker, controlPlaneHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, exitEvents,
                functionStore, vpcNetworkManager, imagePulls, System::nanoTime, efsService);
    }

    public ContainerLauncher(ContainerBuilder containerBuilder,
                      ContainerLifecycleManager lifecycleManager,
                      ContainerLogStreamer logStreamer,
                      ImageResolver imageResolver,
                      RuntimeApiServerFactory runtimeApiServerFactory,
                      DockerHostResolver dockerHostResolver,
                      EmulatorConfig config,
                      EcrRegistryManager ecrRegistryManager,
                      LambdaLayerService layerService,
                      LaunchedContainerAwsEnv awsEnv,
                      LambdaExecutionRoleCredentials executionRoleCredentials,
                      LambdaFunctionStore functionStore,
                      LambdaVpcNetworkManager vpcNetworkManager,
                      LambdaImagePullService imagePulls) {
        this(containerBuilder, lifecycleManager, logStreamer, imageResolver, runtimeApiServerFactory,
                dockerHostResolver, config, ecrRegistryManager, layerService, awsEnv, executionRoleCredentials,
                functionStore, vpcNetworkManager, System::nanoTime, imagePulls);
    }

    ContainerLauncher(ContainerBuilder containerBuilder,
                      ContainerLifecycleManager lifecycleManager,
                      ContainerLogStreamer logStreamer,
                      ImageResolver imageResolver,
                      RuntimeApiServerFactory runtimeApiServerFactory,
                      DockerHostResolver dockerHostResolver,
                      EmulatorConfig config,
                      EcrRegistryManager ecrRegistryManager,
                      LambdaLayerService layerService,
                      LaunchedContainerAwsEnv awsEnv,
                      LambdaExecutionRoleCredentials executionRoleCredentials,
                      LambdaFunctionStore functionStore,
                      LambdaVpcNetworkManager vpcNetworkManager,
                      LongSupplier nanoTime, LambdaImagePullService imagePulls) {
        this(containerBuilder, lifecycleManager, lifecycleManager.getDockerClient(), null, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config,
                new RegionResolver(config.defaultRegion(), config.defaultAccountId()), ecrRegistryManager, layerService,
                awsEnv, executionRoleCredentials, null, null, functionStore, vpcNetworkManager, imagePulls, nanoTime);
    }

    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             @StreamingDocker DockerClient streamingDocker,
                             DockerHttpClient controlPlaneHttp,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             Ec2Service ec2Service,
                             DockerExitEvents exitEvents,
                             LambdaFunctionStore functionStore,
                             LambdaVpcNetworkManager vpcNetworkManager,
                             LambdaImagePullService imagePulls) {
        this(containerBuilder, lifecycleManager, streamingDocker, controlPlaneHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, exitEvents,
                functionStore, vpcNetworkManager, imagePulls, System::nanoTime, null);
    }

    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             @StreamingDocker DockerClient streamingDocker,
                             DockerHttpClient controlPlaneHttp,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             Ec2Service ec2Service,
                             EfsService efsService,
                             DockerExitEvents exitEvents) {
        this(containerBuilder, lifecycleManager, streamingDocker, controlPlaneHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, exitEvents,
                null, null, null, System::nanoTime, efsService);
    }

    ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             DockerClient streamingDocker,
                             DockerHttpClient controlPlaneHttp,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             Ec2Service ec2Service,
                             DockerExitEvents exitEvents,
                             LambdaFunctionStore functionStore,
                             LambdaVpcNetworkManager vpcNetworkManager,
                             LambdaImagePullService imagePulls,
                             LongSupplier nanoTime) {
        this(containerBuilder, lifecycleManager, streamingDocker, controlPlaneHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, exitEvents,
                functionStore, vpcNetworkManager, imagePulls, nanoTime, null);
    }

    ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             DockerClient streamingDocker,
                             DockerHttpClient controlPlaneHttp,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             Ec2Service ec2Service,
                             DockerExitEvents exitEvents,
                             LambdaFunctionStore functionStore,
                             LambdaVpcNetworkManager vpcNetworkManager,
                             LambdaImagePullService imagePulls,
                             LongSupplier nanoTime, EfsService efsService) {
        this(containerBuilder, lifecycleManager, streamingDocker, controlPlaneHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, exitEvents,
                functionStore, vpcNetworkManager, imagePulls, nanoTime, efsService, EXTENSION_SHUTDOWN_BUDGET);
    }

    /** Lets tests set the extension shutdown budget; {@code nanoTime} measures it. */
    ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             DockerClient streamingDocker,
                             DockerHttpClient controlPlaneHttp,
                             ContainerLogStreamer logStreamer,
                             ImageResolver imageResolver,
                             RuntimeApiServerFactory runtimeApiServerFactory,
                             DockerHostResolver dockerHostResolver,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             EcrRegistryManager ecrRegistryManager,
                             LambdaLayerService layerService,
                             LaunchedContainerAwsEnv awsEnv,
                             LambdaExecutionRoleCredentials executionRoleCredentials,
                             Ec2Service ec2Service,
                             DockerExitEvents exitEvents,
                             LambdaFunctionStore functionStore,
                             LambdaVpcNetworkManager vpcNetworkManager,
                             LambdaImagePullService imagePulls,
                             LongSupplier nanoTime, EfsService efsService,
                             Duration extensionShutdownBudget) {
        this.exitEvents = exitEvents;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.streamingDocker = streamingDocker;
        this.controlPlaneHttp = controlPlaneHttp;
        this.logStreamer = logStreamer;
        this.imageResolver = imageResolver;
        this.runtimeApiServerFactory = runtimeApiServerFactory;
        this.dockerHostResolver = dockerHostResolver;
        this.config = config;
        this.regionResolver = regionResolver;
        this.ecrRegistryManager = ecrRegistryManager;
        this.layerService = layerService;
        this.awsEnv = awsEnv;
        this.executionRoleCredentials = executionRoleCredentials;
        this.ec2Service = ec2Service;
        this.efsService = efsService;
        this.containerReconciler = new LambdaContainerReconciler(config, lifecycleManager);
        this.dnsResolver = new LambdaDnsResolver(containerBuilder, lifecycleManager, config);
        this.functionStore = functionStore;
        this.vpcNetworkManager = vpcNetworkManager;
        this.nanoTime = nanoTime;
        this.extensionShutdownBudget = extensionShutdownBudget;
        this.imagePulls = imagePulls;
        this.populateSemaphore = new Semaphore(resolvePopulateConcurrency(config));
    }

    @PostConstruct
    void init() {
        volumeCleanupScheduler.scheduleAtFixedRate(this::cleanupSupersededVolumes,
                VOLUME_CLEANUP_GRACE_MS, VOLUME_CLEANUP_GRACE_MS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() {
        volumeCleanupScheduler.shutdownNow();
    }

    public ContainerHandle launch(LambdaFunction fn) {
        return launch(fn, false);
    }

    public void removeLeftoverContainers() {
        containerReconciler.reconcile();
    }

    @Override
    public boolean supportsProvisionedConcurrency() {
        return true;
    }

    @Override
    public ContainerHandle launchProvisioned(LambdaFunction fn) {
        return launch(fn, true);
    }

    private ContainerHandle launch(LambdaFunction fn, boolean provisioned) {
        LOG.infov("Launching container for function: {0}", fn.getFunctionName());

        // For Zip functions, verify code exists before allocating any resources.
        // Hot-reload functions use a bind-mount: the path is checked against the hot-reload
        // allow-list in force now, and the Docker daemon checks that it exists at start.
        // Image functions carry an imageUri rather than a local path.
        String hotReloadMount = fn.isHotReload() ? HotReloadPathPolicy.launchPath(config, fn) : null;
        if (!fn.isHotReload() && !"Image".equals(fn.getPackageType())) {
            if (fn.getCodeLocalPath() == null) {
                // A null path used to skip validation entirely, which made the one state that
                // always means "no code" the one state never checked: the container started
                // empty, the runtime logged an ImportModuleError nobody saw, and the caller
                // waited out the whole function timeout. Failing here surfaces a dropped code
                // field at its cause instead of as a timeout somewhere else (#1987).
                throw new RuntimeException("No code location for function '"
                        + fn.getFunctionName() + "'"
                        + ("$LATEST".equals(fn.getVersion()) ? "" : " version " + fn.getVersion())
                        + " (function has no deployed code)");
            }
            Path codePath = Path.of(fn.getCodeLocalPath());
            if (!Files.exists(codePath)) {
                throw new RuntimeException("Code directory not found for function '"
                        + fn.getFunctionName() + "': " + fn.getCodeLocalPath()
                        + " (function may have been deleted or updated)");
            }
        }

        removeLeftoverContainers();
        // Start Runtime API server first so container can connect on boot
        RuntimeApiServer runtimeApiServer = runtimeApiServerFactory.create();
        runtimeApiServer.setFunctionMetadata(fn.getFunctionName(), fn.getVersion(), fn.getHandler(),
                fn.getAccountId());

        // Everything after the runtime-api server is allocated runs inside one try/catch: a failure
        // ANYWHERE below — image/host resolve, the code-volume populate (ensureCodeVolume), the spec
        // build, or the create/copy/start — must release that runtime-api port (and reap any
        // half-built container). Otherwise a cold-start burst that trips the Docker daemon leaks one
        // runtime-api port per failed attempt and eventually exhausts the pool, so launches keep
        // failing even after the daemon recovers.
        String containerId = null;
        Closeable logHandle = null;
        ContainerExitWatcher exitWatcher = null;
        boolean registeredForExitEvents = false;
        AppConfigAgentRelay.Relay agentRelay = null;
        // Hoisted alongside containerId, for the same reason: the resolved volume name (if any)
        // must be visible in the catch block below to release its in-flight reference on any
        // failure path, not just the one where useCodeVolume's block itself throws.
        String reservedCodeVolume = null;
        String dnsResolverVolume = null;
        Optional<SessionCreds> roleCredentials = Optional.empty();
        LambdaVpcNetworkManager.Attachment vpcNetwork = null;
        try {

        DockerFlags dockerFlags = configuredDockerFlags();
        // Resolve the image for the same platform used by container creation.
        String image = "Image".equals(fn.getPackageType()) && fn.getImageUri() != null
                ? fn.getImageUri()
                : imageResolver.resolve(fn.getRuntime(), requestedDockerPlatform(fn, dockerFlags).orElse(null));

        // If this is an AWS-shaped ECR URI, rewrite it to Floci's loopback registry
        image = ecrRegistryManager.rewriteImageUri(image);

        // Determine host address reachable from container
        String hostAddress = dockerHostResolver.resolve();
        String runtimeApiEndpoint = hostAddress + ":" + runtimeApiServer.getPort();

        // Give the container a human-readable name (needed for log stream name below)
        String shortId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String containerName = ContainerStorageHelper.prefixedDockerName(config,
                resolveContainerNamePrefix(config), fn.getFunctionName() + "-" + shortId);

        // CloudWatch log coordinates — computed here so they can be injected as env vars
        String cwLogGroup  = LambdaLogDestinations.logGroup(fn);
        String cwLogStream = LOG_STREAM_DATE_FMT.format(LocalDate.now()) + "/"
                + LambdaLogDestinations.logStreamSuffix(fn, shortId);
        String lambdaRegion = regionResolver.regionOf(fn.getFunctionArn());
        String lambdaAccountId = AwsArnUtils.accountOrDefault(fn.getFunctionArn(), config.defaultAccountId());

        List<String> env = LambdaRuntimeEnv.of(fn, runtimeApiEndpoint, cwLogGroup, cwLogStream);
        // Region, credentials and the Floci endpoint the SDK should target: the same baseline
        // Floci gives every launched container. When the host ~/.aws is mounted (awsConfigPath),
        // the SDK discovers credentials from /opt/aws-config instead of injected credentials.
        Optional<String> awsConfigPath = config.services().lambda().awsConfigPath()
                .filter(s -> !s.isBlank());
        if (awsConfigPath.isEmpty()) {
            roleCredentials = executionRoleCredentials.forFunction(fn);
        }
        boolean useEmbeddedDns = dockerFlags.dnsServers().isEmpty();
        if (vpcNetworkManager != null) {
            vpcNetwork = vpcNetworkManager.prepare(fn, containerName, hostAddress,
                    runtimeApiServer.getPort(), dockerFlags).orElse(null);
        }
        Optional<String> awsConfigMount = awsConfigPath.isPresent() ? Optional.of("/opt/aws-config") : Optional.empty();
        env.addAll(awsEnv.sdkBaselineEnv(lambdaRegion, awsConfigMount,
                awsEnv.flociEndpointWithTls(useEmbeddedDns), roleCredentials, lambdaAccountId,
                LaunchedContainerAwsEnv.Launch.of("Lambda")));
        // The function reaches AWS by its regional names when Floci answers them and is its resolver: the one its
        // protected namespace names, or the embedded DNS on its network. Never with the host's credentials in it.
        LambdaVpcNetworkManager.Attachment namespace = vpcNetwork;
        Optional<SessionCreds> sessionCredentials = roleCredentials;
        if (WorkloadEndpointEnvironment.removesEndpointVariables(config, "Lambda", vpcNetwork != null,
                () -> functionWithoutFlociResolver(namespace, useEmbeddedDns),
                () -> !awsEnv.forwardsHostCredentials(awsConfigMount, sessionCredentials, lambdaAccountId) ? null
                        : awsConfigMount.isPresent() ? WorkloadEndpointEnvironment.MOUNTED_AWS_CONFIG
                        : WorkloadEndpointEnvironment.HOST_CREDENTIALS)) {
            WorkloadEndpointEnvironment.strip(env);
        }
        LambdaRuntimeEnv.addFunctionEnvironment(env, fn, roleCredentials.isPresent());
        if (provisioned) {
            env.removeIf(value -> value.startsWith("AWS_LAMBDA_INITIALIZATION_TYPE="));
            env.add("AWS_LAMBDA_INITIALIZATION_TYPE=provisioned-concurrency");
        }

        // Memory and swap together at the function's MemorySize, so the container cannot swap
        // and has what Lambda gives the function, whatever swap the host has.
        int memoryMb = fn.getMemorySize();
        long memoryBytes = (long) memoryMb * 1024 * 1024;
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withEnv(env)
                .withMemoryBytes(memoryBytes)
                .withMemorySwapBytes(memoryBytes)
                .withInit()
                .withDockerNetwork(config.services().lambda().dockerNetwork())
                .withLogRotation();
        List<String> configuredExtraHosts = config.services().lambda().extraHosts().orElse(List.of());
        if (config.services().lambda().scaleCpuWithMemory()) {
            if (memoryMb < LambdaFunction.MIN_MEMORY_MB || memoryMb > LambdaFunction.MAX_MEMORY_MB) {
                LOG.warnv("Skipping CPU scaling for Lambda {0}: stored MemorySize {1} MB is outside the supported range",
                        fn.getFunctionName(), memoryMb);
            } else if (lifecycleManager.cpuQuotaUnavailable()) {
                LOG.warnv("Skipping CPU scaling for Lambda {0}: Docker CPU quota support is unavailable",
                        fn.getFunctionName());
            } else {
                specBuilder.withNanoCpus(memoryMb * 1_000_000_000L / MEMORY_MB_PER_VCPU);
            }
        }
        applyDockerFlags(specBuilder, dockerFlags);
        // No raw sockets, as AWS Lambda gives a function none: without them a function cannot forge another
        // container's address, which is what its Runtime API server tells its own runtime by.
        specBuilder.withCapDrop("NET_RAW");
        specBuilder.withLabels(ContainerStorageHelper.resourceIdentityLabels(
                "lambda", fn.getFunctionName(), lambdaAccountId, lambdaRegion));
        specBuilder.withLabels(containerReconciler.ownershipLabels());
        specBuilder.inVpcOf(lambdaAccountId, lambdaRegion, fn.getVpcId(), LambdaVpcNetworkManager.ids(fn, "SubnetIds"));

        specBuilder.withEmbeddedDns();
        List<String> additionalNetworks = configuredAdditionalDockerNetworks();
        if (vpcNetwork != null) {
            specBuilder.withNetworkMode("container:" + vpcNetwork.helperId())
                    .withLabels(Map.of(ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL, "true",
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)));
        }
        // A container image's runtime is its own, Java as likely as any.
        if ("Image".equals(fn.getPackageType())
                || (isJavaRuntime(fn.getRuntime()) && !mountsRuntimeJavaTrustStore(dockerFlags, image))) {
            specBuilder.withJavaTrustStore();
        }
        // A managed runtime reads the CA bundle's variables, or the Java trust store above, so its SDK can name
        // Floci over https as it names AWS, and the URLs it presigns are https too. A custom runtime or a
        // container image may run a binary that reads neither, a native image say, so it keeps http.
        if (!"Image".equals(fn.getPackageType()) && fn.getRuntime() != null && !isProvidedRuntime(fn.getRuntime())) {
            awsEnv.httpsFlociEndpoint(useEmbeddedDns).ifPresent(specBuilder::withHttpsFlociEndpoint);
        }

        // Inject extra hosts entries into the container if present. Split on the FIRST
        // colon, mirroring docker --add-host: hostnames cannot contain colons, but IPv6
        // addresses do (e.g. "db.internal:2001:db8::1").
        configuredExtraHosts.forEach(entry -> {
            int sep = entry.indexOf(':');
            if (sep <= 0 || sep == entry.length() - 1) {
                LOG.warnv("Ignoring malformed lambda extra-hosts entry (expected hostname:ip): {0}", entry);
                return;
            }
            specBuilder.withExtraHost(entry.substring(0, sep), entry.substring(sep + 1));
        });
        specBuilder.withHostDockerInternalOnLinux();

        // Whether /var/task is served from a shared read-only volume (large code) or copied
        // directly into this container (small code). Decided once here so both the spec (below)
        // and the create->start copy block agree.
        boolean useCodeVolume = false;
        if (hotReloadMount != null) {
            specBuilder.withReadOnlyBind(hotReloadMount, TASK_DIR);
        } else if (fn.getCodeLocalPath() != null) {
            useCodeVolume = shouldUseCodeVolume(Path.of(fn.getCodeLocalPath()));
            if (useCodeVolume) {
                // Large code: mount /var/task from a read-only volume that is populated ONCE per
                // code version, instead of tar-copying its code (e.g. ~34k node_modules files) into
                // every container. That copy cost ~95s per cold start on Docker Desktop (small-file
                // overlay I/O) and, run many-at-once, saturated the daemon so even `docker create`
                // ballooned to ~80s. A pre-populated volume mounts in ~0.2s and is shared read-only
                // by all containers of the function — matching AWS, where /var/task is read-only.
                reservedCodeVolume = ensureCodeVolume(fn, image);
                if (reservedCodeVolume != null) {
                    specBuilder.withNamedVolume(reservedCodeVolume, TASK_DIR, true);
                } else {
                    // The volume's name is held by one this Floci did not create: it is neither written to nor
                    // mounted, and the code is copied into this container as small code is.
                    useCodeVolume = false;
                }
            }
            // Small code takes the original per-container direct copy below (no volume): it's fast
            // enough that a shared volume's helper round-trip would only add cold-start latency.
        }

        if (fn.getFileSystemConfigs() != null && !fn.getFileSystemConfigs().isEmpty()) {
            fn.getFileSystemConfigs().forEach(fileSystem -> mountEfsVolume(specBuilder, fileSystem));
        }

        // For Image package type use ImageConfig.Command/EntryPoint/WorkingDirectory if set, otherwise fall back to Handler (Zip-style)
        if ("Image".equals(fn.getPackageType())) {
            if (fn.getImageConfigEntryPoint() != null && !fn.getImageConfigEntryPoint().isEmpty()) {
                specBuilder.withEntrypoint(fn.getImageConfigEntryPoint());
            }
            if (fn.getImageConfigCommand() != null && !fn.getImageConfigCommand().isEmpty()) {
                specBuilder.withCmd(fn.getImageConfigCommand());
            }
            if (fn.getImageConfigWorkingDirectory() != null && !fn.getImageConfigWorkingDirectory().isBlank()) {
                specBuilder.withWorkingDir(fn.getImageConfigWorkingDirectory());
            }
        } else if (fn.getHandler() != null && !fn.getHandler().isBlank()) {
            specBuilder.withCmd(fn.getHandler());
        }

        // Mount host AWS config into Lambda container (read-only) for SDK credential discovery
        awsConfigPath.ifPresent(hostPath -> {
            if (!Files.isDirectory(Path.of(hostPath))) {
                LOG.warnv("awsConfigPath ''{0}'' does not exist or is not a directory; "
                        + "Lambda containers may fail to discover credentials", hostPath);
            }
            specBuilder.withReadOnlyBind(hostPath, "/opt/aws-config");
        });

        // The resolver helper runs the function's image, so it is created through the same authorized pull.
        dnsResolverVolume = dnsResolver.prepare(specBuilder,
                requestedDockerPlatform(fn, dockerFlags).orElse(null), helper -> createContainer(helper, fn, dockerFlags));
        ContainerSpec spec = specBuilder.build();

        // Create container without starting — provided.* runtimes exec
        // /var/runtime/bootstrap on start, so code must be copied first.
        containerId = createContainer(spec, fn, dockerFlags);
        LOG.infov("Created container {0} for function {1}", containerId, fn.getFunctionName());
        // Docker now holds the real container-to-volume reference, which removeVolume's own in-use
        // check protects from here on - release the in-flight marker that stood in for it before
        // this point, and null it out so the catch block below doesn't release it a second time.
        releaseCodeVolumeReference(reservedCodeVolume);
        reservedCodeVolume = null;

        // Copy code into container via Docker API tar stream (works inside Docker too).
        // Hot-reload functions skip the tar-copy — the bind-mount already wires the host path.
        DockerClient dockerClient = lifecycleManager.getDockerClient();
        AdditionalDockerNetworks.attach(dockerClient, containerId, additionalNetworks);
        if (!fn.isHotReload() && fn.getCodeLocalPath() != null) {
            Path codePath = Path.of(fn.getCodeLocalPath());

            // Large code (useCodeVolume): /var/task is supplied by the read-only named volume
            // mounted on the spec above (populated once per code version) — no per-container copy.
            // Small code: copy it directly into /var/task on this container (the original fast path,
            // cheap enough that a shared volume's helper round-trip would only add cold-start latency).
            if (!useCodeVolume) {
                copyDirToContainer(dockerClient, containerId, codePath, TASK_DIR, fn.getFunctionName());
            }

        }

        // 3. Copy layer contents into /opt (layers are merged in order)
        if (fn.getLayers() != null && !fn.getLayers().isEmpty()) {
            for (String layerArn : fn.getLayers()) {
                if (AwsManagedLayers.find(layerArn).isPresent()) {
                    // Floci has no content of a layer AWS publishes: its extension needs none, or the relay below serves it.
                    continue;
                }
                LambdaLayerVersion layer = layerService.resolveLayerByArnForAccount(
                        layerArn, lambdaAccountId, lambdaRegion);
                if (provisioned && (layer == null || layer.getCodeLocalPath() == null
                        || !Files.isDirectory(Path.of(layer.getCodeLocalPath())))) {
                    throw new IllegalStateException("Configured layer is unavailable for provisioned initialization: "
                            + layerArn);
                }
                if (layer != null && layer.getCodeLocalPath() != null) {
                    Path layerPath = Path.of(layer.getCodeLocalPath());
                    if (Files.exists(layerPath)) {
                        copyDirToContainer(dockerClient, containerId, layerPath, "/opt", fn.getFunctionName());
                        LOG.debugv("Copied layer {0} into container {1} at /opt", layerArn, containerId);
                    } else {
                        LOG.warnv("Layer code path not found for {0}: {1}", layerArn, layer.getCodeLocalPath());
                    }
                } else {
                    LOG.warnv("Could not resolve layer ARN: {0} for function {1}", layerArn, fn.getFunctionName());
                }
            }
        }

        // The base image invokes /var/runtime/bootstrap. Delegate to the original
        // package bootstrap, or the merged layers when the package has none.
        // This also works with hot-reload and read-only code-volume mounts.
        if (isProvidedRuntime(fn.getRuntime()) && !"Image".equals(fn.getPackageType())) {
            RetryingTarCopier.copyBytes(dockerClient, containerId, RUNTIME_DIR, "bootstrap",
                    ProvidedRuntimeBootstrap.SCRIPT.getBytes(StandardCharsets.UTF_8), 0755,
                    COPY_MAX_ATTEMPTS, COPY_RETRY_BACKOFF_MS);
        }

        // AWS runs an image as its own user, not the image's USER; init fails when that user
        // cannot enter the working directory.
        if ("Image".equals(fn.getPackageType())) {
            List<String> mountPaths = fn.getFileSystemConfigs() == null ? List.of()
                    : fn.getFileSystemConfigs().stream().map(LambdaFileSystemConfig::getLocalMountPath).toList();
            WorkingDirectoryAccess.requireLambdaUserCanEnter(dockerClient, controlPlaneHttp, containerId, mountPaths);
        }

        if (vpcNetwork == null) {
            joinVpcNetwork(fn, containerId, lambdaAccountId, lambdaRegion);
        }

        LogDestination logDestination = new LogDestination(
                lambdaAccountId, cwLogGroup, cwLogStream, lambdaRegion);
        logStreamer.ensureLogGroupAndStreamForAccount(
                lambdaAccountId, cwLogGroup, cwLogStream, lambdaRegion);
        Duration readinessBudget = Duration.ofSeconds(config.docker().connectionRequestTimeoutSeconds());
        long readinessDeadline = nanoTime.getAsLong() + readinessBudget.toNanos();
        if (exitEvents != null && exitEvents.enabled()) {
            registeredForExitEvents = true;
            exitEvents.register(containerId, runtimeApiServer::handleRuntimeProcessExited);
        } else {
            exitWatcher = ContainerExitWatcher.watchBeforeStart(dockerClient, streamingDocker, containerId,
                    runtimeApiServer::handleRuntimeProcessExited, readinessBudget);
        }
        logHandle = logStreamer.attachBeforeStartForAccount(
                lambdaAccountId, containerId, cwLogGroup, cwLogStream, lambdaRegion,
                "lambda:" + fn.getFunctionName(),
                Duration.ofNanos(Math.max(0, readinessDeadline - nanoTime.getAsLong())));
        Objects.requireNonNull(logHandle, "Lambda output stream was not attached before start");
        if (exitWatcher != null) {
            exitWatcher.requireHealthy();
        }

        // Output and NEXT_EXIT are acknowledged before a fast runtime can exit and be removed.
        if (config.services().iam().lambdaIdentityVerificationEnabled() && roleCredentials.isPresent()) {
            executionRoleCredentials.bindContainer(fn, roleCredentials.get().accessKeyId(), containerId);
        }
        lifecycleManager.startCreated(containerId, spec);
        pinRuntimePeers(runtimeApiServer, containerId);
        runtimeApiServer.markContainerStarted();
        if (exitWatcher != null) {
            exitWatcher.containerStarted();
        }
        if (config.services().iam().lambdaIdentityVerificationEnabled() && roleCredentials.isPresent()) {
            try {
                executionRoleCredentials.bindStartedContainer(fn, roleCredentials.get().accessKeyId(), containerId,
                        dockerClient.inspectContainerCmd(containerId).exec().getState().getStartedAt());
            } catch (RuntimeException unavailable) {
                // Normal execution remains available; identity verification fails closed without this seal.
                LOG.debug("Could not seal Lambda execution start time");
            }
        }
        // The AppConfig agent is an extension AWS starts before the function's init, which may already read from it.
        agentRelay = startAppConfigAgent(fn, containerId, vpcNetwork, lambdaAccountId, lambdaRegion,
                roleCredentials.map(SessionCreds::accessKeyId).orElse(null), useEmbeddedDns);
        // Initialization may make authenticated calls while invocation admission waits on the probe.
        LambdaContainerReadiness.await(dockerClient, containerId,
                config.services().lambda().containerReadinessCommand(),
                config.services().lambda().containerReadinessTimeoutSeconds());
        // Real AWS's runtime interface client discovers and launches every binary under
        // /opt/extensions/ as a sibling process to the main entrypoint before the runtime is
        // considered ready; Floci only runs the image's own ENTRYPOINT/CMD, so extensions
        // (e.g. aws-lambda-web-adapter) never start without this. Best-effort: an extension
        // launch failure shouldn't fail the whole container launch, since a function with no
        // extensions is the common case and this must be a no-op for it.
        Map<String, ExtensionExec> extensionExecs = launchExtensions(
                dockerClient, containerId, fn.getFunctionName(), runtimeApiServer, logDestination, provisioned);

        // Init-readiness barrier: the execs above are detached, so without waiting here the caller
        // could enqueue the first invocation before an extension is ready to receive it — the
        // adapter would silently miss that invoke. Real AWS likewise holds the environment out of
        // service until every extension is init-ready, which it defines as the extension's first
        // /extension/event/next rather than its register call. A no-extensions function (the
        // common case) does not wait at all; a timeout is non-fatal, since a container that serves
        // invocations without a slow extension is strictly better than failing the launch.
        if (!provisioned) {
            awaitExtensionReadiness(runtimeApiServer, fn.getFunctionName());
        }

        ContainerHandle handle = new ContainerHandle(
                containerId, fn.getFunctionName(), runtimeApiServer, ContainerState.WARM, fn.isHotReload(),
                roleCredentials.map(SessionCreds::accessKeyId).orElse(null),
                LambdaExecutionRoleCredentials.sessionAccountId(fn), vpcNetwork);
        handle.setDnsResolverVolume(dnsResolverVolume);
        handle.setAppConfigAgentRelay(agentRelay);

        handle.setLogStream(logHandle);
        handle.setLogTailReader(initialization -> InvocationLogTail.captureDocker(dockerClient, handle.getContainerId(), initialization));
        handle.setExitWatcher(exitWatcher);
        handle.setExtensionExecs(extensionExecs);

        return handle;
        } catch (RuntimeException e) {
            // Launch failed somewhere after the runtime-api server was allocated — image/host
            // resolve, the code-volume populate, the spec build, a create/copy/start under Docker
            // load, or the log-stream attach. Free the runtime-api port (else a cold-start burst
            // leaks one per attempt and exhausts the pool) and reap any half-built container (leaked
            // "Created" containers bog the daemon and starve reuse). containerId is null when we
            // failed before the container was created (e.g. an ensureCodeVolume populate failure).
            if (e instanceof DockerCapacityExceededException) {
                // A full Docker budget is a throttle the caller sees, not a failed launch.
                LOG.warnv("Not launching a container for function {0}: {1}", fn.getFunctionName(), e.getMessage());
            } else {
                LOG.errorv("Container launch failed for function {0}; cleaning up: {1}",
                        fn.getFunctionName(), e.getMessage());
            }
            runtimeApiServer.quiesce();
            if (agentRelay != null) {
                // The relay lives in the failed container's namespace and serves its token: neither may outlive it.
                appConfigAgentRelay.stop(agentRelay);
            }
            if (registeredForExitEvents) {
                exitEvents.unregister(containerId);
            }
            if (exitWatcher != null) {
                exitWatcher.cancel();
            }
            boolean workloadRetained = false;
            if (containerId != null) {
                try {
                    if (vpcNetwork != null) {
                        lifecycleManager.stopAndRemoveStrict(containerId, logHandle, 1);
                    } else {
                        lifecycleManager.stopAndRemoveStrict(containerId, logHandle);
                    }
                    releaseVpcLease(containerId);
                } catch (Exception cleanupError) {
                    LOG.warnv(cleanupError, "Could not remove failed Lambda container {0}", containerId);
                    e.addSuppressed(cleanupError);
                    workloadRetained = true;
                }
            }
            if (dnsResolverVolume != null && !workloadRetained) {
                try {
                    dnsResolver.remove(dnsResolverVolume, containerId);
                } catch (RuntimeException cleanupError) {
                    if (cleanupError != e) {
                        e.addSuppressed(cleanupError);
                    }
                }
            }
            if (vpcNetwork != null && !workloadRetained) {
                try {
                    vpcNetworkManager.release(vpcNetwork);
                } catch (RuntimeException cleanupError) {
                    LOG.warnv(cleanupError, "Could not release failed Lambda network {0}", vpcNetwork.eniId());
                    e.addSuppressed(cleanupError);
                }
            }
            if (roleCredentials.isPresent()) {
                executionRoleCredentials.unregister(
                        LambdaExecutionRoleCredentials.sessionAccountId(fn),
                        roleCredentials.get().accessKeyId());
            }
            // No-op if create() already succeeded and released this above (reservedCodeVolume is
            // null by then); otherwise the failure happened before Docker ever saw the volume, so
            // its in-flight reference must be released here or cleanup would wait on it forever.
            releaseCodeVolumeReference(reservedCodeVolume);
            if (workloadRetained) {
                // The old process still owns its namespace and Runtime API port, so no caller may retry.
                throw new RetainedLaunchException(e);
            }
            RuntimeApiServerFactory.stopBeforeRelease(runtimeApiServer);
            try {
                runtimeApiServerFactory.release(runtimeApiServer);
            } catch (Exception cleanupError) {
                LOG.warnv(cleanupError, "Could not release Runtime API server for function {0}",
                        fn.getFunctionName());
            }
            throw e;
        }
    }

    private static Optional<String> dockerPlatform(LambdaFunction fn) {
        List<String> architectures = fn.getArchitectures();
        if (architectures == null) {
            return Optional.of("linux/amd64");
        }
        if (architectures.size() != 1) {
            return Optional.empty();
        }
        return Optional.ofNullable(DockerPlatforms.forArchitecture(architectures.getFirst()));
    }

    private Optional<String> requestedDockerPlatform(LambdaFunction fn, DockerFlags dockerFlags) {
        if (dockerFlags.platform() != null) {
            return Optional.of(dockerFlags.platform());
        }
        return config.services().lambda().honourArchitectures() ? dockerPlatform(fn) : Optional.empty();
    }

    private String createContainer(ContainerSpec spec, LambdaFunction fn, DockerFlags dockerFlags) {
        Optional<String> platform = requestedDockerPlatform(fn, dockerFlags);
        if (platform.isEmpty() && config.services().lambda().honourArchitectures()) {
            throw new IllegalStateException("Invalid persisted architectures "
                    + fn.getArchitectures() + " for function '" + fn.getFunctionName() + "'");
        }
        if ("Image".equals(fn.getPackageType()) && config.services().iam().enforcementEnabled()
                && EcrRegistryManager.ecrImage(spec.image(), config).isPresent()) {
            if (imagePulls == null) {
                throw new IllegalStateException("The image-pull authorizer is unavailable");
            }
            return imagePulls.pull(fn, spec.image(),
                    credentials -> lifecycleManager.createWithCredentials(spec, platform.orElse(null), credentials));
        }
        return platform.map(value -> lifecycleManager.create(spec, value))
                .orElseGet(() -> lifecycleManager.create(spec));
    }

    private List<String> configuredAdditionalDockerNetworks() {
        return AdditionalDockerNetworks.validated(config.services().lambda().additionalDockerNetworks(), "Lambda");
    }

    private DockerFlags configuredDockerFlags() {
        Optional<String> configured = Optional.ofNullable(config.services().lambda().dockerFlags())
                .orElse(Optional.empty());
        return configured.filter(value -> !value.isBlank())
                .map(DockerFlags::parse)
                .orElseGet(() -> DockerFlags.none());
    }

    private static boolean mountsRuntimeJavaTrustStore(DockerFlags flags, String image) {
        if (image == null
                || !image.startsWith("public.ecr.aws/lambda/java:")) { // partition-literal: fixed public runtime image
            return false;
        }
        List<String> stores = List.of("/var/lang/lib/security/cacerts",
                "/etc/pki/ca-trust/extracted/java/cacerts");
        return flags.volumes().stream()
                .map(volume -> volume.split(":", -1))
                .filter(parts -> parts.length > 1 && parts[1].startsWith("/"))
                .map(parts -> normalizeContainerPath(parts[1]))
                .anyMatch(target -> stores.stream().anyMatch(store -> store.equals(target)
                        || store.startsWith(target.endsWith("/") ? target : target + "/")));
    }

    private static String normalizeContainerPath(String path) {
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (!parts.isEmpty()) {
                    parts.removeLast();
                }
            } else {
                parts.add(part);
            }
        }
        return "/" + String.join("/", parts);
    }

    private static void applyDockerFlags(ContainerBuilder.Builder builder, DockerFlags flags) {
        flags.applyTo(builder, "Lambda");
    }

    public void stop(ContainerHandle handle) {
        synchronized (handle) {
            stopOwnedContainer(handle);
        }
    }

    private void stopOwnedContainer(ContainerHandle handle) {
        LOG.infov("Stopping container {0}", handle.getContainerId());
        handle.setState(ContainerState.STOPPED);

        if (handle.isRuntimeApiReleased()) {
            removeResolver(handle);
            return;
        }
        RuntimeApiServer server = handle.getRuntimeApiServer();
        // An interrupt must not cut cleanup short; it is restored once cleanup is done.
        boolean interrupted = Thread.interrupted();
        try {
            // Selected before SHUTDOWN is sent, so a process that had already ended is not taken
            // for one answering it. A cleanup retry keeps the first deadline and selection.
            long shutdownStarted = handle.beginExtensionShutdown(nanoTime.getAsLong());
            ExtensionShutdownWait extensionWait = handle.extensionShutdownWait(
                    execId -> extensionExecExited(handle.getContainerId(), execId));

            // Quiesce first: stop accepting new work, notify extensions, complete pending
            // invocations. Existing runtime pollers on /invocation/next stay parked.
            server.quiesce();
            handle.cancelExitWatcher();
            if (exitEvents != null) {
                exitEvents.unregister(handle.getContainerId());
            }

            // External extensions run as sibling execs and die when the container exits. Let
            // those subscribed to SHUTDOWN finish its work and their final output, within AWS's
            // extension budget. A cleanup retry after the deadline does not wait again.
            long remainingNanos = extensionShutdownBudget.toNanos() - (nanoTime.getAsLong() - shutdownStarted);
            if (!interrupted && remainingNanos > 0) {
                try {
                    if (!extensionWait.await(remainingNanos)) {
                        LOG.debugv("Extensions of container {0} outlived their shutdown budget",
                                handle.getContainerId());
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }

            // The container init forwards SIGTERM to the runtime while the runtime API socket
            // stays up. Running the runtime directly as PID 1 would suppress the default
            // SIGTERM action for runtimes without a handler, forcing the full kill timeout.
            // The runtime always gets its own bounded chance to flush, even when extensions
            // used their entire budget.
            RuntimeException cleanupFailure = null;
            if (appConfigAgentRelay != null) {
                appConfigAgentRelay.stop(handle.getAppConfigAgentRelay());
            }
            try {
                lifecycleManager.stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream(),
                        RUNTIME_SHUTDOWN_GRACE_SECONDS);
            } catch (RuntimeException failure) {
                cleanupFailure = failure;
                throw failure;
            } finally {
                try {
                    executionRoleCredentials.unregister(
                            handle.getExecutionRoleSessionAccountId(), handle.getExecutionRoleAccessKeyId());
                } catch (RuntimeException retirementFailure) {
                    if (cleanupFailure == null) {
                        throw retirementFailure;
                    }
                    if (retirementFailure != cleanupFailure) {
                        cleanupFailure.addSuppressed(retirementFailure);
                    }
                }
            }

            if (handle.getVpcNetwork() != null) {
                vpcNetworkManager.release(handle.getVpcNetwork());
            }
            // Only once the container is gone: a failed removal is retried, and until then Docker
            // still holds the address.
            releaseVpcLease(handle.getContainerId());

            // Only now close the runtime API socket. Any pollers that were still parked when
            // the container exited get terminated by their end of the connection closing;
            // this call releases the port for reuse.
            try {
                server.close().get(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (ExecutionException | TimeoutException | CancellationException e) {
                // CancellationException is unchecked; catch it so a cancelled close future
                // is logged here instead of propagating out of stop().
                LOG.warnv(e, "RuntimeApiServer did not close cleanly for container {0}",
                        handle.getContainerId());
            } finally {
                try {
                    runtimeApiServerFactory.release(server);
                    handle.markRuntimeApiReleased();
                } finally {
                    removeResolver(handle);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Puts a VpcConfig function's container on its VPC's Docker network at an address leased from
     * its first subnet, before it starts, so it reaches what the VPC holds by private address.
     * Without Docker-backed VPC networks it stays on the network it was created on.
     */
    private void joinVpcNetwork(LambdaFunction fn, String containerId, String accountId, String region) {
        Object subnetIds = fn.getVpcConfig() == null ? null : fn.getVpcConfig().get("SubnetIds");
        if (fn.getVpcId() == null || ec2Service == null || !(subnetIds instanceof List<?> subnets)
                || subnets.isEmpty() || !(subnets.getFirst() instanceof String subnetId)) {
            return;
        }
        // Provisioned and cross-account launches run outside the owner's request scope, so the owner is named.
        Optional<String> address = ec2Service.allocateVpcPrivateIp(accountId, region, subnetId);
        if (address.isEmpty()) {
            return;
        }
        if (ec2Service.attachContainerToVpc(accountId, region, fn.getVpcId(), subnetId, containerId, address.get())
                .isPresent()) {
            vpcLeases.put(containerId, new VpcLease(accountId, region, subnetId, address.get()));
        } else {
            ec2Service.releaseVpcPrivateIp(accountId, region, subnetId, address.get());
        }
    }

    /** Docker holds the address until the container is gone, so callers run this after removing it. */
    private void releaseVpcLease(String containerId) {
        VpcLease lease = vpcLeases.remove(containerId);
        if (lease != null) {
            ec2Service.releaseVpcPrivateIp(lease.accountId(), lease.region(), lease.subnetId(), lease.address());
        }
    }

    private void removeResolver(ContainerHandle handle) {
        if (handle.getDnsResolverVolume() != null) {
            dnsResolver.remove(handle.getDnsResolverVolume(), null);
            handle.setDnsResolverVolume(null);
        }
    }

    /**
     * Whether the daemon reports an extension's process as gone. Asked only when its output
     * stream failed. A question the daemon does not answer leaves the process its grace.
     */
    private boolean extensionExecExited(String containerId, String execId) {
        DockerClient dockerClient = lifecycleManager.getDockerClient();
        try {
            if (Boolean.FALSE.equals(dockerClient.inspectExecCmd(execId).exec().isRunning())) {
                return true;
            }
        } catch (NotFoundException e) {
            // The daemon forgets an exec once it exited or its container was removed.
            return true;
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not inspect extension exec {0} of container {1}", execId, containerId);
        }
        try {
            // No process outlives its container, whatever the exec reported.
            InspectContainerResponse.ContainerState state =
                    dockerClient.inspectContainerCmd(containerId).exec().getState();
            return state != null && Boolean.FALSE.equals(state.getRunning());
        } catch (NotFoundException e) {
            return true;
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not inspect container {0} for its extension exec {1}", containerId, execId);
            return false;
        }
    }

    public static boolean isAwsCredentialVariable(String name) {
        return "AWS_ACCESS_KEY_ID".equals(name)
                || "AWS_SECRET_ACCESS_KEY".equals(name)
                || "AWS_SESSION_TOKEN".equals(name);
    }

    /**
     * Whether a Lambda's own Environment config defines all three AWS credential variables,
     * the only condition under which any of them may override the baseline env — a partial
     * set must never leak through and split the baseline's credential tuple. Public: both the
     * Docker and Kubernetes launchers append the function's Environment after the same baseline
     * and must apply this rule identically.
     */
    public static boolean definesFullCredentialTriad(Map<String, String> environment) {
        return environment.containsKey("AWS_ACCESS_KEY_ID")
                && environment.containsKey("AWS_SECRET_ACCESS_KEY")
                && environment.containsKey("AWS_SESSION_TOKEN");
    }

    /**
     * Probes whether the handle's underlying container is still running.
     *
     * @param handle the warm-pool handle to probe
     * @return true if the container is still running
     */
    public boolean isAlive(ContainerHandle handle) {
        return lifecycleManager.isContainerRunning(handle.getContainerId());
    }

    // Cap concurrent code-volume POPULATES. Populating a large function's volume creates a helper
    // container and streams ~90MB of node_modules into it; a burst of first-time populates run at
    // once (e.g. a UI page-load firing 6-8 parallel API calls against never-before-seen functions)
    // overwhelmed the Docker daemon, so copies hung/failed and left half-built "Created" containers.
    // This gates ONLY the heavy populate — not every launch — so ordinary cold starts (volume mounts
    // for already-populated large code, or the small-code direct copy) are never serialized.
    //
    // Per-instance rather than static so the permit count can come from configuration; Floci runs a
    // single @ApplicationScoped launcher, so this is still one gate for the whole emulator.
    private final Semaphore populateSemaphore;

    /**
     * Permits for {@link #populateSemaphore}: the configured value when set and positive,
     * otherwise {@code max(2, availableProcessors() / 2)}.
     *
     * <p>The derived default reads the JVM's view of the cgroup CPU quota, so a CPU-constrained
     * Floci container collapses it to 2 and concurrent cold starts of distinct functions
     * serialize into pairs. The populate itself is IO-bound (streaming a tar into a helper
     * container), so CPU count is a weak proxy for how many the daemon can take — hence the
     * override. The default is unchanged, since the daemon overload the cap exists to prevent is
     * real and its safe ceiling is host-specific.
     */
    static int resolvePopulateConcurrency(EmulatorConfig config) {
        int derived = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
        Optional<Integer> configured = config.services().lambda().codeVolumePopulateConcurrency();
        if (configured.isEmpty()) {
            return derived;
        }
        int permits = configured.get();
        if (permits < 1) {
            LOG.warnv("Ignoring floci.services.lambda.code-volume-populate-concurrency {0}: must be "
                    + "at least 1; using {1}", permits, derived);
            return derived;
        }
        return permits;
    }

    private void acquirePopulatePermit(String functionName) {
        try {
            populateSemaphore.acquire();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting to populate code volume for " + functionName, ie);
        }
    }

    // Per-function-version code volumes: populated once, then mounted read-only into every
    // container so cold starts skip the ~95s node_modules copy. Tracks which volumes are already
    // populated and a per-volume lock so a concurrent cold-start storm populates only once - and so
    // ensureCodeVolume's bookkeeping and cleanupSupersededVolumes' claim-and-delete for the same
    // volume name can never interleave (see both call sites).
    //
    // This in-memory bookkeeping is a cache of Docker's actual state, not a source of truth: a
    // volume manually removed mid-session (docker volume rm) or reclaimed by an out-of-band
    // `docker volume prune` would otherwise still read as "populated" here even though Docker has
    // nothing under that name, silently mounting an empty /var/task into the next container.
    // ensureCodeVolume re-checks lifecycleManager.volumeExists() rather than trusting this alone.
    private static final String CODE_VOLUME_MARKER_DIR = "lambda-codevol-markers";
    private static final String NAMESPACE_LABEL = "floci_namespace";
    private final Set<String> populatedCodeVolumes = ConcurrentHashMap.newKeySet();
    // Deliberately never pruned: removing an entry while a caller elsewhere still held a reference
    // to its lock object let a third caller's computeIfAbsent create a replacement lock for the same
    // volume name, so the waiter (once granted the old lock) and the new caller (holding the new
    // one) could run their supposedly-exclusive sections concurrently - the exact race this map
    // exists to prevent. Bounded in practice by the number of distinct function+code-version
    // combinations ever launched, each entry a single Object; negligible next to the disk space the
    // rest of this fix reclaims.
    private final ConcurrentHashMap<String, Object> codeVolumeLocks = new ConcurrentHashMap<>();
    /** Code volumes whose foreign holder has been logged, so each is reported once. */
    private final Set<String> foreignCodeVolumesWarned = ConcurrentHashMap.newKeySet();
    private final Object codeVolumeMarkerIoLock = new Object();

    /** Each function's current code volume, so a redeploy can queue the superseded one for cleanup. */
    private final ConcurrentHashMap<String, String> functionCurrentVolume =
            new ConcurrentHashMap<>();

    /**
     * Serializes the functionCurrentVolume/volumesPendingCleanup transition below, keyed by function
     * name rather than volume name. Two code versions of the same function resolve to two different
     * volume names, so they hold two different codeVolumeLocks entries and can run that per-volume
     * critical section concurrently - which is fine for the populate work, but not for this
     * transition: without a shared lock, a rapid back-to-back redeploy (v2 then v3) can have v2's
     * functionCurrentVolume.put land after v3's, leaving v3 - the actually-current volume - recorded
     * as superseded and queued for cleanup while stale v2 is left marked current. Never pruned, for
     * the same lock-identity reason as codeVolumeLocks, and bounded the same way (one entry per
     * distinct function name ever launched).
     */
    private final ConcurrentHashMap<String, Object> functionVolumeTransitionLocks =
            new ConcurrentHashMap<>();

    /**
     * Superseded code volumes queued for cleanup, mapped to the {@link #nanoTime} reading at which
     * they were superseded. Deletion is deferred rather than immediate: Docker auto-creates an empty named
     * volume for a container mount that doesn't reference an existing one rather than failing, so a
     * launch that resolved the old volume name just before a redeploy, but hasn't created its
     * container yet, could otherwise be handed an empty /var/task by an immediate delete. Waiting
     * out a grace period comfortably longer than a single container launch takes crosses that
     * window safely; removeVolume() also no-ops if the volume is still genuinely in use by then.
     */
    private final ConcurrentHashMap<String, Long> volumesPendingCleanup =
            new ConcurrentHashMap<>();

    /**
     * Counts launches that hold a resolved volume name but haven't yet handed it to Docker via
     * {@code create()} - i.e. no real container-to-volume reference exists yet for Docker's own
     * in-use check to protect. The grace period in {@link #volumesPendingCleanup} assumes a launch
     * completes create() well within it, but create() itself has no proven upper bound (observed
     * up to ~80s under daemon load, longer than the default 60s grace period), so a slow launch can
     * still be mid-flight when a sweep would otherwise delete its volume. cleanupSupersededVolumes
     * re-queues rather than deletes while a volume's count here is nonzero, regardless of elapsed
     * time. Entries are removed once their count returns to zero, so this stays bounded like the
     * other per-volume maps.
     */
    private final ConcurrentHashMap<String, AtomicInteger> volumesInFlight =
            new ConcurrentHashMap<>();
    /** How long a superseded code volume is kept before a sweep may remove it. */
    static final long VOLUME_CLEANUP_GRACE_MS = 60_000L;
    private static final long VOLUME_CLEANUP_GRACE_NANOS =
            TimeUnit.MILLISECONDS.toNanos(VOLUME_CLEANUP_GRACE_MS);
    private final ScheduledExecutorService volumeCleanupScheduler =
            Executors.newSingleThreadScheduledExecutor(
                    r -> { Thread t = new Thread(r, "floci-code-volume-cleanup"); t.setDaemon(true); return t; });

    /**
     * Returns the name of a read-only Docker volume holding this function's {@code /var/task} code,
     * populating it once (per code version) on first use. Populating streams the code into a
     * throwaway helper container that has the volume mounted read-write; every real container then
     * just mounts the volume read-only, turning a ~95s per-container copy into a ~0.2s mount.
     *
     * <p>Returns {@code null} when the volume's name is held by a volume this Floci did not create: it is then neither
     * populated nor mounted, nothing is tracked for it, and the caller copies the code into its container instead.
     * That is logged once per volume.
     */
    String ensureCodeVolume(LambdaFunction fn, String image) {
        String volName = codeVolumeName(config, fn);
        // Held for the whole resolve-and-reconcile, not just the populate branch: this is the same
        // lock cleanupSupersededVolumes acquires before claiming a volume for deletion, so a launch
        // that resolves a volume can never race a sweep that's about to delete that exact volume out
        // from under it - whichever gets the lock first, the other reliably observes the result
        // (rescued-from-cleanup, or actually-gone-and-needs-repopulating) rather than acting on
        // stale state. Population itself is the only expensive part, and it happens at most once
        // per code version regardless, so holding this for cheap map bookkeeping too costs nothing
        // meaningful. codeVolumeLocks is never pruned (see the comment on that field): removing an
        // entry while a waiter still held a reference to its lock object let a third caller create a
        // replacement lock for the same name and run concurrently with the waiter once released,
        // defeating this exclusion entirely.
        Object lock = codeVolumeLocks.computeIfAbsent(volName, k -> new Object());
        synchronized (lock) {
            try {
                lifecycleManager.ensureOwnedVolume(volName, Map.of());
            } catch (IllegalStateException foreign) {
                if (foreignCodeVolumesWarned.add(volName)) {
                    LOG.warnv("Code volume {0} is held by a volume this Floci did not create; it is not used, and"
                            + " function {1} takes its code by copy into each container. Remove or rename the volume"
                            + " to use a code volume again", volName, fn.getFunctionName());
                }
                return null;
            }
            if (!(populatedCodeVolumes.contains(volName) && lifecycleManager.volumeExists(volName))) {
                // Either never populated in this process, or the bookkeeping says populated but
                // Docker disagrees (removed out of band). A completion marker from an earlier run
                // is authoritative only while its independently persisted volume still exists.
                if (reusePersistedCodeVolumeOrRemoveStaleMarker(volName)) {
                    LOG.infov("Reusing code volume {0} populated by a previous run (marker present)",
                            volName);
                } else {
                    long t0 = nanoTime.getAsLong();
                    LOG.infov("Populating code volume {0} for function {1} (one-time per code version)",
                            volName, fn.getFunctionName());
                    populateCodeVolume(volName, fn, image);
                    writeCodeVolumeMarkerAndPruneOrphans(volName);
                    LOG.infov("Populated code volume {0} in {1}ms; future cold starts mount it instead of copying",
                            volName, TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - t0));
                }
                populatedCodeVolumes.add(volName);
            }
            // Reconcile bookkeeping even for an already populated volume. With the authoritative
            // store, keep pending candidates: its live-reference guard protects a rollback, while
            // a stale launch for a deleted function must not cancel that volume's retirement retry.
            //
            // Under the per-function lock too: this specific read-modify-write (put, then queue
            // whatever was previously current) must be atomic across different code versions of the
            // same function, or two concurrent resolves can interleave their put()/queue steps and
            // leave the actually-current volume queued for cleanup instead of the stale one - see the
            // comment on functionVolumeTransitionLocks.
            Object functionLock = functionVolumeTransitionLocks.computeIfAbsent(
                    fn.getFunctionName(), k -> new Object());
            synchronized (functionLock) {
                if (functionStore == null) {
                    volumesPendingCleanup.remove(volName);
                }
                String previous = functionCurrentVolume.put(fn.getFunctionName(), volName);
                if (previous != null && !previous.equals(volName)) {
                    volumesPendingCleanup.put(previous, nanoTime.getAsLong());
                }
            }
            // Mark this volume as having an unconfirmed reference before releasing the lock: the
            // caller now holds this name but hasn't handed it to Docker yet, so a sweep that acquires
            // this same lock next must see the increment and skip deleting it. The caller releases
            // this via releaseCodeVolumeReference once create() succeeds (or the launch fails).
            volumesInFlight.computeIfAbsent(volName, k -> new AtomicInteger())
                    .incrementAndGet();
        }
        return volName;
    }

    /**
     * Releases the in-flight reference {@link #ensureCodeVolume} placed on {@code volName}. Safe to
     * call with {@code null} (nothing was reserved) and idempotent bookkeeping-wise: the counter
     * only ever reflects reservations actually made, since callers null out their local reference
     * after releasing it (see {@link #launch}).
     */
    private void releaseCodeVolumeReference(String volName) {
        if (volName == null) {
            return;
        }
        volumesInFlight.computeIfPresent(volName, (k, count) -> count.decrementAndGet() > 0 ? count : null);
    }

    @Override
    public void retireFunctionCode(List<LambdaFunction> deletedFunctions) {
        if (functionStore == null) {
            return;
        }
        for (LambdaFunction fn : deletedFunctions) {
            String volName = codeVolumeName(config, fn);
            Object lock = codeVolumeLocks.computeIfAbsent(volName, ignored -> new Object());
            synchronized (lock) {
                try {
                    if (!populatedCodeVolumes.contains(volName)
                            && !Files.isRegularFile(codeVolumeMarkerPath(volName), LinkOption.NOFOLLOW_LINKS)
                            && lifecycleManager.tryVolumeLabels(volName).isEmpty()
                            && codeVolumeKnownAbsent(volName)) {
                        continue;
                    }
                } catch (RuntimeException e) {
                    // Retain the captured candidate; a later sweep must verify ownership before removal.
                    LOG.warnv("Could not inspect deleted function's code volume {0}: {1}", volName, e.getMessage());
                }
                Object functionLock = functionVolumeTransitionLocks.computeIfAbsent(
                        fn.getFunctionName(), ignored -> new Object());
                synchronized (functionLock) {
                    functionCurrentVolume.remove(fn.getFunctionName(), volName);
                    // Queued as already due: a deleted function's volume has no grace period.
                    volumesPendingCleanup.put(volName, nanoTime.getAsLong() - VOLUME_CLEANUP_GRACE_NANOS);
                }
            }
        }
        cleanupSupersededVolumes();
    }

    private boolean codeVolumeStillReferenced(String volName) {
        try {
            return functionStore.listAll().stream()
                    .anyMatch(fn -> volName.equals(codeVolumeName(config, fn)));
        } catch (RuntimeException e) {
            LOG.warnv("Could not verify live references for code volume {0}: {1}", volName, e.getMessage());
            return true;
        }
    }

    private boolean codeVolumeKnownAbsent(String volName) {
        // An empty label result also covers failed reads; only the runtime's answer for this name proves absence.
        return lifecycleManager.tryVolumePresent(volName).map(present -> !present).orElse(false);
    }

    /**
     * Removes superseded code volumes whose grace period has elapsed. Scheduled at the same
     * interval as the grace period itself, so a volume is deleted within roughly one to two
     * intervals of becoming superseded. Not a hard deadline, since this is best-effort cleanup,
     * not a correctness requirement (a volume that outlives a few extra sweeps is still reclaimed by
     * `docker volume prune --filter label=floci` same as before this existed).
     */
    void cleanupSupersededVolumes() {
        dnsResolver.retryCleanup();
        // Legacy callers without the authoritative store cannot rule out an uninvoked live function.
        if (functionStore == null) {
            return;
        }
        long now = nanoTime.getAsLong();
        for (String volName : new ArrayList<>(volumesPendingCleanup.keySet())) {
            Long queuedAt = volumesPendingCleanup.get(volName);
            if (queuedAt == null || !graceElapsed(queuedAt, now)) {
                continue;
            }
            // Same lock ensureCodeVolume holds for this volume name: claiming and deleting it here
            // must not interleave with a concurrent launch resolving (and possibly rescuing) it.
            Object lock = codeVolumeLocks.computeIfAbsent(volName, k -> new Object());
            synchronized (lock) {
                // Re-check under the lock: a concurrent ensureCodeVolume may have rescued this
                // volume (removed it from volumesPendingCleanup) or requeued it with a fresher
                // timestamp between the check above and acquiring this lock.
                Long stillQueuedAt = volumesPendingCleanup.get(volName);
                if (stillQueuedAt == null || !graceElapsed(stillQueuedAt, now)) {
                    continue;
                }
                if (codeVolumeStillReferenced(volName)) {
                    continue;
                }
                AtomicInteger inFlight = volumesInFlight.get(volName);
                if (inFlight != null && inFlight.get() > 0) {
                    // A launch has resolved this volume but hasn't handed it to Docker yet, so no
                    // real container-to-volume reference exists for removeVolume's own in-use check
                    // to catch. The grace period alone isn't a safe upper bound on that launch's
                    // duration (create() has been observed taking ~80s under daemon load), so requeue
                    // for a later sweep instead of trusting elapsed time here.
                    volumesPendingCleanup.put(volName, nanoTime.getAsLong());
                    continue;
                }
                try {
                    Optional<Map<String, String>> labels = lifecycleManager.tryVolumeLabels(volName);
                    if (labels.isEmpty()) {
                        if (codeVolumeKnownAbsent(volName)) {
                            volumesPendingCleanup.remove(volName, stillQueuedAt);
                            populatedCodeVolumes.remove(volName);
                        }
                        continue;
                    }
                    if (!Objects.equals(labels.get().get(NAMESPACE_LABEL),
                            ContainerStorageHelper.defaultLabels(config).get(NAMESPACE_LABEL))) {
                        volumesPendingCleanup.remove(volName, stillQueuedAt);
                        LOG.debugv("Left superseded code volume {0} alone: it belongs to another resource namespace",
                                volName);
                        continue;
                    }
                    ContainerLifecycleManager.VolumeRemoval removal = lifecycleManager.removeOwnedVolumeOutcome(volName);
                    if (removal == ContainerLifecycleManager.VolumeRemoval.REMOVED) {
                        volumesPendingCleanup.remove(volName, stillQueuedAt);
                        populatedCodeVolumes.remove(volName);
                        LOG.debugv("Removed superseded code volume {0}", volName);
                    } else if (removal == ContainerLifecycleManager.VolumeRemoval.KEPT_FOREIGN) {
                        // Held by a volume this Floci did not create, and logged with the remedy: not ours to retry. Its
                        // completion marker vouched for the volume Floci populated, not for this one, so it goes too: a later
                        // launch of the same code would otherwise take the foreign volume for its code.
                        volumesPendingCleanup.remove(volName, stillQueuedAt);
                        populatedCodeVolumes.remove(volName);
                        removeCodeVolumeMarker(volName);
                    } else {
                        // Still in use or unconfirmed: retain the populated cache and retry later.
                        volumesPendingCleanup.put(volName, nanoTime.getAsLong());
                    }
                } catch (RuntimeException e) {
                    // One transport failure must neither forget this candidate nor cancel periodic cleanup.
                    LOG.warnv("Deferred code volume cleanup for {0}: {1}", volName, e.getMessage());
                }
            }
        }
    }

    /** Whether the grace period has passed since {@code queuedAt}; a difference, so it survives wraparound. */
    private static boolean graceElapsed(long queuedAt, long now) {
        return now - queuedAt >= VOLUME_CLEANUP_GRACE_NANOS;
    }

    /** Test-only: whether a per-volume lock object has ever been created for this volume name. */
    boolean hasCodeVolumeLock(String volName) {
        return codeVolumeLocks.containsKey(volName);
    }

    /**
     * Test-only: the same lock object ensureCodeVolume synchronizes on for this function's
     * current-volume transition, so a test can hold it directly to prove a concurrent launch blocks
     * on it rather than racing past it.
     */
    Object functionVolumeTransitionLockFor(String functionName) {
        return functionVolumeTransitionLocks.computeIfAbsent(functionName, k -> new Object());
    }

    /** Test-only: the current in-flight reference count for this volume name (0 if none). */
    int inFlightCount(String volName) {
        AtomicInteger count = volumesInFlight.get(volName);
        return count == null ? 0 : count.get();
    }

    void populateCodeVolume(String volName, LambdaFunction fn, String image) {
        lifecycleManager.ensureOwnedVolume(volName, Map.of());
        String shortId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String helperName = ContainerStorageHelper.prefixedDockerName(config, resolveContainerNamePrefix(config),
                "codevol-" + fn.getFunctionName() + "-" + shortId);
        // A minimal helper container (sleep) with the volume mounted read-write at /var/task; we
        // tar-copy the code into it, then discard it — the data persists in the volume.
        ContainerBuilder.Builder helperBuilder = containerBuilder.newContainer(image)
                .withName(helperName)
                .withEnv(List.of())
                .withEntrypoint(List.of("sleep"))
                .withCmd(List.of("3600"))
                .withLabels(containerReconciler.ownershipLabels())
                .withNamedVolume(volName, TASK_DIR, false);
        ContainerSpec helperSpec = helperBuilder.build();
        // Gate the heavy work (helper create + ~90MB tar copy) so a burst of first-time populates
        // doesn't thrash the Docker daemon. Only populates are serialized — plain cold starts aren't.
        acquirePopulatePermit(fn.getFunctionName());
        String helperId = null;
        try {
            helperId = createContainer(helperSpec, fn, configuredDockerFlags());
            lifecycleManager.startCreated(helperId, helperSpec);
            copyDirToContainerStrict(lifecycleManager.getDockerClient(), helperId,
                    Path.of(fn.getCodeLocalPath()), TASK_DIR, fn.getFunctionName());
        } finally {
            if (helperId != null) {
                try {
                    // This helper only sleeps while the copy runs; it has no runtime to drain.
                    lifecycleManager.stopAndRemove(helperId, null, 0);
                } catch (Exception e) {
                    LOG.warnv("Could not remove code-volume helper {0}: {1}", helperId, e.getMessage());
                }
            } else {
                // A create that threw may still have made the helper: the daemon can accept it while
                // its response is lost. Left behind, it outlives this run and makes every later
                // shutdown keep the Floci parent for cleanup. The name is unique to this call.
                try {
                    lifecycleManager.removeIfExistsStrict(helperName);
                } catch (Exception e) {
                    LOG.warnv("Could not remove code-volume helper {0} after its create failed: {1}",
                            helperName, e.getMessage());
                }
            }
            populateSemaphore.release();
        }
    }

    // A code volume survives an emulator restart, but the in-process populatedCodeVolumes set does not.
    // A persisted completion marker lets a later run recognize an already-populated, content-addressed
    // volume and skip re-copying its files. The marker is stored under storage.persistent-path
    // regardless of storage mode; reuse still requires the independently persisted Docker volume.
    private Path codeVolumeMarkerPath(String volName) {
        return Path.of(config.storage().persistentPath(), CODE_VOLUME_MARKER_DIR, volName);
    }

    /**
     * Reuses a completed volume when both marker and volume exist. If the volume is absent or cannot
     * be verified, removes the marker before repopulation so a failed copy cannot leave the old
     * completion signal beside partial data.
     */
    private boolean reusePersistedCodeVolumeOrRemoveStaleMarker(String volName) {
        synchronized (codeVolumeMarkerIoLock) {
            Path marker = codeVolumeMarkerPath(volName);
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            Optional<Boolean> present = lifecycleManager.tryVolumePresent(volName);
            boolean presenceUnknown = present.isEmpty();
            if (present.orElse(false)) {
                return true;
            }
            try {
                Files.deleteIfExists(marker);
                if (presenceUnknown) {
                    LOG.warnv("Could not verify backing volume {0}; removed its marker and re-populating",
                            volName);
                } else {
                    LOG.debugv("Removed stale code-volume marker {0}; backing volume is absent", marker);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Could not invalidate code-volume marker " + marker, e);
            }
            return false;
        }
    }

    /** Withdraws a volume's completion marker, so no later launch takes the volume for populated. */
    private void removeCodeVolumeMarker(String volName) {
        synchronized (codeVolumeMarkerIoLock) {
            Path marker = codeVolumeMarkerPath(volName);
            try {
                Files.deleteIfExists(marker);
            } catch (IOException e) {
                throw new IllegalStateException("Could not invalidate code-volume marker " + marker, e);
            }
        }
    }

    private void writeCodeVolumeMarkerAndPruneOrphans(String volName) {
        synchronized (codeVolumeMarkerIoLock) {
            Path marker = codeVolumeMarkerPath(volName);
            try {
                Path markerDir = marker.getParent();
                Files.createDirectories(markerDir);
                Path tempMarker = Files.createTempFile(markerDir, marker.getFileName().toString(), ".tmp");
                try {
                    Files.writeString(tempMarker, "");
                    try {
                        Files.move(tempMarker, marker, StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tempMarker, marker, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException | RuntimeException e) {
                    try {
                        Files.deleteIfExists(tempMarker);
                    } catch (IOException cleanupError) {
                        e.addSuppressed(cleanupError);
                    }
                    throw e;
                }
            } catch (IOException e) {
                // A missing marker only costs one re-populate on the next boot; never fail a launch over it.
                LOG.warnv("Could not write code-volume marker {0}: {1}", marker, e.getMessage());
            }
            pruneOrphanCodeVolumeMarkers(marker.getParent());
        }
    }

    private void pruneOrphanCodeVolumeMarkers(Path markerDir) {
        if (!Files.isDirectory(markerDir)) {
            return;
        }
        // Markers are named after their volume, so the prune filter must track the configured
        // name prefix and resource namespace. Markers written under a previously configured
        // prefix or namespace are left alone: an orphaned marker file is harmless, and pruning
        // only what this configuration could have written can never delete a concurrent
        // process's live markers. Each marker's volume is asked for by name, never by listing
        // every volume on the daemon, and only an answer that it is absent prunes its marker.
        String markerPrefix = codeVolumeNamePrefix(config);
        try (Stream<Path> markers = Files.list(markerDir)) {
            markers.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().startsWith(markerPrefix))
                    .filter(path -> lifecycleManager.tryVolumePresent(path.getFileName().toString())
                            .map(present -> !present).orElse(false))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                            LOG.debugv("Pruned orphan code-volume marker {0}", path);
                        } catch (IOException e) {
                            LOG.warnv("Could not prune orphan code-volume marker {0}: {1}",
                                    path, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            LOG.warnv("Could not scan code-volume marker directory {0}: {1}", markerDir, e.getMessage());
        }
    }

    /**
     * Total code size (bytes) at or above which a function's {@code /var/task} is served from a
     * shared read-only volume rather than copied into every container. This is roughly the point
     * where per-container small-file overlay copies get slow enough (many-file node_modules trees)
     * that populating a volume once and mounting it read-only wins overall. Below it, the direct
     * per-container copy is faster than the volume's populate-helper round-trip, so we keep it —
     * which is what tiny handlers (e.g. WebSocket-route Lambdas) need to avoid cold-start latency.
     * Non-final and package-private so tests can override it (restore it in a finally).
     */
    static long CODE_VOLUME_MIN_BYTES = 32L * 1024 * 1024;

    /**
     * Returns true iff the total size of files under {@code codeDir} meets or exceeds
     * {@link #CODE_VOLUME_MIN_BYTES}. Walks the tree short-circuiting as soon as the running total
     * crosses the threshold (so huge trees aren't fully summed). Any IO error returns false so the
     * caller falls back to the direct per-container copy.
     */
    static boolean shouldUseCodeVolume(Path codeDir) {
        final long threshold = CODE_VOLUME_MIN_BYTES;
        final long[] total = {0L};
        try (Stream<Path> stream = Files.walk(codeDir)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (Files.isRegularFile(path)) {
                    total[0] += Files.size(path);
                    if (total[0] >= threshold) {
                        return true;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.debugv("Could not size code dir {0} ({1}); using direct copy", codeDir, e.getMessage());
            return false;
        }
        return false;
    }

    /**
     * Docker-volume-safe name keyed by function + code version, so a redeploy yields a new volume.
     * Prefers the code SHA-256; falls back to last-modified when the SHA is unavailable.
     */
    static String codeVolumeName(LambdaFunction fn) {
        return codeVolumeName(DEFAULT_NAME_PREFIX, fn);
    }

    /** {@link #codeVolumeName(LambdaFunction)} with a configured base prefix in place of {@code floci}. */
    static String codeVolumeName(String namePrefix, LambdaFunction fn) {
        return namePrefix + "-code-" + codeVolumeSuffix(fn);
    }

    /**
     * The code volume name this configuration uses: the configured base prefix plus the resource
     * namespace when one is set ({@code <prefix>-<namespace>-code-<function>-<hash>-<namespace hash>}),
     * matching the Lambda container names. Without a namespace it equals
     * {@link #codeVolumeName(String, LambdaFunction)} with the resolved prefix.
     */
    static String codeVolumeName(EmulatorConfig config, LambdaFunction fn) {
        return codeVolumeNamePrefix(config) + codeVolumeSuffix(fn) + namespaceDisambiguator(config);
    }

    /**
     * A namespace and a function name may both contain dashes, so namespace {@code ci} with function
     * {@code foo-code-bar} and namespace {@code ci-code-foo} with function {@code bar} would spell
     * the same volume name for the same code. A short hash of the namespace keeps their volumes
     * apart. Empty without a namespace, so those names are unchanged.
     */
    private static String namespaceDisambiguator(EmulatorConfig config) {
        String namespace = config.docker() == null || config.docker().resourceNamespace() == null
                ? "" : config.docker().resourceNamespace().orElse("").trim();
        return namespace.isEmpty() ? "" : "-" + Digests.sha256Hex(namespace).substring(0, 12);
    }

    /** Leading part shared by every code volume (and completion marker) this configuration names. */
    static String codeVolumeNamePrefix(EmulatorConfig config) {
        return ContainerStorageHelper.prefixedDockerName(config, resolveContainerNamePrefix(config), "code-");
    }

    private static String codeVolumeSuffix(LambdaFunction fn) {
        String key = fn.getCodeSha256();
        if (key == null || key.isBlank()) {
            key = Long.toString(fn.getLastModified());
        }
        String h = key.replaceAll("[^a-zA-Z0-9]", "");
        if (h.length() > 20) {
            h = h.substring(0, 20);
        }
        if (h.isEmpty()) {
            h = "0";
        }
        String fname = fn.getFunctionName().replaceAll("[^a-zA-Z0-9_.-]", "-");
        return fname + "-" + h;
    }

    private void mountEfsVolume(ContainerBuilder.Builder specBuilder, LambdaFileSystemConfig fileSystem) {
        String accessPointArn = fileSystem.getArn();
        AccessPointDescription accessPoint = efsService.findAccessPointByArn(accessPointArn).orElse(null);
        if (accessPoint == null) {
            LOG.warnv("EFS access point {0} metadata unavailable; using floci.storage.efs fallback", accessPointArn);
        }
        EfsVolumeMount.attachLambda(specBuilder, lifecycleManager, config.storage().efs(), accessPoint,
                efsVolumeName(accessPointArn), fileSystem.getLocalMountPath());
    }

    /**
     * The unprefixed name token for an access point's volume. Includes a hash of the whole ARN so
     * two access points sharing a resource id in different accounts or Regions stay distinct.
     */
    static String efsVolumeToken(String accessPointArn) {
        int separator = Math.max(accessPointArn.lastIndexOf('/'), accessPointArn.lastIndexOf(':')); // partition-literal[arn-slice]: the access point's id, kept apart by the hash of the whole ARN
        String resourceId = separator >= 0 ? accessPointArn.substring(separator + 1) : accessPointArn;
        if (resourceId.isBlank()) {
            throw new IllegalArgumentException("File system access point ARN must include a resource id");
        }
        return "efs-" + resourceId + "-" + Digests.sha256Hex(accessPointArn);
    }

    /**
     * The Docker volume backing an access point. EFS volumes hold user data but carry no
     * persisted-name record, so probe: one created before the {@code floci-aws-} migration keeps
     * its legacy name, and its data, forever. Only when no legacy volume exists is the current
     * name used. The probe stays indefinitely; it is what makes upgrades across several versions
     * safe.
     */
    private String efsVolumeName(String accessPointArn) {
        String token = efsVolumeToken(accessPointArn);
        String legacyName = ContainerStorageHelper.legacyDockerName(config, token);
        if (lifecycleManager.volumeExists(legacyName)) {
            return legacyName;
        }
        return ContainerStorageHelper.dockerName(config, token);
    }

    @FunctionalInterface
    interface DirectoryTarWriter {
        void write(Path sourceDir, OutputStream out) throws IOException;
    }

    /**
     * See {@link RetryingTarCopier}: these copies retry at the call site because the transport
     * seam cannot replay a one-shot {@code InputStream} body. A failure throws so launch() cleans
     * up the half-built container instead of leaking it.
     */
    static final int COPY_MAX_ATTEMPTS = 6;
    static final long COPY_RETRY_BACKOFF_MS = 500L;

    private void copyDirToContainer(DockerClient dockerClient, String containerId,
                                    Path sourceDir, String remotePath, String functionName) {
        copyDirToContainer(dockerClient, containerId, sourceDir, remotePath, functionName,
                ContainerLauncher::createTarFromDir);
    }

    static void copyDirToContainer(DockerClient dockerClient, String containerId,
                                   Path sourceDir, String remotePath, String functionName,
                                   DirectoryTarWriter tarWriter) {
        copyDirToContainer(dockerClient, containerId, sourceDir, remotePath, functionName,
                tarWriter, false, COPY_MAX_ATTEMPTS, COPY_RETRY_BACKOFF_MS);
    }

    void copyDirToContainer(DockerClient dockerClient, String containerId,
                            Path sourceDir, String remotePath, String functionName,
                            int maxAttempts, long backoffMillis) {
        copyDirToContainer(dockerClient, containerId, sourceDir, remotePath, functionName,
                ContainerLauncher::createTarFromDir, false, maxAttempts, backoffMillis);
    }

    private void copyDirToContainerStrict(DockerClient dockerClient, String containerId,
                                          Path sourceDir, String remotePath, String functionName) {
        copyDirToContainerStrict(dockerClient, containerId, sourceDir, remotePath, functionName,
                ContainerLauncher::createTarFromDir);
    }

    static void copyDirToContainerStrict(DockerClient dockerClient, String containerId,
                                         Path sourceDir, String remotePath, String functionName,
                                         DirectoryTarWriter tarWriter) {
        copyDirToContainer(dockerClient, containerId, sourceDir, remotePath, functionName,
                tarWriter, true, COPY_MAX_ATTEMPTS, COPY_RETRY_BACKOFF_MS);
    }

    private static void copyDirToContainer(DockerClient dockerClient, String containerId,
                                           Path sourceDir, String remotePath, String functionName,
                                           DirectoryTarWriter tarWriter, boolean failOnTarFailure,
                                           int maxAttempts, long backoffMillis) {
        // No per-copy gating here: the heavy /var/task populate for large code already holds a
        // populateSemaphore permit; small-code direct copies and layer copies are light enough
        // to run unthrottled.
        AtomicReference<IOException> tarFailure = new AtomicReference<>();
        try {
            RetryingTarCopier.copyStreamed(dockerClient, containerId, remotePath,
                    "dir-" + functionName, out -> {
                        tarFailure.set(null);
                        try {
                            tarWriter.write(sourceDir, out);
                        } catch (IOException e) {
                            tarFailure.set(e);
                            if (!failOnTarFailure) {
                                LOG.errorv("Failed to stream directory tar for function {0}: {1}",
                                        functionName, e.getMessage());
                            }
                            throw e;
                        }
                    },
                    maxAttempts, backoffMillis);
        } catch (RuntimeException e) {
            // RetryingTarCopier always surfaces a tar-producer failure it captured (so a writer
            // failure the daemon happened to accept doesn't masquerade as success), wrapped in its
            // own generic message. A distinct docker-level failure (the daemon itself rejecting the
            // stream, not our own writer) isn't ours to reinterpret and must propagate as-is.
            IOException producerFailure = tarFailure.get();
            if (!isCausedBy(e, producerFailure)) {
                throw e;
            }
            if (!failOnTarFailure) {
                LOG.debugv("Ignoring tolerated tar-producer failure for function {0}", functionName);
                return;
            }
            IOException cause = new IOException("Failed to stream tar for function " + functionName
                    + " from " + sourceDir, producerFailure);
            throw new RuntimeException("Failed to copy directory " + sourceDir + " into container "
                    + containerId + " for function " + functionName + ": " + cause.getMessage(), cause);
        }
        LOG.debugv("Copied directory {0} into container {1} at {2}", sourceDir, containerId, remotePath);
    }

    /** True if {@code target} appears by reference in {@code thrown}'s cause chain. */
    private static boolean isCausedBy(Throwable thrown, Throwable target) {
        if (target == null) {
            return false;
        }
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t == target) {
                return true;
            }
        }
        return false;
    }

    private static boolean isProvidedRuntime(String runtime) {
        return runtime != null && runtime.startsWith("provided");
    }

    private static boolean isJavaRuntime(String runtime) {
        return runtime != null && runtime.startsWith("java");
    }

    /** Starts the relay that serves the AWS AppConfig agent on the function's loopback, when it attaches that layer. */
    @Inject
    AppConfigAgentRelay appConfigAgentRelay;

    private AppConfigAgentRelay.Relay startAppConfigAgent(LambdaFunction fn, String containerId,
                                                          LambdaVpcNetworkManager.Attachment vpcNetwork,
                                                          String accountId, String region, String accessKeyId,
                                                          boolean useEmbeddedDns) {
        if (appConfigAgentRelay == null || fn.getLayers() == null || fn.getLayers().stream().noneMatch(layer ->
                AwsManagedLayers.find(layer).filter(match -> match.kind() == AwsManagedLayers.Kind.APPCONFIG_AGENT)
                        .isPresent())) {
            return null;
        }
        Map<String, String> environment = fn.getEnvironment() == null ? Map.of() : fn.getEnvironment();
        // A protected namespace lets nothing but the Runtime API out to Floci's own address. The agent runs beside the
        // function and reaches AppConfig as it does: by its AWS name, over the VPC's routes and endpoints.
        String endpoint = vpcNetwork != null
                && WorkloadEndpointEnvironment.reachesAwsByName(config, true, vpcNetwork.resolver() != null)
                ? (config.tls().enabled() ? "https://" : "http://") + AwsEndpoints.host("appconfigdata", region)
                : awsEnv.flociEndpointWithTls(useEmbeddedDns);
        return appConfigAgentRelay.start(containerId, vpcNetwork != null ? vpcNetwork.helperId() : containerId,
                accountId, region, fn.getFunctionArn(), accessKeyId, endpoint,
                environment.get("AWS_APPCONFIG_EXTENSION_HTTP_PORT"));
    }

    /**
     * Why a function does not resolve names through Floci, null when it does: in its protected namespace the
     * resolver Floci set there, outside one Floci's embedded DNS, reachable on its network, with no DNS server of its
     * own.
     */
    private String functionWithoutFlociResolver(LambdaVpcNetworkManager.Attachment namespace, boolean useEmbeddedDns) {
        if (namespace != null) {
            return namespace.resolver() != null ? null : WorkloadEndpointEnvironment.NO_NAMESPACE_RESOLVER;
        }
        if (!useEmbeddedDns) {
            return WorkloadEndpointEnvironment.OWN_DNS_SERVER;
        }
        Optional<String> network = config.services().lambda().dockerNetwork();
        return containerBuilder.embeddedDnsServerIpReachableOn(network).isPresent() ? null
                : WorkloadEndpointEnvironment.noResolverOn(containerBuilder.resolveDockerNetwork(network));
    }

    /** Directory Lambda's real init system scans for extension binaries. */
    private static final String EXTENSIONS_DIR = "/opt/extensions";

    /**
     * How long a launch waits for extensions to call {@code /extension/register} before giving up
     * and serving invocations without them. Real AWS allows extensions the function's full init
     * budget (10s); this is deliberately shorter, since exceeding it here is non-fatal and the
     * cost of the wait is paid on every cold start of a function that has extensions.
     */
    private static final long EXTENSION_REGISTRATION_TIMEOUT_MS = 5000;

    /**
     * Discovers binaries under {@link #EXTENSIONS_DIR} inside the (already started) container and
     * launches each as a detached process — the piece of real AWS's init system (which starts every
     * registered extension alongside the runtime) that Floci otherwise has no equivalent for. Uses
     * {@code docker exec} rather than baking a wrapper entrypoint into the image, since the image is
     * user-supplied and unmodified.
     *
     * <p>Extensions inherit the container's env (already set on the container itself, including
     * {@code AWS_LAMBDA_RUNTIME_API}) automatically — {@code docker exec} does not need it re-supplied.
     * Best-effort throughout: a function with no {@code /opt/extensions} directory (the common case)
     * must be a silent no-op, and a failure launching one extension must not prevent the container
     * (or other extensions) from running.
     */
    /** Where a container's output is sent: the CloudWatch log group/stream and its region. */
    private record LogDestination(String accountId, String logGroup, String logStream, String region) { }

    private record VpcLease(String accountId, String region, String subnetId, String address) { }

    /**
     * Arms an async watch (via Docker's own wait-for-exit API, not polling) that notices when
     * this container's main process dies while nothing inside the runtime reported it - a
     * stray {@code sys.exit}/{@code process.exit}/{@code System.exit} in the handler, or any
     * other crash (see #3314). Without this, a dead runtime left every pending/in-flight
     * invocation waiting out the full function timeout to be told {@code Function.TimedOut}
     * instead of the {@code Runtime.ExitError} AWS reports immediately.
     *
     * <p>Fires once per container exit, including an intentional {@code docker stop} during
     * normal teardown. {@link RuntimeApiServer#handleRuntimeProcessExited} itself distinguishes
     * a genuine crash from that case (its own {@code stopped}/{@code faulted} guard). The watch
     * survives its stream timing out on a quiet container; see {@link ContainerExitWatcher}.
     */
    private void watchForUnexpectedExit(DockerClient dockerClient, String containerId,
                                        RuntimeApiServer runtimeApiServer) {
        ContainerExitWatcher.watch(dockerClient, streamingDocker, containerId,
                runtimeApiServer::handleRuntimeProcessExited);
    }

    private Map<String, ExtensionExec> launchExtensions(DockerClient dockerClient,
                                  String containerId, String functionName,
                                  RuntimeApiServer runtimeApiServer, LogDestination logDestination, boolean strict) {
        List<String> extensionNames = listExtensionBinaries(dockerClient, containerId, functionName, strict);
        // Arm the readiness barrier before starting any extension process, so the latch already
        // exists when the first one starts polling /extension/event/next — otherwise a
        // fast-starting extension could become ready before there is anything to count it down.
        runtimeApiServer.expectExtensions(extensionNames.size());
        Map<String, ExtensionExec> execs = new HashMap<>();
        for (String name : extensionNames) {
            try {
                String path = EXTENSIONS_DIR + "/" + name;
                ExecCreateCmd create = dockerClient.execCreateCmd(containerId)
                        .withCmd(path)
                        .withAttachStdout(true)
                        .withAttachStderr(true);
                String execId = create.exec().getId();
                // Detached: an extension runs for the container's whole lifetime, so this must not
                // block the launch waiting for it to exit.
                //
                // The callback forwards the exec's output to the function's CloudWatch log group,
                // the same destination the container's PID 1 output goes to. That has to be done
                // explicitly: `docker logs` only covers PID 1, so an exec's stream never reaches
                // the container log and an observability extension's output would vanish entirely.
                // Draining is also required in its own right — an unread exec pipe fills up and
                // stalls the extension process.
                ExtensionLogCallback callback = new ExtensionLogCallback(logStreamer.execLogCallbackForAccount(
                        logDestination.accountId(), logDestination.logGroup(), logDestination.logStream(),
                        logDestination.region(),
                        "lambda:" + functionName + ":" + name));
                // A synchronous connection error may occur after the daemon starts the exec.
                // Keep the entry with a failed stream, so that shutdown asks the daemon
                // whether the process runs instead of assuming either answer.
                execs.put(name, new ExtensionExec(execId, callback.completion()));
                try {
                    streamingDocker.execStartCmd(execId).exec(callback);
                } catch (RuntimeException e) {
                    callback.completion().completeExceptionally(e);
                    throw e;
                }
                LOG.infov("Launched extension {0} for function {1} (container {2})",
                        name, functionName, containerId);
            } catch (Exception e) {
                if (strict) {
                    throw new IllegalStateException("Could not launch a provisioned Lambda extension", e);
                }
                LOG.warnv(e, "Failed to launch extension {0} for function {1}; continuing without it",
                        name, functionName);
            }
        }
        return execs;
    }

    /**
     * Pins {@code server} to the addresses {@code containerId}'s runtime connects from, once the container runs: its
     * addresses on each of its networks, or those of the namespace it shares, a VPC function's helper. Docker
     * Desktop and the rootless engines deliver a container's connection to a natively running Floci through the
     * host's loopback, so loopback is admitted there too: on those, containers cannot be told apart by address. When
     * the addresses cannot be read the server takes loopback alone, so the environment fails rather than serving its
     * invocations to another container.
     */
    private void pinRuntimePeers(RuntimeApiServer server, String containerId) {
        try {
            server.pinPeers(runtimePeers(lifecycleManager.getDockerClient(), containerId, deliversThroughLoopback()));
        } catch (RuntimeException unreadable) {
            LOG.warnv("Could not read the addresses of Lambda container {0}; its Runtime API answers loopback alone: {1}",
                    containerId, unreadable.getMessage());
            server.pinLoopbackOnly();
        }
    }

    /** The addresses {@code containerId}'s runtime connects to its Runtime API from; see {@link #pinRuntimePeers}. */
    static List<String> runtimePeers(DockerClient docker, String containerId, boolean throughLoopback) {
        InspectContainerResponse container = docker.inspectContainerCmd(containerId).exec();
        String mode = container.getHostConfig() == null ? null : container.getHostConfig().getNetworkMode();
        if ("host".equals(mode)) {
            return RuntimeApiPeers.LOOPBACK;
        }
        InspectContainerResponse owner = mode != null && mode.startsWith("container:")
                ? docker.inspectContainerCmd(mode.substring("container:".length())).exec()
                : container;
        List<String> addresses = new ArrayList<>();
        Map<String, ContainerNetwork> networks = owner.getNetworkSettings() == null ? null
                : owner.getNetworkSettings().getNetworks();
        if (networks != null) {
            for (ContainerNetwork network : networks.values()) {
                if (network == null) {
                    continue;
                }
                for (String address : new String[] {network.getIpAddress(), network.getGlobalIPv6Address()}) {
                    if (address != null && !address.isBlank()) {
                        addresses.add(address);
                    }
                }
            }
        }
        if (addresses.isEmpty()) {
            throw new IllegalStateException("the container has no address on any network");
        }
        if (throughLoopback) {
            addresses.addAll(RuntimeApiPeers.LOOPBACK);
        }
        return addresses;
    }

    /**
     * Whether the daemon delivers a container's connection to this host through loopback, read once: Docker Desktop's
     * host proxy, or a rootless engine's user-mode network.
     */
    private boolean deliversThroughLoopback() {
        Boolean known = throughLoopback;
        if (known == null) {
            known = DockerDaemon.deliversThroughLoopback(lifecycleManager.getDockerClient());
            throughLoopback = known;
        }
        return known;
    }

    /**
     * Waits for every launched extension to become init-ready — its first
     * {@code /extension/event/next}, the point at which AWS considers an extension initialised —
     * before the container is handed to the caller for its first invocation.
     *
     * <p>Best-effort by design: a timeout logs and proceeds rather than failing the launch. An
     * extension that is slow or crashes on startup should degrade to "invocations run without it"
     * — the same outcome as before this barrier existed — not take the whole function down. A
     * genuinely broken extension reports {@code init/error} instead, which condemns the
     * environment through {@code RuntimeApiServer}'s fault path.
     */
    private void awaitExtensionReadiness(RuntimeApiServer runtimeApiServer, String functionName) {
        try {
            if (!runtimeApiServer.awaitExtensionsReady(EXTENSION_REGISTRATION_TIMEOUT_MS)) {
                LOG.warnv("Not all extensions for function {0} became ready within {1}ms; "
                                + "continuing without them",
                        functionName, String.valueOf(EXTENSION_REGISTRATION_TIMEOUT_MS));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.debugv("Interrupted waiting for extensions of function {0} to become ready", functionName);
        }
    }

    /**
     * Lists file names directly under {@link #EXTENSIONS_DIR} inside the container, or an empty
     * list if the directory doesn't exist or the probe fails (most functions have no extensions).
     *
     * <p>Uses Docker's archive API ({@code copyArchiveFromContainerCmd}) rather than {@code exec}ing
     * a shell/{@code find}/{@code basename} pipeline inside the container: a minimal or distroless
     * function image can have a valid extension binary under {@code /opt/extensions} without any of
     * those utilities present, which would silently look like "no extensions" to a shell-based probe.
     * The archive API only talks to the Docker daemon, so it works regardless of the image contents.
     */
    private List<String> listExtensionBinaries(DockerClient dockerClient, String containerId,
                                             String functionName, boolean strict) {
        try (InputStream tarStream = dockerClient.copyArchiveFromContainerCmd(containerId, EXTENSIONS_DIR).exec();
             TarArchiveInputStream tar = new TarArchiveInputStream(tarStream)) {

            List<String> names = new ArrayList<>();
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (!tar.canReadEntryData(entry) || entry.isDirectory()) {
                    continue;
                }
                // Docker wraps the requested directory itself as a leading path component (e.g.
                // "extensions/lambda-adapter"); only direct children count as extension binaries,
                // matching the real init system's non-recursive scan of the directory.
                String name = entry.getName();
                int slash = name.indexOf('/');
                if (slash < 0 || name.indexOf('/', slash + 1) >= 0) {
                    continue;
                }
                if ((entry.getMode() & 0111) == 0) {
                    continue;
                }
                names.add(name.substring(slash + 1));
            }
            return names;
        } catch (NotFoundException e) {
            return List.of();
        } catch (Exception e) {
            if (strict) {
                throw new IllegalStateException("Could not discover provisioned Lambda extensions", e);
            }
            LOG.debugv("Could not list {0} for function {1} ({2}); assuming no extensions",
                    EXTENSIONS_DIR, functionName, e.getMessage());
            return List.of();
        }
    }

    /**
     * Creates a TAR archive from all files in {@code sourceDir}, streaming to {@code out}.
     * Uses GNU long-name extension (via Commons Compress) so file paths of any length
     * are preserved without truncation.
     */
    private static void createTarFromDir(Path sourceDir, OutputStream out) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out);
             Stream<Path> stream = Files.walk(sourceDir)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (Files.isDirectory(path)) {
                    continue;
                }
                String entryName = sourceDir.relativize(path).toString();
                TarArchiveEntry entry = new TarArchiveEntry(entryName);
                entry.setSize(Files.size(path));
                entry.setMode(0755);
                tar.putArchiveEntry(entry);
                try (InputStream fis = Files.newInputStream(path)) {
                    fis.transferTo(tar);
                }
                tar.closeArchiveEntry();
            }
        }
    }
}
