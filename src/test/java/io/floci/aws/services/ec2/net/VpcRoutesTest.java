package io.floci.aws.services.ec2.net;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How Floci reads a run of {@link VpcRoutes#script}: the routes it set, and what it reports of the others; and how the
 * script sets a blackhole around the addresses the namespace has to reach, run by a shell with a stand-in {@code ip}.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class VpcRoutesTest {

    @TempDir
    Path directory;

    /** As a run reports it, stdout and stderr together, in any order. */
    private static final String OUTPUT = """
            left out the route to 192.0.2.0/24: it covers an address the namespace reaches Floci at
              set the route to 10.100.0.0/16
            kept the route to 10.101.0.0/16 that is not Floci's

            set the route to 192.0.2.7/32
            could not delete 10.90.0.0/16
            """;

    @Test
    void theRoutesSetAreThoseTheRunReportsItSet() {
        VpcRoutes.Entry set = new VpcRoutes.Entry("10.100.0.0/16", "10.0.1.5", "i-1");
        VpcRoutes.Entry blackhole = new VpcRoutes.Entry("192.0.2.7/32", null, "i-stopped");
        VpcRoutes.Entry leftOut = new VpcRoutes.Entry("192.0.2.0/24", "10.0.1.5", "i-1");
        VpcRoutes.Entry kept = new VpcRoutes.Entry("10.101.0.0/16", "10.0.1.5", "i-1");
        VpcRoutes.Entry invalid = new VpcRoutes.Entry("not-a-cidr", "10.0.1.5", "i-1");
        List<VpcRoutes.Entry> due = List.of(set, blackhole, leftOut, kept, invalid);

        assertEquals(List.of(set, blackhole), VpcRoutes.setBy(due, OUTPUT));
        // Output that couldn't be read reports none set.
        assertEquals(List.of(), VpcRoutes.setBy(due, "(output unavailable: docker is down)"));
        assertEquals(List.of(), VpcRoutes.setBy(due, null));
    }

    @Test
    void whatIsLoggedIsTheReportsOfTheRoutesLeftAsIs() {
        assertEquals("""
                left out the route to 192.0.2.0/24: it covers an address the namespace reaches Floci at
                kept the route to 10.101.0.0/16 that is not Floci's

                could not delete 10.90.0.0/16""", VpcRoutes.unsetReports(OUTPUT));
        assertEquals("", VpcRoutes.unsetReports("set the route to 10.100.0.0/16\n"));
        assertEquals("", VpcRoutes.unsetReports(null));
    }

    /** Docker's gateway is the first address of a VPC's block, so its first subnet always holds one. */
    @Test
    void aBlackholeInsideTheNamespacesNetworkIsSetAroundTheAddressesItReachesFlociAt() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.0/24", null, null),
                new VpcRoutes.Entry("10.0.2.0/24", null, null));

        Run run = run(due, "");

        assertEquals(0, run.exit(), run.output());
        // All of 10.0.0.0/24 but the gateway 10.0.0.1 and Floci's 10.0.0.6.
        assertEquals(blackholes("10.0.0.0/32", "10.0.0.2/31", "10.0.0.4/31", "10.0.0.7/32", "10.0.0.8/29",
                "10.0.0.16/28", "10.0.0.32/27", "10.0.0.64/26", "10.0.0.128/25", "10.0.2.0/24"), run.set());
        assertEquals(due, VpcRoutes.setBy(due, run.output()));
        assertEquals("", VpcRoutes.unsetReports(run.output()));
    }

    /** The router of a tunnel, which the packets inside the tunnel are sent to, is on the VPC's network as well. */
    @Test
    void aBlackholeIsSetAroundTheRoutersOfTunnels() throws Exception {
        Run run = run(List.of(new VpcRoutes.Entry("10.0.3.0/30", null, null),
                new VpcRoutes.Entry("10.98.0.0/16", "10.0.3.2", null, true)), "");

        assertEquals(0, run.exit(), run.output());
        assertEquals(List.of("ip link add flp0a000302 mtu 1430 type ipip local 10.0.0.9 remote 10.0.3.2",
                "ip -4 route replace 10.98.0.0/16 dev flp0a000302 src 10.0.0.9 proto 252",
                "ip -4 route replace blackhole 10.0.3.0/31 proto 252",
                "ip -4 route replace blackhole 10.0.3.3/32 proto 252"), run.set());
    }

    /** Where the default route leaves by another network, as an instance's does, and Floci by an address given to it. */
    @Test
    void aBlackholeSparesTheNetworksGatewayAndTheAddressesFlociComesFromButARouteThroughAGatewayDoesNot()
            throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.0/29", null, null),
                new VpcRoutes.Entry("10.0.4.0/24", "10.0.1.5", "i-1"));

        Run run = run(VpcRoutes.script(due, List.of("floci"), List.of(), List.of("10.0.0.2", "10.0.4.7")),
                "172.17.0.1", "");

        assertEquals(0, run.exit(), run.output());
        List<String> expected = new ArrayList<>(List.of("ip -4 route replace 10.0.4.0/24 via 10.0.1.5 proto 252"));
        expected.addAll(blackholes("10.0.0.0/32", "10.0.0.3/32", "10.0.0.4/31", "10.0.0.7/32"));
        assertEquals(expected, run.set());
        assertEquals(due, VpcRoutes.setBy(due, run.output()));
    }

    /** In parts it would be more specific than the connected route, and take the VPC's own traffic with it. */
    @Test
    void aBlackholeWiderThanTheNamespacesNetworkIsLeftOutAsAWhole() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.0/8", null, null));

        Run run = run(due, "");

        assertEquals(0, run.exit(), run.output());
        assertEquals(List.of(), run.set());
        assertEquals("left out the route to 10.0.0.0/8: it covers an address the namespace reaches Floci at",
                VpcRoutes.unsetReports(run.output()));
    }

    /** One that is one of those addresses has nothing left to set, and a route through a gateway is never split. */
    @Test
    void aRouteToSuchAnAddressAndOneThroughAGatewayAreLeftOut() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.1/32", null, null),
                new VpcRoutes.Entry("10.0.0.0/24", "10.0.1.5", "i-1"));

        Run run = run(due, "");

        assertEquals(0, run.exit(), run.output());
        assertEquals(List.of(), run.set());
        assertEquals(List.of(), VpcRoutes.setBy(due, run.output()));
    }

    /** Its blocks would win over a wider route in them: AWS sends traffic to the most specific route that matches. */
    @Test
    void aBlackholeLeavesTheRangeOfAMoreSpecificRouteToIt() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.0/24", null, null),
                new VpcRoutes.Entry("10.0.0.32/27", "10.0.1.5", "i-1"),
                new VpcRoutes.Entry("10.0.0.64/26", "10.0.1.6", "i-2"),
                new VpcRoutes.Entry("10.0.0.160/27", "10.0.1.5", "i-1"),
                new VpcRoutes.Entry("10.0.0.0/20", "10.0.1.7", "i-3"));

        Run run = run(VpcRoutes.script(due, List.of("10.0.255.1")), "172.17.0.1", "");

        assertEquals(0, run.exit(), run.output());
        List<String> expected = new ArrayList<>(List.of("ip -4 route replace 10.0.0.32/27 via 10.0.1.5 proto 252",
                "ip -4 route replace 10.0.0.64/26 via 10.0.1.6 proto 252",
                "ip -4 route replace 10.0.0.160/27 via 10.0.1.5 proto 252",
                "ip -4 route replace 10.0.0.0/20 via 10.0.1.7 proto 252"));
        // The last block is wider than the third route, which wins over it.
        expected.addAll(blackholes("10.0.0.0/32", "10.0.0.2/31", "10.0.0.4/30", "10.0.0.8/29", "10.0.0.16/28",
                "10.0.0.128/25"));
        assertEquals(expected, run.set());
        assertEquals(due, VpcRoutes.setBy(due, run.output()));
    }

    /** Its traffic would otherwise go straight onto the VPC's network, past both routes. */
    @Test
    void aBlackholeKeepsTheRangeOfAMoreSpecificRouteThatIsNotSet() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.0/24", null, null),
                new VpcRoutes.Entry("10.0.0.0/25", "10.0.1.5", "i-1"),
                new VpcRoutes.Entry("10.0.0.128/25", "10.0.1.5", "i-1"));

        Run run = run(due, "10.0.0.128/25 via 10.0.1.5");

        assertEquals(1, run.exit(), run.output());
        assertEquals(blackholes("10.0.0.0/32", "10.0.0.2/31", "10.0.0.4/31", "10.0.0.7/32", "10.0.0.8/29",
                "10.0.0.16/28", "10.0.0.32/27", "10.0.0.64/26", "10.0.0.128/25"), run.set());
        assertEquals(List.of(due.get(0)), VpcRoutes.setBy(due, run.output()));
    }

    /** Set whole, it would drop what Docker's gateway sends and is sent. */
    @Test
    void aBlackholeWithNothingLeftToDropIsLeftOut() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.0/31", null, null),
                new VpcRoutes.Entry("10.0.0.0/32", "10.0.1.5", "i-1"));

        Run run = run(VpcRoutes.script(due, List.of("10.0.255.1")), "172.17.0.1", "");

        assertEquals(0, run.exit(), run.output());
        assertEquals(List.of("ip -4 route replace 10.0.0.0/32 via 10.0.1.5 proto 252"), run.set());
        assertEquals(List.of(due.get(1)), VpcRoutes.setBy(due, run.output()));
    }

    /** The blackhole of the last run covers the router until this run has set it around the router. */
    @Test
    void aRouteThroughARouterInABlackholeIsSet() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.8/29", null, null),
                new VpcRoutes.Entry("10.98.0.0/16", "10.0.0.12", null, true));

        Run run = run(due, "");

        assertEquals(0, run.exit(), run.output());
        // As large as the network's 1450 bytes take with the router's IP header around them.
        List<String> expected = new ArrayList<>(List.of(
                "ip link add flp0a00000c mtu 1430 type ipip local 10.0.0.9 remote 10.0.0.12",
                "ip -4 route replace 10.98.0.0/16 dev flp0a00000c src 10.0.0.9 proto 252"));
        expected.addAll(blackholes("10.0.0.8/30", "10.0.0.13/32", "10.0.0.14/31"));
        assertEquals(expected, run.set());
        assertEquals(due, VpcRoutes.setBy(due, run.output()));
    }

    @Test
    void aBlackholeSetInPartOnlyFailsTheRunAndIsNotReportedSet() throws Exception {
        List<VpcRoutes.Entry> due = List.of(new VpcRoutes.Entry("10.0.0.0/24", null, null));

        Run run = run(due, "blackhole 10.0.0.64/26");

        assertEquals(1, run.exit(), run.output());
        assertEquals(List.of(), VpcRoutes.setBy(due, run.output()));
        assertEquals("could not route 10.0.0.64/26 blackhole", VpcRoutes.unsetReports(run.output()));
        assertTrue(run.set().containsAll(blackholes("10.0.0.32/27", "10.0.0.128/25")), run.set().toString());
    }

    private static List<String> blackholes(String... destinations) {
        return List.of(destinations).stream()
                .map(destination -> "ip -4 route replace blackhole " + destination + " proto 252").toList();
    }

    /**
     * Runs the script for {@code routes} in a namespace at 10.0.0.9 on the network 10.0.0.0/16 with the gateway
     * 10.0.0.1, which reaches Floci at 10.0.0.6, where setting a route to {@code refused} fails. No address is
     * looked up in its routes, as where a blackhole covers it.
     */
    private Run run(List<VpcRoutes.Entry> routes, String refused) throws Exception {
        return run(VpcRoutes.script(routes, List.of("floci")), "10.0.0.1", refused);
    }

    private Run run(String script, String defaultGateway, String refused) throws Exception {
        Path calls = directory.resolve("calls");
        Path output = directory.resolve("output");
        String stubs = """
                # The helper's file searches the VPC's domain, where musl ends with an answer that names no address.
                getent() { case "$2" in floci.) echo "10.0.0.6 STREAM floci" ;; floci) return 2 ;;
                    *) echo "$2 STREAM" ;; esac; }
                ip() {
                    case "$*" in
                        "-4 route show default") echo "default via $FLOCI_TEST_GATEWAY dev eth0" ;;
                        "-4 route show proto kernel") echo '10.0.0.0/16 dev eth0 scope link src 10.0.0.9' ;;
                        "-4 route show match 10.0.0.0/8") echo 'default via 10.0.0.1 dev eth0' ;;
                        "-4 route show match 10.0."*) echo 'default via 10.0.0.1 dev eth0'
                            echo '10.0.0.0/16 dev eth0 proto kernel scope link src 10.0.0.9' ;;
                        "-4 route get "*) echo 'RTNETLINK answers: Invalid argument' >&2; return 2 ;;
                        "link show dev eth0") echo '2: eth0@if5: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1450 qdisc noqueue' ;;
                        "link add "*) printf 'ip %s\n' "$*" >> "$FLOCI_TEST_CALLS" ;;
                        "route replace $FLOCI_TEST_REFUSED proto 252") return 2 ;;
                        "route replace "*) printf 'ip -4 %s\n' "$*" >> "$FLOCI_TEST_CALLS" ;;
                    esac
                }
                """;
        Files.createFile(calls);
        ProcessBuilder builder = new ProcessBuilder("sh", "-c", stubs + script)
                .redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().put("FLOCI_TEST_CALLS", calls.toString());
        builder.environment().put("FLOCI_TEST_GATEWAY", defaultGateway);
        builder.environment().put("FLOCI_TEST_REFUSED", refused);
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "The script did not finish");
            return new Run(process.exitValue(), Files.readAllLines(calls), Files.readString(output));
        } finally {
            process.destroyForcibly();
        }
    }

    /** A run of the script: its exit code, the tunnels and routes it set in order, and its output. */
    private record Run(int exit, List<String> set, String output) {}
}
