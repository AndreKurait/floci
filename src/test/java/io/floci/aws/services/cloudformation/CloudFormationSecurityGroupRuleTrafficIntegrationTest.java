package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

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
 * A group's inline rule and a rule of its own, whose protocol EC2 keeps in another form than the template's, or whose
 * ports it refuses, as
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/cloudformation__ec2/check_deploy_ec2_security_group_ingress_invalid_port_range_rejected_and_rolled_back.py">
 * recorded</a>.
 */
@QuarkusTest
class CloudFormationSecurityGroupRuleTrafficIntegrationTest {

    private static final String INLINE = "192.0.2.0/24";
    private static final String STANDALONE = "198.51.100.0/24";
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private String stack;

    @BeforeEach
    void clients() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void cleanup() {
        try (CloudFormationClient stacks = cfn; Ec2Client groups = ec2) {
            cfn.deleteStack(request -> request.stackName(stack));
            awaitStatus("DELETE_COMPLETE");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"6", "TCP", "47", "all"})
    void anUpdateLeavesARuleWhoseProtocolIsWrittenInAnotherForm(String protocol) {
        create(rule(protocol, 443, 443, INLINE), rule(protocol, 443, 443, STANDALONE));
        awaitStatus("CREATE_COMPLETE");
        List<SecurityGroupRule> created = rules();
        assertEquals(2, created.size(), created.toString());

        String body = template(rule(protocol, 443, 443, INLINE), described(rule(protocol, 443, 443, STANDALONE)));
        cfn.updateStack(request -> request.stackName(stack).templateBody(body));
        awaitStatus("UPDATE_COMPLETE");

        assertEquals(created.stream().map(SecurityGroupRule::securityGroupRuleId).sorted().toList(),
                rules().stream().map(SecurityGroupRule::securityGroupRuleId).sorted().toList());
    }

    /** It opened all traffic to its source. */
    @Test
    void aRuleWithoutAProtocolIsNotCreated() {
        create(rule(null, 443, 443, INLINE), null);
        awaitStatus("ROLLBACK_COMPLETE");
        cfn.deleteStack(request -> request.stackName(stack));
        awaitStatus("DELETE_COMPLETE");

        create(null, rule(null, 443, 443, STANDALONE));
        awaitStatus("ROLLBACK_COMPLETE");
    }

    @Test
    void aPortRangeInReverseIsNotCreated() {
        create(null, rule("tcp", 100, 50, STANDALONE));
        awaitStatus("ROLLBACK_COMPLETE");

        assertTrue(reason("Rule").contains("Invalid TCP/UDP port range(100:50)"), reason("Rule"));
    }

    /** The type and code limit the rule, so it is not made for every one when the parameter has no value. */
    @ParameterizedTest
    @ValueSource(strings = {"FromPort", "ToPort"})
    void anIcmpv6RuleWhoseTypeOrCodeIsAnEmptyParameterIsNotCreated(String property) {
        Map<String, Object> rule = new LinkedHashMap<>(Map.of("CidrIpv6", "2001:db8::/64", "IpProtocol", "icmpv6",
                "FromPort", 128, "ToPort", 0));
        rule.put(property, Map.of("Ref", "Empty"));
        create(null, rule);
        awaitStatus("ROLLBACK_COMPLETE");

        assertTrue(reason("Rule").contains(property + " must not be empty"), reason("Rule"));
    }

    private String reason(String resource) {
        return cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> resource.equals(event.logicalResourceId())
                        && event.resourceStatus() == ResourceStatus.CREATE_FAILED)
                .map(StackEvent::resourceStatusReason).findFirst().orElseThrow();
    }

    private static Map<String, Object> rule(String protocol, Integer from, Integer to, String cidr) {
        Map<String, Object> rule = new LinkedHashMap<>(Map.of("CidrIp", cidr));
        if (protocol != null) {
            rule.put("IpProtocol", protocol);
        }
        if (from != null) {
            rule.put("FromPort", from);
        }
        if (to != null) {
            rule.put("ToPort", to);
        }
        return rule;
    }

    private static Map<String, Object> described(Map<String, Object> rule) {
        Map<String, Object> described = new LinkedHashMap<>(rule);
        described.put("Description", "another");
        return described;
    }

    private void create(Map<String, Object> inline, Map<String, Object> standalone) {
        String body = template(inline, standalone);
        stack = cfn.createStack(request -> request.stackName("rule-traffic-" + UUID.randomUUID()).templateBody(body))
                .stackId();
    }

    private static String template(Map<String, Object> inline, Map<String, Object> standalone) {
        Map<String, Object> group = new LinkedHashMap<>(Map.of("GroupDescription", "Rule traffic",
                "VpcId", Map.of("Ref", "Vpc")));
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("Vpc", Map.of("Type", "AWS::EC2::VPC", "Properties", Map.of("CidrBlock", "10.176.0.0/16")));
        resources.put("Group", Map.of("Type", "AWS::EC2::SecurityGroup", "Properties", group));
        if (inline != null) {
            group.put("SecurityGroupIngress", List.of(inline));
        }
        if (standalone != null) {
            Map<String, Object> properties = new LinkedHashMap<>(standalone);
            properties.put("GroupId", Map.of("Fn::GetAtt", List.of("Group", "GroupId")));
            resources.put("Rule", Map.of("Type", "AWS::EC2::SecurityGroupIngress", "Properties", properties));
        }
        return JacksonConfig.jsonMapper().writeValueAsString(Map.of("Resources", resources,
                "Parameters", Map.of("Empty", Map.of("Type", "String", "Default", ""))));
    }

    private List<SecurityGroupRule> rules() {
        String group = cfn.describeStackResources(request -> request.stackName(stack)).stackResources().stream()
                .filter(resource -> "Group".equals(resource.logicalResourceId()))
                .map(StackResource::physicalResourceId).findFirst().orElseThrow();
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
