package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.AccountContainers;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StreamedCopies;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@ApplicationScoped
public class SageMakerEndpointManager implements ContainerTeardown, Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(SageMakerEndpointManager.class);
    private static final String SERVICE = "sagemaker";
    private static final String COMPONENT = "endpoint";
    private static final int PORT = 8080;
    private static final int DEFAULT_FILE_MODE = 0644;
    private static final int PING_LOG_FREQUENCY = 15;
    private static final Duration PING_TIMEOUT = Duration.ofSeconds(120);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final ServiceRoleS3Access s3Access;
    // Replaced by afterReset() after a state reset, whose container teardown shuts this pool down.
    private volatile ExecutorService executor = Executors.newCachedThreadPool();
    // Reset is exclusive; unrelated endpoint operations take the shared side of this gate.
    private final ReentrantReadWriteLock resetLock = new ReentrantReadWriteLock(true);
    private final KeyedWriteLocks<String> endpointLocks = new KeyedWriteLocks<>();

    // Keyed by account, Region and name, which together identify an endpoint.
    private final ConcurrentHashMap<String, String> containers = new ConcurrentHashMap<>();
    // The starts running now. A purge of their account cannot finish while one is, as it could bring up a container
    // after the purge looked for them.
    private final Set<EndpointStart> starts = ConcurrentHashMap.newKeySet();
    // The accounts this process started an endpoint for, the only ones that can have a container to remove.
    private final Set<String> accountsWithEndpoints = ConcurrentHashMap.newKeySet();
    // The accounts that were purged: a start of one of theirs brings up nothing until the next reset.
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();
    // Container IDs, not endpoint names: a superseded start must not close a newer start's logs.
    private final ConcurrentHashMap<String, Closeable> logs = new ConcurrentHashMap<>();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    /** Authorizes private ECR image pulls; null only where a test builds the manager without enforcement. */
    private final SageMakerImagePullService imagePulls;

    SageMakerEndpointManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer, EmulatorConfig config,
                             ContainerDetector containerDetector, ServiceRoleS3Access s3Access) {
        this(containerBuilder, lifecycleManager, logStreamer, config, containerDetector, s3Access, null);
    }

    @Inject
    public SageMakerEndpointManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                    ContainerLogStreamer logStreamer, EmulatorConfig config,
                                    ContainerDetector containerDetector, ServiceRoleS3Access s3Access,
                                    SageMakerImagePullService imagePulls) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.config = config;
        this.containerDetector = containerDetector;
        this.s3Access = s3Access;
        this.imagePulls = imagePulls;
    }

    public void startEndpointAsync(EndpointResource endpoint, SageMakerService service) {
        startEndpointAsync(endpoint, service, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    void startEndpointAsync(EndpointResource endpoint, SageMakerService service, long backoffMillis) {
        ExecutorService generation = executor;
        generation.submit(() -> startEndpoint(endpoint, service, backoffMillis, generation));
    }

    private void startEndpoint(EndpointResource endpoint, SageMakerService service, long backoffMillis,
                               ExecutorService generation) {
        // Recorded before the purged flag is read: a purge sees this start or this start sees the purge.
        EndpointStart start = new EndpointStart(endpoint.accountId);
        starts.add(start);
        if (endpoint.accountId != null) {
            accountsWithEndpoints.add(endpoint.accountId);
        }
        String containerId = null;
        try {
            requireNotPurged(endpoint);
            requireNewestStart(endpoint, service);
            // An update leaves the container before it to this start, which replaces it even if the model lookup fails.
            String name = containerName(config, endpoint.accountId, endpoint.region, endpoint.endpointName);
            prepareStart(endpoint, name, generation);
            ModelResource model = service.modelForEndpoint(endpoint);
            if (model.containers != null && model.containers.size() > 1) {
                throw new IllegalArgumentException("Multi-container SageMaker endpoints are not supported");
            }
            endpoint.hostedVariant = service.firstVariant(endpoint).orElse(null);
            endpoint.hostedRoleArn = model.executionRoleArn;
            Map<String, Object> c = model.primaryContainer;
            String image = string(c.get("Image"));
            if (image == null) {
                throw new IllegalArgumentException("PrimaryContainer.Image is required");
            }
            LaunchedContainerAwsEnv.warnRoleNotVended(LaunchedContainerAwsEnv.iamEnforced(config), "SageMaker",
                    "endpoint " + endpoint.endpointName, model.executionRoleArn);
            ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                    .withName(name)
                    .withEnv(environment(endpoint.region, map(c.get("Environment"))))
                    .withDockerNetwork(config.services().sagemaker().dockerNetwork())
                    .withHostDockerInternalOnLinux()
                    .withEmbeddedDns()
                    .withPortBinding(PORT, 0)
                    .withLogRotation()
                    .withLabels(labels(endpoint))
                    .inVpcOf(endpoint.accountId, endpoint.region, null, subnetIds(model.vpcConfig),
                            securityGroupIds(model.vpcConfig));
            applyEntrypoint(builder, c, "serve");
            ContainerSpec spec = builder.build();
            containerId = createContainer(endpoint, model, spec);
            requireNotPurged(endpoint);
            String modelDataUrl = string(c.get("ModelDataUrl"));
            if (modelDataUrl != null && !modelDataUrl.isBlank()) {
                copyModelData(containerId, executionRole(endpoint, model.executionRoleArn), endpoint.region,
                        modelDataUrl, backoffMillis);
            }
            requireNewestStart(endpoint, service);
            // Before the start, so that the output of a container that fails at once is there.
            registerLogs(endpoint, containerId, generation);
            ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
            EndpointInfo ep = info.getEndpoint(PORT);
            endpoint.containerId = containerId;
            endpoint.invokeHost = ep.host();
            endpoint.invokePort = ep.port();
            waitForPing(endpoint, service);
            endpoint.endpointStatus = "InService";
            endpoint.failureReason = null;
            finishStart(endpoint, service);
        } catch (Exception e) {
            LOG.warnv("SageMaker endpoint {0} failed: {1}", endpoint.endpointName, e.getMessage());
            try {
                if (containerId != null) {
                    discardContainer(endpoint, containerId);
                }
                endpoint.endpointStatus = "Failed";
                endpoint.failureReason = e instanceof InterruptedException ? "Endpoint start interrupted" : e.getMessage();
                finishStart(endpoint, service);
            } finally {
                // A reset can interrupt a start while it waits to register its new container.
                // Cleanup must finish before restoring that interrupt on the worker.
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        } finally {
            starts.remove(start);
        }
    }

    private Map<String, String> labels(EndpointResource endpoint) {
        Map<String, String> labels = ContainerStorageHelper.ownedIdentityLabels(
                config, SERVICE, endpoint.endpointName, endpoint.accountId, endpoint.region);
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        return labels;
    }

    private void requireNotPurged(EndpointResource endpoint) {
        if (endpoint.accountId != null && purgedAccounts.contains(endpoint.accountId)) {
            throw new IllegalStateException("The account of the endpoint was closed");
        }
    }

    private static void requireNewestStart(EndpointResource endpoint, SageMakerService service) {
        if (service.endpointStartSuperseded(endpoint)) {
            throw new IllegalStateException("Endpoint start superseded by a delete or newer update");
        }
    }

    /**
     * Creates the container, pulling a private ECR image with the credentials of the model's execution role when IAM
     * enforcement is on; any other image is created as before.
     */
    private String createContainer(EndpointResource endpoint, ModelResource model, ContainerSpec spec) {
        if (imagePulls == null) {
            return lifecycleManager.create(spec);
        }
        return imagePulls.pull(endpoint.accountId, model.executionRoleArn, roleSourceArn(endpoint), spec.image(),
                credentials -> credentials == null ? lifecycleManager.create(spec)
                        : lifecycleManager.createWithCredentials(spec, null, credentials));
    }

    /** {@code roleArn} as SageMaker assumes it to act for {@code endpoint}. */
    static ServiceRole executionRole(EndpointResource endpoint, String roleArn) {
        return new ServiceRole(roleArn, endpoint.accountId, ServicePrincipals.of("sagemaker"),
                roleSourceArn(endpoint));
    }

    /**
     * The {@code aws:SourceArn} the execution role is assumed for inference with: the account's in the Region with an
     * asterisk, which AWS documents as the value itself and not as a wildcard, never the model's or the endpoint's.
     */
    private static String roleSourceArn(EndpointResource endpoint) {
        return AwsArnUtils.Arn.of("sagemaker", endpoint.region, endpoint.accountId, "*").toString();
    }

    /**
     * Publishes a start attempt's outcome unless a delete or a newer update has superseded it
     * while Docker was still working: {@link SageMakerService#finalizeEndpointStart} refuses the
     * write in that case, and the container this attempt just brought up (if any) is torn down
     * instead of being left running as an orphan nothing points to any more.
     */
    private void finishStart(EndpointResource endpoint, SageMakerService service) {
        if (service.finalizeEndpointStart(endpoint)) {
            return;
        }
        LOG.infov("SageMaker endpoint {0} start superseded by a delete or newer update; discarding result",
                endpoint.endpointName);
        String containerId = endpoint.containerId;
        if (containerId != null) {
            discardContainer(endpoint, containerId);
        }
    }

    /** Stops and removes what a start brought up, tracked until it is gone. */
    private void discardContainer(EndpointResource endpoint, String containerId) {
        withEndpointLockForCleanup(endpoint, () -> {
            stopContainer(containerId);
            containers.remove(identity(endpoint), containerId);
        });
    }

    // Lock order is reset gate, then endpoint; no service calls are made while holding either.
    private void withEndpointLock(EndpointResource endpoint, Runnable action) throws InterruptedException {
        String key = identity(endpoint);
        resetLock.readLock().lock();
        try {
            endpointLocks.acquire(key);
            try {
                action.run();
            } finally {
                endpointLocks.release(key);
            }
        } finally {
            resetLock.readLock().unlock();
        }
    }

    // Teardown owns a concrete container ID (or a reserved delete record), so abandoning it on
    // interruption would leave an orphan. Retry the acquisition, then restore the caller's status.
    private void withEndpointLockForCleanup(EndpointResource endpoint, Runnable action) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    withEndpointLock(endpoint, action);
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Removes what is left of an earlier start of the endpoint. It waits for a teardown, and a start from before the
     * reset removes nothing of a newer one.
     */
    private void prepareStart(EndpointResource endpoint, String name, ExecutorService generation)
            throws InterruptedException {
        withEndpointLock(endpoint, () -> {
            requireCurrentGeneration(generation);
            String previous = containers.remove(identity(endpoint));
            if (previous != null) {
                stopContainer(previous);
            }
            // A leftover of this Floci goes. A name held by anything else fails the start, and the container is kept.
            ContainerStorageHelper.removeStaleDatalessContainerStrict(config, lifecycleManager, name);
        });
    }

    private void requireCurrentGeneration(ExecutorService generation) {
        if (!isCurrentGeneration(generation)) {
            throw new IllegalStateException("Endpoint start superseded by reset");
        }
    }

    // A service deletion can be waiting on the endpoint lock across a reset; do not let it stop
    // the new runtime's container by name. The executor is the same generation token used by starts.
    Object resetGeneration() {
        return executor;
    }

    private boolean isCurrentGeneration(Object generation) {
        return generation == executor && !executor.isShutdown();
    }

    /**
     * Sends the container's output to the endpoint's log group, written as the execution role of its model. It waits
     * for a teardown, so once a reset has returned, no start from before it creates a log stream.
     */
    private void registerLogs(EndpointResource endpoint, String containerId, ExecutorService generation)
            throws InterruptedException {
        withEndpointLock(endpoint, () -> {
            requireCurrentGeneration(generation);
            requireNotPurged(endpoint);
            containers.put(identity(endpoint), containerId);
            String variant = endpoint.hostedVariant == null ? "AllTraffic" : endpoint.hostedVariant;
            ServiceRole role = executionRole(endpoint, endpoint.hostedRoleArn);
            try {
                Closeable handle = logStreamer.writingAs(new ContainerLogSink.Writer(role.accountId(), role.arn(),
                                role.servicePrincipal(), role.sourceArn()))
                        .attachPolledForAccount(endpoint.accountId, containerId,
                                "/aws/sagemaker/Endpoints/" + endpoint.endpointName, variant + "/" + containerId,
                                endpoint.region, "sagemaker:" + endpoint.endpointName);
                if (handle != null) {
                    logs.put(containerId, handle);
                }
            } catch (RuntimeException e) {
                LOG.warnv("Could not attach logs for SageMaker endpoint {0}: {1}", endpoint.endpointName, e.getMessage());
            }
        });
    }

    /**
     * Stops and removes the container. The caller holds the endpoint's lock or the exclusive reset gate, so that no
     * second one removes it while its last lines are read; a teardown stops the containers on threads of their own,
     * which is why no lock is taken here.
     */
    private void stopContainer(String containerId) {
        try {
            lifecycleManager.stopAndRemove(containerId, logs.get(containerId));
        } finally {
            closeLogs(containerId);
        }
    }

    /** Ends the reading of a discarded container's log, also of one that Docker could neither stop nor remove. */
    private void closeLogs(String containerId) {
        Closeable handle = logs.remove(containerId);
        if (handle != null) {
            try {
                handle.close();
            } catch (Exception e) {
                LOG.debugv("Could not close SageMaker container log {0}: {1}", containerId, e.getMessage());
            }
        }
    }

    /**
     * Stops and removes the endpoint's container: the one its record names, else the one a start of this process
     * brought up, else one this Floci created under the endpoint's name, which a crash can leave behind with no record
     * of it.
     */
    public void stopEndpoint(EndpointResource endpoint) {
        stopEndpoint(endpoint, resetGeneration());
    }

    void stopEndpoint(EndpointResource endpoint, Object generation) {
        withEndpointLockForCleanup(endpoint, () -> {
            if (!isCurrentGeneration(generation)) {
                return;
            }
            String tracked = containers.remove(identity(endpoint));
            String containerId = endpoint.containerId != null ? endpoint.containerId : tracked;
            if (containerId != null) {
                stopContainer(containerId);
            } else {
                String name = containerName(config, endpoint.accountId, endpoint.region, endpoint.endpointName);
                try {
                    ContainerStorageHelper.ownExactNameContainerId(config, lifecycleManager, name)
                            .ifPresent(lifecycleManager::removeIfExists);
                } catch (RuntimeException e) {
                    LOG.warnv("Could not look for a container left under {0}: {1}", name, e.getMessage());
                }
            }
        });
    }

    /**
     * The endpoint's container name. An endpoint is identified by its account, Region and name, so endpoints of the
     * same name in two accounts or Regions get containers of their own.
     */
    static String containerName(EmulatorConfig config, String accountId, String region, String endpointName) {
        return ContainerStorageHelper.dockerName(config,
                "sagemaker-endpoint-" + accountId + "-" + region + "-" + endpointName);
    }

    private static String identity(EndpointResource endpoint) {
        return endpoint.accountId + "/" + endpoint.region + "/" + endpoint.endpointName;
    }

    @Override
    public void stopManagedContainers() {
        resetLock.writeLock().lock();
        try {
            executor.shutdownNow();
            // A start that was superseded can hold a container that no endpoint names any more.
            Set<String> running = new LinkedHashSet<>(containers.values());
            running.addAll(logs.keySet());
            ContainerTeardowns.stopContainers(List.copyOf(running), this::stopContainer,
                    "Could not stop every SageMaker endpoint container");
            containers.clear();
            accountsWithEndpoints.clear();
            purgedAccounts.clear();
        } finally {
            resetLock.writeLock().unlock();
        }
    }

    /**
     * Removes the endpoint containers Floci started for the account, found by the labels it put on them, so another
     * account's containers and ones Floci did not start stay. An endpoint still starting is stopped at its next step
     * and brings up nothing more, which only a later purge can tell, so a start still running fails the purge until it
     * has ended. So does one that ended while the purge looked: its container may have come after the listing and
     * stayed.
     */
    @Override
    public void purgeAccount(String accountId) {
        purgedAccounts.add(accountId);
        boolean startingBefore = isStarting(accountId);
        if (accountsWithEndpoints.contains(accountId)) {
            new AccountContainers(lifecycleManager, config, SERVICE, accountId).removeContainers(COMPONENT::equals);
        }
        containers.forEach((identity, containerId) -> {
            if (identity.startsWith(accountId + "/") && containers.remove(identity, containerId)) {
                closeLogs(containerId);
            }
        });
        if (startingBefore || isStarting(accountId)) {
            throw new IllegalStateException("Endpoints of the account are still starting");
        }
        accountsWithEndpoints.remove(accountId);
    }

    /** Whether a start of an endpoint of the account is running. */
    boolean isStarting(String accountId) {
        return starts.stream().anyMatch(start -> accountId.equals(start.accountId));
    }

    @Override
    public void clear() {
        // Nothing to wipe: the store holds the endpoints and afterReset() restores the pool.
    }

    /**
     * Runs at the end of every state reset, never on shutdown. The teardown shut the worker
     * pool down, so without a new one every later CreateEndpoint and UpdateEndpoint would be
     * rejected until the emulator restarted. This hook rather than {@code clear()} because the
     * controller runs it even when the storage wipe or another service's {@code clear()} threw,
     * and a failed reset must not leave the pool terminated for good.
     */
    @Override
    public void afterReset() {
        resetLock.writeLock().lock();
        try {
            if (executor.isShutdown()) {
                executor = Executors.newCachedThreadPool();
            }
        } finally {
            resetLock.writeLock().unlock();
        }
    }

    boolean acceptsWork() {
        return !executor.isShutdown();
    }

    private List<String> environment(String region, Map<String, String> modelEnv) {
        List<String> env = new ArrayList<>();
        env.add("SAGEMAKER_BIND_TO_PORT=8080");
        env.add("SAGEMAKER_REGION=" + region);
        env.add("AWS_REGION=" + region);
        env.add("AWS_DEFAULT_REGION=" + region);
        env.addAll(LaunchedContainerAwsEnv.placeholderCredentials(LaunchedContainerAwsEnv.iamEnforced(config), "test"));
        String endpoint = "http://" + resolveEndpointHostname() + ":" + config.port();
        env.add("AWS_ENDPOINT_URL=" + endpoint);
        env.add("FLOCI_ENDPOINT=" + endpoint);
        modelEnv.forEach((k, v) -> env.add(k + "=" + (v == null ? "" : v)));
        return env;
    }

    private String resolveEndpointHostname() {
        return containerDetector.isRunningInContainer() ? config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX) : "host.docker.internal";
    }

    static void applyEntrypoint(ContainerBuilder.Builder builder, Map<String, Object> container, String defaultCommand) {
        Object entrypoint = container.get("ContainerEntrypoint");
        Object arguments = container.get("ContainerArguments");
        if (entrypoint instanceof List<?> list && !list.isEmpty()) {
            builder.withEntrypoint(list.stream().map(String::valueOf).toList());
            if (arguments instanceof List<?> args) {
                builder.withCmd(args.stream().map(String::valueOf).toList());
            }
        } else if (arguments instanceof List<?> args && !args.isEmpty()) {
            builder.withCmd(args.stream().map(String::valueOf).toList());
        } else {
            builder.withCmd(List.of(defaultCommand));
        }
    }

    /** Copies the model's data into the container, read as {@code role}, the model's execution role. */
    void copyModelData(String containerId, ServiceRole role, String region, String s3Uri, long backoffMillis)
            throws Exception {
        S3Uri uri = S3Uri.parse(s3Uri);
        S3Object object = s3Access.read(role, region, uri.bucket(), uri.key(), null);
        byte[] tarData = tarModelData(object.getData(), uri.key());
        StreamedCopies.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "sagemaker-model-data", out -> out.write(tarData),
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    private byte[] tarModelData(byte[] data, String key) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            if (key.endsWith(".tar.gz") || key.endsWith(".tgz")) {
                try (TarArchiveInputStream in = new TarArchiveInputStream(new GzipCompressorInputStream(new ByteArrayInputStream(data)))) {
                    TarArchiveEntry e;
                    while ((e = in.getNextEntry()) != null) {
                        if (!in.canReadEntryData(e) || e.isDirectory()) continue;
                        String entryName = e.getName();
                        Path normalized = Path.of(entryName).normalize();
                        if (normalized.isAbsolute() || normalized.startsWith("..")) continue;
                        addFile(tar, "opt/ml/model/" + normalized.toString(), in.readAllBytes());
                    }
                }
            } else {
                addFile(tar, "opt/ml/model/" + key.substring(key.lastIndexOf('/') + 1), data);
            }
        }
        return out.toByteArray();
    }

    static void addFile(TarArchiveOutputStream tar, String path, byte[] data) throws Exception {
        TarArchiveEntry entry = new TarArchiveEntry(path);
        entry.setSize(data.length);
        entry.setMode(DEFAULT_FILE_MODE);
        tar.putArchiveEntry(entry);
        tar.write(data);
        tar.closeArchiveEntry();
    }

    private void waitForPing(EndpointResource endpoint, SageMakerService service) throws Exception {
        long deadline = System.currentTimeMillis() + PING_TIMEOUT.toMillis();
        URI uri = URI.create("http://" + endpoint.invokeHost + ":" + endpoint.invokePort + "/ping");
        int failures = 0;
        while (System.currentTimeMillis() < deadline) {
            requireNotPurged(endpoint);
            // Its container goes with the delete or update, and Docker may give the address to another one.
            requireNewestStart(endpoint, service);
            try {
                HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build();
                if (httpClient.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
                failures++;
            } catch (ConnectException | HttpTimeoutException e) {
                failures++;
                if (failures % PING_LOG_FREQUENCY == 0) {
                    LOG.warnv("Still waiting for SageMaker endpoint ping after {0} failures: {1}", failures, e.getMessage());
                } else {
                    LOG.debugv("Waiting for SageMaker endpoint ping: {0}", e.getMessage());
                }
            } catch (Exception e) {
                failures++;
                LOG.warnv("Waiting for SageMaker endpoint ping failed: {0}", e.getMessage());
            }
            Thread.sleep(1000);
        }
        throw new IllegalStateException("Container did not pass /ping health check");
    }

    @SuppressWarnings("unchecked")
    static Map<String, String> map(Object value) {
        if (value instanceof Map<?, ?> in) {
            LinkedHashMap<String, String> out = new LinkedHashMap<>();
            in.forEach((k, v) -> out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
            return out;
        }
        return Map.of();
    }

    /** The subnets of a {@code VpcConfig}; none without one. */
    static List<String> subnetIds(Map<String, Object> vpcConfig) {
        return ids(vpcConfig, "Subnets");
    }

    static List<String> securityGroupIds(Map<String, Object> vpcConfig) {
        return ids(vpcConfig, "SecurityGroupIds");
    }

    private static List<String> ids(Map<String, Object> vpcConfig, String member) {
        return vpcConfig == null || !(vpcConfig.get(member) instanceof List<?> ids) ? List.of()
                : ids.stream().map(String::valueOf).toList();
    }

    static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** One start of an endpoint's container, which counts on its own however alike two starts are. */
    private static final class EndpointStart {
        private final String accountId;

        private EndpointStart(String accountId) {
            this.accountId = accountId;
        }
    }
}
