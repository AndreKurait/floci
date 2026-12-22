package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * An EKS cluster's first k3s node killed before its addons are deployed, as k3s crashing on its first start ends it:
 * Floci makes it again on fresh data and the cluster becomes ACTIVE, and one that dies every time is FAILED. The cluster
 * is recorded CREATING before its node starts, as CreateCluster records one, so EksService handles the node's exit and
 * its readiness poller finalizes the cluster; the node is started through {@link EksClusterManager}, which runs a k3s
 * container whatever the EKS mock setting.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksNodeEarlyExitDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksNodeEarlyExitDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    @Inject
    EksService eksService;

    private Cluster cluster;

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available");
    }

    @AfterEach
    void tearDown() {
        if (cluster == null) {
            return;
        }
        try {
            eksService.deleteClusterForAccount(ACCOUNT, cluster.getName());
        } catch (Exception e) {
            LOG.warnv("Failed to delete the test cluster: {0}", e.getMessage());
        }
        try {
            eksClusterManager.stopCluster(cluster);
        } catch (Exception e) {
            LOG.warnv("Failed to stop the test cluster: {0}", e.getMessage());
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void aNodeKilledBeforeItsAddonsAreDeployedIsMadeAgainOnFreshDataAndItsClusterBecomesActive() {
        String first = startRecordedCluster("early-exit-");

        dockerClient.killContainerCmd(first).exec();

        String second = awaitNewRunningNode(first);
        assertFalse(exists(first), "the exited container is removed");
        await("cluster ACTIVE").atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(3))
                .until(() -> status() == ClusterStatus.ACTIVE);
        assertEquals(second, cluster.getContainerId(), "the node made again on fresh data is the cluster's node");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void aNodeKilledBeforeItsAddonsAreDeployedEveryTimeLeavesItsClusterFailed() {
        String node = startRecordedCluster("failing-exit-");
        for (int attempt = 0; attempt < EksClusterManager.MAX_NODE_RESTARTS; attempt++) {
            dockerClient.killContainerCmd(node).exec();
            node = awaitNewRunningNode(node);
        }

        dockerClient.killContainerCmd(node).exec();

        await("cluster FAILED").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                .until(() -> status() == ClusterStatus.FAILED);
    }

    /** Records a new cluster CREATING, as CreateCluster does, and starts its node: the node's container. */
    private String startRecordedCluster(String prefix) {
        cluster = EksTestNode.cluster(ACCOUNT, prefix + UUID.randomUUID().toString().substring(0, 8));
        cluster.setStatus(ClusterStatus.CREATING);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        eksClusterManager.startCluster(cluster);
        assertNotNull(cluster.getContainerId(), "the node must have a container");
        return cluster.getContainerId();
    }

    /** Waits until the cluster names a running node other than {@code previous}, and returns it. */
    private String awaitNewRunningNode(String previous) {
        await("node made again on fresh data").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofMillis(200))
                .until(() -> {
                    String current = cluster.getContainerId();
                    return current != null && !current.equals(previous) && running(current);
                });
        return cluster.getContainerId();
    }

    private ClusterStatus status() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> eksService.describeCluster(cluster.getName())).getStatus();
    }

    private boolean running(String containerId) {
        try {
            return Boolean.TRUE.equals(dockerClient.inspectContainerCmd(containerId).exec().getState().getRunning());
        } catch (NotFoundException gone) {
            return false;
        }
    }

    private boolean exists(String containerId) {
        try {
            dockerClient.inspectContainerCmd(containerId).exec();
            return true;
        } catch (NotFoundException gone) {
            return false;
        }
    }
}
