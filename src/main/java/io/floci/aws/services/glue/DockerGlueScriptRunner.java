package io.floci.aws.services.glue;

import com.github.dockerjava.api.command.InspectContainerResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.AccountContainers;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLaunches;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReconciler;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.StreamedCopies;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.glue.model.PhysicalConnectionRequirements;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Runs a Glue job's script with {@code spark-submit} in a container of AWS's Glue image, which holds the Glue ETL
 * library, so {@code awsglue.utils.getResolvedOptions} reads the script's arguments. The script's AWS calls reach
 * Floci with the job role's credentials.
 */
@ApplicationScoped
public class DockerGlueScriptRunner implements GlueScriptRunner, ContainerTeardown, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(DockerGlueScriptRunner.class);

    static final String SERVICE = "glue";
    private static final String WORKSPACE = "/home/hadoop/workspace/";
    private static final String DEFAULT_SCRIPT_NAME = "script.py";
    private static final String SPARK_SUBMIT = "spark-submit";
    private static final int STOP_TIMEOUT_SECONDS = 0;
    private static final int MAX_FAILED_LOOKS = 3;
    private static final int SCRIPT_BUFFER_BYTES = 64 * 1024;
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final LaunchedContainerAwsEnv awsEnv;
    private final LambdaExecutionRoleCredentials roleCredentials;
    private final IamService iamService;
    private final ServiceRoleAuthorizer roleAuthorizer;
    private final RegionResolver regionResolver;
    private final ServiceRoleS3Access s3Access;
    private final GlueService glueService;
    private final GlueJobConnectionResolver connectionResolver;
    private final EmulatorConfig config;
    private final Clock clock;
    private final Duration pollInterval;
    private final ContainerLaunches launches = new ContainerLaunches();
    private final ContainerReconciler reconciler;
    // The account of each run inside run(), by run.
    private final Map<String, String> runAccounts = new ConcurrentHashMap<>();
    // The accounts that had a run since the last reset, whose purge looks for their containers.
    private final Set<String> accountsWithRuns = ConcurrentHashMap.newKeySet();
    // The accounts purged since the last reset, whose runs start no container.
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();

    @Inject
    public DockerGlueScriptRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                  ContainerLogStreamer logStreamer, LaunchedContainerAwsEnv awsEnv,
                                  LambdaExecutionRoleCredentials roleCredentials, IamService iamService,
                                  ServiceRoleAuthorizer roleAuthorizer, RegionResolver regionResolver,
                                  ServiceRoleS3Access s3Access, GlueService glueService,
                                  GlueJobConnectionResolver connectionResolver, EmulatorConfig config, Clock clock) {
        this(containerBuilder, lifecycleManager, logStreamer, awsEnv, roleCredentials, iamService, roleAuthorizer,
                regionResolver, s3Access, glueService, connectionResolver, config, clock, POLL_INTERVAL);
    }

    DockerGlueScriptRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                           ContainerLogStreamer logStreamer, LaunchedContainerAwsEnv awsEnv,
                           LambdaExecutionRoleCredentials roleCredentials, RegionResolver regionResolver,
                           ServiceRoleS3Access s3Access, EmulatorConfig config, Clock clock, Duration pollInterval) {
        this(containerBuilder, lifecycleManager, logStreamer, awsEnv, roleCredentials, null, null, regionResolver,
                s3Access, null, null, config, clock, pollInterval);
    }

    DockerGlueScriptRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                           ContainerLogStreamer logStreamer, LaunchedContainerAwsEnv awsEnv,
                           LambdaExecutionRoleCredentials roleCredentials, IamService iamService,
                           ServiceRoleAuthorizer roleAuthorizer, RegionResolver regionResolver,
                           ServiceRoleS3Access s3Access, EmulatorConfig config, Clock clock, Duration pollInterval) {
        this(containerBuilder, lifecycleManager, logStreamer, awsEnv, roleCredentials, iamService, roleAuthorizer,
                regionResolver, s3Access, null, null, config, clock, pollInterval);
    }

    DockerGlueScriptRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                           ContainerLogStreamer logStreamer, LaunchedContainerAwsEnv awsEnv,
                           LambdaExecutionRoleCredentials roleCredentials, IamService iamService,
                           ServiceRoleAuthorizer roleAuthorizer, RegionResolver regionResolver,
                           ServiceRoleS3Access s3Access, GlueService glueService,
                           GlueJobConnectionResolver connectionResolver, EmulatorConfig config, Clock clock,
                           Duration pollInterval) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.awsEnv = awsEnv;
        this.roleCredentials = roleCredentials;
        this.iamService = iamService;
        this.roleAuthorizer = roleAuthorizer;
        this.regionResolver = regionResolver;
        this.s3Access = s3Access;
        this.glueService = glueService;
        this.connectionResolver = connectionResolver;
        this.config = config;
        this.clock = clock;
        this.pollInterval = pollInterval;
        this.reconciler = new ContainerReconciler(lifecycleManager, config, LOG);
    }

    @Override
    public boolean isAvailable() {
        try {
            lifecycleManager.getDockerClient().pingCmd().exec();
            return true;
        } catch (RuntimeException e) {
            LOG.debugv(e, "Docker daemon is not reachable for Glue script execution");
            return false;
        }
    }

    @Override
    public Outcome run(Run run, Progress progress) {
        Instant startedOn = run.startedOn() != null ? run.startedOn() : clock.instant();
        Instant deadline = run.timeout().isZero() ? null : startedOn.plus(run.timeout());
        runAccounts.put(run.runId(), run.accountId());
        ContainerLaunches.Launch launch = launches.begin(run.runId());
        // A stop, a reset, a purge or a shutdown is read before the container is created, once it is up, and before
        // its script starts.
        BooleanSupplier stopped = () -> launch.stopRequested() || progress.cancelled();
        Optional<SessionCreds> credentials = Optional.empty();
        Closeable logHandle = null;
        try {
            // A cancel before the run was in launches had nothing to stop, so it is read here, and so is a purge.
            if (purgedAccounts.contains(run.accountId()) || progress.cancelled()) {
                return Outcome.halted();
            }
            accountsWithRuns.add(run.accountId());
            if (timedOut(deadline)) {
                return timedOutOutcome(run);
            }
            S3Uri script = S3Uri.parse(run.scriptLocation());
            Placement placement = placementOf(run);
            credentials = resolveCredentials(run);
            if (connectionResolver != null) {
                credentials.ifPresent(session -> connectionResolver.registerSession(session.accessKeyId()));
            }
            SessionCreds jobSession = credentials.orElse(null);
            requireReadable(run, script, jobSession);
            String network = containerBuilder.resolveDockerNetwork(Optional.ofNullable(run.dockerNetwork()))
                    .orElse(null);
            String scriptPath = WORKSPACE + scriptName(script);
            String resolvedImage = launchImage(run);
            if (stopped.getAsBoolean()) {
                return Outcome.halted();
            }
            if (timedOut(deadline)) {
                return timedOutOutcome(run);
            }
            ContainerSpec spec = containerBuilder.newContainer(resolvedImage)
                    .withName(ContainerStorageHelper.dockerName(config, SERVICE + "-" + run.runId()))
                    .withEnv(awsEnv.sdkBaselineEnv(run.region(), Optional.empty(), credentials, run.accountId(),
                            LaunchedContainerAwsEnv.Launch.of("Glue")))
                    .withEntrypoint(List.of(SPARK_SUBMIT))
                    .withCmd(commandLine(scriptPath, awsEnv.flociEndpoint(),
                            awsEnv.flociEndpoint("glue", run.region()), run.region(), run.accountId(),
                            run.arguments()))
                    .withDockerNetwork(Optional.ofNullable(network))
                    .withHostDockerInternalOnLinux()
                    .withEmbeddedDns()
                    .withLogRotation()
                    .withLabels(labels(run))
                    .withJavaTrustStore()
                    .inVpcOf(run.accountId(), run.region(), null, placement.subnetIds(),
                            placement.securityGroupIds())
                    .build();
            String containerId = lifecycleManager.create(spec);
            launch.started(containerId);
            if (stopped.getAsBoolean()) {
                return Outcome.halted();
            }
            if (timedOut(deadline)) {
                return timedOutOutcome(run);
            }
            putScript(run, script, jobSession, scriptPath, containerId, stopped);
            if (stopped.getAsBoolean()) {
                return Outcome.halted();
            }
            if (timedOut(deadline)) {
                return timedOutOutcome(run);
            }
            lifecycleManager.startCreated(containerId, spec);
            logHandle = logStreamer.attachConsoleOnly(containerId, SERVICE + ":" + run.runId());
            return awaitEnd(containerId, run, launch, progress, deadline);
        } catch (InterruptedException e) {
            // Floci is shutting down: its teardown stops the container.
            Thread.currentThread().interrupt();
            return Outcome.halted();
        } catch (RuntimeException e) {
            if (launch.stopRequested() || progress.cancelled()) {
                // A reset removed the container while it was being watched, or the run was stopped.
                return Outcome.halted();
            }
            LOG.warnv(e, "Glue job run {0} of {1} could not run", run.runId(), run.jobName());
            return Outcome.couldNotStart(e.getMessage());
        } finally {
            runAccounts.remove(run.runId());
            String unclaimed = launches.end(run.runId(), launch);
            if (unclaimed != null) {
                lifecycleManager.stopAndRemove(unclaimed, logHandle, STOP_TIMEOUT_SECONDS);
            } else if (logHandle != null) {
                // Floci's teardown claimed the container, but the log stream is still this run's to close.
                lifecycleManager.closeLogStreamAfterContainerStop(logHandle);
            }
            credentials.ifPresent(session -> {
                if (connectionResolver != null) {
                    connectionResolver.unregisterSession(session.accessKeyId());
                }
                roleCredentials.unregister(run.accountId(), session.accessKeyId());
            });
        }
    }

    @Override
    public void stop(String runId) {
        ContainerLaunches.Launch launch = launches.get(runId);
        if (launch != null) {
            // run() reads it once the container is up and at each look at it after, and removes it itself.
            launch.requestStop();
        }
    }

    /** Stops every run inside {@link #run}, so a reset or a shutdown orphans none. */
    @Override
    public void stopManagedContainers() {
        launches.stopAll(lifecycleManager, STOP_TIMEOUT_SECONDS);
        accountsWithRuns.clear();
        purgedAccounts.clear();
    }

    /**
     * Each run reads that it was asked to stop and removes its container and gives back its credentials itself; what
     * it leaves goes here, by the labels Floci put on every container it started, so another account's containers and
     * ones Floci did not start stay. A run whose container was not up yet may still create it, which only a later
     * purge can tell.
     */
    @Override
    public void purgeAccount(String accountId) {
        purgedAccounts.add(accountId);
        List<String> starting = new ArrayList<>();
        runAccounts.forEach((runId, owner) -> {
            ContainerLaunches.Launch launch = owner.equals(accountId) ? launches.get(runId) : null;
            if (launch != null) {
                launch.requestStop();
                if (launch.container() == null) {
                    starting.add(runId);
                }
            }
        });
        if (accountsWithRuns.contains(accountId)) {
            new AccountContainers(lifecycleManager, config, SERVICE, accountId).removeContainers(component -> true);
        }
        if (!starting.isEmpty()) {
            throw new IllegalStateException("The script runs " + starting + " are still starting");
        }
        accountsWithRuns.remove(accountId);
    }

    /** After {@link GlueJobRunService}, which stops the account's runs and starts no queued one before they go. */
    @Override
    public int purgeOrder() {
        return 1;
    }

    @Override
    public void removeLeftoverContainers() {
        reconciler.reconcile(
                FlociOwnership.filter(config, Map.of(ContainerStorageHelper.SERVICE_LABEL, SERVICE)),
                container -> true);
    }

    /**
     * What follows {@code spark-submit}: Floci's settings for the script's own S3 and Glue Data Catalog access,
     * the script, and its arguments. The Data Catalog's client, given an endpoint, signs for the Region in its name,
     * whatever {@code aws.region} says, so it gets one of its own, {@code catalogEndpoint}.
     */
    static List<String> commandLine(String scriptPath, String flociEndpoint, String catalogEndpoint, String region,
                                    String accountId, List<String> arguments) {
        List<String> command = new ArrayList<>();
        // The s3 scheme a Glue script reads is served by S3A too, and aws.glue.endpoint routes Glue Catalog calls.
        for (String setting : List.of(
                "spark.hadoop.fs.s3a.endpoint=" + flociEndpoint,
                "spark.hadoop.fs.s3a.endpoint.region=" + region,
                "spark.hadoop.fs.s3a.path.style.access=true",
                "spark.hadoop.fs.s3a.connection.ssl.enabled=" + flociEndpoint.startsWith("https"),
                "spark.hadoop.fs.s3a.committer.magic.track.commits.in.memory.enabled=true",
                "spark.hadoop.fs.s3a.aws.credentials.provider="
                        + "org.apache.hadoop.fs.s3a.TemporaryAWSCredentialsProvider,"
                        + "org.apache.hadoop.fs.s3a.SimpleAWSCredentialsProvider,"
                        + "com.amazonaws.auth.EnvironmentVariableCredentialsProvider",
                "spark.hadoop.fs.s3.impl=org.apache.hadoop.fs.s3a.S3AFileSystem",
                "spark.hadoop.fs.AbstractFileSystem.s3.impl=org.apache.hadoop.fs.s3a.S3A",
                "spark.hadoop.aws.glue.endpoint=" + catalogEndpoint,
                "spark.hadoop.hive.metastore.glue.catalogid=" + accountId,
                "spark.hadoop.aws.region=" + region)) {
            command.add("--conf");
            command.add(setting);
        }
        command.add(scriptPath);
        command.addAll(arguments);
        return command;
    }

    /** The script's file name, which {@code spark-submit} needs to end in {@code .py} to run it as Python. */
    static String scriptName(S3Uri script) {
        String key = script.key();
        String name = key.substring(key.lastIndexOf('/') + 1);
        return name.endsWith(".py") ? name : DEFAULT_SCRIPT_NAME;
    }

    private Optional<SessionCreds> resolveCredentials(Run run) {
        String roleRef = run.role();
        boolean enforcement = isIamEnforcementEnabled();
        if (roleRef == null || roleRef.isBlank()) {
            if (enforcement) {
                throw new IllegalArgumentException("Glue job " + run.jobName() + " has no IAM role.");
            }
            return connectionSession(run);
        }
        String roleArn = resolveRoleArn(run, roleRef, enforcement);
        if (roleArn == null) {
            return connectionSession(run);
        }
        if (enforcement) {
            requireUsableRole(run, roleArn);
        }
        Optional<SessionCreds> session = roleCredentials.forRole(roleArn, run.accountId(), run.runId());
        if (session.isEmpty()) {
            if (enforcement) {
                throw new IllegalArgumentException("The role " + roleRef + " does not exist.");
            }
            LOG.debugv("Glue job run {0} uses fallback credentials; role {1} was not found in IAM",
                    run.runId(), roleRef);
            return connectionSession(run);
        }
        return session;
    }

    /**
     * A run on fallback credentials would share its account's key with every other caller, so GetConnection could
     * not tell the job's calls apart: a run that declares connections gets a session of its own, assuming no role.
     */
    private Optional<SessionCreds> connectionSession(Run run) {
        if (connectionResolver == null || run.connections().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(roleCredentials.forAccount(run.accountId()));
    }

    private String resolveRoleArn(Run run, String roleRef, boolean enforcement) {
        String partition = regionResolver.partitionForRegion(run.region());
        if (AwsArnUtils.looksLikeArn(roleRef)) {
            AwsArnUtils.Arn parsed;
            try {
                parsed = AwsArnUtils.parse(roleRef);
            } catch (IllegalArgumentException e) {
                LOG.debugv(e, "Glue job role {0} is not a valid ARN", roleRef);
                // Under enforcement the authorizer words the refusal.
                return enforcement ? roleRef : null;
            }
            boolean namedRole = "iam".equals(parsed.service()) && parsed.resource().startsWith(IamResourceType.ROLE.prefix())
                    && !parsed.resource().substring(parsed.resource().lastIndexOf('/') + 1).isBlank();
            if (!namedRole) {
                return enforcement ? roleRef : null;
            }
            if (!run.accountId().equals(parsed.accountId())) {
                throw new IllegalArgumentException("Cross-account job role " + roleRef + " is not allowed.");
            }
            if (enforcement && !partition.equals(parsed.partition())) {
                throw new IllegalArgumentException("The role " + roleRef + " belongs to another partition.");
            }
            return roleRef;
        }
        int slash = roleRef.lastIndexOf('/');
        String roleName = slash >= 0 ? roleRef.substring(slash + 1) : roleRef;
        if (roleName.isBlank()) {
            if (enforcement) {
                throw new IllegalArgumentException("The role " + roleRef + " has no role name.");
            }
            return null;
        }
        return GlueRoles.arnOfName(iamService, partition, run.accountId(), roleRef);
    }

    private void requireUsableRole(Run run, String roleArn) {
        String jobArn = AwsArnUtils.Arn.of("glue", run.region(), run.accountId(), GlueResourceType.JOB.prefix() + run.jobName()).toString();
        Optional<String> refusal = roleAuthorizer.refusal(roleArn, run.accountId(), ServicePrincipals.of("glue"),
                jobArn, List.of());
        if (refusal.isPresent()) {
            throw new IllegalArgumentException(refusal.get());
        }
    }

    private boolean isIamEnforcementEnabled() {
        return config.services() != null && config.services().iam() != null
                && config.services().iam().enforcementEnabled();
    }

    private boolean timedOut(Instant deadline) {
        return deadline != null && !clock.instant().isBefore(deadline);
    }

    private Outcome timedOutOutcome(Run run) {
        LOG.infov("Glue job run {0} of {1} passed its timeout of {2}", run.runId(), run.jobName(), run.timeout());
        return Outcome.outOfTime();
    }

    private Map<String, String> labels(Run run) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                SERVICE, run.runId(), run.accountId(), run.region()));
        // The deployment that started the container, which removeLeftoverContainers() goes by.
        labels.putAll(FlociOwnership.labels(config));
        return labels;
    }

    private String launchImage(Run run) {
        String image = containerBuilder.resolveImage(run.image());
        return lifecycleManager.resolveImageForLaunch(image, ImagePullPolicy.DEFAULT, null).imageId();
    }

    /**
     * Fails the run when {@code session}, the job's role, may not read its script: the role is to have "access to
     * Amazon S3 for any sources, targets, scripts, and temporary directories"
     * (<a href="https://docs.aws.amazon.com/glue/latest/dg/create-an-iam-role.html">Create an IAM role for AWS
     * Glue</a>).
     */
    private void requireReadable(Run run, S3Uri script, SessionCreds session) {
        try {
            s3Access.head(session, run.accountId(), run.region(), script.bucket(), script.key());
        } catch (AwsException e) {
            throw new IllegalArgumentException(
                    "Could not read the script " + run.scriptLocation() + ": " + e.getMessage(), e);
        }
    }

    /** The subnets a run's connections name, and the security groups its network interfaces there have. */
    private record Placement(List<String> subnetIds, Set<String> securityGroupIds) {}

    /**
     * Where the connections the run declares, all of which must exist, place it. Glue runs it there to its end,
     * whatever becomes of its job or of the connections meanwhile, so they are read once.
     */
    private Placement placementOf(Run run) {
        if (glueService == null || run.connections().isEmpty()) {
            return new Placement(List.of(), Set.of());
        }
        return RequestScopes.callAs(run.accountId(), run.region(), () -> {
            List<String> subnetIds = new ArrayList<>();
            Set<String> securityGroupIds = new LinkedHashSet<>();
            for (String connectionName : run.connections()) {
                try {
                    PhysicalConnectionRequirements placement = glueService.getConnection(connectionName, true)
                            .getPhysicalConnectionRequirements();
                    if (placement != null && placement.getSubnetId() != null && !placement.getSubnetId().isBlank()) {
                        subnetIds.add(placement.getSubnetId());
                        if (placement.getSecurityGroupIdList() != null) {
                            securityGroupIds.addAll(placement.getSecurityGroupIdList());
                        }
                    }
                } catch (AwsException e) {
                    throw new IllegalArgumentException(
                            "Could not resolve Glue connection " + connectionName + ": " + e.getMessage(), e);
                }
            }
            return new Placement(subnetIds, securityGroupIds);
        });
    }

    /** Puts the script in the created container, read from Floci's S3 as {@code session}, the job's role. */
    private void putScript(Run run, S3Uri script, SessionCreds session, String scriptPath, String containerId,
                           BooleanSupplier stopped) {
        if (stopped.getAsBoolean()) {
            return;
        }
        try {
            // Extracted at the root, the entry is the file's path without its leading slash.
            StreamedCopies.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/", scriptPath, out -> {
                try (S3Service.ObjectRead read = s3Access.open(session, run.accountId(), run.region(),
                        script.bucket(), script.key());
                     TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
                    TarArchiveEntry entry = new TarArchiveEntry(scriptPath.substring(1));
                    entry.setSize(read.object().getSize());
                    entry.setMode(0644);
                    tar.putArchiveEntry(entry);
                    transferUntilStopped(read.body(), tar, stopped);
                    tar.closeArchiveEntry();
                }
            });
        } catch (RuntimeException e) {
            // A copy the stop ended, or one whose container a reset removed.
            if (stopped.getAsBoolean()) {
                return;
            }
            throw e;
        }
    }

    private static void transferUntilStopped(InputStream in, OutputStream out, BooleanSupplier stopped)
            throws IOException {
        byte[] buffer = new byte[SCRIPT_BUFFER_BYTES];
        for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
            if (stopped.getAsBoolean()) {
                throw new IOException("the job run was stopped");
            }
            out.write(buffer, 0, read);
        }
    }

    private Outcome awaitEnd(String containerId, Run run, ContainerLaunches.Launch launch, Progress progress,
                             Instant deadline) throws InterruptedException {
        int failedLooks = 0;
        while (!launch.stopRequested() && !progress.cancelled()) {
            if (timedOut(deadline)) {
                return timedOutOutcome(run);
            }
            InspectContainerResponse.ContainerState state;
            try {
                state = lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec().getState();
                failedLooks = 0;
            } catch (RuntimeException e) {
                // One refused look is not the end of a healthy script.
                if (++failedLooks >= MAX_FAILED_LOOKS) {
                    throw e;
                }
                LOG.warnv("Could not look at the container of Glue job run {0}: {1}", run.runId(), e.getMessage());
                Thread.sleep(pollInterval.toMillis());
                continue;
            }
            if (timedOut(deadline)) {
                return timedOutOutcome(run);
            }
            if (!Boolean.TRUE.equals(state.getRunning())) {
                if (launch.stopRequested() || progress.cancelled()) {
                    return Outcome.halted();
                }
                Long exitCode = state.getExitCodeLong();
                return Outcome.exitedWith(exitCode != null ? exitCode.intValue() : -1);
            }
            Thread.sleep(pollInterval.toMillis());
        }
        return Outcome.halted();
    }
}
