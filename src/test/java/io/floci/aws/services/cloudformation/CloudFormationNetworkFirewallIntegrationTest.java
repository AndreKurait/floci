package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::NetworkFirewall::Firewall}, {@code LoggingConfiguration}, {@code FirewallPolicy}, {@code RuleGroup}. */
@QuarkusTest
class CloudFormationNetworkFirewallIntegrationTest {

    private static final String AUTH = EnforcementFixtures.auth("000000000000", "network-firewall");

    private static final State ONE = new State("""
            "RuleGroup": {"RulesSource": {"RulesString": "pass tcp any any -> any any (sid:1;)"}}""", "aws:pass", """
            "SubnetMappings": [{"SubnetId": "subnet-1"}, {"SubnetId": "subnet-2"}], "Description": "one",
            "DeleteProtection": false, "SubnetChangeProtection": false, "FirewallPolicyChangeProtection": false,
            "Tags": [{"Key": "Step", "Value": "one"}]""", "ALERT");
    private static final State TWO = new State("""
            "RuleGroup": {"RulesSource": {"RulesString": "drop tcp any any -> any any (sid:2;)"}},
            "Description": "two\"""", "aws:drop", """
            "SubnetMappings": [{"SubnetId": "subnet-2", "IPAddressType": "IPV4"}, {"SubnetId": "subnet-3"}],
            "EnabledAnalysisTypes": ["TLS_SNI"], "DeleteProtection": false, "SubnetChangeProtection": true,
            "Tags": [{"Key": "Step", "Value": "two"}]""", "FLOW");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-firewall");

    /** What the template says of the rule group, the policy's default action, the firewall and its log. */
    private record State(String rules, String action, String firewall, String log) {
    }

    @Test
    void theyChangeInPlaceAndRollBack() {
        Stack created = stack.create(template(ONE, ""));
        String arn = output(created, "Firewall");
        assertEquals("arn:aws:network-firewall:us-east-1:000000000000:firewall/" + stack.name(), arn);
        JsonPath firewall = describe("Firewall", arn);
        assertEquals(firewall.getString("Firewall.FirewallId"), output(created, "FirewallId"));
        assertEquals("us-east-1a:" + firewall.getString("FirewallStatus.SyncStates.us-east-1a.Attachment.EndpointId")
                + ",us-east-1b:" + firewall.getString("FirewallStatus.SyncStates.us-east-1b.Attachment.EndpointId"),
                output(created, "EndpointIds"));
        assertOne(created);

        stack.update(template(TWO, CfnStackWaits.failingResourceAfter("Logging")), "UPDATE_ROLLBACK_COMPLETE");
        assertOne(created);

        Stack updated = stack.update(template(TWO, ""), "UPDATE_COMPLETE");
        assertEquals(arn, output(updated, "Firewall"));
        firewall = describe("Firewall", arn);
        assertEquals(List.of("subnet-3", "subnet-2"), firewall.getList("Firewall.SubnetMappings.SubnetId"));
        assertEquals("IPV4", firewall.getString("Firewall.SubnetMappings[1].IPAddressType"));
        assertNull(firewall.getString("Firewall.Description"));
        assertEquals(List.of("TLS_SNI"), firewall.getList("Firewall.EnabledAnalysisTypes"));
        assertEquals(true, firewall.getBoolean("Firewall.SubnetChangeProtection"));
        assertEquals(List.of(Map.of("Key", "Step", "Value", "two")),
                firewall.getList("Firewall.Tags.findAll { !it.Key.startsWith('aws:') }"));
        assertEquals(List.of("aws:drop"), describe("FirewallPolicy", output(updated, "Policy"))
                .getList("FirewallPolicy.StatelessDefaultActions"));
        JsonPath rules = describe("RuleGroup", output(updated, "Rules"));
        assertThat(rules.getString("RuleGroup.RulesSource.RulesString"), containsString("sid:2"));
        assertEquals("two", rules.getString("RuleGroupResponse.Description"));
        assertEquals(List.of("FLOW"), logTypes(arn));

        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), second,
                "{\"Resources\": {\"Second\": " + logging('"' + arn + '"', "TLS") + "}}", "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString("already exists"));
        CfnStackWaits.deleteStack(second);
        assertEquals(List.of("FLOW"), logTypes(arn));
    }

    @Test
    void aProtectionThatTheTemplateKeepsRefusesTheChangeAndTheDelete() {
        String arn = output(stack.create(only("\"SubnetMappings\": [{\"SubnetId\": \"subnet-1\"}]")), "Firewall");

        String next = "\"SubnetMappings\": [{\"SubnetId\": \"subnet-2\"}]";
        stack.update(only(next), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("subnet change protection"));
        assertEquals(List.of("subnet-1"), describe("Firewall", arn).getList("Firewall.SubnetMappings.SubnetId"));

        stack.update(only(next + ", \"SubnetChangeProtection\": false"), "UPDATE_COMPLETE");
        assertEquals(List.of("subnet-2"), describe("Firewall", arn).getList("Firewall.SubnetMappings.SubnetId"));

        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        stacks.deleteStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(stacks, stack.name(), "DELETE_FAILED");
        assertEquals(arn, describe("Firewall", arn).getString("Firewall.FirewallArn"));

        call("UpdateFirewallDeleteProtection", "{\"FirewallArn\": \"" + arn + "\", \"DeleteProtection\": false}")
                .then().statusCode(200);
        CfnStackWaits.deleteStack(stack.name());
        call("DescribeFirewall", "{\"FirewallArn\": \"" + arn + "\"}").then().statusCode(400);
    }

    private static void assertOne(Stack from) {
        String arn = output(from, "Firewall");
        JsonPath firewall = describe("Firewall", arn);
        assertEquals(List.of(Map.of("SubnetId", "subnet-1"), Map.of("SubnetId", "subnet-2")),
                firewall.getList("Firewall.SubnetMappings"));
        assertEquals("one", firewall.getString("Firewall.Description"));
        assertNull(firewall.getList("Firewall.EnabledAnalysisTypes"));
        assertEquals(false, firewall.getBoolean("Firewall.SubnetChangeProtection"));
        assertEquals(List.of(Map.of("Key", "Step", "Value", "one")),
                firewall.getList("Firewall.Tags.findAll { !it.Key.startsWith('aws:') }"));
        assertEquals(List.of("aws:pass"), describe("FirewallPolicy", output(from, "Policy"))
                .getList("FirewallPolicy.StatelessDefaultActions"));
        JsonPath rules = describe("RuleGroup", output(from, "Rules"));
        assertThat(rules.getString("RuleGroup.RulesSource.RulesString"), containsString("sid:1"));
        assertNull(rules.getString("RuleGroupResponse.Description"));
        assertEquals(List.of("ALERT"), logTypes(arn));
    }

    private static JsonPath describe(String kind, String arn) {
        return call("Describe" + kind, "{\"" + kind + "Arn\": \"" + arn + "\"}").then().statusCode(200).extract()
                .jsonPath();
    }

    private static List<String> logTypes(String arn) {
        return call("DescribeLoggingConfiguration", "{\"FirewallArn\": \"" + arn + "\"}").then().statusCode(200)
                .extract().jsonPath().getList("LoggingConfiguration.LogDestinationConfigs.LogType");
    }

    private static Response call(String action, String body) {
        return RestAssured.given().contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "NetworkFirewall_20201112." + action)
                .header("Authorization", AUTH).body(body).post("/");
    }

    private String policy(String action, String references) {
        return """
                {"Type": "AWS::NetworkFirewall::FirewallPolicy", "Properties": {"FirewallPolicyName": "%s",
                  "FirewallPolicy": {"StatelessDefaultActions": ["%s"],
                    "StatelessFragmentDefaultActions": ["aws:drop"]%s}}}""".formatted(stack.name(), action, references);
    }

    private String firewall(String properties) {
        return """
                {"Type": "AWS::NetworkFirewall::Firewall", "Properties": {"FirewallName": "%s",
                  "FirewallPolicyArn": {"Ref": "Policy"}, "VpcId": "vpc-1", %s}}""".formatted(stack.name(), properties);
    }

    private static String logging(String firewall, String type) {
        return """
                {"Type": "AWS::NetworkFirewall::LoggingConfiguration", "Properties": {"FirewallArn": %s,
                  "LoggingConfiguration": {"LogDestinationConfigs": [{"LogType": "%s", "LogDestinationType": "S3",
                    "LogDestination": {"bucketName": "logs"}}]}}}""".formatted(firewall, type);
    }

    private String only(String firewall) {
        return "{\"Resources\": {\"Policy\": " + policy("aws:pass", "") + ", \"Firewall\": " + firewall(firewall)
                + "}, \"Outputs\": {\"Firewall\": {\"Value\": {\"Ref\": \"Firewall\"}}}}";
    }

    private String template(State state, String more) {
        return """
                {"Resources": {"Rules": {"Type": "AWS::NetworkFirewall::RuleGroup", "Properties": {
                    "RuleGroupName": "%s", "Type": "STATEFUL", "Capacity": 10, %s}},
                  "Policy": %s, "Firewall": %s, "Logging": %s%s},
                 "Outputs": {"Rules": {"Value": {"Ref": "Rules"}}, "Policy": {"Value": {"Ref": "Policy"}},
                  "Firewall": {"Value": {"Ref": "Firewall"}},
                  "FirewallId": {"Value": {"Fn::GetAtt": ["Firewall", "FirewallId"]}},
                  "EndpointIds": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Firewall", "EndpointIds"]}]}}}}"""
                .formatted(stack.name(), state.rules(), policy(state.action(),
                                ", \"StatefulRuleGroupReferences\": [{\"ResourceArn\": {\"Ref\": \"Rules\"}}]"),
                        firewall(state.firewall()), logging("{\"Ref\": \"Firewall\"}", state.log()), more);
    }
}
