package io.floci.aws.services.ec2.net;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the scripts that change a namespace's routes and rules, with stand-ins for {@code ip} and {@code nft}. */
@EnabledOnOs(OS.LINUX)
@ResourceLock(ParallelLocks.PORTS)
class VpcRouteChangeTest {
    private static final String SHOW = "ip -4 route show table main proto 186";
    private static final String BATCH = "ip -4 -batch -";
    private static final String NEIGHBORS = "ip -4 -force -batch -";
    /** What {@code ip} refuses when each entry that it removes is there again. */
    private static final String BUSY = "busy";
    private static final String RULES = "nft -f -";

    @TempDir
    Path directory;
    /** Whether the namespace has no rule when the script starts. */
    private boolean closed;

    @Test
    void onlyTheDestinationsWhoseRouteChangesAreClosedMeanwhile() throws Exception {
        Run result = run(endpoint(List.of(hop("192.0.2.1"), hop("192.0.2.2")), List.of("192.0.2.4", "192.0.2.5")), """
                192.0.2.1 via 10.0.1.10 dev eth1 src 10.0.2.10\s
                192.0.2.2 dev eth1 scope link src 10.0.2.10\s
                192.0.2.3 via 10.0.1.10 dev eth1 src 10.0.2.10\s
                192.0.2.4 dev eth1 scope link src 10.0.2.10\s
                """, null);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES, NEIGHBORS, BATCH, RULES), result.commands());
        assertEquals(List.of("neigh flush to 10.0.1.10/32 dev eth1"), result.calls().get(2).input());
        assertEquals(List.of("route del 192.0.2.3/32 proto 186",
                "route replace 192.0.2.2/32 via 10.0.1.10 dev eth1 src 10.0.2.10 proto 186",
                "route replace 192.0.2.5/32 dev eth1 scope link src 10.0.2.10 proto 186"),
                result.calls().get(3).input());
        List<String> rules = result.calls().getLast().input();
        List<String> closing = new ArrayList<>(rules);
        closing.add("insert rule inet floci_vpc_routes egress ip daddr { 192.0.2.2, 192.0.2.3, 192.0.2.5 } counter drop");
        assertEquals(closing, result.calls().get(1).input());
        assertTrue(rules.contains("flush chain inet floci_vpc_routes egress"));
        assertTrue(rules.contains("add rule inet floci_vpc_routes egress ip daddr 192.0.2.1 oifname \"eth1\" counter accept"));
        assertTrue(rules.contains("add rule inet floci_vpc_routes egress ip daddr 192.0.2.5 counter drop"));
    }

    @Test
    void withoutARouteToChangeTheNewRulesReplaceTheOldOnesInOneStep() throws Exception {
        Run result = run(endpoint(List.of(), List.of("192.0.2.4")), "192.0.2.4 dev eth1 scope link src 10.0.2.10 \n", null);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES), result.commands());
    }

    @Test
    void aRouteWithoutAWholeAddressEndsTheScriptBeforeAnythingChanges() throws Exception {
        for (String cut : List.of("v eth1", ".1 dev eth1", "0.1 dev eth1", "2.0.2.1. dev eth1", "192.0..1 dev eth1",
                "1.192.0.2.1 dev eth1", "192.0.2.0/ dev eth1", "192.0.2.0/33 dev eth1", "192.0.2.0/2/4 dev eth1",
                "192.0.2/24 dev eth1", "192.0.2.0/2", "192.0.2.1", "dev")) {
            Run result = run(endpoint(List.of(hop("192.0.2.1")), List.of()), cut + " \n", null);

            assertEquals(1, result.exit(), cut);
            assertEquals(List.of(SHOW), result.commands(), cut);
        }
    }

    /** Catches: nft refuses a set with a range and an address of it, and a connection had no route for a moment. */
    @Test
    void aRangeComesBeforeItsAddressesGoAndGoesAfterTheyHaveCome() throws Exception {
        String way = " via 10.0.1.10 dev eth1 src 10.0.2.10";
        String closing = "insert rule inet floci_vpc_routes egress ip daddr ";

        Run toRange = run(endpoint(List.of(hop("192.0.2.0/24")), List.of()), "192.0.2.1" + way + " \n", null);

        assertEquals(0, toRange.exit());
        assertEquals(List.of("route replace 192.0.2.0/24" + way + " proto 186", "route del 192.0.2.1/32 proto 186"),
                toRange.calls().get(3).input());
        assertEquals(List.of(closing + "192.0.2.0/24 counter drop", closing + "{ 192.0.2.1 } counter drop"),
                toRange.calls().get(1).input().stream().filter(line -> line.startsWith("insert")).toList());
        assertTrue(toRange.rulesInForce().contains(
                "add rule inet floci_vpc_routes egress ip daddr 192.0.2.0/24 oifname \"eth1\" counter accept"));

        Run toList = run(endpoint(List.of(hop("192.0.2.1")), List.of()), "192.0.2.0/24" + way + " \n", null);

        assertEquals(List.of("route replace 192.0.2.1/32" + way + " proto 186", "route del 192.0.2.0/24 proto 186"),
                toList.calls().get(3).input());
        assertEquals(List.of(closing + "192.0.2.0/24 counter drop", closing + "{ 192.0.2.1 } counter drop"),
                toList.calls().get(1).input().stream().filter(line -> line.startsWith("insert")).toList());

        Run kept = run(endpoint(List.of(hop("192.0.2.0/24")), List.of()), "192.0.2.0/24" + way + " \n", null);

        assertEquals(List.of(SHOW, RULES, NEIGHBORS), kept.commands());
    }

    @Test
    void aDeniedAddressIsRefusedAheadOfItsRange() throws Exception {
        List<String> rules = run(endpoint(List.of(hop("192.0.2.0/24")), List.of("192.0.2.4")), "", null).rulesInForce();

        int denied = rules.indexOf("add rule inet floci_vpc_routes egress ip daddr 192.0.2.4 counter drop");
        int range = rules.indexOf(
                "add rule inet floci_vpc_routes egress ip daddr 192.0.2.0/24 oifname \"eth1\" counter accept");
        assertTrue(denied >= 0 && denied < range, rules.toString());
    }

    @Test
    void aNewNamespaceIsOpenedOnlyWithItsRoutes() throws Exception {
        closed = true;
        Run result = run(endpoint(List.of(hop("192.0.2.1")), List.of()), "", null);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES, NEIGHBORS, BATCH, RULES), result.commands());
        assertCloses(result.calls().get(1).input());
        assertTrue(result.rulesInForce().contains(
                "add rule inet floci_vpc_routes egress ip daddr 192.0.2.1 oifname \"eth1\" counter accept"));
    }

    /** Catches: a namespace that its guard had closed was open from the first command until the one that failed. */
    @Test
    void aClosedNamespaceStaysClosedWhenACommandIsRefused() throws Exception {
        closed = true;
        for (String refused : List.of("neigh flush", "route del", "route replace")) {
            Run result = run(endpoint(List.of(hop("192.0.2.1")), List.of()),
                    "192.0.2.3 via 10.0.1.10 dev eth1 src 10.0.2.10 \n", refused);

            assertEquals(42, result.exit(), refused);
            assertCloses(result.rulesInForce());
        }
    }

    @Test
    void aClosedNamespaceIsOpenedAlsoWhenNoRouteChanges() throws Exception {
        closed = true;
        Run result = run(endpoint(List.of(), List.of("192.0.2.4")), "192.0.2.4 dev eth1 scope link src 10.0.2.10 \n", null);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES, RULES), result.commands());
        assertTrue(result.rulesInForce().contains("add rule inet floci_vpc_routes egress counter drop"));
    }

    private static void assertCloses(List<String> given) {
        assertEquals(4, given.size(), given.toString());
        assertEquals("flush table inet floci_vpc_routes", given.getLast());
        assertTrue(given.subList(0, 3).stream().allMatch(line -> line.startsWith("add table ") || line.startsWith("add chain ")
                && line.endsWith("policy drop; }")), given.toString());
    }

    @Test
    void aRefusedCommandLeavesTheNewRulesWithTheChangingDestinationsClosed() throws Exception {
        for (String refused : List.of("neigh flush", "route del", "route replace")) {
            Run result = run(endpoint(List.of(hop("192.0.2.1")), List.of()),
                    "192.0.2.3 via 10.0.1.10 dev eth1 src 10.0.2.10 \n", refused);

            assertEquals(42, result.exit(), refused);
            assertEquals("neigh flush".equals(refused) ? List.of(SHOW, RULES, NEIGHBORS)
                    : List.of(SHOW, RULES, NEIGHBORS, BATCH), result.commands(), refused);
            assertTrue(result.calls().get(1).input().contains("flush chain inet floci_vpc_routes egress"), refused);
            assertTrue(result.calls().get(1).input().getLast().contains("{ 192.0.2.3, 192.0.2.1 } counter drop"));
        }
    }

    /** The routes stay as they are then, and so do the rules: nft takes all of a transaction or nothing. */
    @Test
    void refusedRulesEndTheScriptBeforeARouteIsWritten() throws Exception {
        Run result = run(endpoint(List.of(hop("192.0.2.1")), List.of()), "", "nft");

        assertEquals(43, result.exit());
        assertEquals(List.of(SHOW, RULES), result.commands());
    }

    /** Its destination keeps the route of the interface, so nothing but the rules withdraws it. */
    @Test
    void aWithdrawnLocalRangeIsClosedBeforeARouteIsWritten() throws Exception {
        List<VpcRoutingCommands.LocalRoute> range = List.of(
                new VpcRoutingCommands.LocalRoute(Cidr4.parse("10.0.3.0/24").orElseThrow(), true));
        String accept = "add rule inet floci_vpc_routes egress ip daddr 10.0.3.0/24 counter accept";
        String routes = "192.0.2.1 via 10.0.1.10 dev eth1 src 10.0.2.10 \n";

        assertTrue(run(local(range, hop("192.0.2.1")), routes, null).rulesInForce().contains(accept));

        for (List<VpcRoutingCommands.Hop> hops : List.of(List.of(hop("192.0.2.1")),
                List.of(hop("192.0.2.1"), hop("192.0.2.2")))) {
            Run result = run(local(List.of(), hops.toArray(VpcRoutingCommands.Hop[]::new)), routes, "neigh flush");
            assertEquals(42, result.exit());
            assertEquals(NEIGHBORS, result.commands().getLast());
            assertFalse(result.rulesInForce().contains(accept), result.rulesInForce().toString());
            assertTrue(result.rulesInForce().contains("flush chain inet floci_vpc_routes egress"));
        }
    }

    @Test
    void aRemovedGatewayEndpointIsClosedBeforeItsRouteIsWritten() throws Exception {
        List<VpcRoutingCommands.GatewayApi> s3 = List.of(
                new VpcRoutingCommands.GatewayApi(List.of("192.0.2.3"), "172.18.0.9", 4566, "172.18.0.9", 4566));
        Run added = run(gatewayEndpoints(s3), "192.0.2.3 dev eth1 scope link src 10.0.2.10 \n", null);
        assertTrue(added.rulesInForce().stream().anyMatch(line -> line.contains("dnat to 172.18.0.9:4566")));

        Run removed = run(gatewayEndpoints(List.of()), "192.0.2.3 dev eth0 scope link src 10.0.2.10 \n", "route replace");

        assertEquals(42, removed.exit());
        List<String> rules = removed.rulesInForce();
        assertFalse(rules.stream().anyMatch(line -> line.contains("172.18.0.9")), rules.toString());
        assertTrue(rules.contains("flush chain ip floci_gateway_api destination"));
        assertTrue(rules.getLast().contains("{ 192.0.2.3 } counter drop"));
    }

    /** A retained namespace can hold the address that a next hop had before it was made again. */
    @Test
    void theNeighborsOfAllDistinctNextHopsAreRefreshed() throws Exception {
        Run result = run(endpoint(List.of(hop("192.0.2.1"), hop("203.0.113.2"),
                new VpcRoutingCommands.Hop("198.51.100.3", "172.18.0.4", "eth2", true)), List.of()), """
                192.0.2.1 via 10.0.1.10 dev eth1 src 10.0.2.10\s
                203.0.113.2 via 10.0.1.10 dev eth1 src 10.0.2.10\s
                198.51.100.3 via 172.18.0.4 dev eth2 src 10.0.2.10\s
                """, null);

        assertEquals(List.of(SHOW, RULES, NEIGHBORS), result.commands());
        assertEquals(List.of("neigh flush to 10.0.1.10/32 dev eth1", "neigh flush to 172.18.0.4/32 dev eth2"),
                result.calls().get(2).input());
        assertTrue(result.rulesInForce().contains("add rule inet floci_vpc_routes egress"
                + " ip daddr 198.51.100.3 oifname \"eth2\" ct state established,related counter accept"));
    }

    /** A namespace that sends makes the entry again as often as {@code ip} removes it. */
    @Test
    void aNeighborThatComesBackAtOnceLeavesTheNamespaceOpen() throws Exception {
        Run result = run(endpoint(List.of(hop("192.0.2.1"),
                new VpcRoutingCommands.Hop("198.51.100.3", "172.18.0.4", "eth2", true)), List.of()), "", BUSY);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES, NEIGHBORS, BATCH, RULES), result.commands());
        assertEquals(List.of("neigh flush to 10.0.1.10/32 dev eth1", "neigh flush to 172.18.0.4/32 dev eth2"),
                result.calls().get(2).input());
        assertFalse(result.rulesInForce().getLast().startsWith("insert rule"), result.rulesInForce().toString());
    }

    /** Nobody knows then whether the former address is gone. */
    @Test
    void aFlushThatEndsWithoutItsReasonLeavesTheNamespaceClosed() throws Exception {
        for (Map.Entry<String, Integer> end : Map.of("silent", 1, "unnamed", 42, "killed", 137, BUSY + " killed", 137,
                BUSY + " unknown", 42).entrySet()) {
            Run result = run(endpoint(List.of(hop("192.0.2.1")), List.of()), "", end.getKey());

            assertEquals(end.getValue(), result.exit(), end.getKey());
            assertEquals(List.of(SHOW, RULES, NEIGHBORS), result.commands(), end.getKey());
            assertTrue(result.rulesInForce().getLast().contains("{ 192.0.2.1 } counter drop"), end.getKey());
        }
    }

    @Test
    void aNatGatewayForwardsOverEveryRouteThatStays() throws Exception {
        String script = VpcRoutingCommands.nat("198.51.100.1", Cidr4.parse("10.0.0.0/16").orElseThrow(),
                "eth0", "eth1", List.of(hop("192.0.2.1"), hop("192.0.2.2")));
        Run result = run(script, "192.0.2.1 via 10.0.1.10 dev eth1 \n192.0.2.3 via 10.0.1.10 dev eth1 \n", null);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES, BATCH, RULES), result.commands());
        assertEquals("insert rule inet floci_public_nat forwarding ip daddr { 192.0.2.3, 192.0.2.2 } counter drop",
                result.calls().get(1).input().getLast());
        assertEquals(List.of("route flush default", "address replace 198.51.100.1/32 dev lo",
                "route del 192.0.2.3/32 proto 186", "route replace 192.0.2.2/32 via 10.0.1.10 dev eth1 proto 186"),
                result.calls().get(2).input());
    }

    @Test
    void theAwsApiAnswersEveryCallerThatStays() throws Exception {
        String script = VpcRoutingCommands.publicApi("192.0.2.1", "172.18.0.1", 4566, 4566, "eth1", List.of(
                new VpcRoutingCommands.Hop("172.18.0.2", "240.0.0.2", "eth1", true),
                new VpcRoutingCommands.Hop("172.18.0.3", "240.0.0.3", "eth1", true)));
        Run result = run(script, "172.18.0.2 via 240.0.0.2 dev eth1 src 192.0.2.1 \n", null);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES, BATCH, RULES), result.commands());
        assertEquals("insert rule inet floci_public_api egress ip daddr { 172.18.0.3 } counter drop",
                result.calls().get(1).input().getLast());
        assertEquals(List.of("route flush default dev eth1", "address replace 192.0.2.1/32 dev lo",
                "route replace 172.18.0.3/32 via 240.0.0.3 dev eth1 src 192.0.2.1 proto 186"),
                result.calls().get(2).input());
    }

    private static VpcRoutingCommands.Hop hop(String destination) {
        return new VpcRoutingCommands.Hop(destination, "10.0.1.10", "eth1", false);
    }

    private static String local(List<VpcRoutingCommands.LocalRoute> ranges, VpcRoutingCommands.Hop... hops) {
        return VpcRoutingCommands.endpoint("10.0.2.10", "eth1", ranges, List.of(hops), List.of(), List.of(), List.of(),
                false, null, List.of());
    }

    /** A namespace whose Gateway endpoints lead to {@code apis}; without one, S3's address is a denied destination. */
    private static String gatewayEndpoints(List<VpcRoutingCommands.GatewayApi> apis) {
        return VpcRoutingCommands.endpointWithFrontends("10.0.2.10", "eth1", List.of(), List.of(),
                apis.isEmpty() ? List.of("192.0.2.3") : List.of(), List.of(), List.of(), false, null, List.of(),
                List.of(), null, List.of(), null, List.of(), List.of(), ClosedDevices.NONE,
                VpcRoutingCommands.gatewayRoutes("10.0.2.10", "eth0", apis),
                VpcRoutingCommands.gatewayApi("10.0.2.10", "172.18.0.10", "eth0", apis));
    }

    private static String endpoint(List<VpcRoutingCommands.Hop> hops, List<String> denied) {
        return VpcRoutingCommands.endpoint("10.0.2.10", "eth1", List.of(), hops, denied, List.of(), List.of(), false,
                null, List.of());
    }

    @Test
    void theRulesOfAThousandCallersReachTheNamespaceWhole() throws Exception {
        List<VpcRoutingCommands.Hop> callers = IntStream.range(0, 1000)
                .mapToObj(i -> new VpcRoutingCommands.Hop("10.0." + i / 250 + "." + (i % 250 + 1), "100.64.0.2", "eth1", true))
                .toList();
        String script = VpcRoutingCommands.publicApi("192.0.2.1", "172.18.0.2", 4566, "172.18.0.2", 443, "eth1",
                callers, "172.18.0.2", callers);

        Run result = run(script, "", null);

        assertEquals(0, result.exit());
        assertEquals(List.of(SHOW, RULES, BATCH, RULES), result.commands());
        List<String> rules = result.rulesInForce();
        assertEquals(4000, rules.stream().filter(rule -> rule.contains("{ 80, 443 }")).count());
        assertTrue(rules.getLast().contains("10.0.3.250"));
        assertEquals(1000, result.calls().get(2).input().stream().filter(line -> line.startsWith("route replace")).count());
    }

    @Test
    void aLongScriptEndsWithTheStatusOfTheCommandThatFails() throws Exception {
        String script = "set -eu\n: '" + "x".repeat(3 * VpcRoutingCommands.ARGUMENT_LENGTH) + "'\nnft -f - <<EOF\nrule\nEOF\nip after\n";

        Run result = run(script, "", "nft");

        assertEquals(43, result.exit());
        assertEquals(List.of(RULES), result.commands());
    }

    /** Catches: a child that writes the script into a pipe loses a part of it when a signal interrupts it. */
    @Test
    void aScriptOfManyArgumentsIsPutTogetherWithoutAChild() throws Exception {
        String script = "set -eu\n: '" + "x".repeat(11 * VpcRoutingCommands.ARGUMENT_LENGTH) + "'\nnft -f - <<EOF\nrule\nEOF\n";
        String[] command = VpcRoutingCommands.shell("", script);

        assertEquals("eval \"${1}${2}${3}${4}${5}${6}${7}${8}${9}${10}${11}${12}\"", command[2]);
        assertEquals(script, String.join("", List.of(command).subList(4, command.length)));
        Run result = run(script, "", null);
        assertEquals(0, result.exit());
        assertEquals(List.of(RULES), result.commands());
    }

    /**
     * Runs {@code script} in a namespace that has {@code routes}, where {@code ip} refuses lines that begin with
     * {@code refused}, or {@code nft} everything. The question whether it has rules is not among the calls. No program
     * but these two starts: one that fails in front of a pipe would go unseen. Nor does the script {@code read} a list: BusyBox's shell forgets the part of a line that it has
     * when a child ends while it waits for the rest, and goes on as if the line began there.
     */
    private Run run(String script, String routes, String refused) throws Exception {
        Path calls = directory.resolve("calls");
        Files.deleteIfExists(calls);
        String stubs = """
                ip() {
                    printf '> ip %s\\n' "$*" >> "$FLOCI_TEST_CALLS"
                    case "$*" in
                        "-4 route show table main proto 186") printf '%s' "$FLOCI_TEST_ROUTES" ;;
                        "-4 -batch -")
                            while IFS= command read -r line; do
                                [ -n "$line" ] || continue
                                printf '%s\\n' "$line" >> "$FLOCI_TEST_CALLS"
                                case "$line" in "$FLOCI_TEST_REFUSED"*) return 42 ;; esac
                            done ;;
                        "-4 -force -batch -")
                            count=0 result=0
                            while IFS= command read -r line; do
                                count=$((count + 1))
                                printf '%s\\n' "$line" >> "$FLOCI_TEST_CALLS"
                                case "$FLOCI_TEST_REFUSED" in
                                    busy*) echo '*** Flush not complete bailing out after 10 rounds' ;;
                                    unnamed) ;;
                                    silent) return 1 ;;
                                    killed) return 137 ;;
                                    'neigh flush') echo 'Cannot find device "eth1"' ;;
                                    *) continue ;;
                                esac
                                echo "Command failed -:$count"
                                case "$FLOCI_TEST_REFUSED" in
                                    'busy killed') return 137 ;;
                                    'busy unknown') echo 'Failed to send flush request' ;;
                                esac
                                result=42
                            done
                            return "$result" ;;
                    esac
                }
                nft() {
                    case "$*" in "list chain "*) echo "$FLOCI_TEST_RULES"; return ;; esac
                    printf '> nft %s\\n' "$*" >> "$FLOCI_TEST_CALLS"
                    command cat >> "$FLOCI_TEST_CALLS"
                    [ "$FLOCI_TEST_REFUSED" != nft ] || return 43
                }
                cat() {
                    printf '> cat\\n' >> "$FLOCI_TEST_CALLS"
                    return 1
                }
                read() {
                    printf '> read\\n' >> "$FLOCI_TEST_CALLS"
                    command read "$@"
                }
                """;
        ProcessBuilder builder = new ProcessBuilder(VpcRoutingCommands.shell("", stubs + script))
                .redirectErrorStream(true).redirectOutput(directory.resolve("output").toFile());
        builder.environment().put("FLOCI_TEST_CALLS", calls.toString());
        builder.environment().put("FLOCI_TEST_ROUTES", routes);
        builder.environment().put("FLOCI_TEST_RULES", closed ? "policy drop;" : "counter packets 0 bytes 0 drop");
        builder.environment().put("FLOCI_TEST_REFUSED", refused == null ? "nothing" : refused);
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "The route command did not finish");
            List<Call> made = new ArrayList<>();
            for (String line : Files.readAllLines(calls)) {
                if (line.startsWith("> ")) {
                    made.add(new Call(line.substring(2), new ArrayList<>()));
                } else if (!line.isEmpty()) {
                    made.getLast().input().add(line);
                }
            }
            return new Run(process.exitValue(), made);
        } finally {
            process.destroyForcibly();
        }
    }

    /** One command with the lines it was given on its standard input. */
    private record Call(String command, List<String> input) {}

    private record Run(int exit, List<Call> calls) {
        List<String> commands() {
            return calls.stream().map(Call::command).toList();
        }

        /** What the last transaction of the script gave {@code nft}. */
        List<String> rulesInForce() {
            return calls.stream().filter(call -> RULES.equals(call.command())).toList().getLast().input();
        }
    }
}
