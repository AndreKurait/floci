package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.VpnGateway;

import java.util.List;
import java.util.Map;

/**
 * Associates route tables with the internet and virtual private gateways of their VPC. The table is kept with the
 * gateway; it doesn't route what enters the VPC through it.
 */
public final class Ec2GatewayRouteTables {

    private final Ec2Service ec2;
    private final Ec2VpnGatewayService vpnGateways;

    public Ec2GatewayRouteTables(Ec2Service ec2, Ec2VpnGatewayService vpnGateways) {
        this.ec2 = ec2;
        this.vpnGateways = vpnGateways;
    }

    /** With {@code dryRun} the table and the gateway have to be of one VPC, and nothing is associated. */
    public RouteTableAssociation associate(String region, String routeTableId, String gatewayId, boolean dryRun) {
        return ec2.supplyWithSubnetReferencesHeld(region, () -> ec2.associateGatewayRouteTable(region, routeTableId,
                gatewayId, vpcsOf(region, gatewayId), dryRun));
    }

    /** The VPC the gateway is attached to, if any. */
    private List<String> vpcsOf(String region, String gatewayId) {
        if (gatewayId.startsWith("vgw-")) {
            return vpnGateways.describe(region, List.of(gatewayId)).stream().map(VpnGateway::vpcId)
                    .filter(vpcId -> vpcId != null).toList();
        }
        if (!gatewayId.startsWith("igw-")) {
            throw new AwsException("InvalidParameterValue", "The gateway ID '" + gatewayId + "' is not the ID of an "
                    + "internet gateway or a virtual private gateway", 400);
        }
        return ec2.describeInternetGateways(region, List.of(gatewayId), Map.of()).stream()
                .map(InternetGateway::getAttachments).flatMap(List::stream)
                .map(InternetGatewayAttachment::getVpcId).toList();
    }
}
