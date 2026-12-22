package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Inline ingress rules that share a protocol and ports describe as one permission (the way AWS groups them), and an
 * update still revokes exactly the rule the template stopped declaring, not its neighbour in the same permission.
 */
@QuarkusTest
class CloudFormationSecurityGroupMergedRulesIntegrationTest {

    private static final Map<String, Object> FIRST = Map.of(
            "IpProtocol", "tcp", "FromPort", 443, "ToPort", 443, "CidrIp", "192.0.2.0/24");
    private static final Map<String, Object> SECOND = Map.of(
            "IpProtocol", "tcp", "FromPort", 443, "ToPort", 443, "CidrIp", "198.51.100.0/24");
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private String stack;
    private String group;

    @BeforeEach
    void clients() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void cleanup() {
        try {
            if (stack != null) {
                cfn.deleteStack(request -> request.stackName(stack));
                awaitStatus("DELETE_COMPLETE");
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void anUpdateRevokesOnlyTheRuleTheTemplateStoppedDeclaring() throws JacksonException {
        create(List.of(FIRST, SECOND));
        List<IpPermission> initial = ingress();
        assertEquals(1, initial.size(), initial.toString());
        assertEquals(List.of("192.0.2.0/24", "198.51.100.0/24"),
                initial.getFirst().ipRanges().stream().map(IpRange::cidrIp).sorted().toList());
        assertEquals(2, ingressRules().size());

        update(List.of(FIRST), "drop-second");
        assertEquals(List.of("192.0.2.0/24"), ingressRules().stream().map(SecurityGroupRule::cidrIpv4).toList());
        List<IpPermission> afterDrop = ingress();
        assertEquals(1, afterDrop.size());
        assertEquals(List.of("192.0.2.0/24"), afterDrop.getFirst().ipRanges().stream().map(IpRange::cidrIp).toList());

        update(List.of(), "drop-all");
        assertTrue(ingressRules().isEmpty());
        assertTrue(ingress().isEmpty());
    }

    private void create(List<Map<String, Object>> rules) throws JacksonException {
        String body = template(rules, "initial");
        stack = cfn.createStack(request -> request.stackName("merged-rules-" + UUID.randomUUID())
                .templateBody(body)).stackId();
        awaitStatus("CREATE_COMPLETE");
        group = cfn.describeStackResource(request -> request.stackName(stack).logicalResourceId("Group"))
                .stackResourceDetail().physicalResourceId();
    }

    private void update(List<Map<String, Object>> rules, String tag) throws JacksonException {
        String body = template(rules, tag);
        cfn.updateStack(request -> request.stackName(stack).templateBody(body));
        awaitStatus("UPDATE_COMPLETE");
    }

    private String template(List<Map<String, Object>> rules, String tag) throws JacksonException {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("GroupDescription", "merged inline rules");
        properties.put("VpcId", Map.of("Ref", "Vpc"));
        properties.put("Tags", List.of(Map.of("Key", "revision", "Value", tag)));
        properties.put("SecurityGroupIngress", rules);
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("Vpc", Map.of("Type", "AWS::EC2::VPC", "Properties", Map.of("CidrBlock", "10.175.0.0/16")));
        resources.put("Group", Map.of("Type", "AWS::EC2::SecurityGroup", "Properties", properties));
        return mapper.writeValueAsString(Map.of("Resources", resources));
    }

    private List<IpPermission> ingress() {
        return ec2.describeSecurityGroups(request -> request.groupIds(group))
                .securityGroups().getFirst().ipPermissions();
    }

    private List<SecurityGroupRule> ingressRules() {
        return ec2.describeSecurityGroupRules(request -> request.filters(
                filter -> filter.name("group-id").values(group))).securityGroupRules().stream()
                .filter(rule -> !rule.isEgress()).toList();
    }

    private void awaitStatus(String status) {
        await().atMost(Duration.ofSeconds(30)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> assertEquals(status, cfn.describeStacks(request -> request.stackName(stack))
                        .stacks().getFirst().stackStatusAsString()));
    }
}
