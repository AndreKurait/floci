package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerAttribute;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupAttribute;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code LoadBalancerAttributes} and {@code TargetGroupAttributes} on the ELBv2 resources, read back
 * through the AWS SDK's DescribeLoadBalancerAttributes and DescribeTargetGroupAttributes: the stack
 * applies the declared attributes, an update changes them, an attribute the update stops listing keeps
 * its value, a failed update puts them back, an attribute row without a value is
 * rejected, and a load balancer or group another stack owns is not changed.
 */
@QuarkusTest
class CloudFormationElbV2AttributeRollbackIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-elbv2-attrs");
    /** A load balancer the test leaves with deletion protection on, which would fail the delete of its stack. */
    private String protectedArn;

    @AfterEach
    void removeDeletionProtection() {
        if (protectedArn != null) {
            elb().modifyLoadBalancerAttributes(request -> request.loadBalancerArn(protectedArn)
                    .attributes(attribute -> attribute.key("deletion_protection.enabled").value("false")));
        }
    }

    @Test
    void declaredAttributesAreAppliedAndFollowAnUpdate() {
        Stack created = stack.create(template("true", "45"));
        String lbArn = output(created, "LbArn");
        String tgArn = output(created, "TgArn");

        assertEquals("true", loadBalancerAttributes(lbArn).get("deletion_protection.enabled"));
        assertEquals("60", loadBalancerAttributes(lbArn).get("idle_timeout.timeout_seconds"));
        assertEquals("45", targetGroupAttributes(tgArn).get("deregistration_delay.timeout_seconds"));

        stack.update(template("false", "90"), "UPDATE_COMPLETE");

        assertEquals("false", loadBalancerAttributes(lbArn).get("deletion_protection.enabled"));
        assertEquals("90", targetGroupAttributes(tgArn).get("deregistration_delay.timeout_seconds"));
    }

    @Test
    void anAttributeTheUpdateStopsListingKeepsItsValue() {
        Stack created = stack.create(template("true", "45"));
        String lbArn = output(created, "LbArn");
        protectedArn = lbArn;
        String tgArn = output(created, "TgArn");

        stack.update(templateWithoutAttributes(), "UPDATE_COMPLETE");

        assertEquals("true", loadBalancerAttributes(lbArn).get("deletion_protection.enabled"));
        assertEquals("45", targetGroupAttributes(tgArn).get("deregistration_delay.timeout_seconds"));
    }

    /** The stack deletes once the protection is off, which the cleanup after each test shows. */
    @Test
    void aStackIsNotDeletedWhileItsLoadBalancerHasDeletionProtectionOn() {
        protectedArn = output(stack.create(template("true", "45")), "LbArn");
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());

        cloudFormation.deleteStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "DELETE_FAILED");

        StackResource loadBalancer = cloudFormation.describeStackResources(
                request -> request.stackName(stack.name()).logicalResourceId("Lb")).stackResources().getFirst();
        assertEquals("DELETE_FAILED", loadBalancer.resourceStatusAsString());
        assertEquals("true", loadBalancerAttributes(protectedArn).get("deletion_protection.enabled"));
    }

    @Test
    void aFailedUpdatePutsTheAttributesBack() {
        Stack created = stack.create(template("true", "45"));
        String lbArn = output(created, "LbArn");
        protectedArn = lbArn;
        String tgArn = output(created, "TgArn");

        stack.update(template("false", "90", true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("true", loadBalancerAttributes(lbArn).get("deletion_protection.enabled"));
        assertEquals("45", targetGroupAttributes(tgArn).get("deregistration_delay.timeout_seconds"));
    }

    @Test
    void aLoadBalancerWhoseAttributeIsRefusedIsNotLeftBehind() {
        String name = "cfn-attr-refused-" + Long.toString(System.nanoTime(), 36);

        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name(),
                template("true", "45").replace("\"Subnets\":",
                        "\"Name\": \"" + name + "\", \"Subnets\":")
                        .replace("{\"Key\": \"idle_timeout.timeout_seconds\", \"Value\": \"60\"}",
                                "{\"Key\": \"routing.http.xff_header_processing.mode\", \"Value\": \"bogus\"}"),
                "ROLLBACK_COMPLETE");

        assertThrows(ElasticLoadBalancingV2Exception.class,
                () -> elb().describeLoadBalancers(r -> r.names(name)));
    }

    @Test
    void anAttributeWithoutAValueIsRejectedBeforeCreatingTheLoadBalancer() {
        String name = "cfn-attr-missing-" + Long.toString(System.nanoTime(), 36);
        String invalid = singleLoadBalancerTemplate(name, "false")
                .replace("\"Value\": \"false\"", "\"MissingValue\": \"false\"");

        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name(), invalid,
                "ROLLBACK_COMPLETE");

        assertThrows(ElasticLoadBalancingV2Exception.class,
                () -> elb().describeLoadBalancers(request -> request.names(name)));
    }

    @Test
    void aLoadBalancerAnotherStackOwnsKeepsItsAttributes() {
        String name = "cfn-attr-owned-" + Long.toString(System.nanoTime(), 36);
        String owned = template("true", "45").replace("\"Subnets\":", "\"Name\": \"" + name + "\", \"Subnets\":");
        Stack created = stack.create(owned);
        String lbArn = output(created, "LbArn");
        Map<String, String> before = loadBalancerAttributes(lbArn);

        String otherName = stack.name() + "-other";
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        try {
            CfnStackWaits.createStack(cloudFormation, otherName, singleLoadBalancerTemplate(name, "false"),
                    "ROLLBACK_COMPLETE");
            assertTrue(CfnStackWaits.failedResourceReason(otherName).contains("name '" + name + "' "));
            CfnStackWaits.deleteStack(otherName);
            assertEquals("true", before.get("deletion_protection.enabled"));
            assertEquals(before, loadBalancerAttributes(lbArn));
        } finally {
            protectedArn = lbArn;
            removeDeletionProtection();
            CfnStackWaits.deleteStack(otherName);
            protectedArn = null;
        }
    }

    @Test
    void aFailedAttributeMovesTheLoadBalancerBackToItsSubnets() {
        String name = "cfn-attr-subnets-" + Long.toString(System.nanoTime(), 36);
        Stack created = stack.create(subnetTemplate(name, "SubnetA", "SubnetB", "false"));
        String lbArn = output(created, "LbArn");
        Set<String> before = subnetIds(lbArn);

        stack.update(subnetTemplate(name, "SubnetA", "SubnetC", "bogus"), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, subnetIds(lbArn));
        assertEquals(2, before.size());
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private Set<String> subnetIds(String lbArn) {
        return elb().describeLoadBalancers(r -> r.loadBalancerArns(lbArn)).loadBalancers().get(0)
                .availabilityZones().stream().map(zone -> zone.subnetId()).collect(Collectors.toSet());
    }

    /**
     * A named load balancer on two of three subnets that declares {@code xffMode}, so an update that
     * moves it and declares a refused mode fails after the move.
     */
    private static String subnetTemplate(String name, String first, String second, String xffMode) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.96.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.96.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.96.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "SubnetC": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.96.3.0/24", "AvailabilityZone": "us-east-1c"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Name": "%s", "Subnets": [{"Ref": "%s"}, {"Ref": "%s"}],
                      "LoadBalancerAttributes": [
                        {"Key": "routing.http.xff_header_processing.mode", "Value": "%s"}]}}
                }, "Outputs": {"LbArn": {"Value": {"Ref": "Lb"}}}}
                """.formatted(name, first, second, "bogus".equals(xffMode) ? "bogus" : "append");
    }

    private Map<String, String> loadBalancerAttributes(String arn) {
        List<LoadBalancerAttribute> attributes = elb()
                .describeLoadBalancerAttributes(r -> r.loadBalancerArn(arn)).attributes();
        return attributes.stream().collect(Collectors.toMap(LoadBalancerAttribute::key, LoadBalancerAttribute::value));
    }

    private Map<String, String> targetGroupAttributes(String arn) {
        List<TargetGroupAttribute> attributes = elb()
                .describeTargetGroupAttributes(r -> r.targetGroupArn(arn)).attributes();
        return attributes.stream().collect(Collectors.toMap(TargetGroupAttribute::key, TargetGroupAttribute::value));
    }

    private static String template(String deletionProtection, String deregistrationDelay) {
        return template(deletionProtection, deregistrationDelay, false);
    }

    private static String templateWithoutAttributes() {
        return template("false", "300", false)
                .replaceAll("\"LoadBalancerAttributes\": \\[[^\\]]*\\]", "\"Scheme\": \"internet-facing\"")
                .replaceAll(",\\s*\"TargetGroupAttributes\": \\[[^\\]]*\\]", "");
    }

    private static String singleLoadBalancerTemplate(String name, String deletionProtection) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.95.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.95.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.95.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Name": "%s", "Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}],
                      "LoadBalancerAttributes": [
                        {"Key": "deletion_protection.enabled", "Value": "%s"}]}}
                }}
                """.formatted(name, deletionProtection);
    }

    private static String template(String deletionProtection, String deregistrationDelay, boolean laterFails) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.94.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.94.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.94.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}],
                      "LoadBalancerAttributes": [
                        {"Key": "deletion_protection.enabled", "Value": "%s"},
                        {"Key": "idle_timeout.timeout_seconds", "Value": "60"}]}},
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80,
                      "TargetGroupAttributes": [
                        {"Key": "deregistration_delay.timeout_seconds", "Value": "%s"}]}}
                  %s
                }, "Outputs": {"LbArn": {"Value": {"Ref": "Lb"}}, "TgArn": {"Value": {"Ref": "Tg"}}}}
                """.formatted(deletionProtection, deregistrationDelay,
                laterFails ? CfnStackWaits.failingResourceAfter("Tg") : "");
    }
}
