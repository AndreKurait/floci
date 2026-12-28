package io.floci.aws.services.elasticache;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The example policies of the ElastiCache guide's page on condition keys decide what a caller creates and changes. A
 * request they let through names a subnet group, a user group or a replication group there is none of, so it makes
 * nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElastiCacheConditionKeysIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    /** What the guide's policies allow beside the statement with the condition. */
    private static final String GROUPS = """
            {"Effect": "Allow", "Action": "elasticache:*", "Resource": [
              "arn:aws:elasticache:*:*:parametergroup:*", "arn:aws:elasticache:*:*:subnetgroup:*",
              "arn:aws:elasticache:*:*:usergroup:*"]},""";
    private static final String CACHES = """
            {"Effect": "%s", "Action": "elasticache:*", "Resource": ["arn:aws:elasticache:*:*:cluster:*",
              "arn:aws:elasticache:*:*:replicationgroup:*", "arn:aws:elasticache:*:*:serverlesscache:*",
              "arn:aws:elasticache:*:*:user:*"]%s}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "StringEquals": {"elasticache:CacheNodeType": ["cache.t2.micro", "cache.t2.medium"]} | CreateReplicationGroup | CacheNodeType=cache.t2.micro | CacheNodeType=cache.r5.large
            "StringEquals": {"elasticache:CacheNodeType": ["cache.t2.micro", "cache.t2.medium"]} | CreateCacheCluster | CacheNodeType=cache.t2.medium | Port=6379
            "StringEquals": {"elasticache:CacheNodeType": ["cache.t2.micro", "cache.t2.medium"]} | ModifyReplicationGroup | CacheNodeType=cache.t2.medium | CacheNodeType=cache.r5.large
            "NumericLessThanEquals": {"elasticache:NumNodeGroups": "2"} | CreateReplicationGroup | NumNodeGroups=2 | NumNodeGroups=3
            "NumericLessThanEquals": {"elasticache:NumNodeGroups": "2"} | CreateReplicationGroup | NodeGroupConfiguration.NodeGroupConfiguration.1.ReplicaCount=1&NodeGroupConfiguration.NodeGroupConfiguration.2.ReplicaCount=1 | NodeGroupConfiguration.NodeGroupConfiguration.1.ReplicaCount=1&NodeGroupConfiguration.NodeGroupConfiguration.2.ReplicaCount=1&NodeGroupConfiguration.NodeGroupConfiguration.3.ReplicaCount=1
            "NumericLessThanEquals": {"elasticache:NumNodeGroups": "2"} | ModifyReplicationGroupShardConfiguration | NodeGroupCount=2 | NodeGroupCount=3
            "NumericGreaterThanEquals": {"elasticache:ReplicasPerNodeGroup": "1"}, "NumericLessThanEquals": {"elasticache:ReplicasPerNodeGroup": "3"} | CreateReplicationGroup | ReplicasPerNodeGroup=3 | ReplicasPerNodeGroup=4
            "NumericLessThanEquals": {"elasticache:ReplicasPerNodeGroup": "3"} | CreateReplicationGroup | NodeGroupConfiguration.NodeGroupConfiguration.1.ReplicaCount=3 | NodeGroupConfiguration.NodeGroupConfiguration.1.ReplicaCount=3&NodeGroupConfiguration.NodeGroupConfiguration.2.ReplicaCount=4
            "NumericLessThanEquals": {"elasticache:ReplicasPerNodeGroup": "3"} | IncreaseReplicaCount | NewReplicaCount=3&ApplyImmediately=true | NewReplicaCount=4&ApplyImmediately=true
            "NumericLessThanEquals": {"elasticache:ReplicasPerNodeGroup": "3"} | IncreaseReplicaCount | ReplicaConfiguration.ConfigureShard.1.NewReplicaCount=3 | ReplicaConfiguration.ConfigureShard.1.NewReplicaCount=3&ReplicaConfiguration.ConfigureShard.2.NewReplicaCount=4
            "StringEquals": {"elasticache:EngineVersion": "7.1"} | CreateReplicationGroup | EngineVersion=7.1 | EngineVersion=6.2
            "StringEquals": {"elasticache:EngineVersion": "8"} | CreateServerlessCache | Engine=valkey&MajorEngineVersion=8 | Engine=valkey&MajorEngineVersion=7
            "StringEquals": {"elasticache:EngineType": "redis"} | CreateReplicationGroup | Port=6379 | Engine=valkey
            "StringEquals": {"elasticache:EngineType": "redis"} | CreateCacheCluster | Engine=redis | Engine=memcached
            "Bool": {"elasticache:AtRestEncryptionEnabled": "true"} | CreateReplicationGroup | AtRestEncryptionEnabled=true | Port=6379
            "Bool": {"elasticache:AtRestEncryptionEnabled": "true"} | CreateReplicationGroup | AtRestEncryptionEnabled=True | AtRestEncryptionEnabled=false
            "Bool": {"elasticache:TransitEncryptionEnabled": "false"} | CreateReplicationGroup | Port=6379 | TransitEncryptionEnabled=true
            "Bool": {"elasticache:TransitEncryptionEnabled": "false"} | CreateReplicationGroup | TransitEncryptionEnabled=false | TransitEncryptionMode=required
            "Bool": {"elasticache:TransitEncryptionEnabled": "true"} | CreateReplicationGroup | TransitEncryptionEnabled=true&TransitEncryptionMode=required | TransitEncryptionEnabled=true&TransitEncryptionMode=preferred
            "BoolIfExists": {"elasticache:TransitEncryptionEnabled": "true"} | ModifyReplicationGroup | TransitEncryptionMode=required | TransitEncryptionMode=preferred
            "BoolIfExists": {"elasticache:TransitEncryptionEnabled": "true"} | ModifyReplicationGroup | SnapshotRetentionLimit=1 | TransitEncryptionEnabled=false
            "Bool": {"elasticache:AutomaticFailoverEnabled": "true"} | CreateReplicationGroup | AutomaticFailoverEnabled=true | AutomaticFailoverEnabled=false
            "Bool": {"elasticache:ClusterModeEnabled": "true"} | CreateReplicationGroup | NumNodeGroups=2 | NumNodeGroups=1
            "Bool": {"elasticache:ClusterModeEnabled": "true"} | CreateReplicationGroup | ClusterMode=enabled&NumNodeGroups=1 | ClusterMode=compatible&NumNodeGroups=2
            "Bool": {"elasticache:AuthTokenEnabled": "true"} | CreateReplicationGroup | TransitEncryptionEnabled=true&AuthToken=a-token-of-the-group | TransitEncryptionEnabled=true&AuthToken=
            "NumericGreaterThanEquals": {"elasticache:SnapshotRetentionLimit": "30"} | CreateServerlessCache | Engine=valkey&SnapshotRetentionLimit=30 | Engine=valkey&SnapshotRetentionLimit=5
            "StringEquals": {"elasticache:KmsKeyId": "my-key"} | CreateServerlessCache | Engine=valkey&KmsKeyId=my-key | Engine=valkey&KmsKeyId=another
            "StringEquals": {"elasticache:CacheParameterGroupName": "my-org-param-group"} | CreateCacheCluster | CacheParameterGroupName=my-org-param-group | CacheParameterGroupName=default.redis7
            "NumericLessThanEquals": {"elasticache:MaximumDataStorage": "30"}, "StringEquals": {"elasticache:DataStorageUnit": "GB"} | CreateServerlessCache | Engine=valkey&CacheUsageLimits.DataStorage.Maximum=30&CacheUsageLimits.DataStorage.Unit=GB | Engine=valkey&CacheUsageLimits.DataStorage.Maximum=31&CacheUsageLimits.DataStorage.Unit=GB
            "NumericLessThanEquals": {"elasticache:MaximumECPUPerSecond": "100000"} | ModifyServerlessCache | CacheUsageLimits.ECPUPerSecond.Maximum=100000 | CacheUsageLimits.ECPUPerSecond.Maximum=100001
            "StringEquals": {"elasticache:UserAuthenticationMode": "iam"} | ModifyUser | AuthenticationMode.Type=iam | AuthenticationMode.Type=no-password-required
            "StringEquals": {"elasticache:Durability": "sync"} | ModifyReplicationGroup | Durability=sync | Durability=async
            """)
    void anAllowWithAConditionHoldsForWhatTheRequestSays(String condition, String action, String allowed,
                                                         String refused) {
        String caller = caller(GROUPS + CACHES.formatted("Allow", ", \"Condition\": {" + condition + "}"));
        assertAllowed(action, caller, allowed);
        assertRefused(action, caller, refused);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "Bool": {"elasticache:MultiAZEnabled": "false"} | CreateReplicationGroup | MultiAZEnabled=true | Port=6379
            "Bool": {"elasticache:MultiAZEnabled": "false"} | CreateReplicationGroup | MultiAZEnabled=true | PreferredCacheClusterAZs.AvailabilityZone.1=us-east-1a
            "Bool": {"elasticache:MultiAZEnabled": "false"} | CreateCacheCluster | AZMode=cross-az | AZMode=single-az
            "Bool": {"elasticache:MultiAZEnabled": "false"} | CreateCacheCluster | PreferredAvailabilityZones.PreferredAvailabilityZone.1=us-east-1a&PreferredAvailabilityZones.PreferredAvailabilityZone.2=us-east-1b | PreferredAvailabilityZones.PreferredAvailabilityZone.1=us-east-1a&PreferredAvailabilityZones.PreferredAvailabilityZone.2=us-east-1a
            "Bool": {"elasticache:TransitEncryptionEnabled": "false"} | CreateReplicationGroup | TransitEncryptionEnabled=true | TransitEncryptionEnabled=yes
            "Bool": {"elasticache:AtRestEncryptionEnabled": "false"} | IncreaseReplicaCount | - | NewReplicaCount=1&ApplyImmediately=true
            "StringEqualsIgnoreCase": {"elasticache:ConnectionType": "public"} | CreateServerlessCache | Engine=valkey | Engine=valkey&ConnectionType=PUBLIC
            """)
    void aDenyWithAConditionHoldsForWhatTheRequestSays(String condition, String action, String allowed,
                                                       String refused) {
        String caller = caller(GROUPS + CACHES.formatted("Allow", "") + ","
                + CACHES.formatted("Deny", ", \"Condition\": {" + condition + "}"));
        if (!"-".equals(allowed)) {
            assertAllowed(action, caller, allowed);
        }
        assertRefused(action, caller, refused);
    }

    private void assertAllowed(String action, String caller, String parameters) {
        Response response = send(action, caller, parameters);
        assertThat(response.asString(), not(containsString("AccessDenied")));
        assertEquals(4, response.statusCode() / 100, response.asString());
    }

    private void assertRefused(String action, String caller, String parameters) {
        Response response = send(action, caller, parameters);
        assertEquals(403, response.statusCode(), response.asString());
        assertThat(response.asString(), containsString("not authorized to perform: elasticache:" + action));
    }

    private Response send(String action, String caller, String parameters) {
        String id = "none-" + suffix();
        RequestSpecification request = given().port(endpoint.getPort()).header("Authorization", caller)
                .formParam("Action", action).formParam("Version", "2015-02-02");
        switch (action) {
            case "CreateReplicationGroup" -> request.formParam("ReplicationGroupId", id)
                    .formParam("ReplicationGroupDescription", "a group").formParam("CacheSubnetGroupName", id);
            case "CreateCacheCluster" -> request.formParam("CacheClusterId", id).formParam("CacheSubnetGroupName", id);
            case "CreateServerlessCache" -> request.formParam("ServerlessCacheName", id)
                    .formParam("UserGroupId", id);
            case "ModifyServerlessCache" -> request.formParam("ServerlessCacheName", id);
            case "ModifyUser" -> request.formParam("UserId", id);
            default -> request.formParam("ReplicationGroupId", id);
        }
        if ("CreateCacheCluster".equals(action) && !parameters.contains("Engine=")) {
            request.formParam("Engine", "redis");
        }
        for (String parameter : parameters.split("&")) {
            String[] sides = parameter.split("=", 2);
            request.formParam(sides[0], sides[1]);
        }
        return request.when().post("/");
    }

    private String caller(String statements) {
        String iam = auth(ACCOUNT, REGION, "iam");
        String name = "conditions-" + suffix();
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "conditions", policyOf(statements));
        return auth(key, REGION, "elasticache");
    }
}
