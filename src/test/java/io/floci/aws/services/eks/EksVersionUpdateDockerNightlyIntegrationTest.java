package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateClusterVersionRequest;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksPodIdentityProfile;
import io.floci.aws.testing.EksTestNode;
import io.floci.core.storage.StorageJson;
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
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UpdateClusterVersion on a real k3s node: the API server answers with the new version, and the objects made on the
 * old one are still there. A rollback afterwards changes the version the cluster reports and leaves the node. A cluster
 * whose new node failed is tried again when Floci starts, on the new version, and has the same objects.
 */
@QuarkusTest
@TestProfile(EksPodIdentityProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksVersionUpdateDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksVersionUpdateDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    @Inject
    EksService eksService;

    @Inject
    EksAddonService addons;

    private Cluster cluster;

    @BeforeEach
    void requireDocker() {
        boolean available = DockerAvailability.answers(dockerClient);
        if (!available) {
            LOG.warn("Docker is not available; skipping EksVersionUpdateDockerNightlyIntegrationTest");
        }
        Assumptions.assumeTrue(available, "Docker must be available for the version update test");
    }

    @AfterEach
    void tearDown() {
        EksTestNode.delete(eksService::deleteClusterForAccount, eksClusterManager, cluster);
    }

    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void theClusterRunsTheNextVersionWithItsObjectsAndKeepsItAfterARollback() {
        EksTestNode node = startOnTheOldVersionWithAnObject();
        String oldContainer = cluster.getContainerId();

        Update started = eksService.updateClusterVersion(cluster.getName(),
                new UpdateClusterVersionRequest("1.36", null, null, null));

        assertEquals("InProgress", started.status());
        assertEquals(ClusterStatus.UPDATING, cluster.getStatus());
        assertTheUpdateEndsWithTheObjectOnTheNewVersion(node, started);
        assertNotEquals(oldContainer, cluster.getContainerId());

        String newContainer = cluster.getContainerId();
        Update back = eksService.updateClusterVersion(cluster.getName(),
                new UpdateClusterVersionRequest("1.35", null, null, null));

        assertEquals("Successful", addons.describeUpdate(cluster, back.id(), null, null).status());
        assertEquals("1.35", cluster.getVersion());
        assertEquals("1.36", cluster.runningVersion());
        assertEquals(newContainer, cluster.getContainerId());
        assertTrue(serverVersion(node).startsWith("v1.36."), serverVersion(node));
        assertEquals("1.35", node.kubectlOutput("get", "configmap", "kept", "-o", "jsonpath={.data.made-on}"));
    }

    /**
     * The new node is killed as often as Floci starts it again, so the update fails once its k3s had the data volume.
     * Floci's next start knows only the stored record and finds the data volume, as after a stop that removed the
     * node's container.
     */
    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void aClusterWhoseNewNodeFailedRunsTheNextVersionWithItsObjectsAfterFlociStartsAgain() {
        startOnTheOldVersionWithAnObject();
        Update update = eksService.updateClusterVersion(cluster.getName(),
                new UpdateClusterVersionRequest("1.36", null, null, null));
        await("node of the new version started").atMost(Duration.ofMinutes(5)).pollInterval(Duration.ofMillis(500))
                .until(() -> cluster.isFinalizePending() || cluster.getStatus() != ClusterStatus.UPDATING);
        assertEquals(ClusterStatus.UPDATING, cluster.getStatus());
        await("version update failed").atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2))
                .until(() -> {
                    killIfRunning(cluster.getContainerId());
                    return cluster.getStatus() != ClusterStatus.UPDATING;
                });
        assertEquals(ClusterStatus.FAILED, cluster.getStatus());
        assertEquals("Failed", addons.describeUpdate(cluster, update.id(), null, null).status());
        assertEquals("1.35", cluster.getVersion());
        assertEquals("1.36", cluster.runningVersion());

        dockerClient.removeContainerCmd(cluster.getContainerId()).withForce(true).exec();
        ObjectMapper stores = StorageJson.mapper();
        cluster = stores.readValue(stores.writeValueAsString(cluster), Cluster.class);
        cluster.setAccountId(ACCOUNT);
        assertNull(cluster.getContainerId());
        // Without a container it only forgets the node, its restarts included, as the end of Floci does.
        eksClusterManager.stopCluster(cluster);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        eksService.restorePersistedClusters();

        assertTheUpdateEndsWithTheObjectOnTheNewVersion(EksTestNode.of(dockerClient, eksClusterManager, cluster),
                update);
        assertEquals(List.of(), cluster.getHealth().issues());
    }

    private EksTestNode startOnTheOldVersionWithAnObject() {
        cluster = EksTestNode.cluster(ACCOUNT, "version-" + UUID.randomUUID().toString().substring(0, 8));
        cluster.setVersion("1.35");
        cluster.setExplicitVersion(true);
        cluster.setPlatformVersion("eks.1");
        EksTestNode node = EksTestNode.start(dockerClient, eksClusterManager, cluster, Duration.ofSeconds(120));
        cluster.setStatus(ClusterStatus.ACTIVE);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        assertTrue(serverVersion(node).startsWith("v1.35."), serverVersion(node));
        node.kubectlOutput("create", "configmap", "kept", "--from-literal=made-on=1.35");
        return node;
    }

    private void assertTheUpdateEndsWithTheObjectOnTheNewVersion(EksTestNode node, Update update) {
        await("version update finished").atMost(Duration.ofMinutes(8)).pollInterval(Duration.ofSeconds(2))
                .until(() -> !"InProgress".equals(addons.describeUpdate(cluster, update.id(), null, null).status()));
        assertEquals("Successful", addons.describeUpdate(cluster, update.id(), null, null).status());
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
        assertEquals("1.36", cluster.getVersion());
        assertEquals("1.36", cluster.runningVersion());
        assertTrue(serverVersion(node).startsWith("v1.36."), serverVersion(node));
        assertEquals("1.35", node.kubectlOutput("get", "configmap", "kept", "-o", "jsonpath={.data.made-on}"));
    }

    private void killIfRunning(String containerId) {
        try {
            if (Boolean.TRUE.equals(dockerClient.inspectContainerCmd(containerId).exec().getState().getRunning())) {
                dockerClient.killContainerCmd(containerId).exec();
            }
        } catch (ConflictException | NotFoundException exited) {
            LOG.debugv("The node was not running any more: {0}", exited.getMessage());
        }
    }

    private static String serverVersion(EksTestNode node) {
        return node.kubectlOutput("get", "--raw", "/version")
                .replaceAll("(?s).*\"gitVersion\":\\s*\"([^\"]+)\".*", "$1");
    }
}
