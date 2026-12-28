package io.floci.aws.services.rds.model;

import java.util.List;

/**
 * Where a ModifyDBCluster request moves a DB cluster: to the internet access gateway, with nothing else, or into the
 * VPC of {@code subnetGroup} with the security groups and the network type it has there.
 */
public record DbClusterMove(DbSubnetGroup subnetGroup, List<String> vpcSecurityGroupIds, String networkType) {

    public static final DbClusterMove TO_GATEWAY = new DbClusterMove(null, List.of(), null);

    public boolean toGateway() {
        return subnetGroup == null;
    }
}
