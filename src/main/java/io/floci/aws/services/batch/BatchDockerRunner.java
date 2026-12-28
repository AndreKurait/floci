package io.floci.aws.services.batch;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.AccountContainers;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RunLabelledContainers;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.batch.BatchJobRoleCredentials.JobCredentials;
import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchKeyValue;
import io.floci.aws.services.batch.model.BatchNodeExecution;
import io.floci.aws.services.batch.model.BatchResourceRequirement;
import io.floci.aws.services.batch.model.BatchRunResult;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ecs.container.EcsEfsVolumes;
import io.floci.aws.services.efs.EfsClientAccess;
import io.floci.aws.services.efs.EfsService;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class BatchDockerRunner implements ContainerTeardown, VpcDependencyProvider, AccountPurgeable {

    /** The label naming the Floci process that created a job container, set by {@link #jobLabels}. */
    static final String RUN_LABEL = "io.floci.batch.run";

    private static final Logger LOG = Logger.getLogger(BatchDockerRunner.class);
    private static final String SERVICE = "batch";
    /** Why the ECS task of an attempt stops whose container ran, and of one whose container did not start. */
    private static final String CONTAINER_EXITED = "Essential container in task exited";
    private static final String NOT_STARTED = "Task failed to start";
    private static final String OUT_OF_MEMORY = "OutOfMemoryError: Container killed due to memory usage";
    private static final String CANNOT_PULL = "CannotPullContainerError: ";
    private static final String INITIALIZATION_ERROR = "ResourceInitializationError";

    // Containers of jobs currently inside run(); drained on emulator shutdown so a
    // SIGTERM mid-job does not orphan the container.
    private final ConcurrentHashMap<String, String> inFlightContainers = new ConcurrentHashMap<>();
    private final Set<String> stopRequestedJobs = ConcurrentHashMap.newKeySet();
    /** The job and account of each run inside run(), by the key of its container in inFlightContainers. */
    private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();
    /** The accounts that had a run since the last reset, the only ones whose containers a purge has to look for. */
    private final Set<String> accountsWithRuns = ConcurrentHashMap.newKeySet();
    /** The accounts closed since the last reset, whose jobs start no container. */
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();

    private record ActiveRun(String jobId, String accountId) { }

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final RegionResolver regionResolver;
    /** The VPC address each running job container holds, given back once the container is gone. */
    private final VpcContainerLeases vpcLeases;
    /** This run's job containers, so a later run knows the ones a crash leaves for leftovers. */
    private final RunLabelledContainers runContainers;
    private final RunTimer timer;
    /** Authorizes private ECR image pulls; null only where a test builds the runner without enforcement. */
    private final BatchImagePullService imagePulls;
    /** Reads the secrets a job's container names; null only where a test builds the runner without them. */
    private final BatchJobSecrets jobSecrets;
    /** Hands a job's container its job role; null only where a test builds the runner without it. */
    private final BatchJobRoleCredentials jobRoles;
    private final BatchContainerSettings containerSettings;

    @Inject
    public BatchDockerRunner(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer,
                             EmulatorConfig config,
                             ContainerDetector containerDetector,
                             RegionResolver regionResolver,
                             Ec2Service ec2Service,
                             BatchImagePullService imagePulls,
                             BatchJobSecrets jobSecrets,
                             BatchJobRoleCredentials jobRoles,
                             EfsService efsService,
                             EfsClientAccess efsAccess) {
        this(containerBuilder, lifecycleManager, logStreamer, config, containerDetector,
                regionResolver, ec2Service, RunTimer.SYSTEM, imagePulls, jobSecrets, jobRoles, efsService,
                efsAccess);
    }

    BatchDockerRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                      ContainerLogStreamer logStreamer, EmulatorConfig config,
                      ContainerDetector containerDetector, RegionResolver regionResolver, Ec2Service ec2Service) {
        this(containerBuilder, lifecycleManager, logStreamer, config, containerDetector, regionResolver, ec2Service,
                RunTimer.SYSTEM, null, null, null, null, null);
    }

    BatchDockerRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                      ContainerLogStreamer logStreamer, EmulatorConfig config,
                      ContainerDetector containerDetector, RunTimer timer) {
        this(containerBuilder, lifecycleManager, logStreamer, config, containerDetector, null, null, timer, null, null,
                null, null, null);
    }

    BatchDockerRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                      ContainerLogStreamer logStreamer, EmulatorConfig config,
                      ContainerDetector containerDetector, RegionResolver regionResolver,
                      Ec2Service ec2Service, RunTimer timer) {
        this(containerBuilder, lifecycleManager, logStreamer, config, containerDetector, regionResolver,
                ec2Service, timer, null, null, null, null, null);
    }

    BatchDockerRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                      ContainerLogStreamer logStreamer, EmulatorConfig config,
                      ContainerDetector containerDetector, RegionResolver regionResolver,
                      Ec2Service ec2Service, RunTimer timer, BatchImagePullService imagePulls,
                      BatchJobSecrets jobSecrets, BatchJobRoleCredentials jobRoles, EfsService efsService,
                      EfsClientAccess efsAccess) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.config = config;
        this.containerDetector = containerDetector;
        this.regionResolver = regionResolver;
        this.vpcLeases = new VpcContainerLeases(ec2Service, "Batch job", () -> lifecycleManager.getDockerClient());
        this.runContainers = new RunLabelledContainers(lifecycleManager, config, SERVICE, RUN_LABEL, LOG);
        this.timer = timer;
        this.imagePulls = imagePulls;
        this.jobSecrets = jobSecrets;
        this.jobRoles = jobRoles;
        this.containerSettings = new BatchContainerSettings(config,
                new EcsEfsVolumes(config, lifecycleManager, efsService, efsAccess));
    }

    /** The wall clock run results are stamped with, and how a run waits for its container to exit. */
    interface RunTimer {
        RunTimer SYSTEM = new RunTimer() {
            @Override
            public long currentTimeMillis() {
                return System.currentTimeMillis();
            }

            @Override
            public long nanoTime() {
                return System.nanoTime();
            }

            @Override
            public void sleepMillis(long millis) throws InterruptedException {
                Thread.sleep(millis);
            }
        };

        long currentTimeMillis();

        /** A monotonic reading in nanoseconds, like {@link System#nanoTime()}. */
        long nanoTime();

        void sleepMillis(long millis) throws InterruptedException;
    }

    /**
     * Runs one attempt of {@code job} in a container; with a {@code subnet}, from the job's compute environment,
     * the container joins that subnet's VPC network first.
     */
    public BatchRunResult run(BatchJob job, int attemptNumber, JobSubnet subnet) {
        Optional<BatchLogDestination> logs = logsOf(job, job.getContainerProperties(), job.getJobId());
        String containerName = ContainerStorageHelper.dockerName(config, "batch-" + job.getJobId() + "-" + attemptNumber);
        return runContainer(job, job.getJobId(), containerName, logs,
                "batch:" + job.getJobName() + ":" + job.getJobId(),
                job.getContainerImage(), "Job definition container image is missing",
                job.getResolvedCommand(),
                environment(baseEnvironment(job, attemptNumber), job.getResolvedEnvironment()),
                job.getContainerOverrides() == null ? null : job.getContainerOverrides().getEnvironment(),
                job.getContainerProperties(), job.getResourceRequirements(), subnet, null);
    }

    // A distinct inFlightContainers key per node, since nodes of one job run concurrently.
    public BatchRunResult run(BatchJob job, int attemptNumber, BatchNodeExecution node, JobSubnet subnet) {
        Optional<BatchLogDestination> logs = logsOf(job, node.getContainerProperties(),
                job.getJobId() + "/" + node.getNodeIndex());
        String containerName = ContainerStorageHelper.dockerName(config,
                "batch-" + job.getJobId() + "-" + attemptNumber + "-node" + node.getNodeIndex());
        String inFlightKey = job.getJobId() + "#node" + node.getNodeIndex();
        return runContainer(job, inFlightKey, containerName, logs,
                "batch:" + job.getJobName() + ":" + job.getJobId() + ":node" + node.getNodeIndex(),
                node.getContainerImage(), "Node " + node.getNodeIndex() + " container image is missing",
                node.getResolvedCommand(),
                environment(nodeEnvironment(job, attemptNumber, node), node.getResolvedEnvironment()),
                node.getOverriddenEnvironment(),
                node.getContainerProperties(), node.getResourceRequirements(), subnet, node.getExecutionRoleArn());
    }

    private Optional<BatchLogDestination> logsOf(BatchJob job, BatchContainerProperties container, String task) {
        return BatchLogDestination.of(job, container,
                logStreamer.generateLogStreamName(job.getJobDefinitionName() + "/default/" + task), task);
    }

    private BatchRunResult runContainer(BatchJob job, String inFlightKey, String containerName,
                                        Optional<BatchLogDestination> logs,
                                        String logSourceLabel, String image, String missingImageMessage,
                                        List<String> command, List<String> environment,
                                        List<BatchKeyValue> overrides, BatchContainerProperties container,
                                        List<BatchResourceRequirement> resourceRequirements, JobSubnet subnet,
                                        String executionRoleArn) {
        long startedAt = timer.currentTimeMillis();
        String logStreamName = logs.map(BatchLogDestination::stream).orElse(null);
        Closeable logHandle = null;
        String containerId = null;
        boolean started = false;
        String linkLocalAddress = null;

        try {
            // Recorded before the purge is read, so a purge that runs between the two finds this run, and one that ran
            // before it is read here.
            activeRuns.put(inFlightKey, new ActiveRun(job.getJobId(), job.getAccountId()));
            accountsWithRuns.add(job.getAccountId());
            if (purgedAccounts.contains(job.getAccountId()) || stopRequestedJobs.contains(job.getJobId())) {
                return stopped(startedAt, logStreamName);
            }
            if (image == null || image.isBlank()) {
                return failed(startedAt, logStreamName, missingImageMessage);
            }

            JobCredentials credentials;
            try {
                credentials = roleCredentials(job, containerName, container);
            } catch (AwsException refused) {
                return failed(startedAt, logStreamName, refused.getMessage());
            }
            linkLocalAddress = credentials.linkLocalAddress();
            // The last value of a name counts, as for the container of an ECS task: a secret replaces a variable of the
            // job definition, and a variable the job was submitted with replaces a secret.
            List<String> env = new ArrayList<>(environment);
            env.addAll(secretEnvironment(job, container, executionRoleArn));
            appendEnvironment(env, overrides);
            env = lastOfEachName(withCredentials(credentials, env));
            ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                    .withName(containerName)
                    .withEnv(env)
                    .withDockerNetwork(config.services().batch().dockerNetwork())
                    .withHostDockerInternalOnLinux()
                    .withEmbeddedDns()
                    .withLogRotation()
                    .withJavaTrustStore()
                    .withLabels(jobLabels(job));
            if (subnet.told()) {
                builder.inVpcOf(job.getAccountId(), job.getRegion(), null, subnet.ids(),
                        subnet.securityGroupIds());
            } else {
                builder.inVpc(VpcNetworkOwner.UNKNOWN);
            }

            if (linkLocalAddress != null) {
                builder.withLinkLocalIp(linkLocalAddress);
            }
            if (command != null && !command.isEmpty()) {
                builder.withCmd(command);
            }
            // The access points of a volume are those of the job's account, which no request names here.
            EcsEfsVolumes.Task task = new EcsEfsVolumes.Task(job.getAccountId(), job.getRegion(),
                    container == null ? null : container.getJobRoleArn(),
                    () -> subnet.id() == null ? null : vpcLeases.vpcOf(job.getRegion(), subnet.id()));
            RequestScopes.runAs(job.getAccountId(), job.getRegion(), () -> containerSettings.apply(builder,
                    job.getJobId(), task, container, resourceRequirements));

            ContainerSpec spec = builder.build();
            // Job state does not outlive the process, so a crash's job containers have nothing left to finish.
            runContainers.removeLeftovers();
            containerId = createContainer(job, executionRoleArn, spec);
            inFlightContainers.put(inFlightKey, containerId);
            // AWS Batch runs the job on an instance or Fargate task in its compute environment's subnets; the
            // command is the entrypoint, so the container joins that network before it starts.
            vpcLeases.join(job.getAccountId(), job.getRegion(), null, subnet.id(), containerId, job.getJobId());
            ContainerLogStreamer jobLogs = logs.isEmpty() ? logStreamer
                    : openLogStream(job, executionRoleArn, logs.get());
            lifecycleManager.startCreated(containerId, spec);
            started = true;
            if (stopRequestedJobs.contains(job.getJobId())) {
                releaseAndStop(inFlightKey, containerId, null);
                return stopped(startedAt, logStreamName);
            }
            logHandle = logs.isEmpty() ? jobLogs.attachConsoleOnly(containerId, logSourceLabel)
                    : jobLogs.attachForAccount(job.getAccountId(), containerId, logs.get().group(),
                            logs.get().stream(), logs.get().region(), logSourceLabel);
            if (stopRequestedJobs.contains(job.getJobId())) {
                releaseAndStop(inFlightKey, containerId, logHandle);
                return stopped(startedAt, logStreamName);
            }

            Exit exit = waitForExit(containerId, timeout(job));
            long stoppedAt = timer.currentTimeMillis();
            releaseAndStop(inFlightKey, containerId, logHandle);
            if (exit == null) {
                return new BatchRunResult(137, "Job timed out", logStreamName, startedAt, stoppedAt, true);
            }
            return new BatchRunResult(exit.code(), exit.code() != 0 && exit.outOfMemory() ? OUT_OF_MEMORY : null,
                    logStreamName, startedAt, stoppedAt, false, exit.code() == 0 ? null : CONTAINER_EXITED);
        } catch (Exception e) {
            LOG.warnv("Batch Docker job {0} failed: {1}", job.getJobId(), e.getMessage());
            if (containerId != null) {
                releaseAndStop(inFlightKey, containerId, logHandle);
            }
            return started || e instanceof AwsException refused
                    && INITIALIZATION_ERROR.equals(refused.getErrorCode())
                    ? failed(startedAt, logStreamName, e.getMessage())
                    : notStarted(startedAt, logStreamName, e.getMessage());
        } finally {
            if (jobRoles != null) {
                jobRoles.revoke(containerName);
                if (linkLocalAddress != null && isGone(containerId)) {
                    jobRoles.releaseAddress(containerName);
                }
            }
            activeRuns.remove(inFlightKey);
        }
    }

    /** The session of the job role that {@code container} names, for the attempt that runs as {@code containerName}. */
    private JobCredentials roleCredentials(BatchJob job, String containerName, BatchContainerProperties container) {
        if (jobRoles == null || container == null) {
            return JobCredentials.NONE;
        }
        return jobRoles.provision(job, containerName, container.getJobRoleArn(),
                containerBuilder.resolveDockerNetwork(config.services().batch().dockerNetwork()));
    }

    /**
     * {@code own}, a container's variables, after those that give it credentials: its role's, and Floci's placeholder
     * keys for a job without one. Keys that the job sets itself are its owner's and are not mixed with the role's.
     */
    private List<String> withCredentials(JobCredentials credentials, List<String> own) {
        boolean enforced = LaunchedContainerAwsEnv.iamEnforced(config);
        List<String> env = new ArrayList<>();
        if (credentials.env().isEmpty()) {
            env.addAll(LaunchedContainerAwsEnv.placeholderCredentials(enforced, "test"));
        } else {
            env.addAll(LaunchedContainerAwsEnv.instanceMetadataEnv(enforced, false));
            if (own.stream().noneMatch(entry -> credentials.env().containsKey(entry.split("=", 2)[0]))) {
                credentials.env().forEach((name, value) -> env.add(name + "=" + value));
            }
        }
        env.addAll(own);
        return env;
    }

    /** Whether Docker no longer has the container. One that it cannot tell of may still hold its address. */
    private boolean isGone(String containerId) {
        if (containerId == null) {
            return true;
        }
        try {
            lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec();
            LOG.warnv("Batch job container {0} is still there after its removal and keeps its address", containerId);
            return false;
        } catch (NotFoundException expected) {
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Batch job container {0}: Docker cannot tell whether it is gone ({1}); it keeps its address",
                    containerId, e.getMessage());
            return false;
        }
    }

    /**
     * Creates the container, pulling a private ECR image with the credentials of the role Batch pulls with when IAM
     * enforcement is on; any other image is created as before.
     */
    private String createContainer(BatchJob job, String executionRoleArn, ContainerSpec spec) {
        try {
            if (imagePulls == null) {
                return lifecycleManager.create(spec);
            }
            return imagePulls.pull(job, executionRoleArn, spec.image(), credentials -> credentials == null
                    ? lifecycleManager.create(spec) : lifecycleManager.createWithCredentials(spec, null, credentials));
        } catch (RuntimeException e) {
            boolean refused = e instanceof AwsException denied && "AccessDeniedException".equals(denied.getErrorCode());
            if (refused || lifecycleManager.needsImagePull(spec.image())) {
                throw new IllegalStateException(CANNOT_PULL + e.getMessage(), e);
            }
            throw e;
        }
    }

    /** The variables of the secrets the container names, read as it starts; one that cannot be read fails the job. */
    private List<String> secretEnvironment(BatchJob job, BatchContainerProperties container, String executionRoleArn) {
        if (container == null || container.getSecrets().isEmpty()) {
            return List.of();
        }
        if (jobSecrets == null) {
            throw new AwsException(INITIALIZATION_ERROR, INITIALIZATION_ERROR + ": unable to pull "
                    + "secrets or registry auth: The secrets reader is unavailable.", 400);
        }
        return jobSecrets.environment(job, container.getSecrets(), executionRoleArn);
    }

    /**
     * The streamer of the job's output. With IAM enforcement on it writes as the role AWS Batch writes a job's logs
     * with, which creates the job's stream before its container starts: a job whose role may not does not run. AWS
     * Batch's own group is created by its service role, and another that does not exist by the role that writes.
     */
    private ContainerLogStreamer openLogStream(BatchJob job, String executionRoleArn, BatchLogDestination logs) {
        if (!config.services().iam().enforcementEnabled()) {
            return logStreamer;
        }
        if (imagePulls == null) {
            throw BatchImagePullService.logsDenied("The log-writing authorizer is unavailable.");
        }
        ContainerLogStreamer jobLogs = logStreamer.writingAs(imagePulls.logWriter(job, executionRoleArn));
        if (BatchLogDestination.BATCH_GROUP.equals(logs.group())) {
            logStreamer.ensureLogGroupForAccount(job.getAccountId(), logs.group(), logs.region());
        }
        try {
            jobLogs.openLogStreamForAccount(job.getAccountId(), logs.group(), logs.stream(), logs.region());
        } catch (AwsException e) {
            throw BatchImagePullService.logsDenied(e.getErrorCode() + ": " + e.getMessage());
        }
        return jobLogs;
    }

    /** A job container's labels: its resource identity, and the deployment and run that created it. */
    private Map<String, String> jobLabels(BatchJob job) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                SERVICE, job.getJobId(), job.getAccountId(), job.getRegion()));
        labels.putAll(runContainers.labels());
        return labels;
    }

    /**
     * A running job's network interface is in its subnet, so DeleteSubnet refuses it until the job's container is
     * gone, as on AWS; a compute environment's subnets alone hold none here, since Floci runs no idle instances.
     */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return vpcLeases.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return vpcLeases.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    public void requestStop(String jobId) {
        stopRequestedJobs.add(jobId);
    }

    public void stopJob(String jobId) {
        for (Map.Entry<String, String> entry : new ConcurrentHashMap<>(inFlightContainers).entrySet()) {
            if (!entry.getKey().equals(jobId) && !entry.getKey().startsWith(jobId + "#node")) {
                continue;
            }
            if (inFlightContainers.remove(entry.getKey(), entry.getValue())) {
                try {
                    lifecycleManager.stopAndRemove(entry.getValue(), null);
                    vpcLeases.releaseIfGone(entry.getValue());
                } catch (Exception e) {
                    LOG.warnv("Failed to stop Batch container for job {0}: {1}", jobId, e.getMessage());
                }
            }
        }
    }

    public void clearStopRequest(String jobId) {
        stopRequestedJobs.remove(jobId);
    }

    // Whoever wins the map removal owns the stop. stopManagedContainers() may have
    // claimed the container first during shutdown, but the log stream is still ours.
    private void releaseAndStop(String jobId, String containerId, Closeable logHandle) {
        if (inFlightContainers.remove(jobId, containerId)) {
            lifecycleManager.stopAndRemove(containerId, logHandle);
        } else if (logHandle != null) {
            try {
                logHandle.close();
            } catch (Exception e) {
                LOG.debugv("Error closing log stream for job {0}: {1}", jobId, e.getMessage());
            }
        }
        // Whoever removed the container, its address goes back once Docker confirms it gone.
        vpcLeases.releaseIfGone(containerId);
    }

    /**
     * Stops the containers of jobs still inside {@link #run} on emulator shutdown;
     * without this a SIGTERM mid-job orphans the container.
     */
    @Override
    public void stopManagedContainers() {
        ContainerTeardowns.stopContainers(List.copyOf(Map.copyOf(inFlightContainers).entrySet()), entry -> {
            if (inFlightContainers.remove(entry.getKey(), entry.getValue())) {
                try {
                    lifecycleManager.stopAndRemove(entry.getValue(), null);
                    vpcLeases.releaseIfGone(entry.getValue());
                } catch (Exception e) {
                    LOG.warnv("Failed to stop Batch container for job {0} on shutdown: {1}",
                            entry.getKey(), e.getMessage());
                }
            }
        }, "Could not stop every Batch container");
        accountsWithRuns.clear();
        purgedAccounts.clear();
    }

    /**
     * Stops the account's running jobs and removes the containers Floci started for it, found by the labels it put on
     * them, so another account's containers and ones Floci did not start stay. A job that has no container yet is asked
     * to stop and starts none, which only a later purge can tell, so it fails the purge until that job has ended.
     */
    @Override
    public void purgeAccount(String accountId) {
        purgedAccounts.add(accountId);
        Map<String, ActiveRun> own = new LinkedHashMap<>();
        activeRuns.forEach((key, run) -> {
            if (run.accountId().equals(accountId)) {
                own.put(key, run);
            }
        });
        // Read before the stop requests below: a run that sees one releases its own container, and would then count as
        // a run whose container has yet to be created.
        List<String> starting = own.keySet().stream().filter(key -> !inFlightContainers.containsKey(key)).toList();
        own.values().forEach(run -> stopRequestedJobs.add(run.jobId()));
        AccountPurgeable.purgeEach(own.keySet(), this::stopInFlight);
        if (accountsWithRuns.contains(accountId)) {
            new AccountContainers(lifecycleManager, config, SERVICE, accountId).removeContainers(component -> true);
        }
        if (!starting.isEmpty()) {
            throw new IllegalStateException("The containers of the Batch jobs " + starting + " are still starting");
        }
        accountsWithRuns.remove(accountId);
    }

    /** Stops and removes the container of one run inside {@link #run}, and gives its VPC address back. */
    private void stopInFlight(String key) {
        String containerId = inFlightContainers.get(key);
        if (containerId != null && inFlightContainers.remove(key, containerId)) {
            lifecycleManager.stopAndRemove(containerId, null);
            vpcLeases.releaseIfGone(containerId);
        }
    }

    private BatchRunResult failed(long startedAt, String logStreamName, String reason) {
        return new BatchRunResult(1, reason, logStreamName, startedAt, timer.currentTimeMillis(), false);
    }

    /** An attempt whose container did not start, which its container's reason says why. */
    private BatchRunResult notStarted(long startedAt, String logStreamName, String reason) {
        return new BatchRunResult(1, reason, logStreamName, startedAt, timer.currentTimeMillis(), false, NOT_STARTED);
    }

    private BatchRunResult stopped(long startedAt, String logStreamName) {
        return new BatchRunResult(137, "Job terminated", logStreamName,
                startedAt, timer.currentTimeMillis(), false);
    }

    private List<String> nodeEnvironment(BatchJob job, int attemptNumber, BatchNodeExecution node) {
        List<String> env = baseEnvironment(job, attemptNumber);
        int numNodes = job.getNodeProperties() != null && job.getNodeProperties().getNumNodes() != null
                ? job.getNodeProperties().getNumNodes() : 1;
        int mainNode = job.getNodeProperties() != null && job.getNodeProperties().getMainNode() != null
                ? job.getNodeProperties().getMainNode() : 0;
        env.add("AWS_BATCH_JOB_NODE_INDEX=" + node.getNodeIndex());
        env.add("AWS_BATCH_JOB_MAIN_NODE_INDEX=" + mainNode);
        env.add("AWS_BATCH_JOB_NUM_NODES=" + numNodes);
        return env;
    }

    private List<String> baseEnvironment(BatchJob job, int attemptNumber) {
        List<String> env = new ArrayList<>();
        env.add("AWS_REGION=" + job.getRegion());
        env.add("AWS_DEFAULT_REGION=" + job.getRegion());
        String hostname = resolveEndpointHostname();
        String endpoint = "http://" + hostname + ":" + config.port();
        env.add("FLOCI_ENDPOINT=" + endpoint);
        env.add("AWS_ENDPOINT_URL=" + endpoint);
        env.add("FLOCI_HOSTNAME=" + hostname);
        env.add("AWS_BATCH_JOB_ID=" + job.getJobId());
        env.add("AWS_BATCH_JOB_ATTEMPT=" + attemptNumber);
        env.add("AWS_BATCH_JQ_NAME=" + job.getJobQueueName());
        env.add("AWS_BATCH_CE_NAME=local");
        return env;
    }

    private List<String> environment(List<String> base, List<BatchKeyValue> resolvedEnvironment) {
        List<String> env = new ArrayList<>(base);
        appendEnvironment(env, resolvedEnvironment);
        return env;
    }

    private static List<String> lastOfEachName(List<String> env) {
        Map<String, String> byName = new LinkedHashMap<>();
        for (String entry : env) {
            byName.put(entry.substring(0, entry.indexOf('=')), entry);
        }
        return List.copyOf(byName.values());
    }

    private void appendEnvironment(List<String> env, List<BatchKeyValue> resolvedEnvironment) {
        if (resolvedEnvironment == null) {
            return;
        }
        for (BatchKeyValue kv : resolvedEnvironment) {
            env.add(kv.getName() + "=" + (kv.getValue() != null ? kv.getValue() : ""));
        }
    }

    String resolveEndpointHostname() {
        if (containerDetector.isRunningInContainer()) {
            return config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
        }
        return "host.docker.internal";
    }

    private Duration timeout(BatchJob job) {
        if (job.getTimeout() == null || job.getTimeout().getAttemptDurationSeconds() == null) {
            return Duration.ZERO;
        }
        return Duration.ofSeconds(job.getTimeout().getAttemptDurationSeconds());
    }

    /** How a container's process ended. */
    private record Exit(int code, boolean outOfMemory) { }

    private Exit waitForExit(String containerId, Duration timeout) throws InterruptedException {
        // Measured on the monotonic timer, so setting the host's clock cannot end or extend an attempt.
        long started = timer.nanoTime();
        while (timeout.isZero() || timer.nanoTime() - started <= timeout.toNanos()) {
            Exit exit = exitIfStopped(containerId);
            if (exit != null) {
                return exit;
            }
            timer.sleepMillis(250);
        }
        return null;
    }

    private Exit exitIfStopped(String containerId) {
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec();
            if (Boolean.TRUE.equals(inspect.getState().getRunning())) {
                return null;
            }
            Long exitCode = inspect.getState().getExitCodeLong();
            return new Exit(exitCode != null ? exitCode.intValue() : 0,
                    Boolean.TRUE.equals(inspect.getState().getOOMKilled()));
        } catch (NotFoundException e) {
            return new Exit(1, false);
        }
    }
}
