package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stack update that changes an {@code AWS::EC2::SecurityGroup} in place and then fails on a later
 * resource rolls the group back through the AWS SDK: its inline rules and the tag keys the stack
 * owns are the first deployment's again, a tag added through EC2 is kept, and a following update
 * still reconciles from that first deployment.
 */
@QuarkusTest
class CloudFormationSecurityGroupUpdateRollbackIntegrationTest {

    private static final String ORIGINAL = """
            "SecurityGroupIngress": [
              {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"},
              {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "0.0.0.0/0"}
            ],
            "Tags": [{"Key": "team", "Value": "core"}]""";

    private static final String CHANGED = """
            "SecurityGroupIngress": [
              {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"},
              {"IpProtocol": "tcp", "FromPort": 8080, "ToPort": 8080, "CidrIp": "0.0.0.0/0"}
            ],
            "Tags": [{"Key": "owner", "Value": "platform"}]""";

    private final String stackName = "cfn-sg-rollback-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private boolean stackCreated;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteStack() {
        try {
            if (stackCreated) {
                cfn.deleteStack(request -> request.stackName(stackName));
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void aFailedUpdatePutsTheRulesAndTheOwnedTagsBack() {
        cfn.createStack(request -> request.stackName(stackName).templateBody(template(ORIGINAL, "")));
        stackCreated = true;
        String groupId = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE").outputs().getFirst()
                .outputValue();
        ec2.createTags(request -> request.resources(groupId)
                .tags(Tag.builder().key("external").value("preserve").build()));

        cfn.updateStack(request -> request.stackName(stackName).templateBody(template(CHANGED, failingResource())));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Set.of(80, 443), ingressPorts(groupId));
        assertEquals(Map.of("team", "core", "external", "preserve"), tags(groupId));

        // The rollback put the first deployment's records back too, so dropping the rules and tags
        // now removes exactly what that deployment wrote.
        cfn.updateStack(request -> request.stackName(stackName).templateBody(template("\"Tags\": []", "")));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
        assertEquals(Set.of(), ingressPorts(groupId));
        assertEquals(Map.of("external", "preserve"), tags(groupId));
    }

    /** Another GroupDescription replaces the group, and the one that is back has the rules the stack gave it. */
    @Test
    void aGroupThatIsBackAfterAFailedReplacementLosesTheRulesALaterUpdateDrops() {
        cfn.createStack(request -> request.stackName(stackName).templateBody(template(ORIGINAL, "")));
        stackCreated = true;
        String groupId = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE").outputs().getFirst()
                .outputValue();
        String replacing = template(CHANGED, failingResource()).replace("\"rollback\"", "\"replacement\"");

        cfn.updateStack(request -> request.stackName(stackName).templateBody(replacing));
        assertEquals(groupId, CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE").outputs()
                .getFirst().outputValue());
        assertEquals(Set.of(80, 443), ingressPorts(groupId));

        cfn.updateStack(request -> request.stackName(stackName).templateBody(template("\"Tags\": []", "")));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
        assertEquals(Set.of(), ingressPorts(groupId));
    }

    @Test
    void aFullGroupCanReplaceAnInlineRuleAndRollBackAtTheQuota() {
        cfn.createStack(request -> request.stackName(stackName)
                .templateBody(template(quotaIngress("10.65.0.0/24"), "")));
        stackCreated = true;
        String groupId = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE")
                .outputs().getFirst().outputValue();
        assertEquals(60, ingressCidrs(groupId).size());

        cfn.updateStack(request -> request.stackName(stackName)
                .templateBody(template(quotaIngress("10.66.0.0/24"), "")));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
        assertEquals(60, ingressCidrs(groupId).size());
        assertTrue(ingressCidrs(groupId).contains("10.66.0.0/24"));

        cfn.updateStack(request -> request.stackName(stackName)
                .templateBody(template(quotaIngress("10.67.0.0/24"), failingResource())));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        Set<String> afterRollback = ingressCidrs(groupId);
        assertEquals(60, afterRollback.size());
        assertTrue(afterRollback.contains("10.66.0.0/24"));
        assertFalse(afterRollback.contains("10.67.0.0/24"));
    }

    /** A changed port is another rule. The one the resource had stands until the update is through. */
    @ParameterizedTest
    @ValueSource(strings = {"Ingress", "Egress"})
    void aRuleOfItsOwnIsBackAfterAFailedUpdate(String direction) {
        String before = separateRules(direction, 443, 8443);
        String groupId = createWith(before);
        List<SecurityGroupRule> rules = rules(groupId);
        assertEquals(Set.of(443, 8443), ports(rules));

        CfnStackWaits.updateStack(cfn, stackName, template("\"Tags\": []", separateRules(direction, 9443, 8443)
                + CfnStackWaits.failingResourceAfter("First")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(rules, rules(groupId));

        CfnStackWaits.updateStack(cfn, stackName, template("\"Tags\": []", separateRules(direction, 9443, 8443)),
                "UPDATE_COMPLETE");
        assertEquals(Set.of(9443, 8443), ports(rules(groupId)));

        CfnStackWaits.updateStack(cfn, stackName, template("\"Tags\": []", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), rules(groupId));
    }

    /** Each takes the rule that the other one leaves, which stands as it is, also when the update fails. */
    @ParameterizedTest
    @ValueSource(strings = {"Ingress", "Egress"})
    void twoRulesOfTheirOwnCanChangePlaces(String direction) {
        String groupId = createWith(separateRules(direction, 443, 8443));
        List<SecurityGroupRule> rules = rules(groupId);
        Map<String, String> held = held();

        CfnStackWaits.updateStack(cfn, stackName, template("\"Tags\": []", separateRules(direction, 8443, 443)
                + CfnStackWaits.failingResourceAfter("Second")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(rules, rules(groupId));
        assertEquals(held, held());

        CfnStackWaits.updateStack(cfn, stackName, template("\"Tags\": []", separateRules(direction, 8443, 443)),
                "UPDATE_COMPLETE");
        assertEquals(rules, rules(groupId));
        assertEquals(Map.of("First", held.get("Second"), "Second", held.get("First")), held());

        CfnStackWaits.updateStack(cfn, stackName, template("\"Tags\": []", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), rules(groupId));
    }

    private String createWith(String moreResources) {
        stackCreated = true;
        return CfnStackWaits.createStack(cfn, stackName, template("\"Tags\": []", moreResources), "CREATE_COMPLETE")
                .outputs().getFirst().outputValue();
    }

    /** Two resources with a rule each, the second made after the first. */
    private static String separateRules(String direction, int first, int second) {
        String rule = """
                ,
                    "%1$s": {"Type": "AWS::EC2::SecurityGroup%2$s", %3$s"Properties": {"GroupId": {"Ref": "Group"},
                      "IpProtocol": "tcp", "FromPort": %4$d, "ToPort": %4$d, "CidrIp": "10.6.0.0/16"}}""";
        return rule.formatted("First", direction, "", first)
                + rule.formatted("Second", direction, "\"DependsOn\": \"First\", ", second);
    }

    /** Those of {@link #separateRules}, without the one that lets everything out. */
    private List<SecurityGroupRule> rules(String groupId) {
        return ec2.describeSecurityGroupRules(request -> request.filters(filter -> filter.name("group-id")
                .values(groupId))).securityGroupRules().stream().filter(rule -> "10.6.0.0/16".equals(rule.cidrIpv4()))
                .sorted(Comparator.comparing(SecurityGroupRule::securityGroupRuleId)).toList();
    }

    private static Set<Integer> ports(List<SecurityGroupRule> rules) {
        return rules.stream().map(SecurityGroupRule::fromPort).collect(Collectors.toSet());
    }

    /** The rule that each of the two resources has. */
    private Map<String, String> held() {
        return cfn.describeStackResources(request -> request.stackName(stackName)).stackResources().stream()
                .filter(resource -> !"Group".equals(resource.logicalResourceId())
                        && !"DELETE_COMPLETE".equals(resource.resourceStatusAsString()))
                .collect(Collectors.toMap(StackResource::logicalResourceId, StackResource::physicalResourceId));
    }

    private static String quotaIngress(String lastCidr) {
        String firstRules = IntStream.range(0, 59)
                .mapToObj(i -> "10.64." + i + ".0/24")
                .map(CloudFormationSecurityGroupUpdateRollbackIntegrationTest::ingressRule)
                .collect(Collectors.joining(","));
        return "\"SecurityGroupIngress\": [" + firstRules + "," + ingressRule(lastCidr) + "]";
    }

    private static String ingressRule(String cidr) {
        return "{\"IpProtocol\":\"tcp\",\"FromPort\":443,\"ToPort\":443,\"CidrIp\":\"" + cidr + "\"}";
    }

    private String template(String groupProperties, String moreResources) {
        return """
                {
                  "Resources": {
                    "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                        "GroupDescription": "rollback",
                        %s
                    }}%s
                  },
                  "Outputs": {"GroupId": {"Value": {"Ref": "Group"}}}
                }
                """.formatted(groupProperties, moreResources);
    }

    /** A resource that fails after the group, so the update rolls back. */
    private String failingResource() {
        return """
                ,
                    "BadSecret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "DependsOn": "Group",
                      "Properties": {
                        "Name": "%s",
                        "SecretString": "explicit",
                        "GenerateSecretString": {"PasswordLength": 32}
                      }
                    }""".formatted(stackName);
    }

    private Set<Integer> ingressPorts(String groupId) {
        SecurityGroup group = ec2.describeSecurityGroups(request -> request.groupIds(groupId)).securityGroups()
                .getFirst();
        return group.ipPermissions().stream().map(permission -> permission.fromPort()).collect(Collectors.toSet());
    }

    private Set<String> ingressCidrs(String groupId) {
        SecurityGroup group = ec2.describeSecurityGroups(request -> request.groupIds(groupId)).securityGroups()
                .getFirst();
        return group.ipPermissions().stream().flatMap(permission -> permission.ipRanges().stream())
                .map(range -> range.cidrIp()).collect(Collectors.toSet());
    }

    private Map<String, String> tags(String groupId) {
        Map<String, String> tags = new TreeMap<>();
        ec2.describeTags(request -> request.filters(filter -> filter.name("resource-id").values(groupId)))
                .tags().forEach(tag -> tags.put(tag.key(), tag.value()));
        tags.keySet().removeIf(key -> key.startsWith("aws:"));
        return tags;
    }
}
