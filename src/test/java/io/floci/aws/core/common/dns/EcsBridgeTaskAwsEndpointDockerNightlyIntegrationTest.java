package io.floci.aws.core.common.dns;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doReturn;

/**
 * With VPC routing's public AWS API on, a bridge-mode task on a container instance calls an AWS service in another
 * Region. It resolves names as its instance does, in that instance's VPC, but sits on Floci's Docker network, which has
 * no route to the address the instance itself reaches the service at. It used to be answered that address all the same.
 *
 * <p>Skipped without a Linux Docker daemon, which security-group enforcement and VPC routing require.
 */
@QuarkusTest
@TestProfile(EcsBridgeTaskAwsEndpointDockerNightlyIntegrationTest.RoutedApiProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsBridgeTaskAwsEndpointDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String SERVICE_NAME = "sts.us-west-2.amazonaws.com";
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String NAMESPACE = "ecs-bridge-api-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String API_PORT = System.getProperty("floci.port", String.valueOf(freePort()));

    /** The full native VPC stack, and the API on a port its guests reach through Floci's proxy on the Docker bridge. */
    public static final class RoutedApiProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.ofEntries(
                    Map.entry("floci.services.ecs.mock", "false"),
                    Map.entry("floci.services.ec2.mock", "false"),
                    Map.entry("floci.services.ec2.vpc-networks.enabled", "true"),
                    Map.entry("floci.services.ec2.vpc-networks.isolate-address-spaces", "true"),
                    Map.entry("floci.services.ec2.aws-faithful-private-ip", "true"),
                    Map.entry("floci.network.security-group-enforcement.enabled", "true"),
                    Map.entry("floci.network.vpc-routing.enabled", "true"),
                    Map.entry("floci.network.vpc-routing.public-aws-api", "true"),
                    Map.entry("floci.dns.spoof-aws-endpoints", "true"),
                    // A Floci that runs on the host learns which names it answers when it opens a DNS listener of
                    // its own, and tests keep the one on the Docker bridge closed.
                    Map.entry("floci.dns.host-port", String.valueOf(freePort())),
                    Map.entry("floci.services.ecs.docker-network", NAMESPACE + "-it"),
                    Map.entry("floci.docker.resource-namespace", NAMESPACE),
                    Map.entry("floci.port", API_PORT),
                    Map.entry("quarkus.http.port", API_PORT),
                    Map.entry("quarkus.http.test-port", API_PORT),
                    Map.entry("quarkus.http.host", "127.0.0.1"),
                    Map.entry("quarkus.http.test-host", "localhost"));
        }
    }

    @Inject
    EcsService ecs;
    @Inject
    EcsContainerManager containers;
    @InjectSpy
    Ec2Service ec2;
    @Inject
    VpcNetworkManager vpcNetworks;
    @Inject
    SecurityGroupFirewallManager firewall;
    @Inject
    EmbeddedDnsServer dns;
    @Inject
    DockerBridgeAddress bridge;
    @Inject
    DockerClient docker;
    @Inject
    Vertx vertx;

    @ConfigProperty(name = "floci.default-account-id")
    String account;
    @ConfigProperty(name = "floci.services.ecs.docker-network")
    String taskNetwork;
    @ConfigProperty(name = "floci.port")
    int apiPort;

    private final Deque<Executable> cleanup = new ArrayDeque<>();

    @AfterEach
    void removeOwnedResources() {
        assertAll("bridge task cleanup", cleanup);
    }

    @Test
    void aBridgeTaskReachesAnAwsServiceItsContainerInstanceReachesThroughTheVpc() throws Exception {
        assumeTrue(firewall.enabled());
        DockerAvailability.assumeLinuxDocker(docker);
        String floci = bridge.resolve().orElse(null);
        assumeTrue(floci != null, "A local Docker bridge is required");
        String networkId = docker.createNetworkCmd().withName(taskNetwork).exec().getId();
        cleanup.addFirst(() -> docker.removeNetworkCmd(networkId).exec());
        DatagramSocket socket = dns.bind(vertx, floci, 0, false).toCompletionStage()
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
        cleanup.addFirst(() -> socket.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS));
        int dnsPort = socket.localAddress().port();

        recordContainerInstance();
        EcsTask task = runBridgeTask();
        String container = task.getContainers().getFirst().getDockerId();
        List<String> addresses = docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().values()
                .stream().map(ContainerNetwork::getIpAddress).toList();
        assertTrue(addresses.stream().anyMatch(address -> containers.vpcForClient(address).isPresent()),
                "the task's names are its container instance's VPC's, or the test shows nothing");

        DnsTestQuery.assertAddress(DnsTestQuery.queryGuest(docker, container, SERVICE_NAME, floci, dnsPort), floci,
                SERVICE_NAME);
        ContainerExec.Result answer = ContainerExec.run(docker, container, new String[] {"python", "-c",
                "import sys, urllib.request; answer = urllib.request.urlopen(urllib.request.Request("
                        + "'http://' + sys.argv[1] + '/', b'Action=GetCallerIdentity&Version=2011-06-15', "
                        + "{'Host': sys.argv[2]}), timeout=10); "
                        + "print(answer.status, b'GetCallerIdentityResult' in answer.read())",
                floci + ":" + apiPort, SERVICE_NAME}, 20);
        assertEquals("200 True", answer.stdout().trim(), answer.summary());
    }

    /** Only the VPC of a running instance counts here, so none is started. */
    private void recordContainerInstance() {
        String vpc = ec2.createVpc(REGION, "10.88.0.0/16", false).getVpcId();
        cleanup.addFirst(() -> {
            ec2.deleteVpc(REGION, vpc);
            vpcNetworks.deleteVpcNetwork(account, REGION, vpc);
        });
        Instance instance = new Instance();
        instance.setInstanceId(INSTANCE);
        instance.setOwnerId(account);
        instance.setRegion(REGION);
        instance.setVpcId(vpc);
        instance.setState(InstanceState.running());
        doReturn(Optional.of(instance)).when(ec2).findInstanceForAccount(account, REGION, INSTANCE);
    }

    private EcsTask runBridgeTask() throws Exception {
        String cluster = NAMESPACE;
        ecs.createCluster(cluster, REGION);
        ecs.registerContainerInstance(cluster, "{\"instanceId\":\"" + INSTANCE + "\",\"availabilityZone\":\""
                + REGION + "a\",\"instanceType\":\"t3.micro\"}", null, REGION);
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage(TestImages.PYTHON_ALPINE);
        app.setCommand(List.of("sleep", "600"));
        ecs.registerTaskDefinition(cluster, List.of(app), NetworkMode.bridge, null, null, null, null, null, REGION);
        String taskArn = ecs.runTask(cluster, cluster, 1, LaunchType.EC2, null, null, List.of(), null, REGION)
                .getFirst().getTaskArn();
        cleanup.addFirst(() -> {
            ecs.stopTask(cluster, taskArn, "test teardown", REGION);
            awaitLastStatus(() -> ecs.describeTasks(cluster, List.of(taskArn), REGION).getFirst(),
                    EcsTask::getLastStatus, Duration.ofSeconds(60), "STOPPED");
        });
        EcsTask task = awaitLastStatus(() -> ecs.describeTasks(cluster, List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofMinutes(2), "RUNNING", "STOPPED");
        assertEquals("RUNNING", task.getLastStatus(), task.getStoppedReason());
        return task;
    }

    private static int freePort() {
        try {
            return FreePorts.anyInterfacePort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
