package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Policies as they reach nft in the helper of a real network namespace. */
@QuarkusTest
@EnabledIf("dockerListensOnASocket")
@TestProfile(SecurityGroupPolicyDeliveryDockerIntegrationTest.WithFirewalls.class)
class SecurityGroupPolicyDeliveryDockerIntegrationTest {

    private static final Path DOCKER = Path.of("/var/run/docker.sock");
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    /** Twenty times as many as AWS lets one network interface have at most. */
    private static final int MANY_RULES = 20_000;

    static boolean dockerListensOnASocket() {
        return Files.isWritable(DOCKER);
    }

    public static class WithFirewalls implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.network.security-group-enforcement.enabled", "true",
                    "floci.storage.mode", "memory");
        }
    }

    enum Damage {
        LACKS_ITS_END, HAS_ANOTHER_LETTER, IS_EMPTY;

        String of(String policy) {
            int middle = policy.length() / 2;
            return switch (this) {
                case LACKS_ITS_END -> policy.substring(0, middle / 4 * 4);
                case HAS_ANOTHER_LETTER -> policy.substring(0, middle)
                        + (policy.charAt(middle) == 'A' ? 'B' : 'A') + policy.substring(middle + 1);
                case IS_EMPTY -> "";
            };
        }
    }

    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject DockerClient docker;

    private final String eni = "eni-delivery-" + UUID.randomUUID().toString().substring(0, 8);
    private String network;
    private String helper;
    private String address;

    @BeforeEach
    void aNamespaceWithARule() {
        network = docker.createNetworkCmd().withName("floci-sg-" + eni).exec().getId();
        SecurityGroupFirewallManager.Namespace namespace = firewall.createNamespace("ec2", eni, ACCOUNT, REGION,
                Optional.of("floci-sg-" + eni), Map.of());
        helper = namespace.helperId();
        address = namespace.transportAddress();
        firewall.register(endpoint(group()), helper, Map.of());
        assertTrue(rules().contains("tcp dport 8080"));
    }

    @AfterEach
    void removeWhatTheTestMade() {
        if (helper != null) {
            firewall.unregister(eni);
            lifecycle.removeIfExists(helper);
        }
        docker.removeNetworkCmd(network).exec();
    }

    // Catches: nft installing a policy that is not whole, as a part of one can be a valid policy, too.
    @ParameterizedTest
    @EnumSource(Damage.class)
    void aDamagedPolicyIsNotGivenToNft(Damage damage) throws Exception {
        String before = rules();
        String[] command = SecurityGroupFirewallManager.policyWriter("flush chain inet floci_sg ingress\n"
                + "add rule inet floci_sg ingress accept\n".repeat(200) + "add rule inet floci_sg ingress drop\n");
        command[4] = damage.of(command[4]);

        assertNotEquals(0, run(command).exitCode());

        assertEquals(before, rules());
    }

    // Catches: a policy that is larger than one argument of a command can be.
    @Test
    void aPolicyOfManyRulesArrivesWhole() {
        // Without an order, which would make them small once they are packed.
        Random random = new Random(1);
        List<IpRange> ranges = random.ints(0, 1 << 24).distinct().limit(MANY_RULES)
                .mapToObj(i -> new IpRange("10." + (i >> 16) + "." + (i >> 8 & 255) + "." + (i & 255) + "/32")).toList();
        SecurityGroup group = group();
        group.getIpPermissions().getFirst().setIpRanges(ranges);

        firewall.register(endpoint(group), helper, Map.of());

        String rules = rules();
        assertTrue(SecurityGroupFirewallManager.policyWriter(rules).length > 5, "its text fits into one argument");
        for (IpRange range : List.of(ranges.getFirst(), ranges.get(MANY_RULES / 2), ranges.getLast())) {
            assertTrue(rules.contains(range.getCidrIp().replace("/32", "")), range.getCidrIp());
        }
    }

    @Test
    void whatNftSaysAgainstAPolicyIsKept() throws Exception {
        String before = rules();

        Ended ended = run(SecurityGroupFirewallManager.policyWriter("add rule inet floci_sg ingress nonsense\n"));

        assertEquals(1, ended.exitCode());
        assertTrue(ended.output().contains("Error:") && ended.output().contains("nonsense"), ended.output());
        assertEquals(before, rules());
    }

    private SecurityGroupNftCompiler.Endpoint endpoint(SecurityGroup group) {
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc-delivery", eni, "10.73.1.10", address,
                Set.of("sg-delivery"), List.of(group));
    }

    private static SecurityGroup group() {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(8080);
        permission.setToPort(8080);
        permission.setIpRanges(List.of(new IpRange("10.73.1.0/24")));
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-delivery");
        group.setIpPermissions(List.of(permission));
        return group;
    }

    private record Ended(int exitCode, String output) {}

    private Ended run(String... command) throws Exception {
        String id = docker.execCreateCmd(helper).withAttachStdout(true).withAttachStderr(true).withCmd(command).exec()
                .getId();
        StringBuilder output = new StringBuilder();
        ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
            }
        };
        assertTrue(docker.execStartCmd(id).exec(callback).awaitCompletion(10, TimeUnit.SECONDS));
        return new Ended(docker.inspectExecCmd(id).exec().getExitCodeLong().intValue(), output.toString());
    }

    private String rules() {
        try {
            Ended listed = run("nft", "-s", "list", "table", "inet", "floci_sg");
            assertEquals(0, listed.exitCode());
            return listed.output();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
