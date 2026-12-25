package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.net.NamespaceLinks;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.DockerStop;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class SecurityGroupFirewallDockerNightlyIntegrationTest {

    private static final String METADATA_AND_WEB_SERVERS = """
            from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
            from sys import argv

            class Handler(BaseHTTPRequestHandler):
                def respond(self, body):
                    payload = body.encode()
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)

                def do_PUT(self):
                    if self.path == "/latest/api/token" and self.headers.get(
                            "X-aws-ec2-metadata-token-ttl-seconds"):
                        self.respond("fixture-token")
                    else:
                        self.send_error(400)

                def do_GET(self):
                    if self.server.server_port == 80:
                        self.respond("web-ok")
                    elif self.path == "/latest/meta-data/instance-id" and self.headers.get(
                            "X-aws-ec2-metadata-token") == "fixture-token":
                        self.respond("i-fixture")
                    else:
                        self.send_error(401)

                def log_message(self, format, *args):
                    pass

            if argv[1] == "metadata":
                ThreadingHTTPServer(("127.0.0.1", 9169), Handler).serve_forever()
            else:
                ThreadingHTTPServer(("0.0.0.0", 80), Handler).serve_forever()
            """;
    private static final String IMDS_CLIENT = """
            from urllib.request import ProxyHandler, Request, build_opener
            opener = build_opener(ProxyHandler({}))
            endpoint = "http://169.254.169.254"
            token = opener.open(Request(endpoint + "/latest/api/token", method="PUT",
                headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"}), timeout=2).read().decode()
            instance = opener.open(Request(endpoint + "/latest/meta-data/instance-id",
                headers={"X-aws-ec2-metadata-token": token}), timeout=2).read().decode()
            print(token)
            print(instance)
            """;

    // A denied connection is dropped without a reply, so it only ends when nc's timeout expires;
    // a permitted one connects in tens of milliseconds, so one second is ample to call it denied.
    private static final int PERMITTED_TIMEOUT_SECONDS = 2;
    private static final int DENIED_TIMEOUT_SECONDS = 1;

    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;

    @ParameterizedTest
    @ValueSource(strings = {"stop", "remove", "disconnect"})
    void externalHelperChangesRetirePeerAccessBeforeAddressReuse(String action) throws Exception {
        Assumptions.assumeTrue(firewall.enabled());
        Assumptions.assumeTrue(DockerAvailability.answers(docker), "Docker daemon is unavailable");
        Assumptions.assumeTrue("linux".equalsIgnoreCase(docker.infoCmd().exec().getOsType()));
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String sourceEni = "eni-peer-source-" + suffix;
        String targetEni = "eni-peer-target-" + suffix;
        String controlEni = "eni-peer-control-" + suffix;
        String networkName = "floci-sg-peer-" + suffix;
        String network = null;
        String server = null;
        String unmanaged = null;
        List<SecurityGroupFirewallManager.Namespace> namespaces = new ArrayList<>();
        try {
            network = docker.createNetworkCmd().withName(networkName).withIpam(new Network.Ipam()
                    .withConfig(new Network.Ipam.Config().withSubnet("10.199.43.0/24"))).exec().getId();
            SecurityGroupFirewallManager.Namespace target = firewall.createNamespace(
                    "ec2", targetEni, "000000000000", "us-east-1", Optional.of(networkName), Map.of());
            namespaces.add(target);
            SecurityGroupFirewallManager.Namespace source = firewall.createNamespace(
                    "ec2", sourceEni, "000000000000", "us-east-1", Optional.of(networkName), Map.of());
            namespaces.add(source);
            SecurityGroupFirewallManager.Namespace control = firewall.createNamespace(
                    "ec2", controlEni, "000000000000", "us-east-1", Optional.of(networkName), Map.of());
            namespaces.add(control);
            SecurityGroup sourceGroup = group("sg-peer-source-" + suffix, true, "0.0.0.0/0");
            SecurityGroup targetGroup = group("sg-peer-target-" + suffix, false, "192.0.2.0/24");
            IpPermission ingress = targetGroup.getIpPermissions().getFirst();
            ingress.getIpRanges().clear();
            UserIdGroupPair reference = new UserIdGroupPair();
            reference.setGroupId(sourceGroup.getGroupId());
            reference.setUserId("000000000000");
            ingress.getUserIdGroupPairs().add(reference);
            firewall.register(endpoint(targetEni, "10.0.0.10", target, targetGroup),
                    target.helperId(), Map.of());
            firewall.register(endpoint(sourceEni, "10.0.0.11", source, sourceGroup),
                    source.helperId(), Map.of());
            firewall.register(endpoint(controlEni, "10.0.0.12", control, sourceGroup),
                    control.helperId(), Map.of());
            server = lifecycle.createAndStart(builder.newContainer("alpine:3.21")
                    .withName("floci-peer-server-" + suffix)
                    .withNetworkMode("container:" + target.helperId())
                    .withEntrypoint(List.of("sh", "-c"))
                    .withCmd(List.of("exec nc -lk -p 8080 -e /bin/cat")).build()).containerId();
            String targetServer = server;
            await().atMost(Duration.ofSeconds(10)).until(() -> connect(targetServer, "127.0.0.1") == 0);
            assertEquals(0, execute(source.helperId(), "nc", "-z", "-w", "2", "-p", "42710",
                    target.transportAddress(), "8080"));
            assertEquals(0, connect(control.helperId(), target.transportAddress()));
            unmanaged = docker.createContainerCmd("alpine:3.21")
                    .withHostConfig(HostConfig.newHostConfig().withNetworkMode(networkName))
                    .withCmd("sleep", "600").exec().getId();
            docker.startContainerCmd(unmanaged).exec();
            assertNotEquals(0, connect(unmanaged, target.transportAddress(), DENIED_TIMEOUT_SECONDS));
            lifecycle.removeIfExists(unmanaged);
            unmanaged = null;
            String address = source.transportAddress();

            switch (action) {
                case "stop" -> docker.stopContainerCmd(source.helperId()).withTimeout(0).exec();
                case "remove" -> docker.removeContainerCmd(source.helperId()).withForce(true).exec();
                case "disconnect" -> docker.disconnectFromNetworkCmd().withNetworkId(network)
                        .withContainerId(source.helperId()).withForce(true).exec();
                default -> throw new IllegalArgumentException(action);
            }
            await().atMost(Duration.ofSeconds(10)).until(() -> firewall.vpcForClient(address).isEmpty());
            unmanaged = docker.createContainerCmd("alpine:3.21")
                    .withHostConfig(HostConfig.newHostConfig().withNetworkMode(networkName))
                    .withIpv4Address(address).withCmd("sleep", "600").exec().getId();
            docker.startContainerCmd(unmanaged).exec();
            String replacement = unmanaged;
            assertEquals(address, docker.inspectContainerCmd(replacement).exec()
                    .getNetworkSettings().getNetworks().get(networkName).getIpAddress());
            AtomicInteger sourcePort = new AtomicInteger(42711);
            await("stale peer access after " + action).atMost(Duration.ofSeconds(10))
                    .until(() -> execute(replacement, "nc", "-z",
                            "-w", "1", "-p", String.valueOf(sourcePort.getAndIncrement()),
                            target.transportAddress(), "8080") != 0);
            assertTrue(docker.inspectContainerCmd(replacement).exec().getState().getRunning());
            assertEquals(0, connect(control.helperId(), target.transportAddress()),
                    "retirement must preserve another admitted member of the source group");
            assertNotEquals(0, execute(replacement, "nc", "-z", "-w", "1",
                    "-p", String.valueOf(sourcePort.getAndIncrement()), target.transportAddress(), "8080"));
            String retiredHelper = source.helperId();
            firewall.unregister(sourceEni);
            assertThrows(NotFoundException.class, () -> docker.inspectContainerCmd(retiredHelper).exec(),
                    "ordinary ENI cleanup must still remove a retired helper");
        } finally {
            if (unmanaged != null) {
                lifecycle.removeIfExists(unmanaged);
            }
            if (server != null) {
                lifecycle.removeIfExists(server);
            }
            firewall.unregister(sourceEni);
            firewall.unregister(controlEni);
            firewall.unregister(targetEni);
            for (SecurityGroupFirewallManager.Namespace namespace : namespaces) {
                lifecycle.removeIfExists(namespace.helperId());
            }
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop", "remove", "disconnect"})
    void externalHelperChangesRetireDnsWithoutAControlPlaneCall(String action) {
        Assumptions.assumeTrue(firewall.enabled());
        try {
            Assumptions.assumeTrue("linux".equalsIgnoreCase(docker.infoCmd().exec().getOsType()));
        } catch (Exception e) {
            Assumptions.abort("Docker daemon is unavailable");
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String eni = "eni-dns-" + suffix;
        String networkName = "floci-sg-dns-" + suffix;
        String network = null;
        String replacement = null;
        SecurityGroupFirewallManager.Namespace source = null;
        try {
            network = docker.createNetworkCmd().withName(networkName).withIpam(new Network.Ipam()
                    .withConfig(new Network.Ipam.Config().withSubnet("10.199.42.0/24"))).exec().getId();
            source = firewall.createNamespace("ec2", "dns-" + suffix, "000000000000",
                    "us-east-1", Optional.of(networkName), Map.of());
            firewall.register(endpoint(eni, "10.0.0.2", source, group("sg-dns", true, "0.0.0.0/0")),
                    source.helperId(), Map.of());
            String address = source.transportAddress();
            assertTrue(firewall.vpcForClient(address).isPresent());

            switch (action) {
                case "stop" -> docker.stopContainerCmd(source.helperId()).withTimeout(0).exec();
                case "remove" -> docker.removeContainerCmd(source.helperId()).withForce(true).exec();
                case "disconnect" -> docker.disconnectFromNetworkCmd().withNetworkId(network)
                        .withContainerId(source.helperId()).withForce(true).exec();
                default -> throw new IllegalArgumentException(action);
            }
            await().atMost(Duration.ofSeconds(10)).until(() -> firewall.vpcForClient(address).isEmpty());

            replacement = docker.createContainerCmd("alpine:3.21").withName("floci-dns-unmanaged-" + suffix)
                    .withHostConfig(HostConfig.newHostConfig().withNetworkMode(networkName))
                    .withIpv4Address(address).withCmd("sleep", "600").exec().getId();
            docker.startContainerCmd(replacement).exec();
            assertTrue(firewall.vpcForClient(address).isEmpty(), "reused addresses do not inherit VPC identity");
        } finally {
            if (replacement != null) {
                lifecycle.removeIfExists(replacement);
            }
            firewall.unregister(eni);
            if (source != null) {
                lifecycle.removeIfExists(source.helperId());
            }
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    @Test
    void metadataDnatBypassesDeniedEgressWithoutOpeningTheBackendDirectly() throws Exception {
        Assumptions.assumeTrue(firewall.enabled());
        try {
            Assumptions.assumeTrue("linux".equalsIgnoreCase(docker.infoCmd().exec().getOsType()));
        } catch (Exception e) {
            Assumptions.abort("Docker daemon is unavailable");
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String eni = "eni-imds-" + suffix;
        String networkName = "floci-sg-imds-" + suffix;
        String backendName = "floci-sg-imds-backend-" + suffix;
        String network = null;
        String backend = null;
        SecurityGroupFirewallManager.Namespace source = null;
        try {
            network = docker.createNetworkCmd().withName(networkName).exec().getId();
            backend = lifecycle.createAndStart(builder.newContainer("alpine:3.21")
                    .withName(backendName)
                    .withDockerNetwork(Optional.of(networkName))
                    .withEntrypoint(List.of("sh", "-c"))
                    .withCmd(List.of("exec nc -lk -p 8080 -e /bin/cat"))
                    .build()).containerId();
            String backendAddress = docker.inspectContainerCmd(backend).exec().getNetworkSettings()
                    .getNetworks().values().stream().map(ContainerNetwork::getIpAddress)
                    .filter(address -> address != null && !address.isBlank()).findFirst().orElseThrow();
            for (int attempt = 0; attempt < 20 && connect(backend, "127.0.0.1") != 0; attempt++) {
                Thread.sleep(100);
            }
            assertEquals(0, connect(backend, "127.0.0.1"));
            source = firewall.createNamespace("ec2", "sg-imds-" + suffix, "000000000000",
                    "us-east-1", Optional.of(networkName), Map.of());
            SecurityGroup denyEgress = group("sg-imds", false, "192.0.2.0/24");
            firewall.register(endpoint(eni, "10.0.0.2", source, denyEgress), source.helperId(), Map.of());

            assertNotEquals(0, connect(source.helperId(), backendAddress, DENIED_TIMEOUT_SECONDS));
            // The VPC resolver does not serve Docker container names. Match the literal transport
            // address selected by DockerHostResolver when the emulator runs in a container.
            ContainerExec.Result routing = ContainerExec.run(docker, source.helperId(),
                    Ec2MetadataProxy.ec2RoutingCommand(backendAddress, 8080, false), 5);
            assertEquals(0, routing.exitCode(), routing.summary());
            assertEquals(0, execute(source.helperId(), "nc", "-z", "-w", "2", "169.254.169.254", "80"));
            assertNotEquals(0, connect(source.helperId(), backendAddress, DENIED_TIMEOUT_SECONDS));
        } finally {
            firewall.unregister(eni);
            if (source != null) {
                lifecycle.removeIfExists(source.helperId());
            }
            if (backend != null) {
                lifecycle.removeIfExists(backend);
            }
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    /**
     * What the process shutdown does to a namespace before it removes the helper: Docker deletes the interfaces of the
     * containers it removes one after another, so hundreds of helpers took minutes. Whatever shares the namespace is
     * cut off at once, and Docker still releases the helper's address on each network.
     */
    @Test
    void deletingANamespacesInterfacesCutsItOffAndDockerStillReleasesItsNetworks() throws Exception {
        Assumptions.assumeTrue(firewall.enabled());
        DockerAvailability.assumeLinuxDocker(docker);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String eni = "eni-links-" + suffix;
        List<String> networks = new ArrayList<>();
        String backend = null;
        SecurityGroupFirewallManager.Namespace source = null;
        try {
            for (String name : List.of("floci-sg-links-a-" + suffix, "floci-sg-links-b-" + suffix)) {
                networks.add(docker.createNetworkCmd().withName(name).exec().getId());
            }
            backend = lifecycle.createAndStart(builder.newContainer("alpine:3.21")
                    .withName("floci-sg-links-backend-" + suffix)
                    .withDockerNetwork(Optional.of("floci-sg-links-a-" + suffix))
                    .withEntrypoint(List.of("sh", "-c"))
                    .withCmd(List.of("exec nc -lk -p 8080 -e /bin/cat"))
                    .build()).containerId();
            String backendAddress = docker.inspectContainerCmd(backend).exec().getNetworkSettings()
                    .getNetworks().get("floci-sg-links-a-" + suffix).getIpAddress();
            source = firewall.createNamespace("ec2", "sg-links-" + suffix, "000000000000",
                    "us-east-1", Optional.of("floci-sg-links-a-" + suffix), Map.of());
            String helper = source.helperId();
            docker.connectToNetworkCmd().withNetworkId(networks.getLast()).withContainerId(helper).exec();
            firewall.register(endpoint(eni, "10.0.0.2", source, group("sg-links", true, "0.0.0.0/0")),
                    helper, Map.of());
            await().atMost(Duration.ofSeconds(10)).until(() -> connect(helper, backendAddress) == 0);

            assertTrue(NamespaceLinks.delete(docker, helper));

            assertNotEquals(0, connect(helper, backendAddress, DENIED_TIMEOUT_SECONDS));
            assertEquals("", ContainerExec.run(docker, helper,
                    new String[]{"sh", "-c", "ip -o link show type veth"}, 5).stdout());
            assertTrue(NamespaceLinks.delete(docker, helper), "A namespace without interfaces needs nothing more");
            docker.stopContainerCmd(helper).withTimeout(0).exec();
            assertFalse(NamespaceLinks.delete(docker, helper), "Nothing runs in a stopped helper");
            firewall.unregister(eni);
            assertThrows(NotFoundException.class, () -> docker.inspectContainerCmd(helper).exec());
            for (String network : networks) {
                Map<String, Network.ContainerNetworkConfig> attached =
                        docker.inspectNetworkCmd().withNetworkId(network).exec().getContainers();
                assertFalse(attached != null && attached.containsKey(helper));
            }
        } finally {
            firewall.unregister(eni);
            if (source != null) {
                lifecycle.removeIfExists(source.helperId());
            }
            if (backend != null) {
                lifecycle.removeIfExists(backend);
            }
            for (String network : networks) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    @Test
    void legacyImdsRelayMigratesOfflineAndLeavesWildcardHttpPortAvailable() throws Exception {
        Assumptions.assumeTrue(firewall.enabled());
        DockerAvailability.assumeLinuxDocker(docker);

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String eniId = "eni-imds-" + suffix;
        SecurityGroupFirewallManager.Namespace namespace = null;
        String fixtureContainer = null;
        String worker = null;
        try {
            namespace = firewall.createNamespace("ec2", "imds-" + suffix, "000000000000",
                    "us-east-1", Optional.empty(), Map.of());
            SecurityGroup group = group("sg-imds-" + suffix, false, "0.0.0.0/0");
            firewall.register(endpoint(eniId, "10.0.0.2", namespace, group), namespace.helperId(), Map.of());
            fixtureContainer = lifecycle.createAndStart(builder.newContainer(TestImages.PYTHON_ALPINE)
                    .withName("floci-imds-fixture-" + suffix)
                    .withNetworkMode("container:" + namespace.helperId())
                    .withEntrypoint(List.of("python", "-c"))
                    .withCmd(List.of(METADATA_AND_WEB_SERVERS, "metadata"))
                    .build()).containerId();

            ContainerExec.Result fixture = pollCurl(docker, namespace.helperId(), "--noproxy", "*",
                    "-fsS", "--max-time", "1", "-X", "PUT", "-H",
                    "X-aws-ec2-metadata-token-ttl-seconds: 60",
                    "http://127.0.0.1:9169/latest/api/token");
            assertEquals(0, fixture.exitCode(), "IMDS fixture did not start: " + fixture.summary());
            assertEquals("fixture-token", fixture.stdout().trim());

            ContainerExec.Result legacy = ContainerExec.runMerged(docker, namespace.helperId(),
                    preUpgradeImdsRelay("127.0.0.1", 9169), 30);
            assertEquals(0, legacy.exitCode(), "Old IMDS proxy did not start: " + legacy.summary());

            ContainerExec.Result removed = ContainerExec.runMerged(docker, namespace.helperId(),
                    new String[]{"apk", "del", "iptables"}, 10);
            assertEquals(0, removed.exitCode(), "Could not simulate the old helper image: " + removed.summary());
            ContainerExec.Result missing = ContainerExec.runMerged(docker, namespace.helperId(),
                    new String[]{"sh", "-c", "! command -v iptables && command -v nft"}, 5);
            assertEquals(0, missing.exitCode(), "Old helper tool state is wrong: " + missing.summary());

            ContainerExec.Result install = ContainerExec.runMerged(docker, namespace.helperId(),
                    Ec2ContainerManager.metadataProxyInstallCommand(), 20);
            assertEquals(0, install.exitCode(), "Offline IMDS dependencies are unavailable: " + install.summary());
            String[] start = Ec2ContainerManager.metadataProxyStartCommand("127.0.0.1", 9169);
            ContainerExec.Result proxy = ContainerExec.runMerged(docker, namespace.helperId(), start, 30);
            assertEquals(0, proxy.exitCode(), "IMDS proxy did not start: " + proxy.summary());

            worker = lifecycle.createAndStart(builder.newContainer(TestImages.PYTHON_ALPINE)
                    .withName("floci-imds-web-test-" + suffix)
                    .withNetworkMode("container:" + namespace.helperId())
                    .withEntrypoint(List.of("python", "-c"))
                    .withCmd(List.of(METADATA_AND_WEB_SERVERS, "web"))
                    .build()).containerId();
            ContainerExec.Result web = pollCurl(docker, namespace.helperId(), "--noproxy", "*",
                    "-fsS", "--max-time", "1", "http://127.0.0.1:80/");
            assertEquals(0, web.exitCode(), "Wildcard port 80 did not serve HTTP: " + web.summary());
            assertEquals("web-ok", web.stdout().trim());

            ContainerExec.Result imds = ContainerExec.runMerged(docker, worker,
                    new String[]{"python", "-c", IMDS_CLIENT}, 10);
            assertEquals(0, imds.exitCode(), "Workload could not reach IMDSv2: " + imds.summary());
            assertEquals("fixture-token\ni-fixture", imds.stdout().trim().replace("\r", ""));

            ContainerExec.Result reapplied = ContainerExec.runMerged(docker, namespace.helperId(), start, 30);
            assertEquals(0, reapplied.exitCode(), reapplied.summary());
            ContainerExec.Result stale = ContainerExec.runMerged(docker, namespace.helperId(),
                    new String[]{"nft", "flush", "chain", "ip", "floci_imds", "output"}, 5);
            assertEquals(0, stale.exitCode(), stale.summary());
            ContainerExec.Result otherRule = ContainerExec.runMerged(docker, namespace.helperId(),
                    new String[]{"sh", "-c", "printf '%s\\n'"
                            + " 'add rule ip floci_imds output ip daddr 192.0.2.1 counter"
                            + " comment \"guest-preserved\"' | nft -f -"}, 5);
            assertEquals(0, otherRule.exitCode(), otherRule.summary());
            ContainerExec.Result repaired = ContainerExec.runMerged(docker, namespace.helperId(), start, 30);
            assertEquals(0, repaired.exitCode(), "A stale nft table was not repaired: " + repaired.summary());
            ContainerExec.Result rules = ContainerExec.runMerged(docker, namespace.helperId(),
                    new String[]{"nft", "list", "chain", "ip", "floci_imds", "output"}, 5);
            assertEquals(0, rules.exitCode(), rules.summary());
            assertEquals(1L, rules.stdout().lines()
                    .filter(line -> line.contains("floci-imds-relay-42169")
                            && line.contains("169.254.169.254:42169")).count());
            assertTrue(rules.stdout().contains("guest-preserved"), rules.summary());
            assertTrue(Boolean.TRUE.equals(docker.inspectContainerCmd(worker).exec().getState().getRunning()));
        } finally {
            if (worker != null) {
                lifecycle.removeIfExists(worker);
            }
            if (fixtureContainer != null) {
                lifecycle.removeIfExists(fixtureContainer);
            }
            firewall.unregister(eniId);
            if (namespace != null) {
                lifecycle.removeIfExists(namespace.helperId());
            }
        }
    }

    /**
     * The relay an older Floci started on an instance: socat on port 80 of the link-local address, with its PID in
     * the file the routed relay retires it by, ready once an IMDSv2 token reads the instance ID through it.
     */
    private static String[] preUpgradeImdsRelay(String flociHost, int imdsPort) {
        return new String[]{"sh", "-c", String.join("\n",
                "set -eu",
                "ip addr show dev lo | grep -q '169.254.169.254/32' || ip addr add 169.254.169.254/32 dev lo",
                "nohup socat TCP-LISTEN:80,bind=169.254.169.254,fork,reuseaddr TCP:" + flociHost + ":" + imdsPort
                        + " >/tmp/floci-imds-proxy.log 2>&1 &",
                "echo $! > /tmp/floci-imds-proxy.pid",
                "for i in 1 2 3 4 5 6 7 8 9 10 11 12; do",
                "  " + Ec2MetadataProxy.imdsProbeCommand("http://169.254.169.254"),
                "  sleep 1",
                "done",
                "exit 1")};
    }

    private static ContainerExec.Result pollCurl(DockerClient docker, String helperId, String... curlArgs)
            throws Exception {
        String[] command = new String[curlArgs.length + 1];
        command[0] = "curl";
        System.arraycopy(curlArgs, 0, command, 1, curlArgs.length);
        ContainerExec.Result result = null;
        for (int attempt = 0; attempt < 30; attempt++) {
            result = ContainerExec.runMerged(docker, helperId, command, 3);
            if (result.exitCode() == 0) {
                break;
            }
            Thread.sleep(100);
        }
        return result;
    }

    @Test
    void deniedLogicalCidrBlocksManagedPeerThenRuleUpdatePermitsIt() throws Exception {
        Assumptions.assumeTrue(firewall.enabled());
        DockerAvailability.assumeLinuxDocker(docker);

        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetEni = "eni-target-" + suffix;
        String sourceEni = "eni-source-" + suffix;
        List<SecurityGroupFirewallManager.Namespace> namespaces = new ArrayList<>();
        List<String> workers = new ArrayList<>();
        try {
            SecurityGroupFirewallManager.Namespace target = firewall.createNamespace("ec2", "sg-target-" + suffix, "000000000000",
                    "us-east-1", Optional.empty(), Map.of());
            namespaces.add(target);
            SecurityGroupFirewallManager.Namespace source = firewall.createNamespace("ec2", "sg-source-" + suffix, "000000000000",
                    "us-east-1", Optional.empty(), Map.of());
            namespaces.add(source);

            SecurityGroup targetGroup = group("sg-target", false, "10.0.0.0/24");
            SecurityGroup sourceGroup = group("sg-source", true, "0.0.0.0/0");
            firewall.register(endpoint(targetEni, "10.0.0.2", target, targetGroup),
                    target.helperId(), Map.of());
            firewall.register(endpoint(sourceEni, "10.1.0.2", source, sourceGroup),
                    source.helperId(), Map.of());

            workers.add(lifecycle.createAndStart(builder.newContainer("alpine:3.21")
                    .withName("floci-sg-test-target-" + suffix)
                    .withNetworkMode("container:" + target.helperId())
                    .withEntrypoint(List.of("sh", "-c"))
                    .withCmd(List.of("exec nc -lk -p 8080 -e /bin/cat"))
                    .build()).containerId());
            workers.add(lifecycle.createAndStart(builder.newContainer("alpine:3.21")
                    .withName("floci-sg-test-source-" + suffix)
                    .withNetworkMode("container:" + source.helperId())
                    .withEntrypoint(List.of("sleep"))
                    .withCmd(List.of("600"))
                    .build()).containerId());

            for (int attempt = 0; attempt < 20 && connect(workers.getFirst(), "127.0.0.1") != 0; attempt++) {
                Thread.sleep(100);
            }
            assertEquals(0, connect(workers.getFirst(), "127.0.0.1"));
            assertNotEquals(0, connect(workers.get(1), target.transportAddress(), DENIED_TIMEOUT_SECONDS));

            IpRange corrected = new IpRange();
            corrected.setCidrIp("10.1.0.0/24");
            targetGroup.getIpPermissions().getFirst().getIpRanges().add(corrected);
            firewall.refreshPolicies("000000000000", "us-east-1", Map.of("sg-target", targetGroup,
                    "sg-source", sourceGroup), Map.of());
            assertEquals(0, connect(workers.get(1), target.transportAddress()));

            firewall.quarantineSurvivingNamespaces();
            assertNotEquals(0, connect(workers.get(1), target.transportAddress(), DENIED_TIMEOUT_SECONDS));
            firewall.refreshPolicies("000000000000", "us-east-1", Map.of("sg-target", targetGroup,
                    "sg-source", sourceGroup), Map.of());
            assertEquals(0, connect(workers.get(1), target.transportAddress()));

            SecurityGroup replacement = group("sg-replacement", false, "192.0.2.0/24");
            Map<String, SecurityGroup> groups = Map.of("sg-target", targetGroup, "sg-source", sourceGroup,
                    "sg-replacement", replacement);
            firewall.updateGroups(targetEni, Set.of("sg-replacement"), groups, Map.of());
            assertNotEquals(0, connect(workers.get(1), target.transportAddress(), DENIED_TIMEOUT_SECONDS));
            firewall.updateGroups(targetEni, Set.of("sg-target"), groups, Map.of());
            assertEquals(0, connect(workers.get(1), target.transportAddress()));

            DockerStop.stopAndAwaitListed(docker, target.helperId());
            firewall.refreshPolicies("000000000000", "us-east-1", groups, Map.of());
            assertFalse(docker.inspectContainerCmd(workers.getFirst()).exec().getState().getRunning());
        } finally {
            for (String worker : workers) {
                lifecycle.removeIfExists(worker);
            }
            firewall.unregister(sourceEni);
            firewall.unregister(targetEni);
            for (SecurityGroupFirewallManager.Namespace namespace : namespaces) {
                lifecycle.removeIfExists(namespace.helperId());
            }
        }
    }

    private int connect(String worker, String address) throws Exception {
        return connect(worker, address, PERMITTED_TIMEOUT_SECONDS);
    }

    private int connect(String worker, String address, int timeoutSeconds) throws Exception {
        return execute(worker, "nc", "-z", "-w", String.valueOf(timeoutSeconds), address, "8080");
    }

    private int execute(String worker, String... command) throws Exception {
        String id = docker.execCreateCmd(worker).withAttachStdout(true).withAttachStderr(true)
                .withCmd(command)
                .exec().getId();
        try (ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>()) {
            assertTrue(docker.execStartCmd(id).exec(callback).awaitCompletion(5, TimeUnit.SECONDS));
        }
        return docker.inspectExecCmd(id).exec().getExitCodeLong().intValue();
    }

    private static SecurityGroup group(String id, boolean egress, String cidr) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(id);
        group.setVpcId("vpc-1");
        group.setOwnerId("000000000000");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(8080);
        permission.setToPort(8080);
        IpRange range = new IpRange();
        range.setCidrIp(cidr);
        permission.getIpRanges().add(range);
        if (egress) {
            group.getIpPermissionsEgress().add(permission);
        } else {
            group.getIpPermissions().add(permission);
        }
        return group;
    }

    private static SecurityGroupNftCompiler.Endpoint endpoint(String eni, String logical,
            SecurityGroupFirewallManager.Namespace namespace, SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint("000000000000", "us-east-1", "vpc-1",
                eni, logical, namespace.transportAddress(), Set.of(group.getGroupId()), List.of(group));
    }
}
