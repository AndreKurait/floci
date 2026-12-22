package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.eks.EksClusterManager;
import io.floci.aws.services.eks.EksNodeLogTail;
import io.floci.aws.services.eks.model.Cluster;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The k3s node of a cluster that a Docker integration test starts, through {@link EksClusterManager} or the EKS API,
 * with {@code kubectl} and other commands run in it.
 */
public final class EksTestNode {

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(2);
    /**
     * How long the node's container may be seen not running before a wait for its API server gives up on it: longer
     * than Floci takes to start again the node of a cluster it records.
     */
    private static final Duration NOT_RUNNING_GRACE = Duration.ofSeconds(10);

    private final DockerClient dockerClient;
    private final EksClusterManager eksClusterManager;
    private final Cluster cluster;

    private EksTestNode(DockerClient dockerClient, EksClusterManager eksClusterManager, Cluster cluster) {
        this.dockerClient = dockerClient;
        this.eksClusterManager = eksClusterManager;
        this.cluster = cluster;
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
     */
    public static EksTestNode start(DockerClient dockerClient, EksClusterManager eksClusterManager, Cluster cluster,
                                    Duration apiServerTimeout) {
        eksClusterManager.startCluster(cluster);
        assertNotNull(cluster.getContainerId(), "Container ID must not be null");
        EksTestNode node = new EksTestNode(dockerClient, eksClusterManager, cluster);
        node.awaitApiServer(apiServerTimeout);
        eksClusterManager.finalizeCluster(cluster);
        await("default serviceaccount created").atMost(Duration.ofSeconds(30)).pollInterval(POLL_INTERVAL)
                .until(() -> node.kubectl("get", "serviceaccount", "default").exitCode() == 0);
        return node;
    }

    /** The node of {@code cluster}, which was started some other way, such as through the EKS API. */
    public static EksTestNode of(DockerClient dockerClient, EksClusterManager eksClusterManager, Cluster cluster) {
        return new EksTestNode(dockerClient, eksClusterManager, cluster);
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
        AtomicReference<Instant> downSince = new AtomicReference<>();
        await("k3s API server ready").atMost(timeout).pollInterval(POLL_INTERVAL)
                .until(() -> {
                    failIfTheNodeStaysDown(downSince, notRunningGrace);
                    return eksClusterManager.isReady(cluster);
                });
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
        Instant since = downSince.updateAndGet(seen -> seen != null ? seen : Instant.now());
        if (Duration.between(since, Instant.now()).compareTo(notRunningGrace) >= 0) {
            fail("The k3s node container " + id + " of EKS cluster " + cluster.getName() + " stayed down for "
                    + notRunningGrace.toSeconds() + "s ("
                    + (state == null ? "removed" : "status " + state.getStatus() + ", exit code "
                    + state.getExitCodeLong()) + "); its last lines, filtered:\n" + lastLines(id));
        }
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
