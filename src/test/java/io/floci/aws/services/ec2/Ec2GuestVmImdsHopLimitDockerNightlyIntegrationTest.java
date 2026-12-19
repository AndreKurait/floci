package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksRealWorkerProfile;
import io.floci.aws.testing.GuestAgentExec;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IMDS options on a guest VM's real packets, changed on the running instance. HttpPutResponseHopLimit is the IP TTL a
 * token response leaves the metadata service with: the guest's own processes always get the token, and a container
 * behind the guest kernel's forwarding gets it only with a limit of two or more, the TTL-1 response being dropped by
 * that kernel. The container here is a network namespace on the guest-local CNI subnet, routed as a pod is.
 * HttpTokens and HttpEndpoint apply to both at once. Every command runs in the guest through its guest agent.
 */
@QuarkusTest
@TestProfile(EksRealWorkerProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Its profile needs the private worker harness's properties, which only that harness sets: without them the class is
// skipped, never failed, so the hosted nightly selection stays green.
@EnabledIfSystemProperty(named = "eks.worker.integration.namespace", matches = ".+")
class Ec2GuestVmImdsHopLimitDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String IMAGE_PROPERTY = "eks.worker.integration.guest-vm-image";
    private static final String DEFAULT_IMAGE = "ami-0f10c1e0a12023364";
    private static final String IMDS = "http://169.254.169.254";
    private static final String CONTAINER_NETWORK = """
            set -eu
            ip netns add hoptest 2>/dev/null || true
            ip link show hv0 >/dev/null 2>&1 || ip link add hv0 type veth peer name hv1 netns hoptest
            ip address replace 10.88.250.1/24 dev hv0
            ip link set hv0 up
            ip -n hoptest link set lo up
            ip -n hoptest address replace 10.88.250.2/24 dev hv1
            ip -n hoptest link set hv1 up
            ip -n hoptest route replace default via 10.88.250.1
            nft delete table inet floci_hoptest 2>/dev/null || true
            nft add table inet floci_hoptest
            nft 'add chain inet floci_hoptest arrive { type filter hook prerouting priority -300; }'
            nft add rule inet floci_hoptest arrive iifname fimds0 ip saddr 169.254.169.254 tcp sport 80 ip ttl 1 counter
            nft add rule inet floci_hoptest arrive iifname fimds0 ip saddr 169.254.169.254 tcp sport 80 ip ttl 2 counter
            """;
    private static final String TOKEN = token("", IMDS + "/latest/api/token");
    /**
     * Token requests whose path or form Floci normalizes: each is a token request Floci answers with a token, which
     * the guest itself gets (200), a container gets at hop limit 2, and a container never gets at hop limit 1.
     */
    private static final List<String> VARIANT_TOKENS = List.of(
            token("--path-as-is ", IMDS + "/latest/api/token/"),
            token("--path-as-is ", IMDS + "/latest/./api/token"),
            token("--path-as-is ", IMDS + "/latest/api/%74oken"),
            token("", "'" + IMDS + "/latest/api/token?floci=1'"),
            token("--request-target " + IMDS + "/latest/api/token ", IMDS + "/"));
    /**
     * A PUT whose path Floci may or may not take for a token request: whatever Floci answers the guest, a container
     * gets the same at hop limit 2 and no answer at all at hop limit 1, as the relay limits every PUT.
     */
    private static final String DOUBLE_SLASH_TOKEN = token("--path-as-is ", IMDS + "//latest/api/token");
    /** What curl prints when no response arrived: the TTL-limited answer was dropped by the guest kernel. */
    private static final String NO_ANSWER = " exit=";
    private static final Pattern COUNTER = Pattern.compile("ip ttl (\\d) counter packets (\\d+)");

    private static String token(String options, String url) {
        return "curl --noproxy '*' --max-time 5 -sS -o /tmp/hoptest-token -w '%{http_code}' -X PUT " + options
                + "-H 'X-aws-ec2-metadata-token-ttl-seconds: 60' " + url + " || echo \" exit=$?\"";
    }

    /**
     * Ready once systemd finished booting, running or degraded: a guest launched without EKS user data has nodeadm's
     * units failed (no NodeConfig to read), as an EKS AMI does on EC2, which leaves it degraded, not unready.
     */
    private static final String GUEST_BOOTED = "state=$(systemctl is-system-running --wait 2>/dev/null || true);"
            + " case \"$state\" in running|degraded) echo ready;; *) echo \"$state\";; esac";

    @Inject DockerClient dockerClient;
    @Inject Ec2Service ec2;
    @Inject EmulatorConfig config;

    private String vpc;
    private String subnet;
    private String instanceId;

    @BeforeEach
    void requireRealBackends() {
        assertTrue(DockerAvailability.answers(dockerClient), "The guest VM check requires its owned Docker proxy");
        assertFalse(config.services().ec2().mock());
        assertTrue(config.network().securityGroupEnforcement().enabled());
    }

    @AfterEach
    void removeOwnedResources() {
        assertAll("guest VM cleanup",
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (instanceId != null) {
                        ec2.terminateInstances(REGION, List.of(instanceId));
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (subnet != null) {
                        await("the guest VM releases its subnet").atMost(Duration.ofMinutes(3)).ignoreExceptions()
                                .until(() -> {
                                    ec2.deleteSubnet(REGION, subnet);
                                    return true;
                                });
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (vpc != null) {
                        ec2.deleteVpc(REGION, vpc);
                    }
                }));
    }

    @Test
    void theHopLimitAndTokenAndEndpointOptionsApplyToTheGuestsRealPacketsAsTheyChange() {
        Instance instance = launchGuestVm();
        assertEquals("active", guest("systemctl is-active floci-imds-hop"));
        guest(CONTAINER_NETWORK);
        long timeExceededBefore = timeExceeded();

        // Hop limit 1, the launch default: the guest gets a token, a container does not, and IMDSv1 reaches both.
        assertEquals("200", guest(TOKEN));
        assertNotEquals("200", inContainer(TOKEN));
        for (String variant : VARIANT_TOKENS) {
            // The positive control: the variant is a token request Floci answers, not one it refuses.
            assertEquals("200", guest(variant), variant);
            assertTrue(inContainer(variant).contains(NO_ANSWER), variant);
        }
        String doubleSlash = guest(DOUBLE_SLASH_TOKEN);
        assertFalse(doubleSlash.contains(NO_ANSWER), "The guest itself always gets Floci's answer: " + doubleSlash);
        assertTrue(inContainer(DOUBLE_SLASH_TOKEN).contains(NO_ANSWER));
        assertTrue(ttlCount(1) > 0, "A TTL-1 token response reached the guest kernel");
        assertTrue(timeExceeded() > timeExceededBefore, "The guest kernel dropped it as a TTL-1 forward");
        assertEquals(instanceId, inContainer("curl --noproxy '*' --max-time 5 -fsS " + IMDS
                + "/latest/meta-data/instance-id"));

        // Hop limit 2, changed on the running instance: the container now gets a token that works.
        modify(options -> options.setHttpPutResponseHopLimit(2));
        assertEquals("200", inContainer(TOKEN));
        assertTrue(ttlCount(2) > 0, "A TTL-2 token response reached the guest kernel");
        assertEquals(instanceId, inContainer("curl --noproxy '*' --max-time 5 -fsS"
                + " -H \"X-aws-ec2-metadata-token: $(cat /tmp/hoptest-token)\" " + IMDS + "/latest/meta-data/instance-id"));
        for (String variant : VARIANT_TOKENS) {
            assertEquals("200", inContainer(variant), variant);
        }
        assertEquals(doubleSlash, inContainer(DOUBLE_SLASH_TOKEN));

        // A systemd-networkd restart leaves the hop's rule and route alone, and the hop keeps working.
        guest("systemctl restart systemd-networkd && sleep 3");
        assertTrue(guest("ip rule show priority 1000").contains("lookup 170"));
        assertTrue(guest("ip route show table 170").contains("169.254.169.254"));
        assertEquals("200", inContainer(TOKEN));
        // With the rule gone anyway, container metadata traffic is dropped rather than reaching IMDS unlimited, and
        // the policy unit puts the rule back.
        guest("while ip rule del priority 1000 2>/dev/null; do :; done");
        long dropsBefore = hopDrops();
        assertTrue(inContainer(TOKEN).contains(NO_ANSWER));
        assertTrue(hopDrops() > dropsBefore, "The hop's firewall dropped the unrouted container request");
        guest("systemctl restart floci-imds-policy");
        assertEquals("200", inContainer(TOKEN));

        // Tokens required, then the endpoint disabled: both apply to the guest and the container at once.
        modify(options -> options.setHttpTokens("required"));
        String tokenless = "curl --noproxy '*' --max-time 5 -sS -o /dev/null -w '%{http_code}' " + IMDS
                + "/latest/meta-data/instance-id";
        assertEquals("401", guest(tokenless));
        assertEquals("401", inContainer(tokenless));
        modify(options -> options.setHttpEndpoint("disabled"));
        assertEquals("404", guest(tokenless));
        assertEquals("404", inContainer(tokenless));
        assertEquals(instance.getInstanceId(), instanceId);
    }

    private Instance launchGuestVm() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            vpc = ec2.createVpc(REGION, "10.203.0.0/16", false).getVpcId();
            subnet = ec2.createSubnet(REGION, vpc, "10.203.1.0/24", "us-east-1a").getSubnetId();
            instanceId = ec2.runInstances(REGION, System.getProperty(IMAGE_PROPERTY, DEFAULT_IMAGE), "t3.small", 1, 1,
                    null, null, subnet, null, List.of(), null, null).getInstances().getFirst().getInstanceId();
        });
        await("the guest VM runs").atMost(Duration.ofMinutes(2)).until(() -> "running".equals(current().getState()
                .getName()));
        await("the guest's agent answers").atMost(Duration.ofMinutes(5)).ignoreExceptions()
                .until(() -> "ready".equals(guest(GUEST_BOOTED)));
        assertTrue(GuestAgentExec.addressesGuest(dockerClient, current().getDockerContainerId()));
        return current();
    }

    private Instance current() {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> ec2.findInstanceForAccount(ACCOUNT, REGION, instanceId).orElseThrow());
    }

    private void modify(Consumer<LaunchTemplateData.MetadataOptions> change) {
        LaunchTemplateData.MetadataOptions request = new LaunchTemplateData.MetadataOptions();
        change.accept(request);
        RequestScopes.runAs(ACCOUNT, REGION, () -> ec2.modifyInstanceMetadataOptions(REGION, instanceId, request));
    }

    private long ttlCount(int ttl) {
        Matcher counters = COUNTER.matcher(guest("nft list chain inet floci_hoptest arrive"));
        while (counters.find()) {
            if (Integer.parseInt(counters.group(1)) == ttl) {
                return Long.parseLong(counters.group(2));
            }
        }
        throw new AssertionError("No TTL " + ttl + " counter in the guest");
    }

    private long hopDrops() {
        Matcher counter = Pattern.compile("counter packets (\\d+)").matcher(
                guest("nft list chain inet floci_imds_hop forward"));
        assertTrue(counter.find(), "The hop's forward drop is installed");
        return Long.parseLong(counter.group(1));
    }

    private long timeExceeded() {
        return Long.parseLong(guest("nstat -az IcmpOutTimeExcds | awk '/IcmpOutTimeExcds/ {print $2}'"));
    }

    private String inContainer(String script) {
        return guest("ip netns exec hoptest sh -c '" + script.replace("'", "'\\''") + "'");
    }

    private String guest(String script) {
        String container = current().getDockerContainerId();
        ContainerExec.Result result = ContainerExec.run(dockerClient, container,
                GuestAgentExec.inGuest(new String[]{"sh", "-ec", script}, 60), 70).throwIfTimedOut(container);
        assertEquals(0, result.exitCode(), result::summary);
        return result.stdout().trim();
    }
}
