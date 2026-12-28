package io.floci.aws.services.rds.model;

import io.floci.aws.core.common.AwsException;

/**
 * How clients are to reach a DB cluster, as a request says with {@code EnableVPCNetworking} and
 * {@code EnableInternetAccessGateway}: null for the one it leaves out. "A DB cluster uses either VPC networking or the
 * internet access gateway. It can't use both at the same time, and it can't have both turned off" (Aurora user guide).
 */
public record DbClusterNetworking(Boolean vpcNetworking, Boolean internetAccessGateway) {

    private static final String GATEWAY_ENGINE = "aurora-postgresql";

    /**
     * Whether a new DB cluster of {@code engine} uses the gateway. What the request leaves out is VPC networking, or
     * with {@code WithExpressConfiguration} ({@code express}) the gateway.
     */
    public boolean gatewayAtCreate(String engine, boolean express) {
        return gatewayOr(express, engine);
    }

    /** Whether a restored DB cluster uses the gateway, if its engine has one. Without a flag it is in a VPC. */
    public boolean gatewayAtRestore() {
        return gatewayOr(false, GATEWAY_ENGINE);
    }

    /** Whether {@code cluster} uses the gateway after the request, which leaves as it is what it doesn't name. */
    public boolean gatewayAfter(DbCluster cluster) {
        return gatewayOr(cluster.usesInternetAccessGateway(), cluster.getEngineIdentifier());
    }

    private boolean gatewayOr(boolean otherwise, String engine) {
        boolean gateway = internetAccessGateway != null ? internetAccessGateway : otherwise;
        boolean vpc = vpcNetworking != null ? vpcNetworking : !otherwise;
        if (gateway == vpc) {
            throw new AwsException("InvalidParameterCombination", "A DB cluster uses either VPC networking or an "
                    + "internet access gateway. Set EnableVPCNetworking and EnableInternetAccessGateway to opposite "
                    + "values.", 400);
        }
        if (gateway) {
            requireGatewayEngine(engine);
        }
        return gateway;
    }

    public static void requireGatewayEngine(String engine) {
        if (!GATEWAY_ENGINE.equalsIgnoreCase(engine)) {
            throw new AwsException("InvalidParameterCombination", "An internet access gateway is available for "
                    + "Aurora PostgreSQL DB clusters only, not for engine " + engine + ".", 400);
        }
    }
}
