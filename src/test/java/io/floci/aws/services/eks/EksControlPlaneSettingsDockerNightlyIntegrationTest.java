package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.KubeApiServerConfig;
import io.floci.aws.services.eks.model.KubeApiServerConfig.ServiceNodePortRange;
import io.floci.aws.services.eks.model.KubeControllerManagerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig.ResourceWeight;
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
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A real k3s node starts with a cluster's Kubernetes control plane settings, schedules pods and uses the ports. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksControlPlaneSettingsDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksControlPlaneSettingsDockerNightlyIntegrationTest.class);

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    private Cluster cluster;

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available");
    }

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            try {
                eksClusterManager.stopCluster(cluster);
            } catch (RuntimeException e) {
                LOG.warnv("Failed to stop test cluster: {0}", e.getMessage());
            }
        }
    }

    // Catches: a server argument or a scheduler file k3s does not accept, which ends it or leaves pods unscheduled.
    @Test
    void theNodeStartsWithTheSettingsAndSchedulesPods() {
        cluster = EksTestNode.cluster("000000000000", "cp-dock-" + UUID.randomUUID().toString().substring(0, 8));
        cluster.setKubeApiServerConfig(new KubeApiServerConfig("10m", new ServiceNodePortRange(20000, 20050)));
        cluster.setKubeSchedulerConfig(KubeSchedulerConfig.scoring("MostAllocated",
                List.of(new ResourceWeight("cpu", 5), new ResourceWeight("memory", 1))));
        cluster.setKubeControllerManagerConfig(KubeControllerManagerConfig.settings("10s", 10000));
        EksTestNode node = EksTestNode.start(dockerClient, eksClusterManager, cluster, Duration.ofSeconds(60));

        await("CoreDNS scheduled and rolled out").atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(2))
                .until(() -> node.kubectl("rollout", "status", "deployment/coredns", "-n", "kube-system",
                        "--timeout=10s").exitCode() == 0);

        ContainerExec.Result created = node.kubectl("create", "service", "nodeport", "probe", "--tcp=80:80");
        assertEquals(0, created.exitCode(), created.summary());
        int port = Integer.parseInt(node.kubectlOutput("get", "service", "probe", "-o",
                "jsonpath={.spec.ports[0].nodePort}"));
        assertTrue(port >= 20000 && port <= 20050, "node port " + port);
        ContainerExec.Result outside = node.kubectl("create", "service", "nodeport", "outside", "--tcp=80:80",
                "--node-port=30080");
        assertEquals(1, outside.exitCode(), outside.summary());
    }
}
