package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.rds.RdsResourceType;
import io.floci.aws.services.rds.RdsService;

import java.util.Locale;

/**
 * The ARN of the Aurora cluster a relational data source names, for the check of its role and for the statement alike.
 */
final class RelationalClusterArn {

    private RelationalClusterArn() {
    }

    /**
     * {@code identifier} itself when it is an ARN. RDS stores identifiers in lower case, so one in other letters names
     * the cluster in lower case, or the one an older build stored under exactly these letters.
     */
    static String of(RdsService rds, String identifier, String region, String accountId) {
        if (AwsArnUtils.looksLikeArn(identifier)) {
            return identifier;
        }
        String given = arn(identifier, region, accountId);
        return rds.holds(given) ? given : arn(identifier.toLowerCase(Locale.ROOT), region, accountId);
    }

    private static String arn(String identifier, String region, String accountId) {
        return AwsArnUtils.Arn.of("rds", region, accountId, RdsResourceType.DB_CLUSTER.resource(identifier)).toString();
    }
}
