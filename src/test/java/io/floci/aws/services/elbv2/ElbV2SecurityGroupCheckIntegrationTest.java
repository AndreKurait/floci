package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The security groups a load balancer may be given. AWS's answers are recorded for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2__elbv2__opensearch/check_vpc_domain_and_internal_alb_with_a_security_group_from_another_vpc_rejected.py">
 * CreateLoadBalancer with a group of another VPC</a>, SetSecurityGroups with
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_set_security_groups_invalid_sg_fails.py">
 * an unknown group</a> and with
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_network_config_error_semantics.py">
 * an id of another form</a>, of which only the code is.
 */
@QuarkusTest
class ElbV2SecurityGroupCheckIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String INVALID = "InvalidConfigurationRequest";
    private static final List<String> SUBNETS = List.of(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT),
            Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT));
    private static final String OWN = Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "groups-" + UUID.randomUUID().toString().substring(0, 8);

    private final ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
            ACCOUNT, Region.US_EAST_1);

    @AfterEach
    void close() {
        elb.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"application", "network"})
    void aGroupThatIsNotThereOrNotInTheVpcIsRefusedAndNothingChanges(String type) {
        String malformed = "sg-0000000000000000";
        List<String> unusable = List.of("sg-0123456789abcdef0", "sg-01234567",
                group(ACCOUNT, Region.US_EAST_1, vpc("10.97.0.0/16")),
                group("111122223333", Region.US_EAST_1, null), group(ACCOUNT, Region.US_WEST_2, null));
        for (String group : unusable) {
            refused(INVALID, "One or more security groups are invalid", () -> create(type, SUBNETS, OWN, group));
        }
        refused("InvalidSecurityGroup", "The security-group ID '" + malformed + "' is malformed",
                () -> create(type, SUBNETS, OWN, malformed));
        assertThrows(LoadBalancerNotFoundException.class,
                () -> elb.describeLoadBalancers(request -> request.names(name)));

        String arn = create(type, SUBNETS, OWN).loadBalancerArn();
        for (String group : unusable) {
            refused(INVALID, "One or more security groups are invalid",
                    () -> elb.setSecurityGroups(request -> request.loadBalancerArn(arn).securityGroups(OWN, group)));
        }
        refused("InvalidSecurityGroup", "The security-group ID '" + malformed + "' is malformed",
                () -> elb.setSecurityGroups(request -> request.loadBalancerArn(arn).securityGroups(malformed)));
        assertEquals(List.of(OWN), elb.describeLoadBalancers(request -> request.loadBalancerArns(arn))
                .loadBalancers().getFirst().securityGroups());
    }

    /**
     * A group can be <a href="https://docs.aws.amazon.com/vpc/latest/userguide/security-group-assoc.html">associated
     * with another VPC</a>, whose Application and Network Load Balancers may have it then.
     */
    @Test
    void aGroupAssociatedWithTheVpcIsTaken() {
        String vpc = vpc("10.98.0.0/16");
        String subnet = ec2(ACCOUNT, Region.US_EAST_1, client -> client.createSubnet(request -> request.vpcId(vpc)
                .cidrBlock("10.98.1.0/24")).subnet().subnetId());
        cleanup.register(() -> ec2(ACCOUNT, Region.US_EAST_1,
                client -> client.deleteSubnet(request -> request.subnetId(subnet))));
        String group = group(ACCOUNT, Region.US_EAST_1, null);
        refused(INVALID, "One or more security groups are invalid", () -> create("network", List.of(subnet), group));

        ec2(ACCOUNT, Region.US_EAST_1,
                client -> client.associateSecurityGroupVpc(request -> request.groupId(group).vpcId(vpc)));
        cleanup.register(() -> ec2(ACCOUNT, Region.US_EAST_1,
                client -> client.disassociateSecurityGroupVpc(request -> request.groupId(group).vpcId(vpc))));

        LoadBalancer balancer = create("network", List.of(subnet), group);
        assertEquals(List.of(group), balancer.securityGroups());
        assertEquals(List.of(group), elb.setSecurityGroups(request -> request
                .loadBalancerArn(balancer.loadBalancerArn()).securityGroups(group)).securityGroupIds());
    }

    private static void refused(String code, String message, Executable request) {
        ElasticLoadBalancingV2Exception refusal = assertThrows(ElasticLoadBalancingV2Exception.class, request);
        assertEquals(code, refusal.awsErrorDetails().errorCode());
        assertEquals(message, refusal.awsErrorDetails().errorMessage());
        assertEquals(400, refusal.statusCode());
    }

    private LoadBalancer create(String type, List<String> subnets, String... groups) {
        LoadBalancer created = elb.createLoadBalancer(request -> request.name(name).type(type)
                .scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnets).securityGroups(groups))
                .loadBalancers().getFirst();
        cleanup.register(() -> {
            try (ElasticLoadBalancingV2Client client = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                    ACCOUNT, Region.US_EAST_1)) {
                client.deleteLoadBalancer(request -> request.loadBalancerArn(created.loadBalancerArn()));
            }
        });
        return created;
    }

    private String vpc(String cidr) {
        String vpc = ec2(ACCOUNT, Region.US_EAST_1,
                client -> client.createVpc(request -> request.cidrBlock(cidr)).vpc().vpcId());
        cleanup.register(() -> ec2(ACCOUNT, Region.US_EAST_1,
                client -> client.deleteVpc(request -> request.vpcId(vpc))));
        return vpc;
    }

    /** A group of the VPC, or of the default one for none. */
    private String group(String account, Region region, String vpc) {
        String group = ec2(account, region, client -> client.createSecurityGroup(
                request -> request.groupName(name + "-" + vpc).description("load balancer").vpcId(vpc)).groupId());
        cleanup.register(() -> ec2(account, region,
                client -> client.deleteSecurityGroup(request -> request.groupId(group))));
        return group;
    }

    private static <T> T ec2(String account, Region region, Function<Ec2Client, T> call) {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), account, region)) {
            return call.apply(client);
        }
    }
}
