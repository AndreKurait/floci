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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real packets of connections that are open or begin while the routes of their namespace change. */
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
    private final String vpc = run + "-vpc";

    @BeforeEach
    void startTheWorkloadAndItsPeer() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker must be available for the route change test");
        String image = config.network().securityGroupEnforcement().helperImage();
        LocallyBuiltHelperImage.ensureBuilt(docker, builder, image, "floci/network-helper:local",
                "/docker/network-helper.Dockerfile");
        for (String name : List.of(workload, peer)) {
            lifecycle.createAndStart(builder.newContainer(image).withName(name).withNetworkMode("bridge")
                    .withCapAdd("NET_ADMIN").withIdleProcess().build());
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
        docker.listNetworksCmd().withNameFilter(vpc).exec()
                .forEach(network -> docker.removeNetworkCmd(network.getId()).exec());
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

    /** Catches: "argument list too long" from two hundred callers on, and no instance started any more. */
    @Test
    void aNamespaceTakesMoreRoutesThanOneArgumentHolds() {
        List<String> destinations = new ArrayList<>(IntStream.range(0, 1500)
                .mapToObj(i -> "198.18." + i / 250 + "." + (i % 250 + 1)).toList());
        destinations.add(STAYS);
        String script = routesTo(destinations.toArray(String[]::new));
        assertTrue(script.length() > 128 * 1024, "the script fits in one argument");

        execute(workload, script);

        assertEquals("1501", execute(workload, "ip -4 route show table main proto 186 | wc -l").strip());
        assertEquals("", connects(STAYS, 1));

        execute(workload, routesTo(destinations.subList(0, 1500).toArray(String[]::new)));

        assertEquals("1500", execute(workload, "ip -4 route show table main proto 186 | wc -l").strip());
        assertTrue(connects(STAYS, 1).contains("lost"), "a destination that leaves a long list must be closed");
    }

    /**
     * Catches: BusyBox's {@code read} forgets the part of a line that it has when a child ends while it waits for the
     * rest. It waits there once a list is longer than a pipe holds, so each child is held until the shell waits.
     */
    @Test
    void everyRouteOfALongListIsWrittenWhileChildrenEnd() {
        String childrenEnd = """
                me=$$
                (
                  read -r self rest < /proc/self/stat
                  while [ -d /proc/$me ]; do
                    for child in $(pgrep -P $me); do
                      [ $child != $self ] || continue
                      kill -STOP $child
                      until grep -q '^State:.S' /proc/$me/status; do [ -d /proc/$me ] || break; done
                      kill -CHLD $me
                      kill -CONT $child
                    done
                  done
                ) > /dev/null 2>&1 &
                """;
        String way = " via " + address(peer) + " dev eth0 src " + address(workload);
        for (int round = 0; round < 6; round++) {
            int left = round % 3;
            List<String> destinations = IntStream.range(0, 2400).filter(i -> i % 3 != left)
                    .mapToObj(i -> "198.18." + i / 250 + "." + (i % 250 + 1)).toList();

            execute(workload, childrenEnd + routesTo(destinations.toArray(String[]::new)));

            assertEquals(destinations.stream().map(destination -> destination + way).sorted().toList(),
                    execute(workload, "ip -4 route show table main proto 186").lines().map(String::strip).sorted()
                            .toList(), "round " + round);
        }
    }

    /**
     * Catches: a long script that a child of the shell writes into a pipe loses a part when a signal meets that child
     * while the pipe is full. Every child that is a shell gets the signal, those that write the lists for nft and ip too.
     */
    @Test
    void aLongScriptArrivesWholeWhileItsChildrenGetSignals() {
        execute(workload, """
                (
                  while :; do
                    for shell in $(pgrep -f '^sh -c eval'); do
                      for child in $(pgrep -x -P $shell sh); do
                        kill -STOP $shell
                        looks=0
                        until grep -q '^State:.S' /proc/$child/status || [ $looks -gt 50 ]; do looks=$((looks + 1)); done
                        kill -CHLD $child && echo >> /tmp/signals
                        kill -CONT $shell
                      done
                    done
                  done
                ) > /dev/null 2>&1 &
                """);
        String way = " via " + address(peer) + " dev eth0 src " + address(workload);
        for (int round = 0; round < 12; round++) {
            int left = round % 3;
            List<String> destinations = IntStream.range(0, 4500).filter(i -> i % 3 != left)
                    .mapToObj(i -> "198.18." + i / 250 + "." + (i % 250 + 1)).toList();
            String script = routesTo(destinations.toArray(String[]::new));
            assertTrue(script.length() > 2 * VpcRoutingCommands.ARGUMENT_LENGTH, "the script is short");

            execute(workload, script);

            assertEquals(destinations.stream().map(destination -> destination + way).sorted().toList(),
                    execute(workload, "ip -4 route show table main proto 186").lines().map(String::strip).sorted()
                            .toList(), "round " + round);
        }
        assertNotEquals("0", execute(workload, "cat /tmp/signals 2>/dev/null | wc -l").strip(), "no child got a signal");
    }

    /**
     * Catches: one dead shell for each change of a namespace with more than about a hundred next hops, as the child that
     * writes them for {@code ip} was left to the container's first process.
     */
    @Test
    void aChangeOfManyNextHopsLeavesNoDeadProcess() {
        execute(workload, "ip -4 address add 198.19.255.254/16 dev eth0");
        String script = VpcRoutingCommands.endpoint(address(workload), "eth0", List.of(), IntStream.range(0, 300)
                .mapToObj(i -> new VpcRoutingCommands.Hop("198.18." + i / 250 + "." + (i % 250 + 1),
                        "198.19." + i / 250 + "." + (i % 250 + 1), "eth0", false)).toList(),
                List.of(), List.of(), List.of(), false, null, List.of());
        assertEquals(300, script.lines().filter(line -> line.startsWith("neigh flush to ")).count());

        for (int pass = 0; pass < 3; pass++) {
            execute(workload, script);
        }

        assertEquals("300", execute(workload, "ip -4 route show table main proto 186 | wc -l").strip());
        assertEquals("", execute(workload, "sleep 0.5; grep -l '^State:.Z' /proc/[0-9]*/status || true").strip());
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

    /**
     * Catches: each repeat of a write that failed opened the namespace until its guard was back. The peer knocks all
     * the time, and its packets are counted where they arrive, so a try that met none shows.
     */
    @Test
    void aClosedNamespaceTakesNoPacketUntilItsRoutesAreWritten() {
        String own = address(workload);
        execute(workload, routesTo(STAYS));
        execute(workload, "socat -u UDP-RECV:90 CREATE:/tmp/heard > /dev/null 2>&1 &");
        execute(peer, "(while :; do echo knock; sleep 0.01; done) | socat -u - UDP-SENDTO:" + own + ":90 > /dev/null 2>&1 &");
        execute(workload, "until [ -s /tmp/heard ]; do sleep 0.05; done");
        execute(workload, """
                real=$(command -v ip)
                mkdir -p /usr/local/sbin
                cat > /usr/local/sbin/ip <<PROGRAM
                #!/bin/sh
                case "\\$*" in
                  *-force*) step=neighbors ;;
                  *-batch*) step=routes ;;
                  *) exec $real "\\$@" ;;
                esac
                sleep 0.3
                case "\\$(cat /tmp/fault)" in
                  "\\$step refused") exit 2 ;;
                  "\\$step killed") kill -KILL \\$PPID ;;
                esac
                exec $real "\\$@"
                PROGRAM
                chmod +x /usr/local/sbin/ip
                """);
        String guard = VpcRoutingCommands.endpointGuard();

        execute(workload, guard);
        execute(workload, "sleep 0.3");
        String heard = heard();
        for (String fault : List.of("neighbors refused", "routes refused", "routes killed")) {
            execute(workload, "echo " + fault + " > /tmp/fault");
            long came = packetsThatCame();
            ContainerExec.Result routes = ContainerExec.run(docker, workload,
                    VpcRoutingCommands.shell("", routesTo(STAYS, COMES)), 30).throwIfTimedOut(workload);
            assertNotEquals(0L, routes.exitCode(), "the script did not fail: " + fault);
            assertTrue(packetsThatCame() > came + 10, "the peer did not knock");
            assertEquals(heard, heard(), "the closed namespace took a packet: " + fault);
            execute(workload, guard);
        }
        execute(workload, "rm /usr/local/sbin/ip");
        execute(workload, routesTo(STAYS, COMES));

        execute(workload, "until [ $(wc -c < /tmp/heard) -gt " + heard + " ]; do sleep 0.05; done");
        assertEquals("", connects(COMES, 1));
    }

    /**
     * Catches: a namespace that opens again behind its guard. Docker does not end a command whose time is up, and the
     * last thing that a script for routes writes is the rules it was made with.
     */
    @Test
    void aScriptWhoseTimeIsUpOpensNothingBehindTheGuard() {
        HelperScripts scripts = new HelperScripts(docker);
        assertEquals(0, scripts.close(workload, VpcRoutingCommands.endpointGuard(), 20).exitCode());
        assertEquals(0, scripts.run(workload, routesTo(STAYS), 20).exitCode());
        waitFor(STAYS);
        everyIpCommandTakes(5);

        assertTrue(scripts.run(workload, routesTo(STAYS, COMES), 2).timedOut());
        assertEquals(0, scripts.close(workload, VpcRoutingCommands.endpointGuard(), 20).exitCode());

        // Each of its three commands waits for five seconds at most.
        execute(workload, "sleep 16");
        assertEquals("", execute(workload, "nft list table inet floci_vpc_routes | grep accept || true"));
        assertEquals("", execute(workload, "ls /dev/shm | grep floci-script || true"), "the script that was late");
        assertTrue(connects(STAYS, 1).contains("lost"));
        execute(workload, "rm /usr/local/sbin/ip");
        assertEquals(0, scripts.run(workload, routesTo(STAYS, COMES), 20).exitCode());
        assertEquals("", connects(COMES, 1));
    }

    /** Catches: a helper that another Floci left, with a script of it that goes on and writes its old routes. */
    @Test
    void aHelperThatComesKeepsNoScriptOfAFormerFloci() {
        HelperScripts former = new HelperScripts(docker);
        assertEquals(0, former.close(workload, VpcRoutingCommands.endpointGuard(), 20).exitCode());
        everyIpCommandTakes(5);
        assertTrue(former.run(workload, routesTo(STAYS), 2).timedOut());

        ContainerExec.Result taken = new HelperScripts(docker).close(workload,
                VpcRoutingCommands.guardedEndpoint("echo closed"), 20);

        assertEquals(0, taken.exitCode(), taken.summary());
        assertEquals("closed", taken.stdout().strip());
        assertEquals(1, former.run(workload, routesTo(STAYS), 20).exitCode(), "one that Docker begins only now");
        execute(workload, "sleep 16");
        assertEquals("", execute(workload, "nft list table inet floci_vpc_routes | grep accept || true"));
    }

    /** Catches: a helper that starts anew, without a rule, and is opened by what was asked for before it stopped. */
    @Test
    void aHelperThatStartsAnewTakesNoRoutesBeforeItsGuard() {
        HelperScripts scripts = new HelperScripts(docker);
        assertEquals(0, scripts.close(workload, VpcRoutingCommands.endpointGuard(), 20).exitCode());
        assertEquals(0, scripts.run(workload, routesTo(STAYS), 20).exitCode());

        docker.restartContainerCmd(workload).withTimeout(0).exec();

        ContainerExec.Result routes = scripts.run(workload, routesTo(STAYS), 20);
        assertEquals(1, routes.exitCode(), routes.summary());
        assertEquals("", execute(workload, "nft list tables | grep floci_vpc_routes || true"));
        assertEquals(0, scripts.close(workload, VpcRoutingCommands.endpointGuard(), 20).exitCode());
        assertEquals(0, scripts.run(workload, routesTo(STAYS), 20).exitCode());
    }

    private String heard() {
        return execute(workload, "sleep 0.1; wc -c < /tmp/heard").strip();
    }

    private long packetsThatCame() {
        return Long.parseLong(execute(workload, "cat /sys/class/net/eth0/statistics/rx_packets").strip());
    }

    /**
     * Catches: a connection to an instance that had just started hung until the kernel gave it up, after two minutes.
     * It had begun before the caller's namespace knew the instance's address, which lies on the network of the
     * caller's control interface, and so it had that interface's address for good.
     */
    @Test
    void aConnectionBegunBeforeItsRouteTakesTheRouteOnceItIsThere() {
        docker.createNetworkCmd().withName(vpc).withDriver("bridge").exec();
        for (String name : List.of(workload, peer)) {
            docker.connectToNetworkCmd().withNetworkId(vpc).withContainerId(name).exec();
        }
        String destination = address(peer);
        String control = address(workload);
        String own = address(workload, vpc);
        execute(peer, "socat TCP-LISTEN:81,fork,reuseaddr SYSTEM:'printf $SOCAT_PEERADDR' > /dev/null 2>&1 &");
        execute(workload, vpcRoutes(own, control, List.of()));

        execute(workload, "socat -u TCP:" + destination + ":81,connect-timeout=25 CREATE:/tmp/seen 2> /tmp/failure &");
        execute(workload, "until ss -tn state syn-sent | grep -q " + control + "; do sleep 0.05; done");
        execute(workload, vpcRoutes(own, control,
                List.of(new VpcRoutingCommands.Hop(destination, address(peer, vpc), "eth1", false))));

        assertEquals(own, execute(workload, "until [ -s /tmp/seen ] || [ -s /tmp/failure ]; do sleep 0.1; done;"
                + " cat /tmp/seen /tmp/failure 2> /dev/null || true"), "the address that the peer sees");
    }

    /** What the workload may reach by {@code eth1}, the interface of its VPC. */
    private static String vpcRoutes(String own, String control, List<VpcRoutingCommands.Hop> hops) {
        return VpcRoutingCommands.endpointWithFrontends(own, "eth1", List.of(), hops, List.of(), List.of(), List.of(),
                false, null, List.of(), List.of(), null, List.of(), null, List.of(), List.of(), ClosedDevices.NONE,
                Map.of(), VpcRoutingCommands.vpcSource(own, control, "eth1"));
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
        return address(container, "bridge");
    }

    private String address(String container, String network) {
        return docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().get(network)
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
        ContainerExec.Result result = ContainerExec.run(docker, container, VpcRoutingCommands.shell("", script), 30)
                .throwIfTimedOut(container);
        assertEquals(0L, result.exitCode(), result.summary());
        return result.stdout();
    }
}
