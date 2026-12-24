package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.rds.RdsResourceType;
import io.floci.aws.services.rds.RdsService;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Reads the names a template gives resources of a service that stores names in lower case as the service stores them:
 * in lower case, or as written while the service holds a resource an older build stored under exactly that name, so its
 * stack goes on with it.
 */
final class StoredNames {

    private static final Map<String, List<RdsResourceType>> RDS = Map.of(
            "DBInstanceIdentifier", List.of(RdsResourceType.DB_INSTANCE),
            "SourceDBInstanceIdentifier", List.of(RdsResourceType.DB_INSTANCE),
            "DBClusterIdentifier", List.of(RdsResourceType.DB_CLUSTER),
            "SourceDBClusterIdentifier", List.of(RdsResourceType.DB_CLUSTER),
            "DBSnapshotIdentifier", List.of(RdsResourceType.DB_SNAPSHOT),
            "DBClusterSnapshotIdentifier", List.of(RdsResourceType.DB_CLUSTER_SNAPSHOT),
            // Of either kind, for AWS::RDS::DBCluster.
            "SnapshotIdentifier", List.of(RdsResourceType.DB_CLUSTER_SNAPSHOT, RdsResourceType.DB_SNAPSHOT),
            "DBParameterGroupName", List.of(RdsResourceType.DB_PARAMETER_GROUP),
            "DBInstanceParameterGroupName", List.of(RdsResourceType.DB_PARAMETER_GROUP),
            "DBClusterParameterGroupName", List.of(RdsResourceType.DB_CLUSTER_PARAMETER_GROUP));

    private StoredNames() {
    }

    /** {@code value} of the template's {@code property}, as RDS stores it when the property names such a resource. */
    static String rds(RdsService rds, String property, String value, CloudFormationTemplateEngine engine) {
        List<RdsResourceType> types = RDS.get(property);
        return types == null ? value : stored(value, "rds", types, rds::holds, engine);
    }

    /**
     * The name the template gives in {@code property} for the resource whose present name is {@code prior}: that one
     * while it is held and differs in letter case alone, so such a change replaces nothing.
     */
    static String kept(RdsService rds, String property, String name, String prior, CloudFormationTemplateEngine engine) {
        return prior != null && prior.equalsIgnoreCase(name) && prior.equals(rds(rds, property, prior, engine))
                ? prior : name;
    }

    static String elastiCache(ElastiCacheService elastiCache, ElastiCacheResourceType type, String name,
                              CloudFormationTemplateEngine engine) {
        return stored(name, "elasticache", List.of(type), arn -> elastiCache.storedResourceTags(arn).isPresent()
                || elastiCache.holdsMemberCluster(arn), engine);
    }

    private static String stored(String name, String service, List<? extends ArnResourcePrefix> types,
                                 Predicate<String> held, CloudFormationTemplateEngine engine) {
        if (name == null || AwsArnUtils.looksLikeArn(name)) {
            return name;
        }
        String lowerCase = name.toLowerCase(Locale.ROOT);
        return lowerCase.equals(name) || types.stream().anyMatch(type -> held.test(AwsArnUtils.Arn.of(service,
                engine.region(), engine.accountId(), type.resource(name)).toString())) ? name : lowerCase;
    }
}
