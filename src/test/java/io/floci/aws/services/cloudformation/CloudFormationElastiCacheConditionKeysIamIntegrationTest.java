package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** What a policy says of the caches and users a caller makes and changes holds for those of its stacks. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationElastiCacheConditionKeysIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String DENIED = "is not authorized to perform: elasticache:";

    /** A cache that may be made names a subnet group there is none of, so that no server is started for it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ReplicationGroup | "StringEquals": {"elasticache:CacheNodeType": "cache.r5.large"} | "CacheNodeType": "cache.r5.large" | "CacheNodeType": "cache.t2.micro"
            ReplicationGroup | "NumericLessThanEquals": {"elasticache:NumNodeGroups": "2"} | "NumNodeGroups": 2 | "NodeGroupConfiguration": [{"ReplicaCount": 1}, {"ReplicaCount": 1}, {"ReplicaCount": 1}]
            ReplicationGroup | "Bool": {"elasticache:AtRestEncryptionEnabled": "true"} | "AtRestEncryptionEnabled": true | "Port": 6379
            ReplicationGroup | "Bool": {"elasticache:AuthTokenEnabled": "true"} | "TransitEncryptionEnabled": true, "AuthToken": "a-token-of-the-group" | "TransitEncryptionEnabled": true
            CacheCluster | "StringEquals": {"elasticache:EngineType": "redis"} | "NumCacheNodes": 1, "Engine": "redis" | "NumCacheNodes": 1, "Engine": "memcached"
            CacheCluster | "Bool": {"elasticache:MultiAZEnabled": "false"} | "NumCacheNodes": 1, "Engine": "memcached" | "Engine": "memcached", "NumCacheNodes": 2, "AZMode": "cross-az"
            """)
    void aStackMakesOnlyTheCachesItsCallerMay(String type, String condition, String allowed, String refused) {
        String template = resource("AWS::ElastiCache::" + type, ("ReplicationGroup".equals(type)
                ? "\"ReplicationGroupDescription\": \"a group\", \"ReplicationGroupId\": \"g-" + suffix + "\""
                : "\"CacheNodeType\": \"cache.t2.micro\", \"ClusterName\": \"c-" + suffix + "\"")
                + ", \"CacheSubnetGroupName\": \"none-" + suffix + "\", %s");
        Map<String, String> caller = caller(STACKS_ONLY, allow("elasticache:Delete*", "elasticache:Describe*"),
                on("arn:aws:elasticache:*:*:subnetgroup:*", ""), on("arn:aws:elasticache:*:*:parametergroup:*", ""),
                on("arn:aws:elasticache:*:*:cluster:*", condition),
                on("arn:aws:elasticache:*:*:replicationgroup:*", condition));

        deploy("CreateStack", caller, template.replace("%s", refused), "ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(DENIED + "Create" + type));
        deleteStack(root);
        deploy("CreateStack", caller, template.replace("%s", allowed), "ROLLBACK_COMPLETE");
        assertThat(reason(), containsString("Cache subnet group none-" + suffix + " not found"));
    }

    /** A group the template gives no name is made only by a caller who may make one, not by one with its subnets. */
    @Test
    void aGroupTheTemplateGivesNoNameIsMadeOnlyByACallerWhoMayMakeOne() {
        String template = resource("AWS::ElastiCache::ReplicationGroup",
                "\"ReplicationGroupDescription\": \"a group\", \"CacheNodeType\": \"cache.t2.micro\", "
                        + "\"CacheSubnetGroupName\": \"none-" + suffix + "\"");
        String subnetGroups = on("arn:aws:elasticache:*:*:subnetgroup:*", "");

        deploy("CreateStack", caller(STACKS_ONLY, subnetGroups), template, "ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(DENIED + "CreateReplicationGroup"));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, subnetGroups, on("arn:aws:elasticache:*:*:replicationgroup:*", "")),
                template, "ROLLBACK_COMPLETE");
        assertThat(reason(), containsString("Cache subnet group none-" + suffix + " not found"));
    }

    @Test
    void aStackMakesAndChangesOnlyTheUsersItsCallerMay() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("elasticache:Delete*", "elasticache:Describe*"),
                on("*", "\"StringEquals\": {\"elasticache:UserAuthenticationMode\": \"iam\"}"));
        String password = "\"Type\": \"password\", \"Passwords\": [\"example-password-0123456789\"]";

        deploy("CreateStack", caller, user("on ~* +@read", password), "ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(DENIED + "CreateUser"));
        deleteStack(root);
        deploy("CreateStack", caller, user("on ~* +@read", "\"Type\": \"iam\""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, user("on ~* +@all", "\"Type\": \"iam\""), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller, user("on ~* +@all", password), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(DENIED + "ModifyUser"));
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private String user(String access, String mode) {
        return resource("AWS::ElastiCache::User", "\"UserId\": \"u-" + suffix + "\", \"UserName\": \"u-" + suffix
                + "\", \"Engine\": \"redis\", \"AccessString\": \"" + access + "\", \"AuthenticationMode\": {" + mode
                + "}");
    }

    private static String on(String resource, String condition) {
        return "{\"Effect\": \"Allow\", \"Action\": \"elasticache:*\", \"Resource\": \"" + resource + "\""
                + (condition.isEmpty() ? "" : ", \"Condition\": {" + condition + "}") + "}";
    }
}
