package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestDockerClients;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerExec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.VpcEndpoint;
import software.amazon.awssdk.services.ec2.model.VpcEndpointType;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.Task;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A task in a subnet without a way out of its VPC calls STS through an Interface endpoint and S3 through a Gateway
 * endpoint, with security groups enforced and Floci in a container of its own with the Docker socket, as a user's
 * Docker setup runs it. The rules of both sides decide, each for itself.
 *
 * <p>A nightly check: it runs the image {@code nightly.checks.floci-image} names, which the nightly workflow builds
 * from the pull request's own code.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class VpcEndpointsFlociContainerNightlyIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final Region REGION = Region.US_EAST_1;
    private static final String VPC_CIDR = "10.90.0.0/16";
    private static final int FLOCI_PORT = 4566;
    private static final String STS = "sts.us-east-1.amazonaws.com";
    private static final String S3 = "s3.us-east-1.amazonaws.com";
    /** curl's exit code for a connection that nobody answers. */
    private static final long UNANSWERED = 28;

    private final List<Runnable> cleanup = new ArrayList<>();
    /** Floci's resource namespace, which every container and network it makes is named with. */
    private final String namespace = "endpoints-" + UUID.randomUUID().toString().substring(0, 8);
    private DockerClient docker;
    private String floci;
    private URI endpoint;

    @BeforeEach
    @Timeout(value = 4, unit = TimeUnit.MINUTES)
    void startFloci() throws InterruptedException, IOException {
        String image = System.getProperty("nightly.checks.floci-image");
        assertNotNull(image, "the nightly check needs -Dnightly.checks.floci-image naming the Floci image to run");
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        docker = TestDockerClients.local();
        cleanup.add(this::closeDocker);
        String network = "floci-nightly-" + namespace;
        docker.createNetworkCmd().withName(network).withDriver("bridge").exec();
        cleanup.add(this::removeLeftovers);
        int port = FreePorts.loopbackIpv4Port();
        ExposedPort flociPort = ExposedPort.tcp(FLOCI_PORT);
        URI daemon = DefaultDockerClientConfig.createDefaultConfigBuilder().build().getDockerHost();
        String socket = "unix".equals(daemon.getScheme()) ? daemon.getPath() : "/var/run/docker.sock";
        floci = docker.createContainerCmd(image).withName("floci-nightly-container-" + namespace)
                .withEnv("FLOCI_DOCKER_RESOURCE_NAMESPACE=" + namespace, "FLOCI_DOCKER_NETWORK=" + network,
                        "FLOCI_TLS_ENABLED=true", "FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true",
                        "FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP=true",
                        "FLOCI_SERVICES_EC2_VPC_NETWORKS_ISOLATE_ADDRESS_SPACES=true",
                        "FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true",
                        "FLOCI_NETWORK_VPC_ROUTING_ENABLED=true", "FLOCI_NETWORK_VPC_ROUTING_PUBLIC_AWS_API=true")
                .withExposedPorts(flociPort)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network)
                        .withBinds(new Bind(socket, new Volume("/var/run/docker.sock")))
                        .withPortBindings(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", port), flociPort)))
                .exec().getId();
        cleanup.add(this::stopFloci);
        docker.startContainerCmd(floci).exec();
        endpoint = URI.create("http://127.0.0.1:" + port);
        HttpClient http = HttpClient.newHttpClient();
        await("Floci's container to answer its health check").atMost(Duration.ofMinutes(3))
                .pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                .until(() -> http.send(HttpRequest.newBuilder(endpoint.resolve("/_floci/health")).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
    }

    @AfterEach
    void tearDown() {
        List<Executable> actions = new ArrayList<>();
        cleanup.reversed().forEach(action -> actions.add(action::run));
        assertAll("cleanup", actions);
    }

    @Test
    void theRulesOfTheCallerAndOfTheEndpointBothDecide() {
        Ec2Client ec2 = client(Ec2Client.builder());
        String vpc = ec2.createVpc(r -> r.cidrBlock(VPC_CIDR)).vpc().vpcId();
        ec2.modifyVpcAttribute(r -> r.vpcId(vpc).enableDnsSupport(v -> v.value(true)));
        ec2.modifyVpcAttribute(r -> r.vpcId(vpc).enableDnsHostnames(v -> v.value(true)));
        String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.90.1.0/24")).subnet().subnetId();
        String endpointGroup = group(ec2, vpc, "endpoint");
        String sts = ec2.createVpcEndpoint(r -> r.vpcId(vpc).vpcEndpointType(VpcEndpointType.INTERFACE)
                .serviceName("com.amazonaws.us-east-1.sts").subnetIds(subnet).securityGroupIds(endpointGroup)
                .privateDnsEnabled(true)).vpcEndpoint().vpcEndpointId();
        String table = ec2.describeRouteTables(r -> r.filters(f -> f.name("vpc-id").values(vpc))).routeTables()
                .getFirst().routeTableId();
        ec2.createVpcEndpoint(r -> r.vpcId(vpc).vpcEndpointType(VpcEndpointType.GATEWAY)
                .serviceName("com.amazonaws.us-east-1.s3").routeTableIds(table));
        String callerGroup = group(ec2, vpc, "caller");
        String caller = caller(subnet, callerGroup);
        await("the endpoint").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                .until(() -> "available".equals(endpoint(ec2, sts).stateAsString()));
        String address = ec2.describeNetworkInterfaces(r -> r.networkInterfaceIds(
                endpoint(ec2, sts).networkInterfaceIds())).networkInterfaces().getFirst().privateIpAddress();

        ContainerExec.Result resolved = ContainerExec.run(docker, caller,
                new String[]{"getent", "ahostsv4", STS}, 20).throwIfTimedOut(caller);
        assertTrue(resolved.stdout().startsWith(address + " "), STS + ": " + resolved.stdout() + resolved.summary());
        assertUnanswered(caller, "https://" + STS, "the endpoint's group admits nobody");
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(endpointGroup).ipPermissions(fromGroup(callerGroup)));
        assertAnswered(caller, "https://" + STS, address);
        assertUnanswered(caller, "http://" + STS, "the endpoint's group admits port 443 alone");
        assertAnswered(caller, "https://" + S3, "192.0.2.3");

        List<IpPermission> everything = ec2.describeSecurityGroups(r -> r.groupIds(callerGroup)).securityGroups()
                .getFirst().ipPermissionsEgress();
        ec2.revokeSecurityGroupEgress(r -> r.groupId(callerGroup).ipPermissions(everything));
        assertUnanswered(caller, "https://" + STS, "the caller's group lets nothing out");
        assertUnanswered(caller, "https://" + S3, "the caller's group lets nothing out");
        ec2.authorizeSecurityGroupEgress(r -> r.groupId(callerGroup).ipPermissions(fromGroup(endpointGroup)));
        assertAnswered(caller, "https://" + STS, address);
        String s3 = ec2.describePrefixLists(r -> r.filters(f -> f.name("prefix-list-name")
                .values("com.amazonaws.us-east-1.s3"))).prefixLists().getFirst().prefixListId();
        ec2.authorizeSecurityGroupEgress(r -> r.groupId(callerGroup).ipPermissions(p -> p.ipProtocol("tcp")
                .fromPort(443).toPort(443).prefixListIds(l -> l.prefixListId(s3))));
        assertAnswered(caller, "https://" + S3, "192.0.2.3");

        ec2.revokeSecurityGroupIngress(r -> r.groupId(endpointGroup).ipPermissions(fromGroup(callerGroup)));
        assertUnanswered(caller, "https://" + STS, "the endpoint's group admits nobody any more");
    }

    private void assertAnswered(String caller, String url, String address) {
        ContainerExec.Result response = get(caller, url);
        assertEquals(0, response.exitCode(), url + ": " + response.summary());
        assertEquals(address, response.stdout(), url);
    }

    private void assertUnanswered(String caller, String url, String reason) {
        ContainerExec.Result response = get(caller, url);
        assertEquals(UNANSWERED, response.exitCode(), reason + ", but " + url + ": " + response.summary());
    }

    /** The address that answered. Any answer of the service will do, and its certificate is another test's subject. */
    private ContainerExec.Result get(String caller, String url) {
        return ContainerExec.run(docker, caller, new String[]{"curl", "--silent", "--insecure", "--max-time", "5",
                "--output", "/dev/null", "--write-out", "%{remote_ip}", url}, 20).throwIfTimedOut(caller);
    }

    private static VpcEndpoint endpoint(Ec2Client ec2, String id) {
        return ec2.describeVpcEndpoints(r -> r.vpcEndpointIds(id)).vpcEndpoints().getFirst();
    }

    private static String group(Ec2Client ec2, String vpc, String name) {
        return ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName(name).description(name)).groupId();
    }

    private static IpPermission fromGroup(String group) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                .userIdGroupPairs(pair -> pair.groupId(group)).build();
    }

    /** The container that holds a running task's network namespace, and has the tools that the task's own lacks. */
    private String caller(String subnet, String group) {
        EcsClient ecs = client(EcsClient.builder());
        ecs.createCluster(r -> r.clusterName("caller"));
        ecs.registerTaskDefinition(r -> r.family("caller").requiresCompatibilities(Compatibility.FARGATE)
                .networkMode(NetworkMode.AWSVPC).cpu("256").memory("512").containerDefinitions(c -> c.name("caller")
                        .image(TestImages.BUSYBOX).essential(true).entryPoint("sh", "-c")
                        .command("trap 'exit 0' TERM; while :; do sleep 1; done")));
        String arn = ecs.runTask(r -> r.cluster("caller").taskDefinition("caller").launchType(LaunchType.FARGATE)
                .networkConfiguration(n -> n.awsvpcConfiguration(v -> v.subnets(subnet).securityGroups(group))))
                .tasks().getFirst().taskArn();
        Task task = await("the calling task").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                .until(() -> ecs.describeTasks(r -> r.cluster("caller").tasks(arn)).tasks().getFirst(),
                        found -> List.of("RUNNING", "STOPPED").contains(found.lastStatus()));
        assertEquals("RUNNING", task.lastStatus(), task.stoppedReason());
        String mode = docker.inspectContainerCmd(task.containers().getFirst().runtimeId()).exec().getHostConfig()
                .getNetworkMode();
        assertTrue(mode.startsWith("container:"), mode);
        return mode.substring("container:".length());
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder) {
        C client = AwsTestClients.create(builder, ACCOUNT, REGION, endpoint);
        cleanup.add(client::close);
        return client;
    }

    private void closeDocker() {
        try {
            docker.close();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // Stopped as a user stops it, which removes the containers and networks it made.
    private void stopFloci() {
        try {
            docker.stopContainerCmd(floci).withTimeout(60).exec();
        } catch (NotFoundException | NotModifiedException expected) {
            // Gone, or stopped already: nothing to stop.
        }
    }

    // Floci's own container and network, and what a stop that timed out left.
    private void removeLeftovers() {
        docker.listContainersCmd().withShowAll(true).withNameFilter(List.of(namespace)).exec()
                .forEach(container -> ignoringMissing(() -> docker.removeContainerCmd(container.getId())
                        .withForce(true).withRemoveVolumes(true).exec()));
        docker.listNetworksCmd().withNameFilter(namespace).exec()
                .forEach(network -> ignoringMissing(() -> docker.removeNetworkCmd(network.getId()).exec()));
    }

    private static void ignoringMissing(Runnable removal) {
        try {
            removal.run();
        } catch (NotFoundException expected) {
            // Removed meanwhile.
        }
    }
}
