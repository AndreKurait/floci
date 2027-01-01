package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.command.LogContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.AccountContainers;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.StreamedCopies;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@ApplicationScoped
public class SageMakerTrainingRunner implements ContainerTeardown, Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(SageMakerTrainingRunner.class);
    private static final String LOG_GROUP = "/aws/sagemaker/TrainingJobs";
    private static final String SERVICE = "sagemaker";
    private static final String COMPONENT = "training";
    private static final long POLL_MILLIS = 500;
    private static final String NO_CONTAINER =
            "Floci has no container of the training job any more, so its exit code is not known";
    private static final String NOT_BEGUN = "Floci stopped before the training began";
    private static final String INTERRUPTED = "Floci stopped while the training job was running";
    private static final String MAX_RUNTIME_EXCEEDED = "MaxRuntimeExceeded";
    /** How long SageMaker lets a container it stops save its model after SIGTERM. */
    private static final int STOP_TIMEOUT_SECONDS = 120;
    private static final String FAILURE_FILE = "/opt/ml/output/failure";
    private static final int FAILURE_REASON_MAX_CHARACTERS = 1024;
    // A UTF-8 character takes at most four bytes, so these always hold the characters a reason keeps.
    private static final int FAILURE_FILE_MAX_BYTES = 4 * FAILURE_REASON_MAX_CHARACTERS;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final ServiceRoleS3Access s3Access;
    private final ObjectMapper mapper;
    private final SageMakerGpuResolver gpuResolver;
    // Replaced by afterReset() after a state reset, whose container teardown shuts this pool down.
    private volatile ExecutorService executor = Executors.newCachedThreadPool();
    // Set from the start of a teardown to afterReset(): a container it stops says nothing of how its job ended.
    private volatile boolean stopping;
    // Keyed by account, Region and name, which together identify a training job, as stopRequested is.
    private final ConcurrentHashMap<String, String> containers = new ConcurrentHashMap<>();
    // The jobs StopTrainingJob was called for. Their run stops the container, saves the model and ends the job as
    // Stopped, whatever exit code the container leaves.
    private final Set<String> stopRequested = ConcurrentHashMap.newKeySet();
    // The runs in progress, from their start to their end. A purge of their account cannot finish while one is, as it
    // could bring up a container after the purge looked for them.
    private final Set<TrainingRun> runs = ConcurrentHashMap.newKeySet();
    // The accounts this process ran a training job for or found the container of one, the only ones that can have a
    // container to remove.
    private final Set<String> accountsWithRuns = ConcurrentHashMap.newKeySet();
    // The accounts that were purged: a job of one of theirs brings up nothing until the next reset.
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();

    /** Authorizes private ECR image pulls; null only where a test builds the runner without enforcement. */
    private final SageMakerImagePullService imagePulls;

    SageMakerTrainingRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                            ContainerLogStreamer logStreamer, EmulatorConfig config,
                            ContainerDetector containerDetector, ServiceRoleS3Access s3Access, ObjectMapper mapper,
                            SageMakerGpuResolver gpuResolver) {
        this(containerBuilder, lifecycleManager, logStreamer, config, containerDetector, s3Access, mapper,
                gpuResolver, null);
    }

    @Inject
    public SageMakerTrainingRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                   ContainerLogStreamer logStreamer, EmulatorConfig config,
                                   ContainerDetector containerDetector, ServiceRoleS3Access s3Access,
                                   ObjectMapper mapper, SageMakerGpuResolver gpuResolver,
                                   SageMakerImagePullService imagePulls) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.config = config;
        this.containerDetector = containerDetector;
        this.s3Access = s3Access;
        this.mapper = mapper;
        this.gpuResolver = gpuResolver;
        this.imagePulls = imagePulls;
    }

    public void runAsync(TrainingJobResource job, SageMakerService service) {
        runAsync(job, service, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    Future<?> runAsync(TrainingJobResource job, SageMakerService service, long backoffMillis) {
        return executor.submit(() -> run(job, () -> runJob(job, service, backoffMillis)));
    }

    /**
     * Takes up a stored job that had not ended when Floci stopped, once Docker says how its container is. One that
     * still runs is followed to its end, one that has ended ends the job as its exit code says, and one that is gone
     * fails it. A job that had not begun to train fails too, and one that was being stopped is stopped.
     */
    void resumeAsync(TrainingJobResource job, SageMakerService service) {
        executor.submit(() -> run(job, () -> resumeJob(job, service)));
    }

    private void run(TrainingJobResource job, Runnable steps) {
        // Recorded before the purged flag is read: a purge sees this run or this run sees the purge.
        TrainingRun run = new TrainingRun(job.accountId);
        runs.add(run);
        try {
            steps.run();
        } finally {
            // A stop that came after the run last looked for one has nothing left to end.
            stopRequested.remove(identity(job));
            runs.remove(run);
        }
    }

    private void runJob(TrainingJobResource job, SageMakerService service, long backoffMillis) {
        String containerId = null;
        Closeable logs = null;
        try {
            mayHaveContainer(job);
            requireNotPurged(job);
            if (endedByStop(job, service, null)) {
                return;
            }
            String image = SageMakerEndpointManager.string(job.algorithmSpecification.get("TrainingImage"));
            String name = containerName(config, job.accountId, job.region, job.trainingJobName);
            ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                    .withName(name)
                    .withEnv(environment(job))
                    .withDockerNetwork(config.services().sagemaker().dockerNetwork())
                    .withHostDockerInternalOnLinux()
                    .withEmbeddedDns()
                    .withLogRotation()
                    .withLabels(labels(job))
                    .inVpcOf(job.accountId, job.region, null, SageMakerEndpointManager.subnetIds(job.vpcConfig),
                            SageMakerEndpointManager.securityGroupIds(job.vpcConfig));
            SageMakerEndpointManager.applyEntrypoint(builder, job.algorithmSpecification, "train");
            // Throws when the requested instance type asks for hardware this host cannot
            // stand in for, so the job fails with a reason rather than quietly training
            // on CPU and producing an artifact that looks legitimate.
            gpuResolver.applyTo(builder, instanceType(job), instanceCount(job));
            ContainerSpec spec = builder.build();
            // A leftover of this Floci goes. A name held by anything else fails the job, and the container is kept.
            ContainerStorageHelper.removeStaleDatalessContainerStrict(config, lifecycleManager, name);
            containerId = createContainer(job, spec);
            containers.put(identity(job), containerId);
            requireNotPurged(job);
            job.containerId = containerId;
            if (endedByStop(job, service, containerId)) {
                return;
            }
            // Staging can take longer than training. Record the ID before the first upload.
            if (!service.updateTrainingJob(job)) {
                lifecycleManager.stopAndRemove(containerId, null);
                containers.remove(identity(job), containerId);
                return;
            }
            copyTrainingInput(containerId, job, backoffMillis);
            if (endedByStop(job, service, containerId)) {
                return;
            }
            lifecycleManager.startCreated(containerId, spec);
            beginTraining(job, service, System.currentTimeMillis());
            logs = logStreamer.writingAs(logWriter(job)).attachForAccount(job.accountId, containerId, LOG_GROUP,
                    job.trainingJobName + "/algo-1", job.region, "sagemaker:" + job.trainingJobName);
            followToItsEnd(job, service, containerId, logs);
        } catch (Exception e) {
            fail(job, service, containerId, logs, e);
        }
    }

    private void resumeJob(TrainingJobResource job, SageMakerService service) {
        String containerId = null;
        Closeable logs = null;
        try {
            if ("Stopping".equals(job.trainingJobStatus)) {
                stopRequested.add(identity(job));
            }
            Optional<InspectContainerResponse> found = answered(job, () -> ownContainer(job));
            if (found.isPresent()) {
                containerId = found.get().getId();
                containers.put(identity(job), containerId);
                mayHaveContainer(job);
            }
            requireNotPurged(job);
            if (job.failureReason != null || job.modelArtifactsS3ModelArtifacts != null) {
                // Its run had stored how it ended, and was about to remove the container.
                if (containerId != null) {
                    lifecycleManager.stopAndRemove(containerId, null);
                }
                end(job, service);
                return;
            }
            // A container that was created and never started has the exit code 0.
            boolean notBegun = found.map(container -> "created".equals(container.getState().getStatus()))
                    .orElse(job.trainingStartTime == 0);
            if ((notBegun || found.isEmpty()) && endedByStop(job, service, containerId)) {
                return;
            }
            if (notBegun) {
                throw new IllegalStateException(NOT_BEGUN);
            }
            if (found.isEmpty()) {
                throw new IllegalStateException(NO_CONTAINER);
            }
            if (job.trainingStartTime == 0) {
                // Floci stopped between the start of the container and the write that says so.
                job.containerId = containerId;
                beginTraining(job, service, epochMillis(found.get().getState().getStartedAt()));
            }
            logs = logStreamer.writingAs(logWriter(job)).attachFromNowForAccount(job.accountId, containerId,
                    LOG_GROUP, job.trainingJobName + "/algo-1", job.region, "sagemaker:" + job.trainingJobName);
            followToItsEnd(job, service, containerId, logs);
        } catch (Exception e) {
            fail(job, service, containerId, logs, e);
        }
    }

    /** Stores that the training has begun. A job a stop was asked for meanwhile keeps the status that says so. */
    private void beginTraining(TrainingJobResource job, SageMakerService service, long startTime) {
        synchronized (service) {
            job.trainingStartTime = startTime;
            if (!stopRequested.contains(identity(job))) {
                job.secondaryStatus = "Training";
            }
            service.updateTrainingJob(job);
        }
    }

    /**
     * Waits for the end of the job's container, or stops it at the time limit or at a requested stop, saves the model
     * of one that has not failed, removes the container and stores how the job ended.
     */
    private void followToItsEnd(TrainingJobResource job, SageMakerService service, String containerId, Closeable logs)
            throws Exception {
        OptionalInt exit = waitForExit(job, containerId);
        requireNoTeardown();
        if (exit.isEmpty()) {
            stopContainer(job, service, containerId);
        }
        if (exit.isEmpty() || exit.getAsInt() == 0) {
            job.modelArtifactsS3ModelArtifacts = uploadModelArtifacts(containerId, job);
        } else {
            job.failureReason = readFailure(containerId, exit.getAsInt());
        }
        // Stored while the container is there: without it, only the record can still say how the job ended.
        service.updateTrainingJob(job);
        lifecycleManager.stopAndRemove(containerId, logs);
        end(job, service);
    }

    /** Stops the container of a job as SageMaker does, with the time to save its model. */
    private void stopContainer(TrainingJobResource job, SageMakerService service, String containerId)
            throws InterruptedException {
        synchronized (service) {
            if (!stopRequested.contains(identity(job))) {
                // Stored first: the exit code the stop leaves says nothing of how the job ended.
                job.secondaryStatus = MAX_RUNTIME_EXCEEDED;
                service.updateTrainingJob(job);
            }
        }
        if (!lifecycleManager.stop(containerId, STOP_TIMEOUT_SECONDS)) {
            requireNoTeardown();
            // Docker did not answer the stop: the container gets it once Docker does.
            answered(job, () -> inspected(containerId));
            if (!lifecycleManager.stop(containerId, STOP_TIMEOUT_SECONDS)) {
                // It can still be writing its model.
                throw new IllegalStateException("Could not stop the training container");
            }
        }
        requireNoTeardown();
    }

    /** A container that ended because Floci stops it says nothing of its job, whatever its exit code is. */
    private void requireNoTeardown() throws InterruptedException {
        if (stopping) {
            throw new InterruptedException();
        }
    }

    /**
     * Stores how a job ended. It holds the service's lock, as StopTrainingJob does, so a stop is either seen here or
     * finds the job already ended.
     */
    private void end(TrainingJobResource job, SageMakerService service) {
        containers.remove(identity(job));
        synchronized (service) {
            if (stopRequested.remove(identity(job))) {
                job.failureReason = null;
                job.trainingJobStatus = "Stopped";
                job.secondaryStatus = "Stopped";
            } else if (job.failureReason != null) {
                job.trainingJobStatus = "Failed";
                job.secondaryStatus = "Failed";
            } else if (MAX_RUNTIME_EXCEEDED.equals(job.secondaryStatus)) {
                job.trainingJobStatus = "Stopped";
            } else {
                job.trainingJobStatus = "Completed";
                job.secondaryStatus = "Completed";
            }
            job.trainingEndTime = System.currentTimeMillis();
            service.updateTrainingJob(job);
        }
    }

    private void fail(TrainingJobResource job, SageMakerService service, String containerId, Closeable logs,
                      Exception e) {
        try {
            if (e instanceof Unanswered || stopping && stopRequested.contains(identity(job))) {
                // The next start takes the job up, or ends it as stopped.
                containers.remove(identity(job));
                return;
            }
            String reason = stopping || e instanceof InterruptedException ? INTERRUPTED : e.getMessage();
            LOG.warnv("SageMaker training job {0} failed: {1}", job.trainingJobName, reason);
            if (containerId != null) {
                lifecycleManager.stopAndRemove(containerId, logs);
            }
            // An exception without a message fails the job too.
            job.failureReason = reason == null ? e.getClass().getSimpleName() : reason;
            end(job, service);
        } finally {
            if (e instanceof InterruptedException) {
                // Interrupted by a teardown's shutdownNow(): keep the flag for the pool thread.
                Thread.currentThread().interrupt();
            }
        }
    }

    private Map<String, String> labels(TrainingJobResource job) {
        Map<String, String> labels = ContainerStorageHelper.ownedIdentityLabels(
                config, SERVICE, job.trainingJobName, job.accountId, job.region);
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        return labels;
    }

    /** Ends a job a stop was asked for before its training began, so without a model. False when none was. */
    private boolean endedByStop(TrainingJobResource job, SageMakerService service, String containerId) {
        if (!stopRequested.contains(identity(job))) {
            return false;
        }
        if (containerId != null) {
            lifecycleManager.stopAndRemove(containerId, null);
        }
        end(job, service);
        return true;
    }

    /** Recorded before the purged flag is read: a purge looks for the container or the run sees the purge. */
    private void mayHaveContainer(TrainingJobResource job) {
        if (job.accountId != null) {
            accountsWithRuns.add(job.accountId);
        }
    }

    private void requireNotPurged(TrainingJobResource job) {
        if (job.accountId != null && purgedAccounts.contains(job.accountId)) {
            throw new IllegalStateException("The account of the training job was closed");
        }
    }

    /**
     * Creates the container, pulling a private ECR image with the credentials of the job's execution role when IAM
     * enforcement is on; any other image is created as before.
     */
    private String createContainer(TrainingJobResource job, ContainerSpec spec) {
        if (imagePulls == null) {
            return lifecycleManager.create(spec);
        }
        return imagePulls.pull(job.accountId, job.roleArn, job.trainingJobArn, spec.image(),
                credentials -> credentials == null ? lifecycleManager.create(spec)
                        : lifecycleManager.createWithCredentials(spec, null, credentials));
    }

    /** Asks the job's run to stop its container, save the model and end the job. */
    public void stop(TrainingJobResource job) {
        stopRequested.add(identity(job));
    }

    /**
     * The training job's container name. A training job is identified by its account, Region and name, so jobs of the
     * same name in two accounts or Regions get containers of their own.
     */
    static String containerName(EmulatorConfig config, String accountId, String region, String trainingJobName) {
        return ContainerStorageHelper.dockerName(config,
                "sagemaker-training-" + accountId + "-" + region + "-" + trainingJobName);
    }

    private static String identity(TrainingJobResource job) {
        return job.accountId + "/" + job.region + "/" + job.trainingJobName;
    }

    @Override
    public synchronized void stopManagedContainers() {
        stopping = true;
        ContainerTeardowns.stopContainers(List.copyOf(containers.values()),
                id -> lifecycleManager.stopAndRemove(id, null),
                "Could not stop every SageMaker training container");
        containers.clear();
        accountsWithRuns.clear();
        purgedAccounts.clear();
        executor.shutdownNow();
    }

    /**
     * Removes the training containers Floci started for the account, found by the labels it put on them, so another
     * account's containers and ones Floci did not start stay. A run that finds its container gone ends within a poll,
     * and one that has yet to create its container creates none, which only a later purge can tell, so a run still in
     * progress fails the purge until it has ended. So does one that ended while the purge looked: its container may have
     * come after the listing and stayed.
     */
    @Override
    public void purgeAccount(String accountId) {
        purgedAccounts.add(accountId);
        boolean runningBefore = isRunning(accountId);
        if (accountsWithRuns.contains(accountId)) {
            new AccountContainers(lifecycleManager, config, SERVICE, accountId).removeContainers(COMPONENT::equals);
        }
        if (runningBefore || isRunning(accountId)) {
            throw new IllegalStateException("Training jobs of the account are still running");
        }
        stopRequested.removeIf(identity -> identity.startsWith(accountId + "/"));
        accountsWithRuns.remove(accountId);
    }

    /** Whether a stop of the job was asked for that its run has not taken yet. */
    boolean stopPending(TrainingJobResource job) {
        return stopRequested.contains(identity(job));
    }

    /** Whether a run of a training job of the account is in progress. */
    boolean isRunning(String accountId) {
        return runs.stream().anyMatch(run -> accountId.equals(run.accountId));
    }

    @Override
    public synchronized void clear() {
        stopRequested.clear();
    }

    /**
     * Runs at the end of every state reset, never on shutdown. The teardown shut the worker
     * pool down, so without a new one every later CreateTrainingJob would be rejected until
     * the emulator restarted. This hook rather than {@code clear()} because the controller
     * runs it even when the storage wipe or another service's {@code clear()} threw, and a
     * failed reset must not leave the pool terminated for good.
     */
    @Override
    public synchronized void afterReset() {
        stopping = false;
        if (executor.isShutdown()) {
            executor = Executors.newCachedThreadPool();
        }
    }

    boolean acceptsWork() {
        return !executor.isShutdown();
    }

    /** The variables of the request, then the ones Floci sets, which keep their value when the request names one too. */
    private List<String> environment(TrainingJobResource job) {
        Map<String, String> env = new LinkedHashMap<>(job.environment);
        env.put("TRAINING_JOB_NAME", job.trainingJobName);
        env.put("TRAINING_JOB_ARN", job.trainingJobArn);
        env.put("SAGEMAKER_REGION", job.region);
        env.put("AWS_REGION", job.region);
        env.put("AWS_DEFAULT_REGION", job.region);
        for (String variable : LaunchedContainerAwsEnv.placeholderCredentials(
                LaunchedContainerAwsEnv.iamEnforced(config), "test")) {
            int equals = variable.indexOf('=');
            env.put(variable.substring(0, equals), variable.substring(equals + 1));
        }
        String endpoint = "http://" + resolveEndpointHostname() + ":" + config.port();
        env.put("AWS_ENDPOINT_URL", endpoint);
        env.put("FLOCI_ENDPOINT", endpoint);
        return env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList();
    }

    private String resolveEndpointHostname() {
        return containerDetector.isRunningInContainer() ? config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX) : "host.docker.internal";
    }

    void copyTrainingInput(String containerId, TrainingJobResource job, long backoffMillis) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            for (String path : List.of("/opt/ml/model", "/opt/ml/output")) {
                // Docker gives a folder that is there the owner and mode of its entry, so one of the image's stays out.
                if (!ContainerFiles.exists(lifecycleManager.getDockerClient(), containerId, path)) {
                    TarArchiveEntry directory = new TarArchiveEntry(path.substring(1) + "/");
                    // An image can train as another user than root.
                    directory.setMode(0777);
                    tar.putArchiveEntry(directory);
                    tar.closeArchiveEntry();
                }
            }
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/config/hyperparameters.json",
                    mapper.writeValueAsBytes(job.hyperParameters));
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/config/resourceconfig.json",
                    "{\"current_host\":\"algo-1\",\"hosts\":[\"algo-1\"]}".getBytes(StandardCharsets.UTF_8));
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/config/inputdataconfig.json",
                    mapper.writeValueAsBytes(inputDataConfig(job.inputDataConfig)));
            for (Map<String, Object> channel : job.inputDataConfig) {
                copyChannelObjects(tar, job, channel);
            }
        }
        byte[] tarData = out.toByteArray();
        StreamedCopies.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "sagemaker-training-input", stream -> stream.write(tarData),
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    private Map<String, Object> inputDataConfig(List<Map<String, Object>> channels) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> c : channels) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("ContentType", c.getOrDefault("ContentType", "application/octet-stream"));
            value.put("TrainingInputMode", c.getOrDefault("TrainingInputMode", "File"));
            out.put(String.valueOf(c.get("ChannelName")), value);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private void copyChannelObjects(TarArchiveOutputStream tar, TrainingJobResource job, Map<String, Object> channel)
            throws Exception {
        String channelName = String.valueOf(channel.get("ChannelName"));
        Object dataSource = channel.get("DataSource");
        if (!(dataSource instanceof Map<?, ?> ds)) {
            return;
        }
        Object s3 = ds.get("S3DataSource");
        if (!(s3 instanceof Map<?, ?> s3ds)) {
            return;
        }
        String s3Uri = String.valueOf(s3ds.get("S3Uri"));
        S3Uri uri = S3Uri.parse(s3Uri);
        ServiceRole role = executionRole(job);
        String prefix = uri.key().isBlank() ? "" : uri.key();
        Set<String> paths = new HashSet<>();
        for (S3Object object : s3Access.list(role, job.region, uri.bucket(), prefix)) {
            String relative = safeRelativePath(relativeToPrefix(prefix, object.getKey()));
            if (relative == null || relative.isBlank()) {
                continue;
            }
            if (!paths.add(relative)) {
                throw new IllegalArgumentException("Multiple S3 objects map to training input "
                        + channelName + "/" + relative);
            }
            if (object.getKey().endsWith("/")) {
                // The S3 console stores a folder as a 0-byte object whose key ends in "/".
                // Write it as a directory entry: Path.of("sub/").normalize() would drop the
                // slash and add the folder as a regular file named "sub", so the entries below
                // it ("sub/part-1") could not be written. The directory entry also keeps an
                // empty folder, and the channel directory itself, in the container.
                SageMakerEndpointManager.addDirectory(tar, "opt/ml/input/data/" + channelName + "/" + relative);
                continue;
            }
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/data/" + channelName + "/" + relative,
                    s3Access.read(role, job.region, uri.bucket(), object.getKey(), null).getData());
        }
    }

    /**
     * The part of an object key below the channel's S3 prefix, preserving any subdirectory
     * structure instead of flattening every object to its basename (which loses structure and
     * collides same-named objects in different "folders" under the prefix).
     */
    private static String relativeToPrefix(String prefix, String key) {
        if (prefix.isBlank()) {
            return key;
        }
        String folder = prefix.endsWith("/") ? prefix : prefix + "/";
        if (key.startsWith(folder)) {
            return key.substring(folder.length());
        }
        // The prefix matched key without a folder boundary (e.g. prefix "input" matching
        // "input.csv" itself, or a same-named sibling key equal to the prefix): fall back to
        // the basename rather than a key that still carries the shared prefix.
        return key.equals(prefix) || key.startsWith(prefix)
                ? key.substring(key.lastIndexOf('/') + 1)
                : key;
    }

    /** Rejects an absolute path or one that escapes the channel directory via "..". */
    private static String safeRelativePath(String relative) {
        Path normalized = Path.of(relative).normalize();
        if (normalized.isAbsolute() || normalized.startsWith("..") || normalized.toString().equals("..")) {
            return null;
        }
        return normalized.toString();
    }

    /**
     * The exit code of the container once it has ended; empty once the job's time, from its start on, is up or a stop
     * was asked for.
     */
    private OptionalInt waitForExit(TrainingJobResource job, String containerId) throws InterruptedException {
        Duration limit = timeout(job);
        long deadline = limit.isZero() ? Long.MAX_VALUE : job.trainingStartTime + limit.toMillis();
        while (true) {
            if (stopRequested.contains(identity(job)) || MAX_RUNTIME_EXCEEDED.equals(job.secondaryStatus)) {
                return OptionalInt.empty();
            }
            InspectContainerResponse container = answered(job, () -> inspected(containerId));
            if (container == null) {
                throw new IllegalStateException(NO_CONTAINER);
            }
            if (!Boolean.TRUE.equals(container.getState().getRunning())) {
                Long exit = container.getState().getExitCodeLong();
                return OptionalInt.of(exit == null ? 0 : exit.intValue());
            }
            if (System.currentTimeMillis() >= deadline) {
                return OptionalInt.empty();
            }
            Thread.sleep(POLL_MILLIS);
        }
    }

    /**
     * What Docker answers to {@code question}, which is asked again for as long as it answers nothing: until then
     * nobody knows whether the job goes on, so it stays as it is, for the next start too ({@link Unanswered}).
     */
    private <T> T answered(TrainingJobResource job, Supplier<T> question) throws InterruptedException {
        boolean told = false;
        while (true) {
            try {
                return question.get();
            } catch (RuntimeException unanswered) {
                if (!told) {
                    LOG.warnv("Docker does not say how the container of SageMaker training job {0} is, asking again: "
                            + "{1}", job.trainingJobName, unanswered.getMessage());
                    told = true;
                }
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException teardown) {
                throw new Unanswered();
            }
        }
    }

    /**
     * The job's container, the one its record names or else the one under its name, unless that was created before the
     * job, for an earlier one of the same name; empty where it has none.
     */
    private Optional<InspectContainerResponse> ownContainer(TrainingJobResource job) {
        String name = containerName(config, job.accountId, job.region, job.trainingJobName);
        return Optional.ofNullable(job.containerId).flatMap(this::ownContainer)
                .or(() -> ownContainer(name)
                        .filter(container -> epochMillis(container.getCreated()) >= job.creationTime));
    }

    private Optional<InspectContainerResponse> ownContainer(String idOrName) {
        return lifecycleManager.ownContainerId(idOrName, this::isOwn).map(this::inspected);
    }

    private static long epochMillis(String dockerTime) {
        return OffsetDateTime.parse(dockerTime).toInstant().toEpochMilli();
    }

    /**
     * Whether a container a stored job names is this Floci's to follow and to remove. The one of a job read from the
     * files of a state directory by a Floci that runs in memory is not: a Floci started on the directory takes it up.
     */
    private boolean isOwn(Map<String, String> labels) {
        return ContainerStorageHelper.isAdoptable(config, labels, SERVICE)
                && !FlociOwnership.seededByState(config, labels);
    }

    /** The container as Docker has it now; null once it is gone. */
    private InspectContainerResponse inspected(String containerId) {
        try {
            return lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec();
        } catch (NotFoundException e) {
            return null;
        }
    }

    private static String instanceType(TrainingJobResource job) {
        return SageMakerEndpointManager.string(job.resourceConfig.get("InstanceType"));
    }

    /** Absent or unparseable means one, matching how a single-instance job is described. */
    private static int instanceCount(TrainingJobResource job) {
        Object value = job.resourceConfig.get("InstanceCount");
        return value instanceof Number n ? n.intValue() : 1;
    }

    private Duration timeout(TrainingJobResource job) {
        Object value = job.stoppingCondition.get("MaxRuntimeInSeconds");
        if (value instanceof Number n) {
            return Duration.ofSeconds(n.longValue());
        }
        return Duration.ZERO;
    }

    /** The role SageMaker reads the job's input and writes its output and its logs as. */
    private static ServiceRole executionRole(TrainingJobResource job) {
        return new ServiceRole(job.roleArn, job.accountId, ServicePrincipals.of("sagemaker"), job.trainingJobArn);
    }

    // The execution role needs logs:CreateLogGroup, logs:CreateLogStream and logs:PutLogEvents for a job's logs:
    // https://docs.aws.amazon.com/sagemaker/latest/dg/sagemaker-roles.html
    private static ContainerLogSink.Writer logWriter(TrainingJobResource job) {
        ServiceRole role = executionRole(job);
        return new ContainerLogSink.Writer(role.accountId(), role.arn(), role.servicePrincipal(), role.sourceArn());
    }

    String uploadModelArtifacts(String containerId, TrainingJobResource job) throws Exception {
        byte[] data = modelTarGz(containerId);
        S3Uri out = S3Uri.parse(String.valueOf(job.outputDataConfig.get("S3OutputPath")));
        String prefix = out.key().isBlank() ? "" : (out.key().endsWith("/") ? out.key() : out.key() + "/");
        String key = prefix + job.trainingJobName + "/output/model.tar.gz";
        String kmsKeyId = job.outputDataConfig.get("KmsKeyId") instanceof String given && !given.isBlank() ? given
                : null;
        s3Access.write(executionRole(job), job.region, out.bucket(), key, data, "application/x-tar", kmsKeyId);
        return "s3://" + out.bucket() + "/" + key;
    }

    private byte[] modelTarGz(String containerId) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(out);
             TarArchiveOutputStream tarOut = new TarArchiveOutputStream(gz);
             InputStream dockerTar = lifecycleManager.getDockerClient().copyArchiveFromContainerCmd(containerId, "/opt/ml/model").exec();
             TarArchiveInputStream tarIn = new TarArchiveInputStream(dockerTar)) {
            TarArchiveEntry e;
            String prefix = null;
            while ((e = tarIn.getNextEntry()) != null) {
                if (!tarIn.canReadEntryData(e) || e.isDirectory()) continue;
                String name = e.getName();
                if (prefix == null) {
                    int slash = name.indexOf('/');
                    prefix = slash >= 0 ? name.substring(0, slash + 1) : "";
                }
                if (!prefix.isBlank() && name.startsWith(prefix)) {
                    name = name.substring(prefix.length());
                }
                if (!name.isBlank()) {
                    SageMakerEndpointManager.addFile(tarOut, name, tarIn.readAllBytes());
                }
            }
        }
        return out.toByteArray();
    }

    /** What the algorithm wrote to its failure file, or the end of its log where it left none. */
    String readFailure(String containerId, int exitCode) {
        String description = readFailureFile(containerId);
        return description.isBlank() ? readFailureLog(containerId, exitCode) : description;
    }

    /** The first 1024 characters of the failure file; blank where there is none or it cannot be read. */
    private String readFailureFile(String containerId) {
        try {
            String text = ContainerFiles.read(lifecycleManager.getDockerClient(), containerId, FAILURE_FILE,
                    FAILURE_FILE_MAX_BYTES).map(bytes -> new String(bytes, StandardCharsets.UTF_8)).orElse("");
            int characters = Math.min(FAILURE_REASON_MAX_CHARACTERS, text.codePointCount(0, text.length()));
            return text.substring(0, text.offsetByCodePoints(0, characters)).strip();
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the SageMaker training failure file of container {0}: {1}", containerId, e.getMessage());
            return "";
        }
    }

    private String readFailureLog(String containerId, int exitCode) {
        StringBuilder sb = new StringBuilder();
        try {
            lifecycleManager.getDockerClient().logContainerCmd(containerId)
                    .withStdErr(true).withTail(20)
                    .exec(new LogContainerResultCallback() {
                        @Override
                        public void onNext(Frame item) {
                            sb.append(new String(item.getPayload(), StandardCharsets.UTF_8));
                        }
                    }).awaitCompletion(Duration.ofSeconds(2).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            LOG.warnv("Interrupted while reading SageMaker training failure log for container {0}: {1}", containerId, e.getMessage());
            Thread.currentThread().interrupt();
            return "Container exited with code " + exitCode;
        } catch (Exception e) {
            LOG.warnv("Could not read SageMaker training failure log for container {0}: {1}", containerId, e.getMessage());
        }
        String detail = sb.toString().trim();
        return detail.isBlank() ? "Container exited with code " + exitCode : detail;
    }

    /** A teardown ended a run while Docker did not say how the job's container is. */
    private static final class Unanswered extends InterruptedException {
        private static final long serialVersionUID = 1L;
    }

    /** One run of a training job, which counts on its own however alike two runs are. */
    private static final class TrainingRun {
        private final String accountId;

        private TrainingRun(String accountId) {
            this.accountId = accountId;
        }
    }
}
