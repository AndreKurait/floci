package io.floci.aws.services.elbv2;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetDescription;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.CfnStackWaits.failedResourceReason;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** RegisterTargets and a stack's Targets take the addresses and instances AWS's evaluation suite records as taken. */
@QuarkusTest
class ElbV2RegisterTargetsIntegrationTest {

    private static final String PUBLIC_ADDRESS = "The IP address '203.0.113.10' is not allowed, as it must be an "
            + "address from a VPC subnet, RFC1918, or RFC6598";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("register-targets");

    @Test
    void aRequestWithAPublicAddressRegistersNoneOfItsTargets() {
        String group = output(stack.create(template("ip", "10.0.0.10")), "TgArn");

        assertAwsError("ValidationError", 400, PUBLIC_ADDRESS, () -> elb().registerTargets(request -> request
                .targetGroupArn(group).targets(target -> target.id("10.0.0.11"), target -> target.id("203.0.113.10"))));
        for (String id : List.of("i-0123456789abcdef0", "10.0.0.256")) {
            assertAwsError("ValidationError", 400, "The IP address '" + id + "' is not a valid IPv4 address",
                    () -> register(group, id));
        }
        assertEquals(List.of("10.0.0.10"), registered(group));

        stack.update(template("ip", "203.0.113.10"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failedResourceReason(stack.name()), containsString(PUBLIC_ADDRESS));
        assertEquals(List.of("10.0.0.10"), registered(group));
    }

    /** A VPC may have public addresses of its own, and its subnets' are taken. */
    @Test
    void anAddressOfTheVpcsOwnSubnetIsTakenThoughItIsPublic() {
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        String vpc = ec2.createVpc(request -> request.cidrBlock("203.0.113.0/24")).vpc().vpcId();
        Subnet subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("203.0.113.0/28")).subnet();
        String group = elb().createTargetGroup(request -> request.name("own-" + vpc.substring(vpc.length() - 12))
                .protocol("HTTP").port(80).vpcId(vpc).targetType("ip")).targetGroups().getFirst().targetGroupArn();
        try {
            elb().registerTargets(request -> request.targetGroupArn(group)
                    .targets(target -> target.id("203.0.113.10")));
            assertEquals(List.of("203.0.113.10"), registered(group));
            assertAwsError("ValidationError", 400, () -> elb().registerTargets(request -> request.targetGroupArn(group)
                    .targets(target -> target.id("203.0.113.100"))));
        } finally {
            elb().deleteTargetGroup(request -> request.targetGroupArn(group));
            ec2.deleteSubnet(request -> request.subnetId(subnet.subnetId()));
            ec2.deleteVpc(request -> request.vpcId(vpc));
        }
    }

    /** An IPv6 target may be anywhere in the VPC's block, or in that of a VPC an active peering connection joins. */
    @Test
    void anIpv6TargetIsInTheVpcsBlockOrInAPeeredVpcs() {
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        Vpc vpc = ipv6Vpc(ec2, "10.176.0.0/16");
        Vpc peer = ipv6Vpc(ec2, "10.177.0.0/16");
        String inVpc = addressIn(vpc);
        String inPeer = addressIn(peer);
        String peering = ec2.createVpcPeeringConnection(request -> request.vpcId(vpc.vpcId()).peerVpcId(peer.vpcId()))
                .vpcPeeringConnection().vpcPeeringConnectionId();
        String group = elb().createTargetGroup(request -> request.name("v6-" + vpc.vpcId().substring(9))
                .protocol("HTTP").port(80).vpcId(vpc.vpcId()).targetType("ip").ipAddressType("ipv6"))
                .targetGroups().getFirst().targetGroupArn();
        try {
            assertAwsError("ValidationError", 400, () -> register(group, inVpc, inPeer));
            assertEquals(List.of(), registered(group));

            ec2.acceptVpcPeeringConnection(request -> request.vpcPeeringConnectionId(peering));
            register(group, inVpc, inPeer);
            assertEquals(Set.of(inVpc, inPeer), Set.copyOf(registered(group)));
            assertAwsError("ValidationError", 400, () -> register(group, "2001:db8:ffff::1"));
        } finally {
            elb().deleteTargetGroup(request -> request.targetGroupArn(group));
            ec2.deleteVpcPeeringConnection(request -> request.vpcPeeringConnectionId(peering));
            ec2.deleteVpc(request -> request.vpcId(vpc.vpcId()));
            ec2.deleteVpc(request -> request.vpcId(peer.vpcId()));
        }
    }

    private static Vpc ipv6Vpc(Ec2Client ec2, String block) {
        String id = ec2.createVpc(request -> request.cidrBlock(block).amazonProvidedIpv6CidrBlock(true)).vpc().vpcId();
        return ec2.describeVpcs(request -> request.vpcIds(id)).vpcs().getFirst();
    }

    private static String addressIn(Vpc vpc) {
        return vpc.ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock().replaceFirst("::/\\d+$", "::5");
    }

    private void register(String group, String... ids) {
        elb().registerTargets(request -> request.targetGroupArn(group).targets(
                Stream.of(ids).map(id -> TargetDescription.builder().id(id).build()).toList()));
    }

    @Test
    void aGroupOfInstancesTakesNoAddressAndNoInstanceThatIsNotThere() {
        String group = output(stack.create(template("instance")), "TgArn");
        assertAwsError("ValidationError", 400, "Instance ID '10.152.1.77' is not valid", () -> elb().registerTargets(
                request -> request.targetGroupArn(group).targets(target -> target.id("10.152.1.77"))));
        assertAwsError("ValidationError", 400, "The following targets are not valid instances: 'i-0123456789abcdef0'",
                () -> elb().registerTargets(request -> request.targetGroupArn(group)
                        .targets(target -> target.id("i-0123456789abcdef0"))));
        assertEquals(List.of(), registered(group));
    }

    @Test
    void aGroupOfLoadBalancersTakesTheArnOfAnApplicationLoadBalancerAlone() {
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        List<Subnet> subnets = ec2.describeSubnets(request -> request.filters(filter -> filter.name("default-for-az")
                .values("true"))).subnets();
        String name = "tg-alb-" + Long.toString(System.nanoTime(), 36);
        String balancer = elb().createLoadBalancer(request -> request.name(name).subnets(subnets.get(0).subnetId(),
                subnets.get(1).subnetId())).loadBalancers().getFirst().loadBalancerArn();
        String group = elb().createTargetGroup(request -> request.name(name).protocol("TCP").port(80)
                .vpcId(subnets.getFirst().vpcId()).targetType("alb")).targetGroups().getFirst().targetGroupArn();
        try {
            for (String id : List.of("203.0.113.10", "example.com", "::ffff:169.254.169.254", balancer + "0")) {
                assertAwsError("ValidationError", 400, () -> register(group, id));
            }
            assertEquals(List.of(), registered(group));
            register(group, balancer);
            assertEquals(List.of(balancer), registered(group));
        } finally {
            elb().deleteTargetGroup(request -> request.targetGroupArn(group));
            elb().deleteLoadBalancer(request -> request.loadBalancerArn(balancer));
        }
    }

    @Test
    void aTargetGroupOfATypeAwsDoesNotHaveIsNotMade() {
        for (String type : List.of("container", "")) {
            assertAwsError("ValidationError", 400, "1 validation error detected: Value '" + type + "' at 'targetType' "
                    + "failed to satisfy constraint: Member must satisfy enum value set: [lambda, ip, instance, alb]",
                    () -> elb().createTargetGroup(request -> request.name("no-type").protocol("HTTP").port(80)
                            .targetType(type)));
        }
        stack.create(template("IP"), "ROLLBACK_COMPLETE");
        assertThat(failedResourceReason(stack.name()), containsString("Value 'IP' at 'targetType'"));
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private List<String> registered(String group) {
        return elb().describeTargetHealth(request -> request.targetGroupArn(group)).targetHealthDescriptions().stream()
                .map(description -> description.target().id()).toList();
    }

    private static String template(String type, String... targets) {
        String declared = String.join(", ", List.of(targets).stream().map(id -> "{\"Id\": \"" + id + "\"}").toList());
        return """
                {"Resources": {"Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {
                  "TargetType": "%s", "Protocol": "HTTP", "Port": 80, "VpcId": "vpc-0a1b2c3d4e5f60718",
                  "Targets": [%s]}}},
                 "Outputs": {"TgArn": {"Value": {"Ref": "Tg"}}}}
                """.formatted(type, declared);
    }
}
