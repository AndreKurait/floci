package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterMove;
import io.floci.aws.services.rds.model.DbClusterNetworking;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;
import java.util.Map;

/** The checks of express configurations and of moves between networks that need more than the clusters of RDS. */
@ApplicationScoped
public class RdsExpressClusters {

    public static final String CREATE_CLUSTER = "rds:CreateDBCluster";
    public static final String CREATE_WRITER = "rds:CreateDBInstance";
    /** What a caller needs who starts a DB cluster on the gateway, asked for where {@link #GATEWAY_MEMBER} is true. */
    public static final String ENABLE_GATEWAY = "rds:EnableInternetAccessGateway";
    public static final String GATEWAY_MEMBER = "EnableInternetAccessGateway";

    private final RdsService rds;
    private final RdsFamilyIdentifiers identifiers;
    private final RdsIntegrationService integrations;
    private final ForwardedRequestAuthorizer access;
    private final RegionResolver regions;

    @Inject
    public RdsExpressClusters(RdsService rds, RdsFamilyIdentifiers identifiers, RdsIntegrationService integrations,
                              ForwardedRequestAuthorizer access, RegionResolver regions) {
        this.rds = rds;
        this.identifiers = identifiers;
        this.integrations = integrations;
        this.access = access;
        this.regions = regions;
    }

    /**
     * Refuses the express configuration of {@code request}, a {@code CreateDBCluster}, before anything of it is made,
     * when the identifier of its writer is taken or {@code caller} may not make what comes with the cluster. The user
     * guide has the caller need {@code rds:CreateDBInstance} for the writer and
     * {@code rds:EnableInternetAccessGateway}, also for a cluster in a VPC, which starts on the gateway.
     */
    public void requireCreatable(Caller caller, MultivaluedMap<String, String> request, String region) {
        String clusterId = request.getFirst("DBClusterIdentifier");
        requireFreeWriter(clusterId, region);
        String partition = regions.partitionForRegion(region);
        String accountId = regions.getAccountId();
        MultivaluedMap<String, String> onGateway = new MultivaluedHashMap<>(request);
        onGateway.putSingle(GATEWAY_MEMBER, "true");
        access.actionRefusal(caller, ENABLE_GATEWAY, CREATE_CLUSTER, SentRequest.form(onGateway), "", partition,
                region, accountId).ifPresent(RdsExpressClusters::refuse);
        MultivaluedMap<String, String> writer = new MultivaluedHashMap<>();
        writerRequest(clusterId, request.getFirst("Engine")).forEach(writer::putSingle);
        access.requestRefusal(caller, CREATE_WRITER, SentRequest.form(writer), partition, region, accountId)
                .ifPresent(RdsExpressClusters::refuse);
    }

    private static void refuse(String refusal) {
        throw new AwsException("AccessDenied", refusal, 403);
    }

    public void requireFreeWriter(String clusterId, String region) {
        identifiers.requireFreeInstance(RdsExpressConfiguration.writerIdentifier(clusterId), region);
    }

    /** The members of the {@link #CREATE_WRITER} that makes the writer of an express configuration. */
    public static Map<String, String> writerRequest(String clusterId, String engine) {
        return Map.of(
                "DBInstanceIdentifier", RdsExpressConfiguration.writerIdentifier(clusterId),
                "DBClusterIdentifier", clusterId,
                "DBInstanceClass", RdsExpressConfiguration.WRITER_CLASS,
                "Engine", engine);
    }

    /** As {@link RdsService#requireClusterMove}, and refuses to move a cluster with a zero-ETL integration. */
    public DbClusterMove requireMove(String region, String id, DbClusterNetworking networking,
                                     String dbSubnetGroupName, List<String> securityGroupIds, String networkType) {
        DbClusterMove move = rds.requireClusterMove(region, id, networking, dbSubnetGroupName, securityGroupIds,
                networkType);
        DbCluster cluster = rds.getDbCluster(id, region);
        if (move != null && integrations.hasIntegrationOf(cluster.getDbClusterArn())) {
            throw new AwsException("InvalidDBClusterStateFault", "DB cluster " + id
                    + " can't be moved: it has a zero-ETL integration.", 400);
        }
        return move;
    }
}
