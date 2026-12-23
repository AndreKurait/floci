package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real packets over a route that stays, while another one changes on a machine whose network lock is held for long. */
@QuarkusTest
class VpcRouteChangeDockerIntegrationTest {
    private static final String STAYS = "192.0.2.1";
    private static final String COMES = "192.0.2.2";

    @Inject DockerClient docker;
    @Inject ContainerBuilder builder;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject EmulatorConfig config;

    private final String run = "route-change-" + UUID.randomUUID();
    private final String workload = run + "-workload";
    private final String peer = run + "-peer";

    @BeforeEach
    void startTheWorkloadAndItsPeer() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker must be available for the route change test");
        String image = config.network().securityGroupEnforcement().helperImage();
        LocallyBuiltHelperImage.ensureBuilt(docker, builder, image, "floci/network-helper:local",
                "/docker/network-helper.Dockerfile");
        for (String name : List.of(workload, peer)) {
            lifecycle.createAndStart(builder.newContainer(image).withName(name).withNetworkMode("bridge")
                    .withCapAdd("NET_ADMIN").withCmd(List.of("sleep", "300")).build());
        }
        for (String address : List.of(STAYS, COMES)) {
            execute(peer, "ip -4 address replace " + address + "/32 dev lo");
        }
        execute(peer, "socat TCP-LISTEN:80,fork,reuseaddr /dev/null > /dev/null 2>&1 &");
    }

    @AfterEach
    void removeThem() {
        for (String name : List.of(workload, peer)) {
            lifecycle.removeIfExists(name);
        }
    }

    @Test
    void connectionsOverARouteThatStaysGoOnWhileAnotherRouteChanges() throws Exception {
        execute(workload, routesTo(STAYS));
        waitFor(STAYS);
        everyIpCommandTakes(1);

        CompletableFuture<Void> change = CompletableFuture.runAsync(() -> execute(workload, routesTo(STAYS, COMES)));
        String lost = connects(STAYS, 25);
        change.get(30, TimeUnit.SECONDS);

        assertEquals("", lost, "a connection that no change concerns was lost");
        assertEquals("", connects(COMES, 1));
        execute(workload, routesTo(COMES));
        assertEquals("", connects(COMES, 1));
        assertTrue(connects(STAYS, 1).contains("lost"), "a route that is gone must be closed");
    }

    /** The neighbor's address needs no route of its own, so the new rules alone withdraw it. */
    @Test
    void whatAChangeWithdrawsIsClosedBeforeARouteIsWritten() throws Exception {
        String neighbor = address(peer);
        execute(workload, routesTo(List.of(neighbor), STAYS));
        waitFor(neighbor);
        everyIpCommandTakes(2);

        CompletableFuture<Void> change = CompletableFuture.runAsync(() -> execute(workload, routesTo(STAYS, COMES)));
        while (connects(neighbor, 1).isEmpty()) {
            assertFalse(change.isDone(), "the neighbor stayed open");
        }
        assertFalse(change.isDone(), "the neighbor stayed open until the routes were written");
        change.get(30, TimeUnit.SECONDS);

        assertEquals("", connects(COMES, 1));
    }

    private void waitFor(String address) {
        execute(workload, "until " + connect(address) + "; do sleep 0.1; done");
    }

    /** As when Docker holds the kernel's network lock. */
    private void everyIpCommandTakes(int seconds) {
        execute(workload, "real=$(command -v ip) && mkdir -p /usr/local/sbin && printf"
                + " '#!/bin/sh\\nsleep " + seconds + "\\nexec %s \"$@\"\\n' \"$real\" > /usr/local/sbin/ip"
                + " && chmod +x /usr/local/sbin/ip");
    }

    private String routesTo(String... destinations) {
        return routesTo(List.of(), destinations);
    }

    private String routesTo(List<String> neighbors, String... destinations) {
        String gateway = address(peer);
        String source = address(workload);
        return VpcRoutingCommands.endpoint(source, "eth0", neighbors.stream()
                .map(neighbor -> new VpcRoutingCommands.LocalRoute(Cidr4.parse(neighbor + "/32").orElseThrow(), true))
                .toList(), List.of(destinations).stream()
                .map(destination -> new VpcRoutingCommands.Hop(destination, gateway, "eth0", false)).toList(),
                List.of(), List.of(), List.of(), false, null, List.of());
    }

    private String address(String container) {
        return docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().get("bridge")
                .getIpAddress();
    }

    /** Connects {@code times} times, ten a second, each within half a second; returns a line for each that fails. */
    private String connects(String address, int times) {
        return execute(workload, "for i in $(seq " + times + "); do " + connect(address)
                + " || echo \"$i lost\"; sleep 0.1; done");
    }

    private static String connect(String address) {
        return "socat -u /dev/null TCP:" + address + ":80,connect-timeout=0.5 2> /dev/null";
    }

    private String execute(String container, String script) {
        ContainerExec.Result result = ContainerExec.run(docker, container, new String[]{"sh", "-c", script}, 30)
                .throwIfTimedOut(container);
        assertEquals(0L, result.exitCode(), result.summary());
        return result.stdout();
    }
}
