package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.net.Ec2ControlNetwork;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * With VPC networks and the default shared address spaces, an instance in a VPC is on its VPC's Docker network alone,
 * at its private address: it has no address on the network Floci's other containers share, so nothing there has an
 * address of it to reach. It still reaches Floci from there for its metadata, the AWS endpoint and DNS, and its SSH is
 * published on loopback only. {@link Ec2OwnInternalVpcNetworkDockerNightlyIntegrationTest} runs it on internal VPC
 * networks, where Docker publishes no port.
 */
@QuarkusTest
@TestProfile(Ec2OwnVpcNetworkDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class Ec2OwnVpcNetworkDockerNightlyIntegrationTest {

    /** Docker-backed VPC networks under a namespace of their own. */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.docker.resource-namespace", "ec2-own-vpc-network-it");
        }
    }

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String GUEST_CLIENT = """
            import os, socket
            from urllib.request import ProxyHandler, Request, build_opener
            opener = build_opener(ProxyHandler({}))
            imds = "http://169.254.169.254"
            token = opener.open(Request(imds + "/latest/api/token", method="PUT",
                headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"}), timeout=2).read().decode()
            print("instance " + opener.open(Request(imds + "/latest/meta-data/instance-id",
                headers={"X-aws-ec2-metadata-token": token}), timeout=2).read().decode())
            print("api " + str(opener.open(os.environ["AWS_ENDPOINT_URL"] + "/_floci/health", timeout=5).status))
            print("dns " + socket.gethostbyname("probe.localhost.floci.io"))
            print("own names", *(sorted({found[4][0] for found in socket.getaddrinfo(name, 80, socket.AF_INET)})
                for name in (socket.gethostname(), os.environ["PRIVATE_DNS_NAME"])))
            print("host name " + socket.gethostname())
            print("resolver " + open("/etc/resolv.conf").readline())
            """;

    @TestHTTPResource("/")
    URI endpoint;
    @Inject Ec2Service ec2;
    @Inject VpcNetworkManager networks;
    @Inject DockerClient docker;
    @Inject ContainerDetector containerDetector;
    @Inject Ec2ControlNetwork controlNetwork;
    @InjectMock AmiImageResolver images;

    /** Whether this deployment's VPC networks are internal. */
    boolean internalNetworks() {
        return false;
    }

    // Catches: an instance started on the shared network and attached to its VPC's after, or one whose metadata, AWS
    // endpoint or resolver is an address of Floci's that its VPC network has no way to.
    @Test
    void anInstanceIsOnItsVpcNetworkAloneAndReachesFlociThere() {
        DockerAvailability.assumeLinuxDocker(docker);
        when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal(TestImages.PYTHON_ALPINE));
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.of(REGION), endpoint)) {
            String vpc = client.createVpc(r -> r.cidrBlock("10.191.0.0/16")).vpc().vpcId();
            try {
                String subnet = client.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.191.1.0/24")).subnet().subnetId();
                try {
                    launchAndCheck(vpc, subnet);
                } finally {
                    client.deleteSubnet(r -> r.subnetId(subnet));
                }
            } finally {
                client.deleteVpc(r -> r.vpcId(vpc));
            }
        }
    }

    private void launchAndCheck(String vpc, String subnet) {
        Instance instance = ec2.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1, null, List.of(), subnet, null,
                List.of(), null, null).getInstances().getFirst();
        try {
            ec2.awaitContainerLaunch(instance);
            assertEquals("running", instance.getState().getName());
            String containerId = instance.getDockerContainerId();
            String networkMode = docker.inspectContainerCmd(containerId).exec().getHostConfig().getNetworkMode();
            assertTrue(networkMode.startsWith("container:"), networkMode);
            InspectContainerResponse helper = docker.inspectContainerCmd(networkMode.substring("container:".length()))
                    .exec();
            Map<String, ContainerNetwork> joined = helper.getNetworkSettings().getNetworks();
            String network = networks.networkNameFor(ACCOUNT, REGION, vpc).orElseThrow();
            // An internal VPC network has no route off it: natively, where Floci is not on it, the instance reaches
            // Floci on the EC2 control network beside it, never on the shared network.
            boolean alone = !internalNetworks() || containerDetector.isRunningInContainer();
            if (alone) {
                assertEquals(Set.of(network), joined.keySet(), "the instance is on its VPC network alone");
            } else {
                assertEquals(Set.of(network, controlNetwork.networkName()), joined.keySet(),
                        "natively an instance on an internal network is on it and the EC2 control network alone");
            }
            assertEquals(instance.getPrivateIpAddress(), joined.get(network).getIpAddress());
            Ports.Binding[] ssh = helper.getHostConfig().getPortBindings() == null ? null
                    : helper.getHostConfig().getPortBindings().getBindings().get(ExposedPort.tcp(22));
            if (internalNetworks()) {
                assertEquals(0, instance.getSshHostPort(), "an internal network publishes no port");
                assertTrue(ssh == null || ssh.length == 0, Arrays.toString(ssh));
            } else {
                assertTrue(instance.getSshHostPort() > 0);
                assertTrue(ssh != null && ssh.length > 0
                        && Arrays.stream(ssh).allMatch(binding -> "127.0.0.1".equals(binding.getHostIp())),
                        "SSH is published on loopback only: " + Arrays.toString(ssh));
            }

            AtomicReference<ContainerExec.Result> guest = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(2)).until(() -> {
                guest.set(ContainerExec.runMerged(docker, containerId, new String[]{"env",
                        "PRIVATE_DNS_NAME=" + instance.getPrivateDnsName(), "python", "-c", GUEST_CLIENT}, 15));
                return guest.get().exitCode() == 0;
            });
            String output = guest.get().stdout();
            assertTrue(output.contains("instance " + instance.getInstanceId()), guest.get().summary());
            assertTrue(output.contains("api 200"), guest.get().summary());
            assertTrue(output.contains("dns "), guest.get().summary());
            assertTrue(output.contains("own names ['%1$s'] ['%1$s']".formatted(instance.getPrivateIpAddress())),
                    guest.get().summary());
            // The resolver file on an internal network is read-only without security-group enforcement.
            assertEquals(!internalNetworks(), output.contains("resolver search ec2.internal"), guest.get().summary());
            if (alone) {
                assertTrue(output.contains("host name " + instance.getPrivateDnsName()), guest.get().summary());
            }
        } finally {
            ec2.terminateInstances(REGION, List.of(instance.getInstanceId()));
            await().atMost(Duration.ofSeconds(60)).until(() -> "terminated".equals(instance.getState().getName()));
        }
    }
}
