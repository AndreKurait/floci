package io.floci.aws.services.elasticache.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.StatsCmd;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.BackendReadiness;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages backend Docker container lifecycle for ElastiCache replication groups.
 * In native (dev) mode, binds container port 6379 to a random host port.
 * In Docker mode, uses the container's internal network IP directly.
 *
 * <p>The backend runs with protected mode off and trusts every connection that reaches it, since Floci's proxy
 * authenticates each client in front of it. So it joins ElastiCache's own backend network ({@link BackendNetworks}),
 * which only the backends and Floci are on, never the network Lambda functions, ECS tasks or EC2 instances share.
 * {@code floci.services.elasticache.docker-network} puts it on another network instead.
 */
@ApplicationScoped
public class ElastiCacheContainerManager implements ShutdownHook {

    private static final Logger LOG = Logger.getLogger(ElastiCacheContainerManager.class);
    private static final int BACKEND_PORT = 6379;
    static final String SERVICE = "elasticache";
    private static final int SNAPSHOT_SAVE_TIMEOUT_MS = 300_000;
    private static final int KEYSPACE_TIMEOUT_MS = 30_000;

    /**
     * Docker can publish a host port before Valkey inside the container is listening. Without a probe,
     * the auth proxy may connect, forward PING, and block on PONG until the client times out.
     */
    private static final int BACKEND_READY_RETRY_MS = 100;
    private static final byte[] RESP_PING = "*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final BackendNetworks backendNetworks;
    private final Map<String, ElastiCacheContainerHandle> activeContainers = new ConcurrentHashMap<>();
    private volatile boolean dockerUnavailableLogged;

    @Inject
    public ElastiCacheContainerManager(ContainerBuilder containerBuilder,
                                       ContainerLifecycleManager lifecycleManager,
                                       ContainerLogStreamer logStreamer,
                                       ContainerDetector containerDetector,
                                       EmulatorConfig config,
                                       RegionResolver regionResolver,
                                       BackendNetworks backendNetworks) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.backendNetworks = backendNetworks;
    }

    /**
     * Attempts {@link #start} and reports the backend as unavailable instead of propagating the
     * failure, when the cause is that no Docker daemon is reachable from Floci: Floci running
     * inside Docker without a mounted socket, or a stopped daemon on the host. A failure raised
     * while the daemon <em>is</em> reachable is a genuine container problem and still propagates,
     * so nothing changes for a Floci that can start Valkey containers.
     *
     * @return the container handle, or {@code null} when no Docker daemon is reachable and no
     *         container was created
     */
    public ElastiCacheContainerHandle tryStart(String groupId, String image, String region) {
        return tryStart(groupId, image, region, null);
    }

    /**
     * {@link #tryStart(String, String, String)} for a backend that starts from a snapshot: see
     * {@link #start(String, String, List, String, String)} for {@code seedRdbBase64}.
     */
    public ElastiCacheContainerHandle tryStart(String groupId, String image, String region,
                                               String seedRdbBase64) {
        try {
            ElastiCacheContainerHandle handle = start(groupId, image, List.of(), region, seedRdbBase64);
            dockerUnavailableLogged = false;
            return handle;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            boolean partial = activeContainers.containsKey(groupId);
            stopByGroupId(groupId);
            if (partial) {
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). ElastiCache metadata "
                        + "operations keep working and replication groups still reach ''available'', "
                        + "but they have no backing Valkey container until a daemon becomes "
                        + "reachable.", e.getMessage());
            }
            return null;
        }
    }

    /**
     * Probes the configured Docker endpoint, which is how a missing daemon is told apart from a
     * container that failed for its own reasons.
     */
    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    public ElastiCacheContainerHandle start(String groupId, String image, String region) {
        return start(groupId, image, List.of(), region);
    }

    /**
     * Starts a backend container for the cache of the given {@linkplain CacheRuntimeIds runtime id}, appending
     * {@code extraServerFlags} to the Valkey server command line (via the image's {@code VALKEY_EXTRA_FLAGS} hook).
     * Cluster-mode nodes use this to pass {@code --cluster-enabled} and announce settings.
     */
    public ElastiCacheContainerHandle start(String groupId, String image, List<String> extraServerFlags,
                                            String region) {
        return start(groupId, image, extraServerFlags, region, null);
    }

    /** Whether backends start and snapshot the way an image with no shell or CLI needs. */
    public boolean isShellLessBackend() {
        return config.services().elasticache().shellLessBackend();
    }

    /**
     * {@link #start(String, String, List, String)} that also loads a snapshot at startup: the RDB
     * file is placed in the container's data directory before the server process starts, so it loads
     * the dataset itself. No {@code DEBUG} command is needed, nor {@code --enable-debug-command},
     * which a server before Redis 7 refuses to start with.
     * A container that cannot be seeded is removed and reported as a {@link SnapshotRestoreException}.
     *
     * @param seedRdbBase64 a {@link #snapshot} archive to start from, or {@code null} for an empty cache
     */
    public ElastiCacheContainerHandle start(String groupId, String image, List<String> extraServerFlags,
                                            String region, String seedRdbBase64) {
        LOG.infov("Starting ElastiCache backend container for group: {0}", groupId);
        boolean shellLess = isShellLessBackend();
        String cacheId = CacheRuntimeIds.cacheId(groupId);
        String accountId = CacheRuntimeIds.accountId(regionResolver, groupId);

        String containerName = containerName(groupId);
        Optional<Integer> memoryMb = config.services().elasticache().containerMemoryMb();
        Optional<Integer> cpuUnits = config.services().elasticache().containerCpuUnits();
        ContainerStorageHelper.requirePositiveLimits("floci.services.elasticache", memoryMb, cpuUnits);

        // A stale container under the name goes only when this Floci created it, by its ID and with its anonymous
        // volumes; a name held by anything else fails the start and is kept.
        ContainerStorageHelper.removeStaleExactNameStrict(config, lifecycleManager, containerName, true);

        // Build container spec. Only publish the backend port to the host in
        // native mode: in Docker mode the JVM reaches the container via its
        // network IP, no host binding needed.
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.ownedIdentityLabels(
                config, SERVICE, cacheId, accountId, region));
        labels.putAll(BackendNetworks.memberLabels(SERVICE));
        String network = backendNetworks.network(SERVICE, config.services().elasticache().dockerNetwork());
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withNetworkMode(network)
                .withLogRotation()
                .withPushedLogs()
                .withLabels(labels);
        if (shellLess) {
            // The server flags are the container's arguments, after the image's own entrypoint.
            // Replacing the image's default arguments drops whatever they set, so the listening
            // port and protected mode, which the proxy and the readiness probe rely on, are
            // stated here. DEBUG is not enabled: a snapshot is restored by file, before start.
            List<String> arguments = new ArrayList<>(List.of("--port", String.valueOf(BACKEND_PORT),
                    "--protected-mode", "no", "--loglevel", "verbose"));
            arguments.addAll(extraServerFlags);
            specBuilder.withCmd(arguments);
        } else {
            // No --enable-debug-command, which a server before Redis 7 refuses to start with: a
            // snapshot is restored by file, before start, here too.
            StringBuilder serverFlags = new StringBuilder("--loglevel verbose");
            for (String flag : extraServerFlags) {
                serverFlags.append(' ').append(flag);
            }
            specBuilder.withEnv("VALKEY_EXTRA_FLAGS", serverFlags.toString());
        }

        ContainerStorageHelper.applyLimits(specBuilder, memoryMb, cpuUnits);
        if (!containerDetector.isRunningInContainer()) {
            // Only Floci's proxy dials the backend: its port never leaves the host's loopback address.
            specBuilder.withLoopbackPortBinding(BACKEND_PORT, 0);
        } else {
            specBuilder.withExposedPort(BACKEND_PORT);
        }

        ContainerSpec spec = specBuilder.build();

        // Create and start container
        String seededDirectory = null;
        ContainerInfo info;
        if (seedRdbBase64 == null) {
            // A start that fails removes the container with its anonymous volumes, as stop does.
            info = lifecycleManager.createAndStartEphemeral(spec);
        } else {
            String[] placedIn = new String[1];
            info = lifecycleManager.createAndStartEphemeral(spec, null,
                    id -> placedIn[0] = placeSnapshot(id, seedRdbBase64));
            seededDirectory = placedIn[0];
        }
        EndpointInfo endpoint = info.getEndpoint(BACKEND_PORT);

        LOG.infov("ElastiCache backend for group {0}: {1}", groupId, endpoint);

        ElastiCacheContainerHandle handle = new ElastiCacheContainerHandle(
                info.containerId(), groupId, endpoint.host(), endpoint.port());
        try {
            handle.setNetworkIp(lifecycleManager.resolveContainerNetworkIp(info.containerId(), network));
        } catch (RuntimeException e) {
            LOG.warnv("Could not resolve network IP for ElastiCache container {0}: {1}",
                    info.containerId(), e.getMessage());
        }
        activeContainers.put(groupId, handle);

        // Attach log streaming
        String shortId = info.containerId().length() >= 8
                ? info.containerId().substring(0, 8)
                : info.containerId();
        String logGroup = "/aws/elasticache/cluster/" + cacheId + "/engine-log";
        String logStream = logStreamer.generateLogStreamName(shortId);

        Closeable logHandle = logStreamer.attachPolledForAccount(accountId,
                info.containerId(), logGroup, logStream, region, "elasticache:" + groupId);
        handle.setLogStream(logHandle);

        // A container that exited before its port binding was read has no endpoint of its own, and the one it is given
        // instead can belong to another cache, so a reply from there says nothing until the container is seen running.
        BooleanSupplier backendExited =
                () -> lifecycleManager.probeContainer(info.containerId()) == ContainerLiveness.NOT_RUNNING;
        if (seededDirectory == null) {
            waitForBackendReady(groupId, endpoint.host(), endpoint.port(), backendExited);
        } else {
            // A server that cannot load the snapshot exits instead of starting empty; noticing that
            // saves waiting out the whole readiness deadline.
            try {
                waitForBackendReady(groupId, endpoint.host(), endpoint.port(), backendExited);
            } catch (RuntimeException e) {
                throw new SnapshotRestoreException("the backend did not become ready with the snapshot in "
                        + "place: " + e.getMessage(), e);
            }
            verifySnapshotDirectory(endpoint.host(), endpoint.port(), seededDirectory,
                    config.services().elasticache().shellLessBackendDbfilename());
        }

        return handle;
    }

    /** A snapshot that could not be placed in, or loaded by, a starting backend. */
    public static class SnapshotRestoreException extends RuntimeException {
        public SnapshotRestoreException(String message, Throwable cause) {
            super(message, cause);
        }

        public SnapshotRestoreException(String message) {
            super(message);
        }
    }

    /**
     * Puts the snapshot into the data directory of a created, not yet started container, under the
     * file name the server loads at startup. The data directory is the one a server started without
     * {@code --dir} uses, the image's working directory.
     *
     * @return the directory the file was placed in
     */
    private String placeSnapshot(String containerId, String rdbBase64) {
        try {
            byte[] rdb = Base64.getDecoder().decode(rdbBase64);
            DockerClient docker = lifecycleManager.getDockerClient();
            String workingDir = docker.inspectContainerCmd(containerId).exec().getConfig().getWorkingDir();
            String directory = workingDir == null || workingDir.isBlank() ? "/" : workingDir;
            RetryingTarCopier.copyBytes(docker, containerId, directory,
                    config.services().elasticache().shellLessBackendDbfilename(), rdb, 0644);
            return directory;
        } catch (RuntimeException e) {
            throw new SnapshotRestoreException("could not place the snapshot in the backend's data directory: "
                    + e.getMessage(), e);
        }
    }

    /**
     * Checks over RESP that the running server uses the directory and file name the snapshot was placed
     * under, since a server that reads another file would start empty and the restore would look
     * successful.
     */
    private static void verifySnapshotDirectory(String host, int port, String placedIn,
                                                String placedFileName) {
        try (ValkeyClusterFormation.RespClient client = new ValkeyClusterFormation.RespClient(host, port)) {
            String directory = configValue(client, "dir");
            if (directory == null || !directory.equals(placedIn)) {
                throw new SnapshotRestoreException("the backend's data directory is " + directory
                        + ", not " + placedIn + " where the snapshot was placed");
            }
            // A server that reports another snapshot file name loads that one and starts empty.
            String fileName = configValue(client, "dbfilename");
            String placedAs = placedFileName;
            if (fileName != null && !fileName.isBlank() && !fileName.equals(placedAs)) {
                throw new SnapshotRestoreException("the backend loads its snapshot from " + fileName
                        + ", not " + placedAs + " where the snapshot was placed; set "
                        + "floci.services.elasticache.shell-less-backend-dbfilename to " + fileName);
            }
        } catch (IOException e) {
            throw new SnapshotRestoreException("could not confirm the backend's data directory: "
                    + e.getMessage(), e);
        }
    }

    private static String configValue(ValkeyClusterFormation.RespClient client, String parameter)
            throws IOException {
        Object reply = client.call("CONFIG", "GET", parameter);
        if (reply instanceof List<?> items && items.size() >= 2 && items.get(1) != null) {
            return items.get(1).toString();
        }
        return null;
    }

    private static void waitForBackendReady(String groupId, String host, int port,
                                            BooleanSupplier backendExited) {
        BackendReadiness.await("ElastiCache backend for group " + groupId, host, port, BACKEND_READY_RETRY_MS,
                ElastiCacheContainerManager::answersPing, backendExited);
    }

    private static boolean answersPing(Socket socket) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(RESP_PING);
        out.flush();
        return RespLineReader.readAsciiLineCrLf(socket.getInputStream()).startsWith("+PONG");
    }

    /** The server's own CLI, valkey-cli or redis-cli, run inside its container against the local server. */
    private static final String CLI = "C=$(command -v valkey-cli || command -v redis-cli); ";

    /** Signs {@link #CLI} in as the administrator named by {@code FLOCI_CLI_USER}, when set; see cliEnvironment. */
    private static final String CLI_SIGN_IN = "if [ -n \"$FLOCI_CLI_USER\" ]; then C=\"$C --user $FLOCI_CLI_USER"
            + " --no-auth-warning\"; fi;";

    /** A database that holds keys in the reply to {@code INFO keyspace}: {@code db0:keys=3,expires=0,avg_ttl=0}. */
    private static final Pattern KEYSPACE_DATABASE = Pattern.compile("^db\\d+:keys=(\\d+)", Pattern.MULTILINE);

    /**
     * The files at {@code paths} in the container, one after the other, as {@code cat} prints them, run with no shell.
     * The kernel's {@code /proc} files report no size, so they are read this way rather than copied out of the
     * container.
     *
     * @throws IOException when the command cannot run, as in an image with no {@code cat}, or fails
     */
    public String readFiles(String containerId, List<String> paths) throws IOException {
        String[] cmd = new String[paths.size() + 1];
        cmd[0] = "cat";
        for (int i = 0; i < paths.size(); i++) {
            cmd[i + 1] = paths.get(i);
        }
        ContainerExec.Result result;
        try {
            result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, 10);
        } catch (RuntimeException e) {
            throw new IOException("cannot run cat in container " + containerId + ": " + e.getMessage(), e);
        }
        if (result.timedOut() || result.exitCode() != 0) {
            throw new IOException("cat in container " + containerId + " exited " + result.exitCode() + ": "
                    + result.summary());
        }
        return result.stdout();
    }

    /**
     * The container's Docker stats, streamed to {@code onSample} as Docker sends them, about one sample a second, until
     * the returned stream is closed. {@code onEnd} runs when Docker ends the stream first, as when the container stops.
     * The stream stays open for as long as the container runs, so it goes over the streaming client and never holds a
     * control-plane connection.
     *
     * @throws IOException when Docker refuses the stream
     */
    public Closeable streamStats(String containerId, Consumer<Statistics> onSample, Runnable onEnd)
            throws IOException {
        StatsCmd command = null;
        try {
            command = lifecycleManager.getStreamingDockerClient().statsCmd(containerId);
            ResultCallback.Adapter<Statistics> stream = command.exec(new ResultCallback.Adapter<>() {
                @Override
                public void onNext(Statistics statistics) {
                    onSample.accept(statistics);
                }

                @Override
                public void onError(Throwable throwable) {
                    LOG.debugv("The stats stream of container {0} failed: {1}", containerId, throwable.getMessage());
                    onEnd.run();
                    try {
                        close();
                    } catch (IOException e) {
                        LOG.debugv("Could not close the stats stream of container {0}: {1}", containerId,
                                e.getMessage());
                    }
                }

                @Override
                public void onComplete() {
                    onEnd.run();
                    super.onComplete();
                }
            });
            StatsCmd opened = command;
            return () -> {
                try {
                    stream.close();
                } finally {
                    opened.close();
                }
            };
        } catch (RuntimeException e) {
            if (command != null) {
                command.close();
            }
            throw new IOException("cannot stream the stats of container " + containerId + ": " + e.getMessage(), e);
        }
    }

    /**
     * A snapshot of the dataset: the server's RDB file, written by SAVE, base64 encoded so it
     * travels through the exec's text output. The CLI exits 0 on an error reply too, so the reply
     * itself must be OK: a SAVE refused while a BGSAVE runs would otherwise hand back the previous
     * RDB file.
     */
    public String snapshot(String containerId) {
        return snapshot(containerId, List.of());
    }

    /**
     * As {@link #snapshot(String)}, signed in as {@code administrator}, the backend's administrator's username and
     * password, once Floci's proxy has turned the backend's default user off; empty while it is on. The password
     * travels in the exec's environment, never on a command line.
     */
    public String snapshot(String containerId, List<String> administrator) {
        List<String> signIn = administrator == null ? List.of() : administrator;
        if (isShellLessBackend()) {
            return snapshotWithoutShell(containerId, signIn);
        }
        String[] cmd = {"sh", "-c", CLI + CLI_SIGN_IN
                + " R=$($C SAVE); if [ \"$R\" != OK ]; then echo \"SAVE: $R\" >&2; exit 1; fi;"
                + " base64 -w0 \"$($C CONFIG GET dir | sed -n 2p)/$($C CONFIG GET dbfilename | sed -n 2p)\""};
        ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd,
                cliEnvironment(signIn), 300);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("SAVE failed with exit code " + result.exitCode() + ": " + result.stderr());
        }
        return result.stdout().trim();
    }

    /** The environment that signs the server's CLI in as {@code administrator}: no password on a command line. */
    private static List<String> cliEnvironment(List<String> administrator) {
        return administrator.size() == 2
                ? List.of("FLOCI_CLI_USER=" + administrator.get(0), "VALKEYCLI_AUTH=" + administrator.get(1),
                        "REDISCLI_AUTH=" + administrator.get(1))
                : List.of();
    }

    /**
     * Whether any database of the backend holds a key, as the server's own {@code INFO keyspace} reports it, signed in
     * as {@code administrator} like {@link #snapshot(String, List)}. An answer that is no keyspace report, as an error
     * reply is, is no answer: the data is then unknown, never empty.
     *
     * @throws IllegalStateException when the server cannot be asked or does not report its keyspace
     */
    public boolean holdsKeys(String containerId, List<String> administrator) {
        List<String> signIn = administrator == null ? List.of() : administrator;
        String keyspace = isShellLessBackend() ? keyspaceWithoutShell(containerId, signIn)
                : keyspaceInShell(containerId, signIn);
        return keyspaceHoldsKeys(keyspace);
    }

    private String keyspaceInShell(String containerId, List<String> administrator) {
        String[] cmd = {"sh", "-c", CLI + CLI_SIGN_IN + " $C INFO keyspace"};
        ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd,
                cliEnvironment(administrator), 30);
        if (result.timedOut() || result.exitCode() != 0) {
            throw new IllegalStateException("INFO keyspace failed with exit code " + result.exitCode() + ": "
                    + result.stderr());
        }
        return result.stdout();
    }

    private String keyspaceWithoutShell(String containerId, List<String> administrator) {
        ElastiCacheContainerHandle handle = activeContainers.values().stream()
                .filter(h -> containerId.equals(h.getContainerId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no running backend for container " + containerId));
        try (ValkeyClusterFormation.RespClient client = new ValkeyClusterFormation.RespClient(
                handle.getHost(), handle.getPort(), KEYSPACE_TIMEOUT_MS)) {
            if (administrator.size() == 2) {
                client.call("AUTH", administrator.get(0), administrator.get(1));
            }
            Object reply = client.call("INFO", "keyspace");
            return reply == null ? null : reply.toString();
        } catch (IOException e) {
            throw new IllegalStateException("INFO keyspace failed: " + e.getMessage(), e);
        }
    }

    /** Whether {@code keyspace}, the reply to {@code INFO keyspace}, lists a database with keys in it. */
    static boolean keyspaceHoldsKeys(String keyspace) {
        if (keyspace == null || !keyspace.contains("# Keyspace")) {
            throw new IllegalStateException("the backend did not report its keyspace");
        }
        Matcher databases = KEYSPACE_DATABASE.matcher(keyspace);
        while (databases.find()) {
            if (!databases.group(1).matches("0+")) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@link #snapshot} for a backend with no shell or CLI: {@code SAVE} and the server's
     * {@code dir} and {@code dbfilename} are asked over a RESP connection, and the file is read
     * out of the container through the Docker archive API.
     */
    private String snapshotWithoutShell(String containerId, List<String> administrator) {
        ElastiCacheContainerHandle handle = activeContainers.values().stream()
                .filter(h -> containerId.equals(h.getContainerId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no running backend for container " + containerId));
        String directory;
        String fileName;
        try (ValkeyClusterFormation.RespClient client = new ValkeyClusterFormation.RespClient(
                handle.getHost(), handle.getPort(), SNAPSHOT_SAVE_TIMEOUT_MS)) {
            if (administrator.size() == 2) {
                client.call("AUTH", administrator.get(0), administrator.get(1));
            }
            Object reply = client.call("SAVE");
            if (!"OK".equals(reply)) {
                throw new IllegalStateException("SAVE: " + reply);
            }
            directory = configValue(client, "dir");
            fileName = configValue(client, "dbfilename");
        } catch (IOException e) {
            throw new IllegalStateException("SAVE failed: " + e.getMessage(), e);
        }
        if (directory == null || directory.isBlank()) {
            throw new IllegalStateException("the backend did not report its data directory");
        }
        if (fileName == null || fileName.isBlank()) {
            fileName = config.services().elasticache().shellLessBackendDbfilename();
        }
        String path = directory.endsWith("/") ? directory + fileName : directory + "/" + fileName;
        byte[] snapshot;
        try {
            snapshot = ContainerFiles.read(lifecycleManager.getDockerClient(), containerId, path).orElseThrow(
                    () -> new IllegalStateException("the snapshot file " + path + " is not in the backend"));
        } catch (UncheckedIOException e) {
            throw new IllegalStateException("could not read the snapshot file " + path + ": "
                    + e.getCause().getMessage(), e.getCause());
        }
        return Base64.getEncoder().encodeToString(snapshot);
    }

    public void stop(ElastiCacheContainerHandle handle) {
        if (handle == null) {
            return;
        }
        ElastiCacheContainerHandle existing = activeContainers.remove(handle.getGroupId());
        Closeable logStream = handle.getLogStream() != null ? handle.getLogStream()
                : (existing != null ? existing.getLogStream() : null);
        // With the image's anonymous /data volume, which nothing else would ever remove.
        lifecycleManager.stopAndConfirmRemoved(handle.getContainerId(), logStream, 5, true);
    }

    /**
     * Stops and removes the backend container for a group by id, if one exists.
     * Used by the service's provisioning rollback: {@link #start} registers the container in
     * {@code activeContainers} <em>before</em> {@link #waitForBackendReady}, so a readiness
     * timeout throws without ever returning the handle to the caller. In that case rollback
     * can't go through {@link #stop} (it has no handle), so it cleans up by id instead. Falls
     * back to the deterministic container name to catch a container that failed before it was
     * registered, removing it only when this Floci created it. Idempotent: a no-op when nothing
     * is running for the id.
     */
    public void stopByGroupId(String groupId) {
        ElastiCacheContainerHandle handle = activeContainers.get(groupId);
        if (handle != null) {
            stop(handle);
            return;
        }
        try {
            ContainerStorageHelper.removeStaleExactNameStrict(config, lifecycleManager, containerName(groupId), true);
        } catch (RuntimeException kept) {
            // A rollback must not fail on a container it may not remove: one Floci did not create is kept.
            LOG.warnv("ElastiCache rollback for group {0} left its container name alone: {1}", groupId,
                    kept.getMessage());
        }
    }

    private String containerName(String groupId) {
        return ContainerStorageHelper.resourceName(config, "valkey", null, groupId);
    }

    @Override
    public String shutdownHookName() {
        return "ElastiCache container";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 10;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    public void stopAllForReset() {
        ElastiCacheContainerReset.stopAll(activeContainers, lifecycleManager);
    }

    /** Whether {@code containerId}, which a cache's record names, runs under the cache's id rather than another's. */
    public boolean runs(String id, String containerId) {
        return ElastiCacheContainerReset.runs(activeContainers, id, containerId);
    }

    /** Stops the container that runs under {@code id}, and throws when Docker does not confirm it gone. */
    public void stopConfirmed(String id) {
        ElastiCacheContainerReset.stop(activeContainers, lifecycleManager, id);
    }

    public void stopAll() {
        List<ElastiCacheContainerHandle> handles = new ArrayList<>(activeContainers.values());
        if (!handles.isEmpty()) {
            LOG.infov("Stopping {0} ElastiCache container(s) on shutdown", handles.size());
        }
        ContainerTeardowns.stopContainers(handles, this::stop, "Could not stop every ElastiCache container");
    }
}
