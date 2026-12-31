package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.services.eks.EksClusterManager;
import io.floci.aws.services.eks.EksNodeLogTail;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.core.docker.ContainerExec;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The k3s node of a cluster that a Docker integration test starts, through {@link EksClusterManager} or the EKS API,
 * with {@code kubectl} and other commands run in it.
 */
public final class EksTestNode {

    private static final Logger LOG = Logger.getLogger(EksTestNode.class);
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(2);
    /**
     * How often a node that exits before {@link #start} is through with it is started again: as often as a flaky k3s
     * start may need, and few enough that a node which can never start still fails the test with its last lines.
     */
    static final int MAX_RESTARTS = 2;
    /**
     * How long the node's container may be seen not running before a wait for its API server gives up on it: longer
     * than Floci takes to start again the node of a cluster it records.
     */
    private static final Duration NOT_RUNNING_GRACE = Duration.ofSeconds(10);

    private final DockerClient dockerClient;
    private final EksClusterManager eksClusterManager;
    private final Cluster cluster;
    private final boolean restartsAnExitedNode;
    private final AtomicInteger restarts = new AtomicInteger();
    private volatile boolean startedUp;

    private EksTestNode(DockerClient dockerClient, EksClusterManager eksClusterManager, Cluster cluster,
                        boolean restartsAnExitedNode) {
        this.dockerClient = dockerClient;
        this.eksClusterManager = eksClusterManager;
        this.cluster = cluster;
        this.restartsAnExitedNode = restartsAnExitedNode;
    }

    /** A cluster named {@code name} in us-east-1 of {@code account}, not started yet. */
    public static Cluster cluster(String account, String name) {
        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setAccountId(account);
        cluster.setArn("arn:aws:eks:us-east-1:" + account + ":cluster/" + name);
        cluster.setCreatedAt(Instant.now());
        cluster.setRoleArn("arn:aws:iam::" + account + ":role/eks-service-role");
        return cluster;
    }

    /**
     * Starts {@code cluster}'s node and waits, up to {@code apiServerTimeout}, until its API server answers, then until
     * the controller manager has created the default service account, which a pod needs before it can be created.
     * A node that exits before all of that is started again and waited for from the beginning, at most
     * {@link #MAX_RESTARTS} times, as {@code EksService} starts again the node of a cluster it records: a k3s start can
     * end by itself, its cloud controller manager failing on a permission the API server has not granted yet, which can
     * be seconds after the API server first answered. A cluster that records no status
     * is recorded as {@code CREATING}, as {@code EksService} records a cluster being created, so that a node that
     * never was ready is made again on fresh data, which one stopped that early never recovers from.
     */
    public static EksTestNode start(DockerClient dockerClient, EksClusterManager eksClusterManager, Cluster cluster,
                                    Duration apiServerTimeout) {
        if (cluster.getStatus() == null) {
            cluster.setStatus(ClusterStatus.CREATING);
        }
        eksClusterManager.startCluster(cluster);
        assertNotNull(cluster.getContainerId(), "Container ID must not be null");
        EksTestNode node = started(dockerClient, eksClusterManager, cluster);
        node.awaitStarted(apiServerTimeout, NOT_RUNNING_GRACE, POLL_INTERVAL);
        return node;
    }

    /** The node of {@code cluster}, which {@link #start} started, and which is started again if it exits too early. */
    static EksTestNode started(DockerClient dockerClient, EksClusterManager eksClusterManager, Cluster cluster) {
        return new EksTestNode(dockerClient, eksClusterManager, cluster, true);
    }

    /**
     * The node of {@code cluster}, which was started some other way, such as through the EKS API, and which that
     * way starts again, as {@code EksService} does: this node never starts it.
     */
    public static EksTestNode of(DockerClient dockerClient, EksClusterManager eksClusterManager, Cluster cluster) {
        return new EksTestNode(dockerClient, eksClusterManager, cluster, false);
    }

    /**
     * Deletes {@code cluster}, stored with EksService, through {@code deleteCluster}, which takes its account and name,
     * then stops its node, which may never have started. A step that fails is logged and doesn't keep the other from
     * running. {@code cluster} is null when the test made none.
     */
    public static void delete(BiConsumer<String, String> deleteCluster, EksClusterManager eksClusterManager,
                              Cluster cluster) {
        if (cluster == null) {
            return;
        }
        try {
            deleteCluster.accept(cluster.getAccountId(), cluster.getName());
        } catch (Exception e) {
            LOG.warnv("Failed to delete the test cluster: {0}", e.getMessage());
        }
        try {
            eksClusterManager.stopCluster(cluster);
        } catch (Exception e) {
            LOG.warnv("Failed to stop test cluster: {0}", e.getMessage());
        }
    }

    /** The node's container, as the cluster names it now. */
    public String containerId() {
        return cluster.getContainerId();
    }

    /**
     * Waits up to {@code timeout} until the node's API server answers, as after the node starts again. A node whose
     * container stays down for {@link #NOT_RUNNING_GRACE} fails the wait at once, with its exit code and its last
     * lines, as {@link EksNodeLogTail} filters them, rather than when the timeout runs out.
     */
    public void awaitApiServer(Duration timeout) {
        awaitApiServer(timeout, NOT_RUNNING_GRACE);
    }

    void awaitApiServer(Duration timeout, Duration notRunningGrace) {
        awaitApiServer(timeout, notRunningGrace, POLL_INTERVAL);
    }

    void awaitApiServer(Duration timeout, Duration notRunningGrace, Duration pollInterval) {
        AtomicReference<Instant> downSince = new AtomicReference<>();
        await("k3s API server ready").atMost(timeout).pollInterval(pollInterval)
                .until(() -> {
                    failIfTheNodeStaysDown(downSince, notRunningGrace);
                    return eksClusterManager.isReady(cluster);
                });
    }

    /**
     * The waits of {@link #start}, all of them again on a node that was started again meanwhile, whose API server has
     * yet to answer and whose cluster is to be finalized again, as {@code EksService} does it. After them an exit is a
     * failure of the test's cluster, not a start to be tried again.
     */
    void awaitStarted(Duration apiServerTimeout, Duration notRunningGrace, Duration pollInterval) {
        do {
            awaitApiServer(apiServerTimeout, notRunningGrace, pollInterval);
            eksClusterManager.finalizeCluster(cluster);
        } while (!awaitDefaultServiceAccount(notRunningGrace, pollInterval));
        startedUp = true;
    }

    /** Waits until the default service account is there, or, returning {@code false}, until the node is started again. */
    private boolean awaitDefaultServiceAccount(Duration notRunningGrace, Duration pollInterval) {
        int restartsBefore = restarts.get();
        AtomicReference<Instant> downSince = new AtomicReference<>();
        await("default serviceaccount created").atMost(Duration.ofSeconds(30)).pollInterval(pollInterval)
                .until(() -> {
                    failIfTheNodeStaysDown(downSince, notRunningGrace);
                    return restarts.get() != restartsBefore || downSince.get() == null && hasDefaultServiceAccount();
                });
        return restarts.get() == restartsBefore;
    }

    private boolean hasDefaultServiceAccount() {
        try {
            return kubectl("get", "serviceaccount", "default").exitCode() == 0;
        } catch (ConflictException | NotFoundException exited) {
            // The node exited since it was seen running: the next poll starts it again.
            return false;
        }
    }

    private void failIfTheNodeStaysDown(AtomicReference<Instant> downSince, Duration notRunningGrace) {
        String id = containerId();
        InspectContainerResponse.ContainerState state;
        try {
            state = dockerClient.inspectContainerCmd(id).exec().getState();
        } catch (NotFoundException gone) {
            state = null;
        }
        if (state != null && Boolean.TRUE.equals(state.getRunning())) {
            downSince.set(null);
            return;
        }
        if (startedAgain(id, state)) {
            downSince.set(null);
            return;
        }
        Instant since = downSince.updateAndGet(seen -> seen != null ? seen : Instant.now());
        if (Duration.between(since, Instant.now()).compareTo(notRunningGrace) >= 0) {
            fail("The k3s node container " + id + " of EKS cluster " + cluster.getName() + " stayed down for "
                    + notRunningGrace.toSeconds() + "s ("
                    + (state == null ? "removed" : "status " + state.getStatus() + ", exit code "
                    + state.getExitCodeLong()) + "); its last lines, filtered:\n" + lastLines(id));
        }
    }

    /**
     * Starts the node again, as {@code EksService} does when the node of a cluster it records exits without Floci
     * stopping it, if it exited before {@link #start} was through and has been started again fewer than
     * {@link #MAX_RESTARTS} times. Its exit code and last lines are logged each time, as the container is made again.
     *
     * @return whether the node, or another container in its place, may be running again
     */
    private boolean startedAgain(String id, InspectContainerResponse.ContainerState state) {
        if (!restartsAnExitedNode || startedUp || state == null || restarts.get() >= MAX_RESTARTS) {
            return false;
        }
        int exitCode = state.getExitCodeLong() == null ? -1 : state.getExitCodeLong().intValue();
        int attempt = restarts.incrementAndGet();
        LOG.warnv("The k3s node container {0} of EKS cluster {1} exited (code {2}) before its start was through; "
                + "starting it again (attempt {3} of {4}). Its last lines, filtered:\n{5}", id, cluster.getName(),
                String.valueOf(exitCode), String.valueOf(attempt), String.valueOf(MAX_RESTARTS), lastLines(id));
        EksClusterManager.NodeExitOutcome outcome = eksClusterManager.restartExitedNode(
                new EksClusterManager.NodeExit(cluster, id, exitCode), cluster);
        return outcome == EksClusterManager.NodeExitOutcome.RESTARTED
                || outcome == EksClusterManager.NodeExitOutcome.RECREATED || !id.equals(containerId());
    }

    private String lastLines(String id) {
        StringBuffer output = new StringBuffer();
        try (ResultCallback.Adapter<Frame> reader = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
            }
        }) {
            dockerClient.logContainerCmd(id).withStdOut(true).withStdErr(true).withTail(EksNodeLogTail.MAX_LINES)
                    .exec(reader).awaitCompletion(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            return "(its log could not be read: " + e.getMessage() + ")";
        }
        String tail = EksNodeLogTail.of(output.toString());
        return tail.isEmpty() ? "(no output)" : tail;
    }

    /** Applies {@code yaml} with {@code kubectl apply}. */
    public void apply(String yaml) {
        execOutput("sh", "-c", "cat << 'EOF' | kubectl apply -f -\n" + yaml + "\nEOF");
    }

    /**
     * Waits up to {@code timeout} until pod {@code pod} of the default namespace runs, reporting its container's state
     * if it doesn't.
     */
    public void awaitPodRunning(String pod, Duration timeout) {
        await("pod " + pod + " running").atMost(timeout).pollInterval(POLL_INTERVAL)
                .untilAsserted(() -> assertEquals("Running",
                        kubectl("get", "pod", pod, "-o", "jsonpath={.status.phase}").stdout().trim(),
                        () -> "the pod must start, but its container reports: " + kubectl("get", "pod", pod, "-o",
                                "jsonpath={.status.containerStatuses[0].state}").stdout()));
    }

    /** Runs {@code kubectl} with {@code args}, which must succeed, and returns what it printed to stdout, trimmed. */
    public String kubectlOutput(String... args) {
        return execOutput(kubectlCommand(args));
    }

    /** Runs {@code command}, which must succeed, and returns what it printed to stdout, trimmed. */
    public String execOutput(String... command) {
        ContainerExec.Result result = exec(command);
        assertEquals(0, result.exitCode(), () -> String.join(" ", command) + " failed: " + result.summary());
        return result.stdout().trim();
    }

    public ContainerExec.Result kubectl(String... args) {
        return exec(kubectlCommand(args));
    }

    public ContainerExec.Result exec(String... command) {
        return ContainerExec.run(dockerClient, containerId(), command, 30).throwIfTimedOut(containerId());
    }

    private static String[] kubectlCommand(String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "kubectl";
        System.arraycopy(args, 0, command, 1, args.length);
        return command;
    }
}
