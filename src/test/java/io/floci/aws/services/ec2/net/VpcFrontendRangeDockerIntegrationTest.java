package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real packets from a namespace with one route to all public frontend addresses, through the gateway that knows each. */
@QuarkusTest
class VpcFrontendRangeDockerIntegrationTest {
    private static final String RANGE = "198.51.100.0/24";
    private static final String STAYS = "198.51.100.1";
    private static final String GOES = "198.51.100.2";
    private static final String UNKNOWN = "198.51.100.9";
    private static final String GATEWAY_ADDRESS = "203.0.113.20";

    @Inject DockerClient docker;
    @Inject ContainerBuilder builder;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject EmulatorConfig config;

    private final String run = "frontend-range-" + UUID.randomUUID();
    private final String workload = run + "-workload";
    private final String gateway = run + "-gateway";
    private final String frontend = run + "-frontend";
    private final String transport = run + "-transport";

    @BeforeEach
    void startAFrontendBehindAGateway() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker must be available for the frontend range test");
        String image = config.network().securityGroupEnforcement().helperImage();
        LocallyBuiltHelperImage.ensureBuilt(docker, builder, image, "floci/network-helper:local",
                "/docker/network-helper.Dockerfile");
        docker.createNetworkCmd().withName(transport).withDriver("bridge").exec();
        for (String name : List.of(workload, gateway, frontend)) {
            lifecycle.createAndStart(builder.newContainer(image).withName(name).withNetworkMode("bridge")
                    .withCapAdd("NET_ADMIN").withCmd(List.of("sleep", "300")).build());
        }
        for (String name : List.of(gateway, frontend)) {
            docker.connectToNetworkCmd().withNetworkId(transport).withContainerId(name).exec();
        }
        for (String address : List.of(STAYS, GOES)) {
            execute(frontend, "ip -4 address replace " + address + "/32 dev lo");
        }
        execute(frontend, "ip -4 route replace " + GATEWAY_ADDRESS + "/32 via " + address(gateway, transport));
        // One connection each: what goes on arriving came by the one that was open.
        execute(frontend, "socat -u TCP-LISTEN:81,bind=" + STAYS + " CREATE:/tmp/stays > /dev/null 2>&1 &");
        execute(frontend, "socat -u TCP-LISTEN:81,bind=" + GOES + " CREATE:/tmp/goes > /dev/null 2>&1 &");
        execute(frontend, "socat TCP-LISTEN:80,fork,reuseaddr /dev/null > /dev/null 2>&1 &");
        forward(STAYS, GOES);
    }

    @AfterEach
    void removeThem() {
        for (String name : List.of(workload, gateway, frontend)) {
            lifecycle.removeIfExists(name);
        }
        docker.listNetworksCmd().withNameFilter(transport).exec()
                .forEach(network -> docker.removeNetworkCmd(network.getId()).exec());
    }

    @Test
    void anOpenConnectionOutlivesTheChangeToTheRangeAndBack() {
        route(STAYS, GOES);
        keepSending(STAYS);
        awaitMore("stays");

        route(RANGE);
        awaitMore("stays");
        assertEquals("connected", connect(GOES));

        route(STAYS, GOES);
        awaitMore("stays");
        assertEquals("connected", connect(GOES));
    }

    @Test
    void aFrontendThatLeavesIsCutOffAtTheGateway() {
        route(RANGE);
        keepSending(STAYS);
        keepSending(GOES);
        awaitMore("stays");
        awaitMore("goes");

        forward(STAYS);

        String arrived = size("goes");
        awaitMore("stays");
        execute(workload, "sleep 2");
        assertEquals(arrived, size("goes"), "the open connection went on");
        assertTrue(connect(GOES).contains("timed out"), connect(GOES));
        assertEquals("connected", connect(STAYS));
    }

    /** Catches: "no route to host" where AWS lets the packet get lost. */
    @Test
    void anAddressThatNoFrontendHasGivesNoAnswer() {
        route(RANGE);
        assertEquals("connected", connect(STAYS));

        assertTrue(connect(UNKNOWN).contains("timed out"), connect(UNKNOWN));
    }

    private void route(String... destinations) {
        String source = address(workload, "bridge");
        execute(workload, VpcRoutingCommands.endpoint(source, "eth0", List.of(), hops(address(gateway, "bridge"), "eth0",
                destinations), List.of(), List.of(), List.of(), false, null, List.of()));
    }

    private void forward(String... destinations) {
        execute(gateway, VpcRoutingCommands.nat(GATEWAY_ADDRESS, VpcRouteSelection.cidr(address(workload, "bridge") + "/16"),
                "eth0", "eth1", hops(address(frontend, transport), "eth1", destinations)));
    }

    private static List<VpcRoutingCommands.Hop> hops(String next, String device, String... destinations) {
        return Stream.of(destinations).map(each -> new VpcRoutingCommands.Hop(each, next, device, false)).toList();
    }

    private void keepSending(String address) {
        execute(workload, "(while :; do echo more; sleep 0.1; done) | socat -u - TCP:" + address
                + ":81 > /dev/null 2>&1 &");
    }

    private void awaitMore(String file) {
        execute(frontend, "until [ -s /tmp/" + file + " ]; do sleep 0.1; done; had=$(wc -c < /tmp/" + file + ");"
                + " until [ $(wc -c < /tmp/" + file + ") -gt $had ]; do sleep 0.1; done");
    }

    private String size(String file) {
        return execute(frontend, "sleep 0.5; wc -c < /tmp/" + file).strip();
    }

    private String connect(String address) {
        return execute(workload, "socat -u /dev/null TCP:" + address + ":80,connect-timeout=2 2>&1 && echo connected || true")
                .strip();
    }

    private String address(String container, String network) {
        return docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().get(network)
                .getIpAddress();
    }

    private String execute(String container, String script) {
        ContainerExec.Result result = ContainerExec.run(docker, container, VpcRoutingCommands.shell("", script), 30)
                .throwIfTimedOut(container);
        assertEquals(0L, result.exitCode(), result.summary());
        return result.stdout();
    }
}
