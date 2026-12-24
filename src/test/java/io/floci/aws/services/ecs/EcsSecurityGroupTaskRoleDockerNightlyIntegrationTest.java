package io.floci.aws.services.ecs;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ecs.container.EcsCredentialsProxy;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.KeyValuePair;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A task under security-group enforcement reads its role credentials from 169.254.170.2 and calls STS
 * with them from inside its protected namespace, while its security group still drops a port it does
 * not allow. That port is the credentials server's own port on the Floci host, so the test also shows
 * that the endpoint's exception opens no path around the proxy.
 *
 * <p>Skipped without a Linux Docker daemon, which security-group enforcement requires.
 */
@QuarkusTest
@TestProfile(EcsSecurityGroupTaskRoleDockerNightlyIntegrationTest.ProtectedTaskRoleProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsSecurityGroupTaskRoleDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EcsSecurityGroupTaskRoleDockerNightlyIntegrationTest.class);
    private static final String REGION = "us-east-1";
    private static final String SUBNET = Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000");
    private static final String NETWORK = "floci-ecs-sg-task-role-it";
    private static final int CREDENTIALS_PORT = freePort();
    private static final String API_PORT = System.getProperty("floci.port", String.valueOf(freePort()));

    /** STS GetCallerIdentity signed with the vended credentials, using only the Python standard library. */
    private static final String TASK_SCRIPT = """
            import datetime, errno, hashlib, hmac, json, os, re, socket, time, urllib.parse, urllib.request
            uri = os.environ["AWS_CONTAINER_CREDENTIALS_RELATIVE_URI"]
            creds = json.loads(urllib.request.urlopen("http://169.254.170.2" + uri, timeout=10).read())
            print("CREDENTIALS " + creds["AccessKeyId"], flush=True)
            metadata = json.loads(urllib.request.urlopen("http://169.254.170.2/v2/metadata", timeout=10).read())
            print("METADATA V2 " + metadata["TaskARN"], flush=True)
            print("LOCALHOST", sorted({found[4][0] for found in socket.getaddrinfo("localhost", 80)}), flush=True)
            try:
                socket.create_connection(("169.254.169.254", 80), timeout=5)
                print("INSTANCE_METADATA open", flush=True)
            except OSError as e:
                print("INSTANCE_METADATA " + errno.errorcode.get(e.errno, "timeout"), flush=True)
            try:
                advertised = urllib.parse.urlparse(os.environ["AWS_ENDPOINT_URL"])
                endpoint = urllib.parse.urlparse("http://" + advertised.hostname + ":" + os.environ["FLOCI_TEST_PORT"])
                body = "Action=GetCallerIdentity&Version=2011-06-15"
                now = datetime.datetime.now(datetime.timezone.utc)
                amz_date, day = now.strftime("%Y%m%dT%H%M%SZ"), now.strftime("%Y%m%d")
                region = os.environ.get("AWS_REGION", "us-east-1")
                headers = {"content-type": "application/x-www-form-urlencoded; charset=utf-8",
                           "host": endpoint.netloc, "x-amz-date": amz_date, "x-amz-security-token": creds["Token"]}
                signed = ";".join(sorted(headers))
                canonical = "\\n".join(["POST", "/", "", "".join(k + ":" + headers[k] + "\\n" for k in sorted(headers)),
                                        signed, hashlib.sha256(body.encode()).hexdigest()])
                scope = day + "/" + region + "/sts/aws4_request"
                to_sign = "\\n".join(["AWS4-HMAC-SHA256", amz_date, scope, hashlib.sha256(canonical.encode()).hexdigest()])
                key = ("AWS4" + creds["SecretAccessKey"]).encode()
                for part in (day, region, "sts", "aws4_request"):
                    key = hmac.new(key, part.encode(), hashlib.sha256).digest()
                signature = hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()
                headers["authorization"] = ("AWS4-HMAC-SHA256 Credential=" + creds["AccessKeyId"] + "/" + scope
                                            + ", SignedHeaders=" + signed + ", Signature=" + signature)
                request = urllib.request.Request(endpoint.geturl().rstrip("/") + "/", data=body.encode(),
                                                 headers=headers, method="POST")
                reply = urllib.request.urlopen(request, timeout=10).read().decode()
                print("IDENTITY " + re.search("<Arn>([^<]+)</Arn>", reply).group(1), flush=True)
            except OSError as e:
                print("IDENTITY unreachable " + type(e).__name__, flush=True)
            endpoint = urllib.parse.urlparse("http://" + urllib.parse.urlparse(os.environ["AWS_ENDPOINT_URL"]).hostname + ":" + os.environ["FLOCI_TEST_PORT"])
            probe = socket.socket()
            probe.settimeout(3)
            try:
                probe.connect((endpoint.hostname, int(os.environ["DENIED_PORT"])))
                print("DENIED_PORT open", flush=True)
            except OSError as e:
                print("DENIED_PORT blocked " + type(e).__name__, flush=True)
            time.sleep(600)
            """;

    /**
     * Real containers, task-role credentials on, and a user-defined network for the proxy. Security-group
     * enforcement is already on in the test configuration.
     */
    public static class ProtectedTaskRoleProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.ofEntries(Map.entry("floci.services.ecs.mock", "false"),
                    Map.entry("floci.services.ecs.docker-network", NETWORK),
                    Map.entry("floci.services.ecs.task-role-credentials.enabled", "true"),
                    Map.entry("floci.services.ecs.task-role-credentials.port", String.valueOf(CREDENTIALS_PORT)),
                    Map.entry("floci.services.ecs.task-role-credentials.proxied-port", String.valueOf(freePort())),
                    Map.entry("floci.port", API_PORT),
                    Map.entry("quarkus.http.port", API_PORT),
                    Map.entry("quarkus.http.test-port", API_PORT),
                    Map.entry("quarkus.http.host", "127.0.0.1"),
                    Map.entry("quarkus.http.test-host", "localhost"),
                    Map.entry("floci.docker.resource-namespace", "ecs-sg-task-role-it"));
        }
    }

    @Inject
    EcsService ecsService;

    @Inject
    Ec2Service ec2Service;

    @Inject
    SecurityGroupFirewallManager firewallManager;

    @Inject
    EcsCredentialsProxy credentialsProxy;

    @Inject
    DockerClient dockerClient;

    @ConfigProperty(name = "floci.port")
    int apiPort;

    @BeforeEach
    void requireLinuxDockerWithEnforcement() {
        Assumptions.assumeTrue(firewallManager.enabled() || !enforced());
        DockerAvailability.assumeLinuxDocker(dockerClient);
    }

    @Test
    void aProtectedTaskRunsAsItsRoleWhileItsGroupStillDropsOtherPorts() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String networkId = ensureNetwork();
        String cluster = "ecs-protected-" + suffix;
        String taskArn = null;
        try {
            String roleName = "ecs-protected-task-role-" + suffix;
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "CreateRole").formParam("RoleName", roleName)
                    .formParam("AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":"
                            + "[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"ecs-tasks.amazonaws.com\"},"
                            + "\"Action\":\"sts:AssumeRole\"}]}")
                    .post("/").then().statusCode(200);

            // Egress to Floci's API only: the credentials server's port stays closed to the task.
            String vpcId = ec2Service.describeSubnets(REGION, List.of(SUBNET), Map.of()).getFirst().getVpcId();
            prepareVpc(vpcId);
            SecurityGroup group = ec2Service.createSecurityGroup(REGION, "ecs-protected-" + suffix,
                    "egress to the Floci API only", vpcId);
            ec2Service.revokeSecurityGroupEgress(REGION, group.getGroupId(), List.of(permission("-1", null)));
            ec2Service.authorizeSecurityGroupEgress(REGION, group.getGroupId(),
                    List.of(permission("tcp", apiPort)));

            ecsService.createCluster(cluster, REGION);
            ContainerDefinition app = new ContainerDefinition();
            app.setName("app");
            app.setImage(TestImages.PYTHON_ALPINE);
            app.setEntryPoint(List.of("python3", "-u", "-c"));
            app.setCommand(List.of(TASK_SCRIPT));
            // Guests call the managed API proxy; the Quarkus test listener is loopback-only.
            app.setEnvironment(List.of(
                    new KeyValuePair("FLOCI_TEST_PORT", String.valueOf(apiPort)),
                    new KeyValuePair("DENIED_PORT", String.valueOf(CREDENTIALS_PORT))));
            TaskDefinition taskDef = ecsService.registerTaskDefinition("ecs-protected-" + suffix, List.of(app),
                    NetworkMode.awsvpc, null, null, "arn:aws:iam::000000000000:role/" + roleName, null, null,
                    REGION);

            taskArn = ecsService.runTask(cluster, taskDef.getTaskDefinitionArn(), 1, LaunchType.FARGATE,
                    null, null, List.of(), awsvpcNetwork(group.getGroupId()), REGION).getFirst().getTaskArn();
            String launched = taskArn;
            EcsTask described = awaitLastStatus(
                    () -> ecsService.describeTasks(cluster, List.of(launched), REGION).getFirst(),
                    EcsTask::getLastStatus, Duration.ofMinutes(2), "RUNNING", "STOPPED");
            assertEquals("RUNNING", described.getLastStatus(), "the task must start: " + described.getStoppedReason());
            String dockerId = described.getContainers().getFirst().getDockerId();
            String helper = dockerClient.inspectContainerCmd(dockerId).exec().getHostConfig().getNetworkMode()
                    .substring("container:".length());

            String logs = await("the task's probe of the denied port").atMost(Duration.ofSeconds(90))
                    .pollInterval(Duration.ofMillis(500))
                    .until(() -> logs(dockerId), output -> output.contains("DENIED_PORT "));
            assertTrue(logs.contains("CREDENTIALS ASIA"), logs);
            assertTrue(logs.contains("METADATA V2 " + taskArn), logs);
            assertTrue(logs.contains("LOCALHOST ['127.0.0.1']"), logs);
            if (enforced()) {
                // What Linux answers at once where a route is a blackhole.
                assertTrue(logs.contains("INSTANCE_METADATA EINVAL"), logs);
                assertTrue(logs.contains("DENIED_PORT blocked"), logs);
            }
            if (guestReachesApi()) {
                assertTrue(logs.contains("IDENTITY arn:aws:sts::000000000000:assumed-role/" + roleName + "/"), logs);
            }

            ecsService.stopTask(cluster, taskArn, "protected task role test", REGION);
            awaitStopped(cluster, taskArn);
            taskArn = null;
            assertThrows(NotFoundException.class, () -> dockerClient.inspectContainerCmd(helper).exec(),
                    "a stopped task's protected helper, which held its link-local address, must be removed");
        } finally {
            if (taskArn != null) {
                ecsService.stopTask(cluster, taskArn, "test teardown", REGION);
                awaitStopped(cluster, taskArn);
            }
            credentialsProxy.stopManagedContainers();
            try {
                dockerClient.removeNetworkCmd(networkId).exec();
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove test network {0}: {1}", NETWORK, e.getMessage());
            }
        }
    }

    private void awaitStopped(String cluster, String taskArn) {
        awaitLastStatus(() -> ecsService.describeTasks(cluster, List.of(taskArn), REGION).getFirst(),
                task -> {
                    synchronized (task) {
                        return task.getLastStatus();
                    }
                }, Duration.ofMinutes(2), "STOPPED");
    }

    /** Adds to the task's VPC, before the task runs, what a variant of this test runs the task alongside. */
    void prepareVpc(String vpcId) {
    }

    /** The Ec2 service the variants prepare the VPC through. */
    Ec2Service ec2() {
        return ec2Service;
    }

    /** Whether security groups are enforced, so that the task's namespace is a protected one. */
    boolean enforced() {
        return true;
    }

    /** Whether a guest can call Floci's API at all; not from an internal network when Floci runs on the host. */
    boolean guestReachesApi() {
        return true;
    }

    /** Whether the Docker network the task runs on is created {@code --internal}, as a fleet's run network is. */
    boolean internalNetwork() {
        return false;
    }

    private String ensureNetwork() {
        List<Network> existing = dockerClient.listNetworksCmd().withNameFilter(NETWORK).exec().stream()
                .filter(network -> NETWORK.equals(network.getName())).toList();
        return existing.isEmpty()
                ? createNetwork()
                : existing.getFirst().getId();
    }

    private String createNetwork() {
        CreateNetworkCmd create = dockerClient.createNetworkCmd().withName(NETWORK).withInternal(internalNetwork());
        String subnet = networkSubnet();
        if (subnet != null) {
            create.withIpam(new Network.Ipam().withConfig(new Network.Ipam.Config().withSubnet(subnet)
                    .withGateway(subnet.substring(0, subnet.lastIndexOf('.')) + ".1")));
        }
        return create.exec().getId();
    }

    /** The subnet to give the network, or null for Docker's pick. */
    String networkSubnet() {
        return null;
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

    private static NetworkConfiguration awsvpcNetwork(String groupId) {
        AwsVpcConfiguration awsvpc = new AwsVpcConfiguration();
        awsvpc.setSubnets(List.of(SUBNET));
        awsvpc.setSecurityGroups(List.of(groupId));
        NetworkConfiguration networkConfiguration = new NetworkConfiguration();
        networkConfiguration.setAwsvpcConfiguration(awsvpc);
        return networkConfiguration;
    }

    private static IpPermission permission(String protocol, Integer port) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(protocol);
        if (port != null) {
            permission.setFromPort(port);
            permission.setToPort(port);
        }
        IpRange anywhere = new IpRange();
        anywhere.setCidrIp("0.0.0.0/0");
        permission.getIpRanges().add(anywhere);
        return permission;
    }

    private static int freePort() {
        try {
            return FreePorts.anyInterfacePort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
