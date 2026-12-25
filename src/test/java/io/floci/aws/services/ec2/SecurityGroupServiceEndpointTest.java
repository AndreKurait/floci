package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.net.ClosedDevices;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A caller reaches an Interface endpoint when its own outbound rules admit the endpoint's interface and the endpoint's
 * inbound rules admit the caller, as between any two interfaces of a VPC.
 */
class SecurityGroupServiceEndpointTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String FIRST = "10.0.1.21";
    private static final String SECOND = "10.0.3.21";
    private static final Map<String, List<String>> LISTS = Map.of("pl-vpc", List.of("10.0.0.0/16"),
            "pl-other", List.of("10.9.0.0/16"));

    @ParameterizedTest
    @CsvSource({
            // The caller's outbound rule, the endpoint's inbound one, and whether HTTPS and HTTP pass.
            "0.0.0.0/0:443, 10.0.0.0/16:443, accept, drop",
            "0.0.0.0/0:all, 10.0.0.0/16:all, accept, accept",
            "10.0.0.0/16:443, 10.0.0.0/16:443, accept, drop",
            "sg-endpoint:443, sg-caller:443, accept, drop",
            "pl-vpc:443, pl-vpc:443, accept, drop",
            "10.0.0.0/16:443, 10.0.2.10/32:443, accept, drop",
            "0.0.0.0/0:443, none, drop, drop",
            "0.0.0.0/0:443, 10.9.0.0/16:443, drop, drop",
            "0.0.0.0/0:443, sg-other:443, drop, drop",
            "0.0.0.0/0:443, pl-other:443, drop, drop",
            "0.0.0.0/0:443, 10.0.0.0/16:80, drop, drop",
            "none, 10.0.0.0/16:443, drop, drop",
            "10.9.0.0/16:443, 10.0.0.0/16:443, drop, drop",
            "sg-other:443, 10.0.0.0/16:443, drop, drop",
            "192.0.2.1/32:443, 10.0.0.0/16:443, drop, drop"
    })
    void bothSidesRulesDecide(String outbound, String inbound, String https, String http) {
        String compiled = compile(group("sg-caller", outbound, "none"), group("sg-endpoint", "none", inbound));

        assertEquals(https, verdict(compiled, 443, FIRST + ", " + SECOND), compiled);
        assertEquals(http, verdict(compiled, 80, FIRST + ", " + SECOND), compiled);
    }

    @Test
    void eachInterfaceIsDecidedByItself() {
        String compiled = compile(group("sg-caller", SECOND + "/32:443", "none"),
                group("sg-endpoint", "none", "10.0.0.0/16:443"));

        assertEquals("accept", verdict(compiled, 443, SECOND));
        assertEquals("drop", verdict(compiled, 443, FIRST));
    }

    /** The connection's own destination decides, before a rule can meet the address it is translated to. */
    @Test
    void theVerdictComesBeforeTheRulesOfRanges() {
        String compiled = compile(group("sg-caller", "0.0.0.0/0:443", "none"), group("sg-endpoint", "none", "none"));

        int verdict = compiled.indexOf("{ " + FIRST + ", " + SECOND + " } ct original proto-dst 443 counter drop");
        assertTrue(verdict > compiled.indexOf("egress ct state established,related accept"), compiled);
        assertTrue(verdict < compiled.indexOf("egress ip daddr 0.0.0.0/0 tcp dport 443 accept"), compiled);
    }

    /** {@code addresses}' verdict for new connections to {@code port}, each of which has exactly one. */
    private static String verdict(String compiled, int port, String addresses) {
        List<String> verdicts = compiled.lines().filter(line -> line.contains("ct original ip daddr { " + addresses
                + " } ct original proto-dst " + port + " counter ")).toList();
        assertEquals(1, verdicts.size(), compiled);
        return verdicts.getFirst().substring(verdicts.getFirst().lastIndexOf(' ') + 1);
    }

    private static String compile(SecurityGroup caller, SecurityGroup endpoint) {
        SecurityGroupNftCompiler.Endpoint target = new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc",
                "eni-caller", "10.0.2.10", "172.18.0.2", Set.of(caller.getGroupId()), List.of(caller), List.of(), false,
                Set.of("10.0.2.10"));
        SecurityGroupNftCompiler.ServiceEndpoint service = new SecurityGroupNftCompiler.ServiceEndpoint(
                List.of(FIRST, SECOND), Set.of(endpoint.getGroupId()), List.of(endpoint), LISTS);
        return SecurityGroupNftCompiler.compile(target, List.of(), LISTS, List.of(), true, peer -> true, List.of(),
                List.of(), Set.of(), List.of(), ClosedDevices.NONE, List.of(service));
    }

    private static SecurityGroup group(String id, String outbound, String inbound) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(id);
        group.setOwnerId(ACCOUNT);
        group.setVpcId("vpc");
        group.setIpPermissionsEgress(rules(outbound));
        group.setIpPermissions(rules(inbound));
        return group;
    }

    /** One rule as {@code PEER:PORT}, where the port can be {@code all}. */
    private static List<IpPermission> rules(String rule) {
        if ("none".equals(rule)) {
            return List.of();
        }
        String peer = rule.substring(0, rule.lastIndexOf(':'));
        String port = rule.substring(rule.lastIndexOf(':') + 1);
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("all".equals(port) ? "-1" : "tcp");
        if (!"all".equals(port)) {
            permission.setFromPort(Integer.valueOf(port));
            permission.setToPort(Integer.valueOf(port));
        }
        if (peer.startsWith("sg-")) {
            UserIdGroupPair pair = new UserIdGroupPair();
            pair.setGroupId(peer);
            permission.getUserIdGroupPairs().add(pair);
        } else if (peer.startsWith("pl-")) {
            permission.getPrefixListIds().add(new PrefixListId(peer, null));
        } else {
            permission.getIpRanges().add(new IpRange(peer));
        }
        return List.of(permission);
    }
}
