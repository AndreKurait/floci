package io.floci.aws.services.ec2;

import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Ec2MetadataRoutingTest {

    @ParameterizedTest
    @CsvSource({
        "172.17.0.1, 172.17.0.1",
        "240.10.0.1, 240.10.0.1",
        "host.docker.internal, 240.10.0.1",
        "255.255.255.254, 255.255.255.254"
    })
    void routedDockerHostReachesFirewallInspection(String host, String address, @TempDir Path directory)
            throws Exception {
        Map<String, String> environment = tools(directory, address,
                address + " dev eth0 src 240.10.0.2");

        int result = HelperShellFixture.run(Ec2MetadataProxy.ec2RoutingCommand(host, 9169, false),
                directory, environment);

        assertEquals(43, result, HelperShellFixture.output(directory));
        assertEquals("-w 2 -t nat -S OUTPUT\n", Files.readString(directory.resolve("firewall")));
    }

    /**
     * A started instance's resolver file searches the domain of its VPC. For a name of one label, musl's resolver ends
     * with that domain's answer, so the name is found as it stands, or in the hosts file, where it has no dot.
     */
    @ParameterizedTest
    @ValueSource(strings = {"floci.", "floci"})
    void aHostNameOfOneLabelIsFoundPastTheVpcsDomain(String found, @TempDir Path directory) throws Exception {
        Map<String, String> environment = tools(directory, "172.17.0.1", "172.17.0.1 dev eth0 src 240.10.0.2");
        HelperShellFixture.writeTool(directory.resolve("bin"), "getent",
                "[ \"$2\" = '" + found + "' ] || exit 2\nprintf '172.17.0.1 STREAM floci\\n'\n");

        int result = HelperShellFixture.run(Ec2MetadataProxy.ec2RoutingCommand("floci", 9169, false), directory,
                environment);

        assertEquals(43, result, HelperShellFixture.output(directory));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "0.1.2.3", "127.0.0.2", "169.254.169.254", "224.0.0.1", "239.255.255.255",
        "255.255.255.255", "240.10.0.2", "256.10.0.1", "240.010.0.1"
    })
    void unsuitableAddressFailsBeforeFirewallInspection(String address, @TempDir Path directory)
            throws Exception {
        Map<String, String> environment = tools(directory, address,
                address + " dev eth0 src 240.10.0.2");

        int result = HelperShellFixture.run(Ec2MetadataProxy.ec2RoutingCommand(address, 9169, false),
                directory, environment);

        assertEquals(1, result, HelperShellFixture.output(directory));
        assertFalse(Files.exists(directory.resolve("firewall")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"broadcast", "local", "multicast"})
    void nonUnicastRouteFailsBeforeFirewallInspection(String routeType, @TempDir Path directory)
            throws Exception {
        Map<String, String> environment = tools(directory, "172.17.0.255",
                routeType + " 172.17.0.255 dev eth0 src 240.10.0.2");

        int result = HelperShellFixture.run(Ec2MetadataProxy.ec2RoutingCommand("172.17.0.255", 9169, false),
                directory, environment);

        assertEquals(1, result, HelperShellFixture.output(directory));
        assertTrue(HelperShellFixture.output(directory).contains("remote unicast route"));
        assertFalse(Files.exists(directory.resolve("firewall")));
    }

    @Test
    void ec2InstallCommandContainsRoutingDependenciesForSupportedPackageManagers() {
        String[] command = Ec2MetadataProxy.ec2InstallCommand();
        assertEquals(3, command.length);
        assertEquals("sh", command[0]);
        assertEquals("-c", command[1]);

        String script = command[2];
        assertTrue(script.contains("command -v iptables >/dev/null 2>&1; then exit 0; fi"));
        assertTrue(script.contains("apt-get install -y --no-install-recommends iproute2 socat curl ca-certificates iptables"));
        assertTrue(script.contains("dnf install -y --allowerasing iproute socat curl ca-certificates iptables-nft"));
        assertTrue(script.contains("yum install -y iproute socat curl ca-certificates iptables"));
        assertTrue(script.contains("apk add --no-cache iproute2 socat curl ca-certificates iptables"));
    }

    @Test
    void legacyInstallerKeepsItsExistingDependencyContract() {
        String script = Ec2MetadataProxy.installCommand()[2];
        assertFalse(script.contains("iptables"));
        assertTrue(script.contains("command -v curl >/dev/null 2>&1; then exit 0; fi"));
        assertTrue(script.contains("iproute2 socat curl ca-certificates >/dev/null"));
        assertTrue(script.contains("dnf install -y --allowerasing iproute socat curl ca-certificates >/dev/null"));
        assertTrue(script.contains("yum install -y iproute socat curl ca-certificates >/dev/null"));
    }

    @Test
    void startCommandRoutesOnlyImdsWithoutBindingAListenerOrLocalAddress() {
        String[] command = Ec2MetadataProxy.ec2RoutingCommand("10.0.0.1", 9169);
        assertEquals(3, command.length);
        assertEquals("sh", command[0]);
        assertEquals("-c", command[1]);

        String script = command[2];
        assertFalse(script.contains("ip addr add"));
        assertFalse(script.contains("socat"));
        assertFalse(script.contains("pid"));
        assertFalse(script.contains(" -F "));
        assertTrue(script.contains("target_ip='10.0.0.1'"));
        assertTrue(script.contains("-I OUTPUT 1 -d 169.254.169.254/32 -p tcp --dport 80"));
        assertTrue(script.contains("--comment floci-imds -j DNAT --to-destination \"$target_ip:9169\""));
        assertTrue(script.contains("-X PUT -H 'X-aws-ec2-metadata-token-ttl-seconds: 60'"));
        assertTrue(script.contains("http://169.254.169.254/latest/api/token"));
        assertTrue(script.contains(
                "-H \"X-aws-ec2-metadata-token: $token\" http://169.254.169.254/latest/meta-data/instance-id"));
    }

    @Test
    void podIdentityStartCommandAttachesAddressIdempotentlyAndTargetsHostAndPort() {
        String[] command = Ec2MetadataProxy.podIdentityStartCommand("10.0.0.1", 4566);
        assertEquals(3, command.length);
        assertEquals("sh", command[0]);
        assertEquals("-c", command[1]);

        String script = command[2];
        assertTrue(script.contains(
                "ip addr show dev lo | grep -q '169.254.170.23/32' || ip addr add 169.254.170.23/32 dev lo"));
        assertTrue(script.contains("if [ -f /tmp/floci-pod-identity-proxy.pid ]"
                + " && pid=\"$(cat /tmp/floci-pod-identity-proxy.pid)\""));
        assertTrue(script.contains("| grep -q 'TCP-LISTEN:80,bind=169.254.170.23,'; then\n  exit 0\nfi"));
        assertTrue(script.contains("nohup socat TCP-LISTEN:80,bind=169.254.170.23,fork,reuseaddr"
                + " TCP:10.0.0.1:4566 >/tmp/floci-pod-identity-proxy.log 2>&1 &"));
        assertTrue(script.contains("http://169.254.170.23/v1/credentials"));
    }

    @Test
    void installCommandIsolatesSystemToolsWithoutChangingTheCallingEnvironment(@TempDir Path directory)
            throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        Path arguments = directory.resolve("arguments");
        HelperShellFixture.writeTool(bin, "dnf", HelperShellFixture.checkedToolEnvironment()
                + "printf '%s\\n' \"$*\" > \"$TEST_ARGUMENTS\"\n");

        assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.ec2InstallCommand(), directory,
                HelperShellFixture.applicationEnvironment(Map.of("PATH", bin.toString(),
                        "TEST_RECORD", record.toString(), "TEST_ARGUMENTS", arguments.toString()))),
                HelperShellFixture.output(directory));

        assertEquals("dnf\n", Files.readString(record));
        assertEquals("install -y --allowerasing iproute socat curl ca-certificates iptables-nft\n",
                Files.readString(arguments));
    }

    @Test
    void startCommandIsolatesAddressProxyAndProbeTools(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        Path proxyReady = directory.resolve("proxy-ready");
        HelperShellFixture.writeTool(bin, "ip", HelperShellFixture.checkedToolEnvironment()
                + "printf '127.0.0.1/32\\n'\n");
        HelperShellFixture.writeTool(bin, "socat", HelperShellFixture.checkedToolEnvironment()
                + ": > \"$TEST_PROXY_READY\"\n");
        HelperShellFixture.writeTool(bin, "curl", HelperShellFixture.checkedToolEnvironment()
                + "for attempt in 1 2 3 4 5 6 7 8 9 10; do\n"
                + "  [ -f \"$TEST_PROXY_READY\" ] && exit 0\n"
                + "  /bin/sleep 0.1\n"
                + "done\nexit 1\n");
        String name = "unit-" + UUID.randomUUID();
        try {
            String[] command = Ec2MetadataProxy.startCommand(
                    name, "127.0.0.1", 80, "127.0.0.1", 9169, "curl fixture && exit 0");

            assertEquals(0, HelperShellFixture.run(command, directory,
                    HelperShellFixture.applicationEnvironment(Map.of(
                            "PATH", bin + ":" + System.getenv("PATH"),
                            "TEST_RECORD", record.toString(), "TEST_PROXY_READY", proxyReady.toString()))),
                    HelperShellFixture.output(directory));

            List<String> tools = Files.readAllLines(record);
            assertEquals(3, tools.size());
            assertTrue(tools.containsAll(List.of("ip", "socat", "curl")));
        } finally {
            Files.deleteIfExists(Path.of("/tmp/floci-" + name + "-proxy.pid"));
            Files.deleteIfExists(Path.of("/tmp/floci-" + name + "-proxy.log"));
        }
    }

    @Test
    void imdsRoutingReusesOnlyItsExactRuleAndStillProbesOnEveryCall(@TempDir Path directory) throws Exception {
        Map<String, String> environment = routingTools(directory);
        Path rules = Path.of(environment.get("TEST_RULES"));
        Files.writeString(rules, "-A OUTPUT -d 192.0.2.1/32 -j ACCEPT\n");
        String[] command = Ec2MetadataProxy.ec2RoutingCommand("10.0.0.1", 9169);

        assertEquals(0, HelperShellFixture.run(command, directory, environment), HelperShellFixture.output(directory));
        String first = Files.readString(rules);
        assertEquals(0, HelperShellFixture.run(command, directory, environment), HelperShellFixture.output(directory));

        assertEquals(first, Files.readString(rules));
        assertTrue(first.contains("-A OUTPUT -d 192.0.2.1/32 -j ACCEPT\n"));
        assertEquals(1, Files.readAllLines(Path.of(environment.get("TEST_CALLS"))).stream()
                .filter(line -> line.contains("-I OUTPUT")).count());
        assertEquals(List.of("token", "metadata", "token", "metadata"),
                Files.readAllLines(Path.of(environment.get("TEST_REQUESTS"))));
        assertEquals("169.254.169.254 dev eth2 scope link src 10.0.0.2\n",
                Files.readString(Path.of(environment.get("TEST_ROUTE"))));
        assertEquals(1, Files.readAllLines(Path.of(environment.get("TEST_ROUTE_CALLS"))).stream()
                .filter(line -> line.startsWith("-4 route add ")).count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"device", "source", "gateway", "duplicate", "missing-source", "foreign-source"})
    void imdsRoutingRefusesForeignRoutesBeforeChangingEitherTable(String conflict, @TempDir Path directory)
            throws Exception {
        Map<String, String> environment = new HashMap<>(routingTools(directory));
        Path route = Path.of(environment.get("TEST_ROUTE"));
        String expected = "169.254.169.254 dev eth2 scope link src 10.0.0.2\n";
        switch (conflict) {
            case "device" -> Files.writeString(route, expected.replace("eth2", "eth0"));
            case "source" -> Files.writeString(route, expected.replace("10.0.0.2", "10.2.0.2"));
            case "gateway" -> Files.writeString(route, "169.254.169.254 via 10.2.0.1 dev eth0\n");
            case "duplicate" -> Files.writeString(route, expected + expected);
            case "missing-source" -> environment.put("TEST_TARGET_ROUTE", "10.0.0.1 dev eth2");
            case "foreign-source" -> environment.put("TEST_TARGET_ROUTE", "10.0.0.1 dev eth2 src 10.2.0.2");
            default -> throw new IllegalArgumentException(conflict);
        }
        String before = Files.readString(route);
        String reason = switch (conflict) {
            case "missing-source" -> "Invalid IMDS route source";
            case "foreign-source" -> "IMDS route source is not on its selected guest interface";
            default -> "Conflicting existing IMDS host route";
        };

        assertEquals(1, HelperShellFixture.run(Ec2MetadataProxy.ec2RoutingCommand("10.0.0.1", 9169),
                directory, environment), HelperShellFixture.output(directory));

        assertTrue(HelperShellFixture.output(directory).contains(reason), HelperShellFixture.output(directory));
        assertEquals(before, Files.readString(route));
        assertEquals("", Files.readString(Path.of(environment.get("TEST_RULES"))));
        assertEquals("", Files.readString(Path.of(environment.get("TEST_REQUESTS"))));
        assertFalse(Files.readString(Path.of(environment.get("TEST_ROUTE_CALLS"))).contains("route add"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"legacy-address", "own-address", "conflicting-rule", "duplicate-rule"})
    void imdsRoutingRefusesConflictsWithoutChangingRules(String conflict, @TempDir Path directory)
            throws Exception {
        Map<String, String> environment = new HashMap<>(routingTools(directory));
        Path rules = Path.of(environment.get("TEST_RULES"));
        String rule = "-A OUTPUT -d 169.254.169.254/32 -p tcp --dport 80 -m comment --comment floci-imds"
                + " -j DNAT --to-destination 10.0.0.1:9169\n";
        switch (conflict) {
            case "legacy-address" -> environment.put("TEST_ADDRESSES",
                    "1: lo inet 169.254.169.254/32 scope global lo\n2: eth2 inet 10.0.0.2/24 scope global eth2");
            case "own-address" -> environment.put("TEST_ADDRESSES",
                    "2: eth0 inet 10.0.0.1/24 scope global eth0\n2: eth2 inet 10.0.0.2/24 scope global eth2");
            case "conflicting-rule" -> Files.writeString(rules, rule.replace("10.0.0.1", "10.0.0.2"));
            case "duplicate-rule" -> Files.writeString(rules, rule + rule);
            default -> throw new IllegalArgumentException(conflict);
        }
        String before = Files.readString(rules);
        String reason = switch (conflict) {
            case "legacy-address" -> "IMDS refuses an existing local 169.254.169.254 address";
            case "own-address" -> "IMDS target must not be a guest interface address";
            case "conflicting-rule" -> "Conflicting existing Floci IMDS routing rule";
            default -> "Multiple existing Floci IMDS routing rules";
        };

        assertEquals(1, HelperShellFixture.run(Ec2MetadataProxy.ec2RoutingCommand("host.docker.internal", 9169),
                directory, environment), HelperShellFixture.output(directory));

        assertTrue(HelperShellFixture.output(directory).contains(reason), HelperShellFixture.output(directory));
        assertEquals(before, Files.readString(rules));
        assertEquals("", Files.readString(Path.of(environment.get("TEST_REQUESTS"))));
        assertFalse(Files.readString(Path.of(environment.get("TEST_CALLS"))).contains("-I OUTPUT"));
    }

    @Test
    void imdsRoutingResolvesInsideGuestAndRefusesFailedReadinessOnReuse(@TempDir Path directory)
            throws Exception {
        Map<String, String> environment = new HashMap<>(routingTools(directory));
        String[] command = Ec2MetadataProxy.ec2RoutingCommand("host.docker.internal", 9169);

        assertEquals(0, HelperShellFixture.run(command, directory, environment), HelperShellFixture.output(directory));
        Path rules = Path.of(environment.get("TEST_RULES"));
        String before = Files.readString(rules);
        assertTrue(before.contains("--to-destination 10.0.0.1:9169"));

        environment.put("TEST_REJECT_TOKEN", "true");
        assertEquals(1, HelperShellFixture.run(command, directory, environment), HelperShellFixture.output(directory));

        assertEquals(before, Files.readString(rules));
        assertTrue(HelperShellFixture.output(directory).contains("IMDSv2 routing readiness failed"));
        assertEquals(1, Files.readAllLines(Path.of(environment.get("TEST_REQUESTS"))).stream()
                .filter("metadata"::equals).count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "::1", "127.0.0.1", "0.0.0.0", "169.254.169.254",
            "224.0.0.1", "10.0.0.256", "10.0.00.1", "10.0.1", "10.0.0.1.1", "10.0.0.1.",
            ".10.0.0.1", "10..0.1"})
    void imdsRoutingRefusesInvalidResolvedTargetsBeforeWriting(String target, @TempDir Path directory)
            throws Exception {
        Map<String, String> environment = new HashMap<>(routingTools(directory));
        environment.put("TEST_RESOLVED_IP", target);

        assertEquals(1, HelperShellFixture.run(Ec2MetadataProxy.ec2RoutingCommand("host.docker.internal", 9169),
                directory, environment), HelperShellFixture.output(directory));

        String output = HelperShellFixture.output(directory);
        assertTrue(output.contains("IMDS target") || output.contains("IMDS IPv4 target"),
                "the target check must be what refuses: " + output);
        assertEquals("", Files.readString(Path.of(environment.get("TEST_RULES"))));
        assertEquals("", Files.readString(Path.of(environment.get("TEST_CALLS"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "::1", "-option", "host/path", "host;id", "host'quote", "host\nname"})
    void imdsRoutingRejectsInvalidHostBeforeGeneratingShell(String host) {
        assertThrows(IllegalArgumentException.class, () -> Ec2MetadataProxy.ec2RoutingCommand(host, 9169));
    }

    @Test
    void imdsRoutingRejectsInvalidPortsBeforeGeneratingShell() {
        assertThrows(IllegalArgumentException.class, () -> Ec2MetadataProxy.ec2RoutingCommand("10.0.0.1", 0));
        assertThrows(IllegalArgumentException.class, () -> Ec2MetadataProxy.ec2RoutingCommand("10.0.0.1", 65536));
    }

    /**
     * Fake guest tools that keep their own state: a routing table, an {@code iptables} NAT {@code OUTPUT} chain, the
     * link-local route and what {@code curl} was asked. The environment names the files each one reads and writes.
     */
    private static Map<String, String> routingTools(Path directory) throws IOException {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path rules = Files.createFile(directory.resolve("rules"));
        Path calls = Files.createFile(directory.resolve("calls"));
        Path requests = Files.createFile(directory.resolve("requests"));
        Path record = Files.createFile(directory.resolve("tools"));
        Path route = Files.createFile(directory.resolve("route"));
        Path routeCalls = Files.createFile(directory.resolve("route-calls"));
        String checked = HelperShellFixture.checkedToolEnvironment();
        HelperShellFixture.writeTool(bin, "ip", checked
                + "printf '%s\\n' \"$*\" >> \"$TEST_ROUTE_CALLS\"\n"
                + "case \"$*\" in\n"
                + "  '-4 -o addr show'*) printf '%s\\n' \"${TEST_ADDRESSES-2: eth2 inet 10.0.0.2/24 scope global eth2}\" ;;\n"
                + "  '-4 route get 10.0.0.1') printf '%s\\n' \"${TEST_TARGET_ROUTE-10.0.0.1 dev eth2 src 10.0.0.2 uid 0}\" ;;\n"
                + "  '-4 route show table main exact 169.254.169.254/32') /bin/cat \"$TEST_ROUTE\" ;;\n"
                + "  '-4 route add 169.254.169.254/32 dev eth2 scope link src 10.0.0.2')"
                + " printf '169.254.169.254 dev eth2 scope link src 10.0.0.2\\n' > \"$TEST_ROUTE\" ;;\n"
                + "  *) exit 87 ;;\nesac\n");
        HelperShellFixture.writeTool(bin, "getent", checked
                + "printf '%s\\n' \"${TEST_RESOLVED_IP-10.0.0.1} STREAM host.docker.internal\"\n");
        HelperShellFixture.writeTool(bin, "iptables", checked
                + "printf '%s\\n' \"$*\" >> \"$TEST_CALLS\"\n"
                + "[ \"$1 $2 $3 $4\" = '-w 2 -t nat' ] || exit 81\n"
                + "shift 4\n"
                + "operation=$1; shift\n"
                + "[ \"$1\" = OUTPUT ] || exit 82\n"
                + "shift\n"
                + "case \"$operation\" in\n"
                + "  -S) /bin/cat \"$TEST_RULES\" ;;\n"
                + "  -C) grep -Fx -- \"-A OUTPUT $*\" \"$TEST_RULES\" >/dev/null ;;\n"
                + "  -I) [ \"$1\" = 1 ] || exit 83; shift; printf '%s\\n' \"-A OUTPUT $*\" >> \"$TEST_RULES\" ;;\n"
                + "  *) exit 84 ;;\nesac\n");
        HelperShellFixture.writeTool(bin, "curl", checked
                + "case \"$*\" in\n"
                + "  *'/latest/api/token'*) printf 'token\\n' >> \"$TEST_REQUESTS\";"
                + " [ \"${TEST_REJECT_TOKEN-false}\" = false ] || exit 22; printf 'fixture-token' ;;\n"
                + "  *'/latest/meta-data/instance-id'*) case \"$*\" in\n"
                + "    *'X-aws-ec2-metadata-token: fixture-token'*) printf 'metadata\\n' >> \"$TEST_REQUESTS\" ;;\n"
                + "    *) exit 85 ;;\nesac ;;\n"
                + "  *) exit 86 ;;\nesac\n");
        HelperShellFixture.writeTool(bin, "sleep", "exit 0\n");
        return HelperShellFixture.applicationEnvironment(Map.of(
                "PATH", bin + ":" + System.getenv("PATH"), "TEST_RULES", rules.toString(),
                "TEST_CALLS", calls.toString(), "TEST_REQUESTS", requests.toString(),
                "TEST_RECORD", record.toString(), "TEST_ROUTE", route.toString(),
                "TEST_ROUTE_CALLS", routeCalls.toString()));
    }

    private static Map<String, String> tools(Path directory, String resolvedAddress, String route)
            throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        HelperShellFixture.writeTool(bin, "getent",
                "printf '%s STREAM host.docker.internal\\n' \"$TEST_RESOLVED_ADDRESS\"\n");
        HelperShellFixture.writeTool(bin, "ip", """
                case "$*" in
                  '-4 -o addr show'|'-4 -o addr show dev eth0')
                    printf '2: eth0 inet 240.10.0.2/24 scope global eth0\\n' ;;
                  '-4 route get '*) printf '%s\\n' "$TEST_ROUTE" ;;
                  '-4 route show table main exact 169.254.169.254/32') : ;;
                  *) echo "Unexpected ip command: $*" >&2; exit 99 ;;
                esac
                """);
        // Stop at the first firewall inspection; this fixture never changes host networking.
        HelperShellFixture.writeTool(bin, "iptables",
                "printf '%s\\n' \"$*\" > \"$TEST_FIREWALL\"\nexit 43\n");
        return Map.of("PATH", bin + ":" + System.getenv("PATH"),
                "TEST_RESOLVED_ADDRESS", resolvedAddress,
                "TEST_ROUTE", route,
                "TEST_FIREWALL", directory.resolve("firewall").toString());
    }
}
