package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.transport.DockerHttpClient;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ApplicationLoaderThreads;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.AdditionalDockerNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.core.common.docker.DockerDaemon;
import io.floci.aws.core.common.docker.DockerExitEvents;
import io.floci.aws.core.common.docker.DockerFlags;
import io.floci.aws.core.common.docker.DockerPlatform;
import io.floci.aws.core.common.docker.DockerPlatforms;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.aws.core.common.docker.StreamedCopies;
import io.floci.aws.core.common.docker.StreamingDocker;
import io.floci.aws.services.appconfig.AppConfigAgent;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.common.container.WorkloadEndpointEnvironment;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.efs.EfsClientAccess;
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
import io.floci.aws.services.lambda.runtime.TelemetrySource;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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
    /** At least the time the server gives its last telemetry, and some for the SHUTDOWN events after it. */
    private static final long SHUTDOWN_NOTICE_TIMEOUT_MS = 1_000;
    private static final long FIRST_EXIT_CHECK_DELAY_MS = 100;
    private static final long MAX_EXIT_CHECK_DELAY_MS = 10_000;
    private static final String TASK_DIR = "/var/task";
    private static final String RUNTIME_DIR = "/var/runtime";
    /** How often one launch starts over when its function's code is replaced while it is being copied. */
    private static final int MAX_CODE_ATTEMPTS = 3;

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
    /** Null only where a test has no IAM; with enforcement on, no file system is mounted then. */
    private final EfsClientAccess efsAccess;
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
                             LambdaImagePullService imagePulls, EfsService efsService,
                             EfsClientAccess efsAccess) {
        this(containerBuilder, lifecycleManager, streamingDocker, controlPlaneHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, exitEvents,
                functionStore, vpcNetworkManager, imagePulls, System::nanoTime, efsService, efsAccess,
                EXTENSION_SHUTDOWN_BUDGET);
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
                functionStore, vpcNetworkManager, imagePulls, nanoTime, efsService, null,
                EXTENSION_SHUTDOWN_BUDGET);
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
                             LongSupplier nanoTime, EfsService efsService, EfsClientAccess efsAccess,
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
        this.efsAccess = efsAccess;
        this.containerReconciler = new LambdaContainerReconciler(config, lifecycleManager);
        this.dnsResolver = new LambdaDnsResolver(containerBuilder, lifecycleManager, config);
        this.functionStore = functionStore;
        this.vpcNetworkManager = vpcNetworkManager;
        this.nanoTime = nanoTime;
        this.extensionShutdownBudget = extensionShutdownBudget;
        this.imagePulls = imagePulls;
        this.populateSemaphore = new Semaphore(resolvePopulateConcurrency(config));
        this.codeVolumes = new LambdaCodeVolumes(config, lifecycleManager, functionStore, nanoTime,
                (volume, fn, image, tree) -> populateCodeVolume(volume, fn, image, tree));
    }

    @PostConstruct
    void init() {
        volumeCleanupScheduler.scheduleAtFixedRate(this::cleanupUnusedVolumes, LambdaCodeVolumes.CLEANUP_GRACE_MS,
                LambdaCodeVolumes.CLEANUP_GRACE_MS, TimeUnit.MILLISECONDS);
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
    public boolean givesNetworkInterface(LambdaFunction fn) {
        return vpcNetworkManager != null && vpcNetworkManager.protects(fn);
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
        if (fn.isHotReload() || "Image".equals(fn.getPackageType())) {
            return launch(fn, provisioned, null);
        }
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
        for (int attempt = 1; ; attempt++) {
            try (CodeStore.Held code = holdCode(fn)) {
                return launch(fn, provisioned, code.directory());
            } catch (CodeChangedException e) {
                if (attempt == MAX_CODE_ATTEMPTS) {
                    throw e;
                }
                LOG.infov("Launching again with the code function {0} has now", fn.getFunctionName());
            }
        }
    }

    /** The function's code, whose package a deployment or a deletion leaves in place while this launch reads it. */
    private CodeStore.Held holdCode(LambdaFunction fn) {
        try {
            return codeStore == null ? new CodeStore.Held(CodeTree.of(fn), () -> { })
                    : codeStore.hold(Path.of(fn.getCodeLocalPath()));
        } catch (IOException e) {
            throw new RuntimeException("Code directory not found for function '"
                    + fn.getFunctionName() + "': " + fn.getCodeLocalPath()
                    + " (function may have been deleted or updated)", e);
        }
    }

    /** @param code the function's files, null when it does not come from a .zip package */
    private ContainerHandle launch(LambdaFunction fn, boolean provisioned, Path code) {
        String hotReloadMount = fn.isHotReload() ? HotReloadPathPolicy.launchPath(config, fn) : null;
        removeLeftoverContainers();
        // Start Runtime API server first so container can connect on boot
        RuntimeApiServer runtimeApiServer = runtimeApiServerFactory.create();
        runtimeApiServer.setFunctionMetadata(fn.getFunctionName(), fn.getVersion(), fn.getHandler(),
                fn.getAccountId());

        // Everything after the runtime-api server is allocated runs inside one try/catch: a failure
        // ANYWHERE below — image/host resolve, the code-volume populate, the spec
        // build, or the create/copy/start — must release that runtime-api port (and reap any
        // half-built container). Otherwise a cold-start burst that trips the Docker daemon leaks one
        // runtime-api port per failed attempt and eventually exhausts the pool, so launches keep
        // failing even after the daemon recovers.
        String containerId = null;
        Closeable logHandle = null;
        ContainerExitWatcher exitWatcher = null;
        boolean registeredForExitEvents = false;
        String agentRelay = null;
        // Hoisted alongside containerId, for the same reason: the resolved volume name (if any)
        // must be visible in the catch block below to release its in-flight reference on any
        // failure path.
        LambdaCodeVolumes.CodeVolume reservedCodeVolume = null;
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
        image = "Image".equals(fn.getPackageType())
                ? ecrRegistryManager.rewriteImageUri(image, fn.getResolvedImageUri())
                : ecrRegistryManager.rewriteImageUri(image);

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
        if (WorkloadEndpointEnvironment.removesEndpointVariables(config, "Lambda",
                () -> functionWithoutFlociResolver(namespace, useEmbeddedDns),
                () -> !awsEnv.forwardsHostCredentials(awsConfigMount, sessionCredentials, lambdaAccountId) ? null
                        : awsConfigMount.isPresent() ? WorkloadEndpointEnvironment.MOUNTED_AWS_CONFIG
                        : WorkloadEndpointEnvironment.HOST_CREDENTIALS)) {
            WorkloadEndpointEnvironment.strip(env);
        } else if (vpcNetwork != null) {
            WorkloadEndpointEnvironment.warnIfUnreachable(config, "Lambda");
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
                .withQuickArpRetries()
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
        specBuilder.inVpcOf(lambdaAccountId, lambdaRegion, fn.getVpcId(), LambdaVpcNetworkManager.ids(fn, "SubnetIds"),
                LambdaVpcNetworkManager.ids(fn, "SecurityGroupIds"));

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
        // Its client may name the image's own CA file, and then reads none of the CA bundle's variables.
        if ("Image".equals(fn.getPackageType())) {
            specBuilder.withLabels(Map.of(ContainerCaBundle.SYSTEM_TRUST_LABEL, "true"));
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
        if (vpcNetwork == null) {
            addSandboxHostNames(specBuilder, dockerFlags);
        }

        // Large code is mounted read-only, as /var/task is on AWS, from a volume filled once for every
        // function and container that runs it. Writing many small files into each container instead took
        // tens of seconds per start and, run many at once, overloaded the daemon. Small code is copied
        // into the container below, which is faster than a volume's helper round trip.
        LambdaCodeVolumes.CodeVolume codeVolume = null;
        // A package that stays where it is unpacked needs no copy at all, however small it is.
        Optional<String> mountedCode = code == null || codeStore == null ? Optional.empty() : codeStore.mountable(code);
        if (hotReloadMount != null) {
            specBuilder.withReadOnlyBind(hotReloadMount, TASK_DIR);
        } else if (mountedCode.isPresent()) {
            specBuilder.withReadOnlyBind(mountedCode.get(), TASK_DIR);
        } else if (code != null && shouldUseCodeVolume(code)) {
            codeVolume = codeVolumes.reserve(fn, image);
            reservedCodeVolume = codeVolume;
            if (codeVolume != null) {
                // It holds the code by now, so functions that start at once don't wait for each other's create.
                specBuilder.withPreparedVolume(codeVolume.name(), TASK_DIR, true);
            }
        }

        if (fn.getFileSystemConfigs() != null && !fn.getFileSystemConfigs().isEmpty()) {
            fn.getFileSystemConfigs().forEach(fileSystem -> mountEfsVolume(specBuilder, fileSystem, () ->
                    decideMount(fn, fileSystem.getArn(), lambdaAccountId, lambdaRegion)));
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
        // From here Docker keeps the volume, so what the container has mounted can be checked and the
        // reservation given back; nulled so the catch block below does not give it back again.
        if (codeVolume != null) {
            codeVolumes.requireMounted(codeVolume, fn);
            codeVolumes.release(codeVolume.name());
            reservedCodeVolume = null;
        }

        // Copy code into container via Docker API tar stream (works inside Docker too).
        // Hot-reload functions skip the tar-copy — the bind-mount already wires the host path.
        DockerClient dockerClient = lifecycleManager.getDockerClient();
        AdditionalDockerNetworks.attach(dockerClient, containerId, additionalNetworks);
        if (code != null && codeVolume == null && mountedCode.isEmpty()) {
            copyCodeToContainer(dockerClient, containerId, fn, code);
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
                        copyLayerToContainer(dockerClient, containerId, layerPath, fn.getFunctionName(),
                                CodeTree::writeTar);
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
            // A protected namespace admits no connection from Floci, so its extensions are told there is no telemetry.
            String telemetryContainerId = containerId;
            runtimeApiServer.enableTelemetry(new TelemetrySource(fn.getFunctionName(), fn.getVersion(), memoryMb,
                    provisioned, "JSON".equalsIgnoreCase(fn.getLogFormat()), () -> addressesOf(telemetryContainerId)));
            joinVpcNetwork(fn, containerId, lambdaAccountId, lambdaRegion);
        }

        ContainerLogStreamer functionLogs = logStreamer.writingAs(LambdaLogDestinations.writer(fn, lambdaAccountId));
        LogDestination logDestination = new LogDestination(
                functionLogs, lambdaAccountId, cwLogGroup, cwLogStream, lambdaRegion);
        functionLogs.ensureLogGroupAndStreamForAccount(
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
        logHandle = functionLogs.attachBeforeStartForAccount(
                lambdaAccountId, containerId, cwLogGroup, cwLogStream, lambdaRegion,
                "lambda:" + fn.getFunctionName(),
                Duration.ofNanos(Math.max(0, readinessDeadline - nanoTime.getAsLong())),
                runtimeApiServer::recordFunctionLog);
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
        agentRelay = startAppConfigAgent(fn, containerId, vpcNetwork, runtimeApiServer, hostAddress,
                new AppConfigAgent.Scope(lambdaAccountId, lambdaRegion, fn.getFunctionArn(),
                        roleCredentials.map(SessionCreds::accessKeyId).orElse(null), fn.getEnvironment()));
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
            // failed before the container was created (e.g. a code-volume populate failure).
            if (e instanceof DockerCapacityExceededException || e instanceof CodeChangedException) {
                // A full Docker budget is a throttle the caller sees, and code that changed is launched again.
                LOG.warnv("Not launching a container for function {0}: {1}", fn.getFunctionName(), e.getMessage());
            } else {
                LOG.errorv("Container launch failed for function {0}; cleaning up: {1}",
                        fn.getFunctionName(), e.getMessage());
            }
            runtimeApiServer.quiesce();
            if (agentRelay != null) {
                // The relay lives in the failed container's namespace and must not outlive it.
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
                endTelemetry(runtimeApiServer);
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
            // its reservation must be released here or cleanup would wait on it forever.
            if (reservedCodeVolume != null) {
                codeVolumes.release(reservedCodeVolume.name());
            }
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

    /**
     * Gives the container the names AWS documents for a Telemetry API listener. They map to the unspecified address,
     * so a listener bound to one accepts connections on the container's own address, which Floci delivers to. On the
     * host's network that would open the listener to the host's network, so a function there does not get them.
     */
    private void addSandboxHostNames(ContainerBuilder.Builder specBuilder, DockerFlags dockerFlags) {
        String network = dockerFlags.network() != null ? dockerFlags.network()
                : containerBuilder.resolveDockerNetwork(config.services().lambda().dockerNetwork()).orElse(null);
        if (!"host".equals(network)) {
            specBuilder.withExtraHost(TelemetrySource.SANDBOX_DOMAIN, "0.0.0.0");
            specBuilder.withExtraHost(TelemetrySource.SANDBOX_HOST, "0.0.0.0");
        }
    }

    private Set<String> addressesOf(String containerId) {
        return lifecycleManager.networksOf(containerId).values().stream()
                .map(ContainerNetwork::getIpAddress)
                .filter(address -> address != null && !address.isBlank())
                .collect(Collectors.toUnmodifiableSet());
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
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        if (!lambda.honourArchitectures()) {
            return Optional.empty();
        }
        return fn.getRuntime() != null && lambda.hostArchitectureRuntimes().orElse(List.of()).contains(fn.getRuntime())
                ? Optional.of(DockerPlatforms.host()) : dockerPlatform(fn);
    }

    private String createContainer(ContainerSpec spec, LambdaFunction fn, DockerFlags dockerFlags) {
        Optional<String> platform = requestedDockerPlatform(fn, dockerFlags);
        if (platform.isEmpty() && config.services().lambda().honourArchitectures()) {
            throw new IllegalStateException("Invalid persisted architectures "
                    + fn.getArchitectures() + " for function '" + fn.getFunctionName() + "'");
        }
        boolean authorizesPull = "Image".equals(fn.getPackageType()) && config.services().iam().enforcementEnabled()
                && EcrRegistryManager.ecrImage(spec.image(), config).isPresent();
        if (authorizesPull && imagePulls == null) {
            throw new IllegalStateException("The image-pull authorizer is unavailable");
        }
        try {
            if (authorizesPull) {
                return imagePulls.pull(fn, spec.image(),
                        credentials -> lifecycleManager.createWithCredentials(spec, platform.orElse(null), credentials));
            }
            return platform.map(value -> lifecycleManager.create(spec, value))
                    .orElseGet(() -> lifecycleManager.create(spec));
        } catch (RuntimeException failure) {
            String image = otherReference(spec.image(), fn, platform.orElse(null), failure);
            LOG.debugv("Docker does not start {0}. Function {1} starts from {2}", spec.image(), fn.getFunctionName(), image);
            return authorizesPull
                    ? imagePulls.pull(fn, ImageCacheService.isImageId(image) ? spec.image() : image, credentials ->
                            lifecycleManager.createFromImage(spec, image, platform.orElse(null), credentials))
                    : lifecycleManager.createFromImage(spec, image, platform.orElse(null), null);
        }
    }

    /**
     * What else names the function's image, where Docker does not start it by the digest it was deployed with. Docker's
     * classic image store keeps one image for a digest, so functions of two architectures cannot both start from the
     * digest of an index: then it is the image of the function's platform by its own digest. The containerd store knows
     * an image that lost its tag by its ID only: then it is that ID.
     */
    private String otherReference(String image, LambdaFunction fn, String platform, RuntimeException failure) {
        if (imagePulls == null || !"Image".equals(fn.getPackageType())) {
            throw failure;
        }
        if (!ImageCacheService.digestTaken(failure)) {
            return imagePulls.untaggedImage(functionStore.deployedImage(fn), image, failure).orElseThrow(() -> failure);
        }
        String wanted = platform != null ? platform : DockerPlatform.daemon(lifecycleManager.getDockerClient());
        return imagePulls.platformImage(image, wanted).orElseThrow(() -> failure);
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

    /**
     * The output also ends when the connection to Docker breaks, so ask Docker until the process has really exited or
     * the environment stops. On its own thread, because this is called on the one that reads from Docker.
     */
    private void extensionOutputEnded(String containerId, String execId, String name, String functionName,
                                      RuntimeApiServer runtimeApiServer) {
        String thread = "lambda-extension-exit-" + functionName + "-" + name;
        ApplicationLoaderThreads.virtual(ContainerLauncher.class, thread).execute(() -> {
            long delayMs = FIRST_EXIT_CHECK_DELAY_MS;
            try {
                while (!extensionExecExited(containerId, execId)) {
                    if (runtimeApiServer.awaitStopped(delayMs)) {
                        return;
                    }
                    delayMs = Math.min(delayMs * 2, MAX_EXIT_CHECK_DELAY_MS);
                }
                runtimeApiServer.extensionExited(name);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.debugv("Interrupted while waiting for extension {0} of function {1} to exit", name, functionName);
            }
        });
    }

    public void stop(ContainerHandle handle) {
        synchronized (handle) {
            stopOwnedContainer(handle);
        }
    }

    /** Gives the last telemetry of a failed start its time, among it why the start failed, and sends none after it. */
    private static void endTelemetry(RuntimeApiServer server) {
        try {
            server.awaitShutdownNotified(SHUTDOWN_NOTICE_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        server.closeTelemetry();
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
                    // The last telemetry goes out first, also to an extension that asked for no SHUTDOWN.
                    server.awaitShutdownNotified(Math.min(SHUTDOWN_NOTICE_TIMEOUT_MS,
                            TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                    remainingNanos = extensionShutdownBudget.toNanos() - (nanoTime.getAsLong() - shutdownStarted);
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
            server.closeTelemetry();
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

    private final LambdaCodeVolumes codeVolumes;
    private final ScheduledExecutorService volumeCleanupScheduler =
            Executors.newSingleThreadScheduledExecutor(
                    r -> { Thread t = new Thread(r, "floci-code-volume-cleanup"); t.setDaemon(true); return t; });

    @Override
    public void retireFunctionCode(List<LambdaFunction> deletedFunctions) {
        codeVolumes.retire(deletedFunctions);
    }

    void cleanupUnusedVolumes() {
        dnsResolver.retryCleanup();
        codeVolumes.removeUnused();
    }

    LambdaCodeVolumes codeVolumes() {
        return codeVolumes;
    }

    /** How the containers that code is copied into volumes through are used on this Docker. */
    private enum CopyHelper {
        /** Not known yet: no copy of this run has shown whether an upload needs a running container. */
        UNPROVEN,
        /** Docker writes an upload for a container that never started into its volumes. */
        NEVER_STARTED,
        /** It does not, so the container is started first. */
        STARTED
    }

    /** Set once, under {@link #copyHelperCheck}. */
    private volatile CopyHelper copyHelper = CopyHelper.UNPROVEN;
    private final Object copyHelperCheck = new Object();
    private final AtomicBoolean startedHelperReported = new AtomicBoolean();

    private void settle(CopyHelper shown) {
        synchronized (copyHelperCheck) {
            if (copyHelper == CopyHelper.UNPROVEN) {
                copyHelper = shown;
            }
        }
    }

    /**
     * Copies the function's code, whose {@link CodeTree#digest} is {@code tree}, into its new, empty volume. Docker
     * takes files for a volume only through a container that has it. Each copy has a container of its own, as Docker
     * holds a container's lock for the whole of an upload. It is not started, which saves its start and its stop.
     */
    void populateCodeVolume(String volName, LambdaFunction fn, String image, String tree) {
        ContainerSpec helperSpec = copyHelperSpec(volName, fn, image, false);
        long asked = nanoTime.getAsLong();
        // Gate the heavy work (helper create + ~90MB tar copy) so a burst of first-time populates
        // doesn't thrash the Docker daemon. Only populates are serialized — plain cold starts aren't.
        acquirePopulatePermit(fn.getFunctionName());
        String helperId = null;
        boolean started = false;
        boolean copied = false;
        try {
            long admitted = nanoTime.getAsLong();
            helperId = createContainer(helperSpec, fn, configuredDockerFlags());
            long created = nanoTime.getAsLong();
            started = copyHelper == CopyHelper.STARTED
                    || !copyWithoutStart(helperId, volName, fn, image, tree);
            if (started) {
                lifecycleManager.startCreated(helperId, helperSpec);
                copyCode(helperId, volName, fn, tree);
                settle(CopyHelper.STARTED);
            }
            copied = true;
            LOG.infov("Copied the code of function {0} into volume {1}: waited {2} ms for a free copy slot, created the"
                            + " copy container in {3} ms, copied the files in {4} ms", fn.getFunctionName(), volName,
                    TimeUnit.NANOSECONDS.toMillis(admitted - asked), TimeUnit.NANOSECONDS.toMillis(created - admitted),
                    TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - created));
        } finally {
            if (copied && !started) {
                removeLater(helperId);
            } else if (helperId != null) {
                removeCopyHelper(helperId, started);
            } else {
                // A create that threw may still have made the helper: the daemon can accept it while
                // its response is lost. Left behind, it outlives this run and makes every later
                // shutdown keep the Floci parent for cleanup. The name is unique to this call.
                removeCopyHelper(helperSpec.name(), false);
            }
            populateSemaphore.release();
        }
    }

    private ContainerSpec copyHelperSpec(String volName, LambdaFunction fn, String image, boolean readOnly) {
        String shortId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return containerBuilder.newContainer(image)
                .withName(ContainerStorageHelper.prefixedDockerName(config, resolveContainerNamePrefix(config),
                        (readOnly ? "codevolcheck-" : "codevol-") + fn.getFunctionName() + "-" + shortId))
                .withEnv(List.of())
                .withEntrypoint(List.of("sleep"))
                .withCmd(List.of("3600"))
                .withNetworkMode("none")
                .withLabels(containerReconciler.ownershipLabels())
                .withNamedVolume(volName, TASK_DIR, readOnly)
                .build();
    }

    /** Whether the code is in the volume without the helper having been started. */
    private boolean copyWithoutStart(String helperId, String volName, LambdaFunction fn, String image, String tree) {
        String reason;
        try {
            copyCode(helperId, volName, fn, tree);
            if (uploadReachedVolume(volName, fn, image)) {
                return true;
            }
            reason = "a second container did not find the files in the volume";
        } catch (RuntimeException e) {
            // Once an upload has worked, a refusal is this copy's own failure.
            if (copyHelper == CopyHelper.NEVER_STARTED || !refusedByDocker(e)) {
                throw e;
            }
            reason = e.getMessage();
        }
        if (startedHelperReported.compareAndSet(false, true)) {
            LOG.warnv("Docker did not copy code into volume {0} through a container that never started: {1}. The"
                    + " container is started for it, which takes longer", volName, reason);
        }
        return false;
    }

    private void copyCode(String helperId, String volName, LambdaFunction fn, String tree) {
        AtomicReference<String> copied = new AtomicReference<>();
        copyDirToContainerStrict(lifecycleManager.getDockerClient(), helperId,
                Path.of(fn.getCodeLocalPath()), TASK_DIR, fn.getFunctionName(),
                (sourceDir, out) -> copied.set(CodeTree.writeTarDigested(sourceDir.toRealPath(), out)));
        if (!tree.equals(copied.get())) {
            throw new IllegalStateException("What was copied into code volume " + volName
                    + " is not the code of function '" + fn.getFunctionName() + "'");
        }
    }

    /**
     * Whether a second container with the volume has a file of the code. Asked once per run: an engine that keeps an
     * upload for a container that never started in that container would otherwise leave every volume empty.
     */
    private boolean uploadReachedVolume(String volName, LambdaFunction fn, String image) {
        synchronized (copyHelperCheck) {
            if (copyHelper != CopyHelper.UNPROVEN) {
                return copyHelper == CopyHelper.NEVER_STARTED;
            }
            ContainerSpec spec = copyHelperSpec(volName, fn, image, true);
            String checkId = null;
            try {
                checkId = createContainer(spec, fn, configuredDockerFlags());
                boolean reached = ContainerFiles.read(lifecycleManager.getDockerClient(), checkId,
                        TASK_DIR + "/" + CodeTree.anyFile(CodeTree.of(fn)), 1).isPresent();
                settle(reached ? CopyHelper.NEVER_STARTED : CopyHelper.STARTED);
                return reached;
            } catch (IOException | RuntimeException e) {
                LOG.debugv("Could not check code volume {0}: {1}", volName, e.getMessage());
                return false;
            } finally {
                removeCopyHelper(checkId != null ? checkId : spec.name(), false);
            }
        }
    }

    private static boolean refusedByDocker(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof DockerException refusal && refusal.getHttpStatus() > 0) {
                return true;
            }
        }
        return false;
    }

    /** No start waits for this. A shutdown removes the containers Floci never started, so one still queued then goes too. */
    private void removeLater(String helperId) {
        try {
            volumeCleanupScheduler.execute(() -> removeCopyHelper(helperId, false));
        } catch (RejectedExecutionException shuttingDown) {
            removeCopyHelper(helperId, false);
        }
    }

    private void removeCopyHelper(String helper, boolean started) {
        try {
            if (started) {
                // It only sleeps while the copy runs; it has no runtime to drain.
                lifecycleManager.stopAndRemove(helper, null, 0);
            } else {
                lifecycleManager.removeIfExistsStrict(helper, true);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove code-volume helper {0}: {1}", helper, e.getMessage());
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

    /** Leading part shared by every code volume, and the record of it, that this configuration names. */
    static String codeVolumeNamePrefix(EmulatorConfig config) {
        return ContainerStorageHelper.prefixedDockerName(config, resolveContainerNamePrefix(config), "code-");
    }

    /** {@code decision} is what the file system decides of the function, asked only with IAM enforcement on. */
    private void mountEfsVolume(ContainerBuilder.Builder specBuilder, LambdaFileSystemConfig fileSystem,
                                Supplier<EfsClientAccess.Mount> decision) {
        String accessPointArn = fileSystem.getArn();
        EfsClientAccess.Mount mount = config.services().iam().enforcementEnabled() ? decision.get()
                : new EfsClientAccess.Mount(efsService.findAccessPointByArn(accessPointArn).orElse(null), true);
        AccessPointDescription accessPoint = mount.accessPoint();
        if (accessPoint == null) {
            LOG.warnv("EFS access point {0} metadata unavailable; using floci.storage.efs fallback", accessPointArn);
        }
        EfsVolumeMount.attachLambda(specBuilder, lifecycleManager, config.storage().efs(), accessPoint,
                efsVolumeName(accessPointArn), fileSystem.getLocalMountPath(), !mount.writable());
    }

    /**
     * Whether the function may mount the file system of the access point, as its execution role: "If the file system
     * has a user-configured IAM policy, your function's execution role must have the correct elasticfilesystem
     * permissions", with {@code elasticfilesystem:ClientWrite} "not required for read-only connections".
     *
     * @throws FileSystemMountException when it may not
     */
    private EfsClientAccess.Mount decideMount(LambdaFunction fn, String accessPointArn, String account,
                                              String region) {
        EfsClientAccess authorizer = Objects.requireNonNull(efsAccess, "The authorizer of EFS clients is unavailable");
        try {
            return authorizer.require(new EfsClientAccess.Client(account, region, fn::getVpcId, true, true,
                    fn.getRole()), accessPointArn);
        } catch (EfsClientAccess.MountRefusedException e) {
            throw new FileSystemMountException(accessPointArn, e.getMessage());
        }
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

    /**
     * Copies all of the function's code, and that of one deployment only: a function that misses a file, or has another
     * deployment's, may fail long after its start.
     */
    private static void copyCodeToContainer(DockerClient dockerClient, String containerId, LambdaFunction fn,
                                            Path code) {
        RuntimeException failure = null;
        try {
            String copied = CodeTree.identity(code);
            try {
                copyDirToContainerStrict(dockerClient, containerId, code, TASK_DIR, fn.getFunctionName(),
                        CodeTree::writeTar);
            } catch (RuntimeException e) {
                failure = e;
            }
            if (!copied.equals(CodeTree.identity(code))) {
                throw new CodeChangedException(fn, failure);
            }
        } catch (IOException gone) {
            throw new CodeChangedException(fn, gone);
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * A layer is copied strictly: a file that cannot be read to its end would otherwise count as copied, and the
     * function would start with a layer cut short.
     */
    static void copyLayerToContainer(DockerClient dockerClient, String containerId, Path layerDir,
                                     String functionName, DirectoryTarWriter tarWriter) {
        copyDirToContainerStrict(dockerClient, containerId, layerDir, "/opt", functionName, tarWriter);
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
                CodeTree::writeTar, false, maxAttempts, backoffMillis);
    }

    static void copyDirToContainerStrict(DockerClient dockerClient, String containerId,
                                         Path sourceDir, String remotePath, String functionName,
                                         DirectoryTarWriter tarWriter) {
        copyDirToContainer(dockerClient, containerId, sourceDir, remotePath, functionName,
                tarWriter, true, COPY_MAX_ATTEMPTS, COPY_RETRY_BACKOFF_MS);
    }

    static void copyDirToContainer(DockerClient dockerClient, String containerId,
                                   Path sourceDir, String remotePath, String functionName,
                                   DirectoryTarWriter tarWriter, boolean failOnTarFailure,
                                   int maxAttempts, long backoffMillis) {
        // No per-copy gating here: the heavy /var/task populate for large code already holds a
        // populateSemaphore permit; small-code direct copies and layer copies are light enough
        // to run unthrottled.
        AtomicReference<IOException> tarFailure = new AtomicReference<>();
        try {
            StreamedCopies.copyStreamed(dockerClient, containerId, remotePath,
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

    /** Keeps a function's package on disk while a launch reads it. */
    @Inject
    CodeStore codeStore;

    /** Starts the relay that serves the AWS AppConfig agent on the function's loopback, when it attaches that layer. */
    @Inject
    AppConfigAgentRelay appConfigAgentRelay;

    private String startAppConfigAgent(LambdaFunction fn, String containerId,
                                       LambdaVpcNetworkManager.Attachment vpcNetwork, RuntimeApiServer runtimeApi,
                                       String runtimeHost, AppConfigAgent.Scope function) {
        if (appConfigAgentRelay == null || fn.getLayers() == null || fn.getLayers().stream().noneMatch(layer ->
                AwsManagedLayers.find(layer).filter(match -> match.kind() == AwsManagedLayers.Kind.APPCONFIG_AGENT)
                        .isPresent())) {
            return null;
        }
        Map<String, String> environment = fn.getEnvironment() == null ? Map.of() : fn.getEnvironment();
        return appConfigAgentRelay.start(function, containerId, vpcNetwork != null ? vpcNetwork.helperId() : containerId,
                runtimeApi, runtimeHost, environment.get("AWS_APPCONFIG_EXTENSION_HTTP_PORT"));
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
    /** Where a container's output is sent, the CloudWatch log group/stream and its region, and who writes it. */
    private record LogDestination(ContainerLogStreamer writer, String accountId, String logGroup, String logStream,
                                  String region) { }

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
                ExtensionLogCallback callback = new ExtensionLogCallback(logDestination.writer()
                        .execLineCallbackForAccount(logDestination.accountId(), logDestination.logGroup(),
                                logDestination.logStream(), logDestination.region(),
                                "lambda:" + functionName + ":" + name, runtimeApiServer::recordExtensionLog,
                                () -> extensionOutputEnded(containerId, execId, name, functionName,
                                        runtimeApiServer)));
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
}
