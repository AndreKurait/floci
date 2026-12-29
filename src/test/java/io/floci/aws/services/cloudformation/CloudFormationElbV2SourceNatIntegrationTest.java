package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerNotFoundException;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code EnablePrefixForIpv6SourceNat} of an {@code AWS::ElasticLoadBalancingV2::LoadBalancer} through the AWS
 * SDK: a create stores it, an update changes it and a dropped property puts it back to off, a failed update
 * restores the value, and on for a load balancer that is not dualstack fails the stack and leaves none.
 */
@QuarkusTest
class CloudFormationElbV2SourceNatIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lb-nat");

    @Test
    void theSettingIsStoredChangedDroppedAndRestoredAfterAFailedUpdate() {
        Stack created = stack.create(template("dualstack", "on", false));
        String arn = output(created, "Balancer");
        assertEquals("on", describe(arn).enablePrefixForIpv6SourceNatAsString());

        stack.update(template("dualstack", "off", false), "UPDATE_COMPLETE");
        assertEquals("off", describe(arn).enablePrefixForIpv6SourceNatAsString());

        stack.update(template("dualstack", "on", false), "UPDATE_COMPLETE");
        assertEquals("on", describe(arn).enablePrefixForIpv6SourceNatAsString());

        stack.update(template("dualstack", null, false), "UPDATE_COMPLETE");
        assertEquals("off", describe(arn).enablePrefixForIpv6SourceNatAsString());

        stack.update(template("dualstack", "on", true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("off", describe(arn).enablePrefixForIpv6SourceNatAsString());
    }

    /** The setting needs a dualstack load balancer, so the update that gives it both has to change the type first. */
    @Test
    void anUpdateChangesTheIpAddressTypeAndAFailedOneChangesItBack() {
        String arn = output(stack.create(template("ipv4", null, false)), "Balancer");

        Stack changed = stack.update(template("dualstack", "on", false), "UPDATE_COMPLETE");
        assertEquals(arn, output(changed, "Balancer"));
        assertHas(arn, "dualstack", "on");

        stack.update(template("ipv4", null, true), "UPDATE_ROLLBACK_COMPLETE");
        assertHas(arn, "dualstack", "on");

        stack.update(template("dualstack", null, false)
                .replace("\"IpAddressType\":\"dualstack\",", ""), "UPDATE_COMPLETE");
        assertHas(arn, "dualstack", "off");

        stack.update(template("ipv4", null, false), "UPDATE_COMPLETE");
        assertHas(arn, "ipv4", "off");
    }

    @Test
    void aLoadBalancerThatDeclaresNoSettingReportsNone() {
        Stack created = stack.create(template("ipv4", null, false));
        assertNull(describe(output(created, "Balancer")).enablePrefixForIpv6SourceNatAsString());
    }

    @Test
    void onForALoadBalancerThatIsNotDualstackFailsTheStackAndLeavesNoLoadBalancer() {
        stack.create(template("ipv4", "on", false), "ROLLBACK_COMPLETE");
        assertThrows(LoadBalancerNotFoundException.class,
                () -> elb().describeLoadBalancers(request -> request.names(stack.name())));
    }

    // Catches: a load balancer whose create fails after its deletion protection is on, so that it can't be removed.
    @Test
    void aRefusedSettingLeavesNoLoadBalancerThatDeclaresDeletionProtection() {
        stack.create(template("ipv4", "on", false).replace("\"Type\":\"network\",", """
                "Type":"network",
                "LoadBalancerAttributes":[{"Key":"deletion_protection.enabled","Value":"true"}],"""),
                "ROLLBACK_COMPLETE");
        assertThrows(LoadBalancerNotFoundException.class,
                () -> elb().describeLoadBalancers(request -> request.names(stack.name())));
    }

    private void assertHas(String arn, String ipAddressType, String prefix) {
        LoadBalancer balancer = describe(arn);
        assertEquals(ipAddressType, balancer.ipAddressTypeAsString());
        assertEquals(prefix, balancer.enablePrefixForIpv6SourceNatAsString());
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private LoadBalancer describe(String arn) {
        return elb().describeLoadBalancers(request -> request.loadBalancerArns(arn)).loadBalancers().getFirst();
    }

    private String template(String ipAddressType, String prefix, boolean fail) {
        String setting = prefix == null ? "" : ",\"EnablePrefixForIpv6SourceNat\":\"" + prefix + "\"";
        return """
                {
                  "Resources":{
                    "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.97.0.0/16"}},
                    "VpcIpv6":{"Type":"AWS::EC2::VPCCidrBlock","Properties":{
                      "VpcId":{"Ref":"Vpc"},"AmazonProvidedIpv6CidrBlock":true}},
                    "SubnetA":{"Type":"AWS::EC2::Subnet","DependsOn":"VpcIpv6","Properties":{
                      "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.97.0.0/24","Ipv6CidrBlock":{"Fn::Select":[0,{"Fn::Cidr":[
                        {"Fn::Select":[0,{"Fn::GetAtt":["Vpc","Ipv6CidrBlocks"]}]},2,"64"]}]},
                      "AvailabilityZone":{"Fn::Select":[0,{"Fn::GetAZs":""}]}}},
                    "SubnetB":{"Type":"AWS::EC2::Subnet","DependsOn":"VpcIpv6","Properties":{
                      "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.97.1.0/24","Ipv6CidrBlock":{"Fn::Select":[1,{"Fn::Cidr":[
                        {"Fn::Select":[0,{"Fn::GetAtt":["Vpc","Ipv6CidrBlocks"]}]},2,"64"]}]},
                      "AvailabilityZone":{"Fn::Select":[1,{"Fn::GetAZs":""}]}}},
                    "Balancer":{"Type":"AWS::ElasticLoadBalancingV2::LoadBalancer","Properties":{
                      "Name":"%s","Type":"network","IpAddressType":"%s",
                      "Subnets":[{"Ref":"SubnetA"},{"Ref":"SubnetB"}]%s
                    }}%s
                  },
                  "Outputs":{"Balancer":{"Value":{"Ref":"Balancer"}}}
                }
                """.formatted(stack.name(), ipAddressType, setting,
                fail ? CfnStackWaits.failingResourceAfter("Balancer") : "");
    }
}
