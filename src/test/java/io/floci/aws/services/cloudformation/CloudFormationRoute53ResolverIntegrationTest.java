package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The resolver endpoints, rules, associations and DNSSEC validation of a stack. */
@QuarkusTest
class CloudFormationRoute53ResolverIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/route53resolver/aws4_request";
    private static final String NETWORK = """
            "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.93.0.0/16"}},
            "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {
              "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.93.1.0/24"}},
            "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {
              "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.93.2.0/24"}},
            "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
              "VpcId": {"Ref": "Vpc"}, "GroupDescription": "resolver"}},""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-resolver");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anEndpointAndItsRuleFollowTheTemplate() {
        Stack created = stack.create(forwarding("old", "10.93.2.10", "example.com", ""));
        String endpoint = output(created, "Endpoint");
        String rule = output(created, "Rule");
        assertEquals(output(created, "Vpc"), output(created, "HostVpc"));
        assertEquals("2", output(created, "Count"));
        assertEndpoint(endpoint, "old", List.of("10.93.1.10", "10.93.2.10"));
        assertRule(rule, "old", "example.com", endpoint);

        stack.update(forwarding("new", "10.93.2.20", "example.com", CfnStackWaits.failingResourceAfter("Rule")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEndpoint(endpoint, "old", List.of("10.93.1.10", "10.93.2.10"));
        assertRule(rule, "old", "example.com", endpoint);

        Stack updated = stack.update(forwarding("new", "10.93.2.20", "example.com", ""), "UPDATE_COMPLETE");
        assertEquals(endpoint, output(updated, "Endpoint"));
        assertEquals(rule, output(updated, "Rule"));
        assertEndpoint(endpoint, "new", List.of("10.93.1.10", "10.93.2.20"));
        assertRule(rule, "new", "example.com", endpoint);

        Stack moved = stack.update(forwarding("new", "10.93.2.20", "example.org", ""), "UPDATE_COMPLETE");
        assertNotEquals(rule, output(moved, "Rule"));
        assertRule(output(moved, "Rule"), "new", "example.org", endpoint);
        call("GetResolverRule", "ResolverRuleId", rule, 400);

        CfnStackWaits.deleteStack(stack.name());
        call("GetResolverEndpoint", "ResolverEndpointId", endpoint, 400);
        call("GetResolverRule", "ResolverRuleId", output(moved, "Rule"), 400);
    }

    @Test
    void aVpcIsAssociatedWithARuleAndValidatesDnssec() {
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.94.0.0/16"}},
                  "Rule": {"Type": "AWS::Route53Resolver::ResolverRule", "Properties": {
                    "RuleType": "SYSTEM", "DomainName": "inside.example.com"}},
                  "Association": {"Type": "AWS::Route53Resolver::ResolverRuleAssociation", "Properties": {
                    "Name": "%s", "ResolverRuleId": {"Ref": "Rule"}, "VPCId": {"Ref": "Vpc"}}},
                  "Dnssec": {"Type": "AWS::Route53Resolver::ResolverDNSSECConfig", "Properties": {
                    "ResourceId": {"Ref": "Vpc"}}}%s},
                 "Outputs": {
                  "Vpc": {"Value": {"Ref": "Vpc"}}, "Rule": {"Value": {"Ref": "Rule"}},
                  "Association": {"Value": {"Ref": "Association"}},
                  "Validation": {"Value": {"Fn::GetAtt": ["Dnssec", "ValidationStatus"]}}}}""";
        Stack created = stack.create(template.formatted("old", ""));
        String vpc = output(created, "Vpc");
        String association = output(created, "Association");
        assertEquals("ENABLED", output(created, "Validation"));
        assertEquals("ENABLED", validation(vpc));
        JsonPath held = call("GetResolverRuleAssociation", "ResolverRuleAssociationId", association, 200);
        assertEquals(output(created, "Rule"), held.getString("ResolverRuleAssociation.ResolverRuleId"));
        assertEquals(vpc, held.getString("ResolverRuleAssociation.VPCId"));
        assertEquals("old", held.getString("ResolverRuleAssociation.Name"));

        String second = """
                ,
                  "Second": {"Type": "AWS::Route53Resolver::ResolverDNSSECConfig", "DependsOn": "Dnssec",
                    "Properties": {"ResourceId": {"Ref": "Vpc"}}}""";
        stack.update(template.formatted("old", second), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("ENABLED", validation(vpc));

        stack.update("""
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.94.0.0/16"}}}}""",
                "UPDATE_COMPLETE");
        assertEquals("DISABLED", validation(vpc));
        call("GetResolverRuleAssociation", "ResolverRuleAssociationId", association, 400);
    }

    private static String forwarding(String stage, String address, String domain, String more) {
        return """
                {"Resources": {%1$s
                  "Endpoint": {"Type": "AWS::Route53Resolver::ResolverEndpoint", "Properties": {
                    "Name": "%2$s", "Direction": "OUTBOUND", "SecurityGroupIds": [{"Ref": "Group"}],
                    "Protocols": ["%3$s"], "IpAddresses": [
                      {"SubnetId": {"Ref": "SubnetA"}, "Ip": "10.93.1.10"},
                      {"SubnetId": {"Ref": "SubnetB"}, "Ip": "%4$s"}],
                    "Tags": [{"Key": "stage", "Value": "%2$s"}, {"Key": "kept", "Value": "1"}]}},
                  "Rule": {"Type": "AWS::Route53Resolver::ResolverRule", "Properties": {
                    "Name": "%2$s", "RuleType": "FORWARD", "DomainName": "%5$s",
                    "ResolverEndpointId": {"Ref": "Endpoint"},
                    "TargetIps": [{"Ip": "%4$s", "Port": "5353"}],
                    "Tags": [{"Key": "stage", "Value": "%2$s"}, {"Key": "kept", "Value": "1"}]}}%6$s},
                 "Outputs": {
                  "Vpc": {"Value": {"Ref": "Vpc"}}, "Endpoint": {"Value": {"Ref": "Endpoint"}},
                  "Rule": {"Value": {"Ref": "Rule"}},
                  "HostVpc": {"Value": {"Fn::GetAtt": ["Endpoint", "HostVPCId"]}},
                  "Count": {"Value": {"Fn::GetAtt": ["Endpoint", "IpAddressCount"]}}}}"""
                .formatted(NETWORK, stage, protocol(stage), address, domain, more);
    }

    private static String protocol(String stage) {
        return "old".equals(stage) ? "Do53" : "DoH";
    }

    private void assertEndpoint(String id, String stage, List<String> addresses) {
        JsonPath endpoint = call("GetResolverEndpoint", "ResolverEndpointId", id, 200);
        assertEquals(stage, endpoint.getString("ResolverEndpoint.Name"));
        assertEquals(List.of(protocol(stage)), endpoint.getList("ResolverEndpoint.Protocols"));
        assertEquals(addresses, call("ListResolverEndpointIpAddresses", "ResolverEndpointId", id, 200)
                .getList("IpAddresses.Ip", String.class).stream().sorted().toList());
        assertTags(endpoint.getString("ResolverEndpoint.Arn"), "Endpoint", stage);
    }

    private void assertRule(String id, String stage, String domain, String endpoint) {
        JsonPath rule = call("GetResolverRule", "ResolverRuleId", id, 200);
        assertEquals(stage, rule.getString("ResolverRule.Name"));
        assertEquals(domain, rule.getString("ResolverRule.DomainName"));
        assertEquals(endpoint, rule.getString("ResolverRule.ResolverEndpointId"));
        assertEquals(List.of("old".equals(stage) ? "10.93.2.10" : "10.93.2.20"),
                rule.getList("ResolverRule.TargetIps.Ip"));
        assertEquals(List.of(5353), rule.getList("ResolverRule.TargetIps.Port"));
        assertTags(rule.getString("ResolverRule.Arn"), "Rule", stage);
    }

    private void assertTags(String arn, String logicalId, String stage) {
        assertEquals(stack.withOwnTags(logicalId, Map.of("stage", stage, "kept", "1")),
                call("ListTagsForResource", "ResourceArn", arn, 200)
                        .getMap("Tags.collectEntries { [it.Key, it.Value] }"));
    }

    private static String validation(String vpc) {
        return call("GetResolverDnssecConfig", "ResourceId", vpc, 200)
                .getString("ResolverDNSSECConfig.ValidationStatus");
    }

    private static JsonPath call(String action, String field, String value, int status) {
        return Route53ResolverRequests.call(action, "{\"" + field + "\": \"" + value + "\"}", AUTH_HEADER)
                .statusCode(status).extract().jsonPath();
    }
}
