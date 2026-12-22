package io.floci.aws.services.ecs;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.RouteTable;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link EcsInternalNetworkTaskRoleDockerNightlyIntegrationTest} in a VPC with a NAT gateway and native VPC routing, as
 * a fleet's private subnets have: the task's namespace is also attached to the VPC's network and Floci's
 * public-API helper exists, and the task still reads its role credentials from 169.254.170.2 over the internal Docker
 * network.
 */
// Selected on its own for a nightly run on this commit.
@QuarkusTest
@TestProfile(EcsInternalNetworkNatTaskRoleDockerNightlyIntegrationTest.NatProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsInternalNetworkNatTaskRoleDockerNightlyIntegrationTest
        extends EcsInternalNetworkTaskRoleDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    /** The internal profile with native VPC routing, which is what makes a NAT gateway a routed one. */
    public static final class NatProfile extends InternalProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.docker.resource-namespace", "ecs-internal-nat-task-role-it");
            overrides.put("floci.services.ec2.mock", "false");
            overrides.put("floci.services.ec2.vpc-networks.enabled", "true");
            overrides.put("floci.services.ec2.vpc-networks.isolate-address-spaces", "true");
            overrides.put("floci.services.ec2.aws-faithful-private-ip", "true");
            overrides.put("floci.network.vpc-routing.enabled", "true");
            overrides.put("floci.network.vpc-routing.public-aws-api", "true");
            return overrides;
        }
    }

    /** The task's subnet routes its default traffic through a NAT gateway in the zone's other, public subnet. */
    @Override
    void prepareVpc(String vpcId) {
        Ec2Service ec2 = ec2();
        String publicSubnet = Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT);
        String allocationId = ec2.allocateAddress(REGION).getAllocationId();
        NatGateway nat = ec2.createNatGateway(REGION, publicSubnet, allocationId, "public", List.of());
        RouteTable privateRoutes = ec2.createRouteTable(REGION, vpcId);
        ec2.createRoute(REGION, privateRoutes.getRouteTableId(), "0.0.0.0/0", null, null, null,
                nat.getNatGatewayId(), null, null);
        ec2.associateRouteTable(REGION, privateRoutes.getRouteTableId(),
                Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT));
    }
}
