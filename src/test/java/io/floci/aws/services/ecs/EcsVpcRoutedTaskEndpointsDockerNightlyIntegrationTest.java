package io.floci.aws.services.ecs;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ecs.container.EcsCredentialsProxy;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An awsvpc task in an isolated subnet, with VPC routing, security-group enforcement and isolated
 * address spaces on, sees what a Fargate task sees from inside: an IPv6 link-local address on eth0,
 * its role credentials at 169.254.170.2, and the task metadata documents at both the v3 and v4 URIs.
 * A task without a role reads its metadata from 169.254.170.2 too, as on Fargate, and has no
 * credentials variable.
 *
 * <p>Skipped without a Linux Docker daemon, which security-group enforcement and VPC routing require.
 */
@QuarkusTest
@TestProfile(EcsVpcRoutedTaskEndpointsDockerNightlyIntegrationTest.VpcRoutedTaskProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsVpcRoutedTaskEndpointsDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EcsVpcRoutedTaskEndpointsDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "ecs-vpc-routed-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String NETWORK = NAMESPACE + "-it";
    private static final int CREDENTIALS_PORT = freePort();

    /**
     * What the task reports from inside its namespace. Credentials are reported only by status and
     * whether the document has an access key, so the log never carries a secret.
     */
    private static final String TASK_SCRIPT = """
            import json, os, time, urllib.error, urllib.request, uuid
            def reply_type(doc):
                return "object" if isinstance(doc, dict) else "other"
            def get(url):
                try:
                    reply = urllib.request.urlopen(url, timeout=5)
                    return reply.status, reply.read().decode()
                except urllib.error.HTTPError as e:
                    return e.code, ""
                except Exception as e:
                    return None, type(e).__name__ + ": " + str(e)
            try:
                with open("/proc/net/if_inet6") as f:
                    inet6 = f.read().splitlines()
            except OSError as e:
                inet6 = ["unreadable " + type(e).__name__]
            linklocal = [line for line in inet6 if line.startswith("fe80") and line.split()[-1] == "eth0"]
            print("IPV6_ETH0 " + ("fe80" if linklocal else "none") + " " + json.dumps(inet6), flush=True)
            def sysctl(interface):
                try:
                    with open("/proc/sys/net/ipv6/conf/" + interface + "/disable_ipv6") as f:
                        return f.read().strip()
                except OSError as e:
                    return type(e).__name__
            print("IPV6_DISABLED all=" + sysctl("all") + " default=" + sysctl("default") + " eth0=" + sysctl("eth0"),
                  flush=True)
            print("CREDENTIALS_VAR " + ("set" if "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI" in os.environ else "unset"),
                  flush=True)
            for name in ("ECS_CONTAINER_METADATA_URI", "ECS_CONTAINER_METADATA_URI_V4"):
                value = os.environ.get(name, "unset")
                print("URI " + name + " " + value.rsplit("/", 1)[0], flush=True)
            status, body = get("http://169.254.170.2" + os.environ.get("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "/unset"))
            print("CREDENTIALS " + str(status) + " " + str("AccessKeyId" in body), flush=True)
            status, body = get("http://169.254.170.2/v2/credentials/" + str(uuid.uuid4()))
            print("GUESSED_CREDENTIALS " + str(status) + " " + str("AccessKeyId" in body), flush=True)
            for name in ("ECS_CONTAINER_METADATA_URI", "ECS_CONTAINER_METADATA_URI_V4"):
                base = os.environ.get(name)
                if not base:
                    print("METADATA " + name + " unset", flush=True)
                    continue
                status, body = get(base + "/task")
                try:
                    doc = json.loads(body)
                    print("METADATA " + name + " " + str(status) + " " + str(reply_type(doc)) + " " + str(doc.get("Cluster")) + " "
                          + str(doc.get("TaskARN")) + " " + str(doc.get("Family")), flush=True)
                except ValueError:
                    print("METADATA " + name + " " + str(status) + " invalid " + json.dumps(body[:200]), flush=True)
            print("PROBES_DONE", flush=True)
            time.sleep(600)
            """;

    /** Real ECS and EC2 with the full native VPC stack and task-role credentials on. */
    public static final class VpcRoutedTaskProfile implements QuarkusTestProfile {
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
                    Map.entry("floci.services.ecs.docker-network", NETWORK),
                    Map.entry("floci.services.ecs.task-role-credentials.enabled", "true"),
                    Map.entry("floci.services.ecs.task-role-credentials.port", String.valueOf(CREDENTIALS_PORT)),
                    Map.entry("floci.docker.resource-namespace", NAMESPACE));
        }
    }

    @Inject
    EcsService ecsService;

    @Inject
    SecurityGroupFirewallManager firewallManager;

    @Inject
    VpcNetworkManager vpcNetworkManager;

    @Inject
    EcsCredentialsProxy credentialsProxy;

    @Inject
    DockerClient dockerClient;

    @TestHTTPResource
    URI endpoint;

    /** Read back rather than shared through a static: the profile can be loaded by another class loader. */
    @ConfigProperty(name = "floci.services.ecs.docker-network")
    String taskNetwork;

    private final Deque<Executable> cleanup = new ArrayDeque<>();

    @BeforeEach
    void requireLinuxDocker() {
        Assumptions.assumeTrue(firewallManager.enabled());
        DockerAvailability.assumeLinuxDocker(dockerClient);
    }

    @AfterEach
    void removeOwnedResources() {
        assertAll("VPC-routed task cleanup", cleanup);
    }

    @Test
    void isolatedTasksWithAndWithoutARoleSeeWhatAFargateTaskSees() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String networkId = dockerClient.createNetworkCmd().withName(taskNetwork).exec().getId();
        cleanup.addFirst(() -> {
            credentialsProxy.stopManagedContainers();
            try {
                dockerClient.removeNetworkCmd(networkId).exec();
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove test network {0}: {1}", taskNetwork, e.getMessage());
            }
        });

        Ec2Client ec2 = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT, "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        cleanup.addFirst(ec2::close);
        // No internet gateway, NAT or endpoint: the subnet's route table has only its local route.
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.86.0.0/16")).vpc().vpcId();
        cleanup.addFirst(() -> {
            ec2.deleteVpc(request -> request.vpcId(vpc));
            vpcNetworkManager.deleteVpcNetwork(ACCOUNT, REGION, vpc);
        });
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.86.1.0/24")
                .availabilityZone(REGION + "a")).subnet().subnetId();
        cleanup.addFirst(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        String group = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName("ecs-vpc-routed-" + suffix)
                .description("default egress only")).groupId();
        cleanup.addFirst(() -> ec2.deleteSecurityGroup(request -> request.groupId(group)));

        String roleName = "ecs-vpc-routed-role-" + suffix;
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateRole").formParam("RoleName", roleName)
                .formParam("AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":"
                        + "[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"ecs-tasks.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}]}")
                .post("/").then().statusCode(200);

        String cluster = "ecs-vpc-routed-" + suffix;
        ecsService.createCluster(cluster, REGION);
        AwsVpcConfiguration awsvpc = new AwsVpcConfiguration();
        awsvpc.setSubnets(List.of(subnet));
        awsvpc.setSecurityGroups(List.of(group));
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(awsvpc);

        Probes withRole = runProbes(cluster, "ecs-vpc-routed-" + suffix,
                "arn:aws:iam::" + ACCOUNT + ":role/" + roleName, network);
        Probes withoutRole = runProbes(cluster, "ecs-vpc-routed-norole-" + suffix, null, network);

        String logs = withRole.logs();
        assertAll("what the task with a role sees from inside its namespace",
                () -> assertTrue(logs.contains("IPV6_ETH0 fe80"),
                        "eth0 must carry an IPv6 link-local address, as a Fargate task's does:\n" + logs),
                () -> assertTrue(logs.contains("IPV6_DISABLED all=0 default=0 eth0=0"),
                        "IPv6 must be on for the namespace and for eth0:\n" + logs),
                () -> assertTrue(logs.contains("CREDENTIALS_VAR set"),
                        "a task with a role must get its credentials variable:\n" + logs),
                () -> assertTrue(logs.contains("CREDENTIALS 200 True"),
                        "the task must read its role credentials from 169.254.170.2:\n" + logs),
                () -> assertMetadataOnTheEndpointAddress(withRole));
        String bare = withoutRole.logs();
        assertAll("what the task without a role sees from inside its namespace",
                () -> assertTrue(bare.contains("IPV6_ETH0 fe80"),
                        "eth0 must carry an IPv6 link-local address without a role too:\n" + bare),
                () -> assertTrue(bare.contains("CREDENTIALS_VAR unset"),
                        "a task without a role must get no credentials variable, as on AWS:\n" + bare),
                () -> assertTrue(bare.contains("GUESSED_CREDENTIALS 404 False"),
                        "a credentials path the task was not given must answer 404, never another task's role:\n"
                                + bare),
                () -> assertMetadataOnTheEndpointAddress(withoutRole));
    }

    /** Both metadata URIs on 169.254.170.2, and both task documents a 200 JSON object naming the task. */
    private static void assertMetadataOnTheEndpointAddress(Probes probes) {
        String logs = probes.logs();
        String names = probes.clusterArn() + " " + probes.taskArn() + " " + probes.family();
        assertAll("task metadata of " + probes.family(),
                () -> assertTrue(logs.contains("URI ECS_CONTAINER_METADATA_URI http://169.254.170.2/v3\n"),
                        "the v3 URI must be on 169.254.170.2, as on Fargate:\n" + logs),
                () -> assertTrue(logs.contains("URI ECS_CONTAINER_METADATA_URI_V4 http://169.254.170.2/v4\n"),
                        "the v4 URI must be on 169.254.170.2, as on Fargate:\n" + logs),
                () -> assertTrue(logs.contains("METADATA ECS_CONTAINER_METADATA_URI 200 object " + names),
                        "the v3 task metadata document must be reachable and name the task:\n" + logs),
                () -> assertTrue(logs.contains("METADATA ECS_CONTAINER_METADATA_URI_V4 200 object " + names),
                        "the v4 task metadata document must be reachable and name the task:\n" + logs));
    }

    /** What one task printed, and the names its metadata must carry. */
    private record Probes(String logs, String clusterArn, String taskArn, String family) {
    }

    private Probes runProbes(String cluster, String family, String taskRoleArn, NetworkConfiguration network)
            throws Exception {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage(TestImages.PYTHON_ALPINE);
        app.setEntryPoint(List.of("python3", "-u", "-c"));
        app.setCommand(List.of(TASK_SCRIPT));
        TaskDefinition taskDef = ecsService.registerTaskDefinition(family, List.of(app), NetworkMode.awsvpc,
                null, null, taskRoleArn, null, null, REGION);
        String taskArn = ecsService.runTask(cluster, taskDef.getTaskDefinitionArn(), 1, LaunchType.FARGATE,
                null, null, List.of(), network, REGION).getFirst().getTaskArn();
        cleanup.addFirst(() -> {
            ecsService.stopTask(cluster, taskArn, "test teardown", REGION);
            ecsService.awaitPendingStop(taskArn);
        });
        EcsTask described = awaitLastStatus(
                () -> ecsService.describeTasks(cluster, List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofMinutes(3), "RUNNING", "STOPPED");
        assertEquals("RUNNING", described.getLastStatus(), "the task must start: " + described.getStoppedReason());
        String dockerId = described.getContainers().getFirst().getDockerId();

        String logs = await("the task's probes").atMost(Duration.ofSeconds(120))
                .pollInterval(Duration.ofMillis(500))
                .until(() -> logs(dockerId), output -> output.contains("PROBES_DONE"));
        LOG.infov("Probes of {0}:\n{1}", family, logs);
        return new Probes(logs, described.getClusterArn(), taskArn, family);
    }

    private String logs(String containerId) throws InterruptedException {
        StringBuilder out = new StringBuilder();
        dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true)
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        out.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }).awaitCompletion(10, TimeUnit.SECONDS);
        return out.toString();
    }

    private static int freePort() {
        try {
            return FreePorts.anyInterfacePort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
