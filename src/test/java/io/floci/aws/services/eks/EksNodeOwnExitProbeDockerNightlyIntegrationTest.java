package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Why k3s ends by itself during a first start: starts nodes in a row and prints what an ended one logged. */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksNodeOwnExitProbeDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksNodeOwnExitProbeDockerNightlyIntegrationTest.class);
    private static final int ROUNDS = 24;
    private static final Duration WATCHED = Duration.ofSeconds(35);

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void startsNodesInARow() throws Exception {
        int touched = 0;
        int untouched = 0;
        for (int round = 0; round < ROUNDS; round++) {
            boolean floci = round % 2 == 0;
            if (round % 4 >= 2) {
                Cluster killed = newCluster("killed-");
                eksClusterManager.startCluster(killed);
                dockerClient.killContainerCmd(killed.getContainerId()).exec();
                stop(killed);
            }
            if (watchOne(round, floci)) {
                if (floci) {
                    touched++;
                } else {
                    untouched++;
                }
            }
        }
        LOG.infov("PROBE SUMMARY of {0} rounds: ended by itself {1} with Floci''s setup, {2} without it",
                ROUNDS, touched, untouched);
    }

    /** Whether the node ended by itself; with {@code floci}, Floci's readiness check sets it up and finalizes it. */
    private boolean watchOne(int round, boolean floci) throws Exception {
        Cluster cluster = newCluster("probe-");
        eksClusterManager.startCluster(cluster);
        String containerId = cluster.getContainerId();
        long started = System.nanoTime();
        String ready = "never";
        try {
            while (System.nanoTime() - started < WATCHED.toNanos()) {
                InspectContainerResponse.ContainerState state =
                        dockerClient.inspectContainerCmd(containerId).exec().getState();
                if (!Boolean.TRUE.equals(state.getRunning())) {
                    LOG.warnv("PROBE round {0} floci={1} ENDED BY ITSELF code={2} oom={3} error={4} started={5} "
                            + "finished={6} ready={7}", round, floci, state.getExitCodeLong(), state.getOOMKilled(),
                            state.getError(), state.getStartedAt(), state.getFinishedAt(), ready);
                    printLog(containerId);
                    return true;
                }
                if (floci && "never".equals(ready) && eksClusterManager.isReady(cluster)) {
                    ready = Duration.ofNanos(System.nanoTime() - started).toMillis() + " ms";
                    eksClusterManager.finalizeCluster(cluster);
                }
                Thread.sleep(500);
            }
            LOG.infov("PROBE round {0} floci={1} still runs, ready={2}", round, floci, ready);
            return false;
        } finally {
            stop(cluster);
        }
    }

    private void printLog(String containerId) throws InterruptedException {
        dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true).withTail(160)
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        System.out.println("PROBE-LOG " + new String(frame.getPayload()).stripTrailing());
                    }
                }).awaitCompletion(20, TimeUnit.SECONDS);
    }

    private void stop(Cluster cluster) {
        try {
            eksClusterManager.stopCluster(cluster);
        } catch (RuntimeException e) {
            LOG.warnv("PROBE could not stop {0}: {1}", cluster.getName(), e.getMessage());
        }
    }

    private static Cluster newCluster(String prefix) {
        return EksTestNode.cluster("000000000000", prefix + UUID.randomUUID().toString().substring(0, 8));
    }
}
