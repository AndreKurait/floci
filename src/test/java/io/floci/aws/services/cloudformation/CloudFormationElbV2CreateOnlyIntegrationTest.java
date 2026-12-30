package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Listener;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stack update that changes a create-only property of a load balancer or a target group makes another one, moves
 * the listener to it and deletes the old one, or keeps the old one when the update fails.
 */
@QuarkusTest
class CloudFormationElbV2CreateOnlyIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("elb-co");

    @ParameterizedTest
    @CsvSource({"Port, 80, 8080, false", "Port, 80, 8080, true", "ProtocolVersion, HTTP1, HTTP2, false"})
    void aTargetGroupIsReplacedUnderTheListenerThatForwardsToIt(String property, String before, String after,
                                                               boolean fails) {
        String port = "Port".equals(property) ? "" : "\"Port\": 80, ";
        boolean https = "ProtocolVersion".equals(property);
        Stack created = stack.create(template("\"Scheme\": \"internal\"",
                port + "\"" + property + "\": \"" + before + "\"", https, false));
        String group = output(created, "Group");

        Stack updated = stack.update(template("\"Scheme\": \"internal\"",
                port + "\"" + property + "\": \"" + after + "\"", https, fails), ends(fails));

        assertEquals(fails, group.equals(output(updated, "Group")));
        assertEquals(output(created, "Listener"), output(updated, "Listener"), "the listener changes in place");
        TargetGroup only = only(elb().describeTargetGroups().targetGroups().stream()
                .filter(found -> output(updated, "Vpc").equals(found.vpcId())).toList());
        assertEquals(output(updated, "Group"), only.targetGroupArn());
        assertEquals(fails ? before : after,
                "Port".equals(property) ? String.valueOf(only.port()) : only.protocolVersion());
        assertEquals(List.of(output(updated, "Balancer")), only.loadBalancerArns());
        assertEquals(only.targetGroupArn(), listener(updated).defaultActions().getFirst().targetGroupArn());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherSchemeReplacesALoadBalancerWithItsListener(boolean fails) {
        Stack created = stack.create(template("\"Scheme\": \"internal\"", "\"Port\": 80", false));

        Stack updated = stack.update(template("\"Scheme\": \"internet-facing\"", "\"Port\": 80", fails), ends(fails));

        LoadBalancer only = onlyBalancer(updated);
        assertEquals(fails, only.loadBalancerArn().equals(output(created, "Balancer")));
        assertEquals(fails ? "internal" : "internet-facing", only.schemeAsString());
        assertEquals(fails, output(updated, "Listener").equals(output(created, "Listener")));
        assertEquals(output(updated, "Listener"), listener(updated).listenerArn());
        assertEquals(output(created, "Group"), output(updated, "Group"));
        assertEquals(output(created, "Group"), listener(updated).defaultActions().getFirst().targetGroupArn());
    }

    @Test
    void anotherSchemeOrPortIsRefusedUnderANameThatStays() {
        String name = stack.name();
        String balancer = "\"Name\": \"" + name + "\", \"Scheme\": ";
        String group = "\"Name\": \"" + name + "\", \"Port\": ";
        Stack created = stack.create(template(balancer + "\"internal\"", group + "80", false));

        stack.update(template(balancer + "\"internet-facing\"", group + "80", false), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("A load balancer with the same name '" + name + "' exists, but with different settings");

        Stack kept = stack.update(template(balancer + "\"internal\"", group + "8080", false),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("A target group with the same name '" + name + "' exists, but with different settings");

        assertEquals(created.outputs(), kept.outputs());
        assertEquals("internal", onlyBalancer(kept).schemeAsString());
        assertEquals(80, elb().describeTargetGroups(request -> request.names(name)).targetGroups().getFirst().port());
    }

    /** A network load balancer can have the name of an application load balancer, so this one replaces it. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherTypeReplacesALoadBalancerThatKeepsItsName(boolean fails) {
        String settings = "\"Name\": \"" + stack.name() + "\", \"Scheme\": \"internal\", \"Type\": ";
        Stack created = stack.create(balancerAlone(settings + "\"application\"", false));

        Stack updated = stack.update(balancerAlone(settings + "\"network\"", fails), ends(fails));

        LoadBalancer only = onlyBalancer(updated);
        assertEquals(fails, only.loadBalancerArn().equals(output(created, "Balancer")));
        assertEquals(output(updated, "Balancer"), only.loadBalancerArn());
        assertEquals(fails ? "application" : "network", only.typeAsString());
        assertEquals(List.of(only), elb().describeLoadBalancers(request -> request.names(stack.name()))
                .loadBalancers());
    }

    private static String ends(boolean fails) {
        return fails ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_COMPLETE";
    }

    private void assertReason(String message) {
        String reason = CfnStackWaits.failedResourceReason(stack.name());
        assertTrue(reason.contains(message), reason);
    }

    private LoadBalancer onlyBalancer(Stack of) {
        return only(elb().describeLoadBalancers().loadBalancers().stream()
                .filter(found -> output(of, "Vpc").equals(found.vpcId())).toList());
    }

    private Listener listener(Stack of) {
        return only(elb().describeListeners(request -> request.loadBalancerArn(output(of, "Balancer"))).listeners());
    }

    private static <T> T only(List<T> found) {
        assertEquals(1, found.size(), found.toString());
        return found.getFirst();
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private static String template(String balancer, String group, boolean fails) {
        return template(balancer, group, false, fails);
    }

    /** With {@code https}, the listener is an HTTPS one: only it may forward to a group of another protocol version. */
    private static String template(String balancer, String group, boolean https, boolean fails) {
        String certificate = https ? """
                "Certificate": {"Type": "AWS::CertificateManager::Certificate", "Properties": {
                  "DomainName": "elb-create-only.example.com", "ValidationMethod": "DNS"}},
                """ : "";
        String listener = https
                ? "\"Protocol\": \"HTTPS\", \"Port\": 443, \"Certificates\": "
                        + "[{\"CertificateArn\": {\"Ref\": \"Certificate\"}}]"
                : "\"Protocol\": \"HTTP\", \"Port\": 80";
        return stackOf(balancer, certificate + """
                "Group": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {
                  "Protocol": "HTTP", "TargetType": "ip", "VpcId": {"Ref": "Vpc"}, %s}},
                "Listener": {"Type": "AWS::ElasticLoadBalancingV2::Listener", "Properties": {
                  "LoadBalancerArn": {"Ref": "Balancer"}, %s,
                  "DefaultActions": [{"Type": "forward", "TargetGroupArn": {"Ref": "Group"}}]}},
                """.formatted(group, listener), """
                , "Group": {"Value": {"Ref": "Group"}}, "Listener": {"Value": {"Ref": "Listener"}}""",
                fails ? "Listener" : null);
    }

    private static String balancerAlone(String balancer, boolean fails) {
        return stackOf(balancer, "", "", fails ? "Balancer" : null);
    }

    private static String stackOf(String balancer, String resources, String outputs, String failsAfter) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.77.0.0/16"}},
                  "Gateway": {"Type": "AWS::EC2::InternetGateway"},
                  "Attachment": {"Type": "AWS::EC2::VPCGatewayAttachment", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "InternetGatewayId": {"Ref": "Gateway"}}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.77.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.77.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  %s
                  "Balancer": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "DependsOn": "Attachment",
                    "Properties": {"Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}], %s}}%s
                }, "Outputs": {"Vpc": {"Value": {"Ref": "Vpc"}}, "Balancer": {"Value": {"Ref": "Balancer"}}%s}}
                """.formatted(resources, balancer,
                failsAfter == null ? "" : CfnStackWaits.failingResourceAfter(failsAfter), outputs);
    }
}
