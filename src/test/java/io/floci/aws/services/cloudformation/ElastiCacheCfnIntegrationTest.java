package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.CacheCluster;
import software.amazon.awssdk.services.elasticache.model.CacheClusterNotFoundException;
import software.amazon.awssdk.services.elasticache.model.CacheParameterGroupNotFoundException;
import software.amazon.awssdk.services.elasticache.model.CacheSubnetGroupNotFoundException;
import software.amazon.awssdk.services.elasticache.model.ElastiCacheException;
import software.amazon.awssdk.services.elasticache.model.Endpoint;
import software.amazon.awssdk.services.elasticache.model.LogDeliveryConfiguration;
import software.amazon.awssdk.services.elasticache.model.Parameter;
import software.amazon.awssdk.services.elasticache.model.ReplicationGroup;
import software.amazon.awssdk.services.elasticache.model.ReplicationGroupNotFoundException;
import software.amazon.awssdk.services.elasticache.model.Snapshot;
import software.amazon.awssdk.services.elasticache.model.Tag;
import software.amazon.awssdk.services.elasticache.model.UserGroupNotFoundException;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provisions the ElastiCache resource types through CloudFormation and checks them against the
 * ElastiCache API. Output values are asserted, not only the stack status: an unmapped type is
 * stubbed as CREATE_COMPLETE, and its Fn::GetAtt resolves to the literal "LogicalId.Attr".
 */
@QuarkusTest
class ElastiCacheCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260903/us-east-1/cloudformation/aws4_request";
    private static final String METADATA_STACK = "elasticache-cfn-metadata-it";
    private static final String DATA_STACK = "elasticache-cfn-data-it";
    /**
     * Creating or deleting a cache cluster or replication group starts or stops its containers
     * and proxies inside the stack's own operation, so a busy host can take longer than the ten
     * seconds of a stack of metadata. The wait ends at the status, so a quick host waits no longer.
     */
    private static final Duration STACK_WAIT = Duration.ofSeconds(60);

    private static final String METADATA_TEMPLATE = """
        {
          "Resources": {
            "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.71.0.0/16"}},
            "Subnet": {"Type": "AWS::EC2::Subnet",
                       "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.71.0.0/24"}},
            "SubnetGroup": {"Type": "AWS::ElastiCache::SubnetGroup",
                            "Properties": {"CacheSubnetGroupName": "cfn-it-sng", "Description": "example",
                                           "SubnetIds": [{"Ref": "Subnet"}]}},
            "DefaultUser": {"Type": "AWS::ElastiCache::User",
                            "Properties": {"UserId": "cfn-it-default", "UserName": "default", "Engine": "redis",
                                           "AccessString": "off -@all", "NoPasswordRequired": true}},
            "AppUser": {"Type": "AWS::ElastiCache::User",
                        "Properties": {"UserId": "cfn-it-app", "UserName": "cfn-it-app", "Engine": "redis",
                                       "AccessString": "on ~* +@all",
                                       "AuthenticationMode": {"Type": "password",
                                                              "Passwords": ["example-password-0123456789"]}}},
            "UserGroup": {"Type": "AWS::ElastiCache::UserGroup",
                          "Properties": {"UserGroupId": "cfn-it-users", "Engine": "redis",
                                         "UserIds": [{"Ref": "DefaultUser"}, {"Ref": "AppUser"}]}}
          },
          "Outputs": {
            "SubnetGroupRef": {"Value": {"Ref": "SubnetGroup"}},
            "UserRef": {"Value": {"Ref": "AppUser"}},
            "UserArn": {"Value": {"Fn::GetAtt": ["AppUser", "Arn"]}},
            "GroupRef": {"Value": {"Ref": "UserGroup"}},
            "GroupArn": {"Value": {"Fn::GetAtt": ["UserGroup", "Arn"]}}
          }
        }
        """;

    private static final String DATA_TEMPLATE = """
        {
          "Resources": {
            "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.72.0.0/16"}},
            "Subnet": {"Type": "AWS::EC2::Subnet",
                       "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.72.0.0/24"}},
            "SubnetGroup": {"Type": "AWS::ElastiCache::SubnetGroup",
                            "Properties": {"Description": "example", "SubnetIds": [{"Ref": "Subnet"}]}},
            "Cluster": {"Type": "AWS::ElastiCache::CacheCluster",
                        "Properties": {"ClusterName": "cfn-it-cluster", "Engine": "redis",
                                       "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1,
                                       "AutoMinorVersionUpgrade": false,
                                       "CacheSubnetGroupName": {"Ref": "SubnetGroup"}}}
          },
          "Outputs": {
            "ClusterRef": {"Value": {"Ref": "Cluster"}},
            "ClusterAddress": {"Value": {"Fn::GetAtt": ["Cluster", "RedisEndpoint.Address"]}},
            "ClusterPort": {"Value": {"Fn::GetAtt": ["Cluster", "RedisEndpoint.Port"]}}
          }
        }
        """;

    private static final String UPDATE_TEMPLATE = """
        {
          "Resources": {
            "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.73.0.0/16"}},
            "Subnet": {"Type": "AWS::EC2::Subnet",
                       "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.73.0.0/24"}},
            "SubnetGroup": {"Type": "AWS::ElastiCache::SubnetGroup",
                            "Properties": {"CacheSubnetGroupName": "@@SNG@@", "Description": "example",
                                           "SubnetIds": [{"Ref": "Subnet"}]}},
            "DefaultUser": {"Type": "AWS::ElastiCache::User",
                            "Properties": {"UserId": "cfn-it-upd-default", "UserName": "default", "Engine": "redis",
                                           "AccessString": "off -@all", "NoPasswordRequired": true}},
            "AppUser": {"Type": "AWS::ElastiCache::User",
                        "Properties": {"UserId": "cfn-it-upd-app", "UserName": "cfn-it-upd-app", "Engine": "redis",
                                       "AccessString": "on ~* +@all",
                                       "AuthenticationMode": {"Type": "password",
                                                              "Passwords": ["example-password-0123456789"]}}},
            "UserGroup": {"Type": "AWS::ElastiCache::UserGroup",
                          "Properties": {"UserGroupId": "cfn-it-upd-users", "Engine": "redis",
                                         "UserIds": @@MEMBERS@@}}
          },
          "Outputs": {
            "SubnetGroupRef": {"Value": {"Ref": "SubnetGroup"}}
          }
        }
        """;

    @TestHTTPResource
    URI endpoint;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private ElastiCacheClient client() {
        return AwsTestClients.create(ElastiCacheClient.builder(), "000000000000", Region.US_EAST_1, endpoint);
    }

    @Test
    void subnetGroupUsersAndUserGroupAreCreatedAndRemovedWithTheStack() {
        cloudFormation(METADATA_STACK, "CreateStack", METADATA_TEMPLATE);
        String stacks = describeStacks(METADATA_STACK, "CREATE_COMPLETE");

        assertEquals("cfn-it-sng", outputValue(stacks, "SubnetGroupRef"));
        assertEquals("cfn-it-app", outputValue(stacks, "UserRef"));
        assertEquals("cfn-it-users", outputValue(stacks, "GroupRef"));
        assertTrue(outputValue(stacks, "UserArn").endsWith(":user:cfn-it-app"));
        assertTrue(outputValue(stacks, "GroupArn").endsWith(":usergroup:cfn-it-users"));

        try (ElastiCacheClient client = client()) {
            assertEquals(1, client.describeCacheSubnetGroups(r -> r.cacheSubnetGroupName("cfn-it-sng"))
                    .cacheSubnetGroups().size());
            assertEquals(2, client.describeUserGroups(r -> r.userGroupId("cfn-it-users"))
                    .userGroups().getFirst().userIds().size());

            cloudFormation(METADATA_STACK, "DeleteStack", null);
            awaitDeleted(METADATA_STACK);

            assertThrows(UserGroupNotFoundException.class,
                    () -> client.describeUserGroups(r -> r.userGroupId("cfn-it-users")));
            assertThrows(ElastiCacheException.class, () -> client.describeUsers(r -> r.userId("cfn-it-app")));
            assertThrows(CacheSubnetGroupNotFoundException.class,
                    () -> client.describeCacheSubnetGroups(r -> r.cacheSubnetGroupName("cfn-it-sng")));
        }
    }

    @Test
    void updateChangesGroupMembershipInPlaceAndRenamedSubnetGroupIsReplaced() {
        String stack = "elasticache-cfn-update-it";
        String create = UPDATE_TEMPLATE.replace("@@SNG@@", "cfn-it-upd-sng-a").replace("@@MEMBERS@@",
                "[{\"Ref\": \"DefaultUser\"}]");
        cloudFormation(stack, "CreateStack", create);
        describeStacks(stack, "CREATE_COMPLETE");

        String update = UPDATE_TEMPLATE.replace("@@SNG@@", "cfn-it-upd-sng-b").replace("@@MEMBERS@@",
                "[{\"Ref\": \"DefaultUser\"}, {\"Ref\": \"AppUser\"}]");
        cloudFormation(stack, "UpdateStack", update);
        String stacks = describeStacks(stack, "UPDATE_COMPLETE");

        assertEquals("cfn-it-upd-sng-b", outputValue(stacks, "SubnetGroupRef"));
        try (ElastiCacheClient client = client()) {
            assertEquals(2, client.describeUserGroups(r -> r.userGroupId("cfn-it-upd-users"))
                    .userGroups().getFirst().userIds().size());
            assertThrows(CacheSubnetGroupNotFoundException.class,
                    () -> client.describeCacheSubnetGroups(r -> r.cacheSubnetGroupName("cfn-it-upd-sng-a")));
            assertEquals(1, client.describeCacheSubnetGroups(r -> r.cacheSubnetGroupName("cfn-it-upd-sng-b"))
                    .cacheSubnetGroups().size());
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void updatingAUserToTheBuiltInDefaultIdRollsBackAndLeavesTheDefaultUserAlone() {
        String stack = "elasticache-cfn-builtin-default-it";
        String template = """
            {"Resources": {"User": {"Type": "AWS::ElastiCache::User",
              "Properties": {"UserId": "@@ID@@", "UserName": "default", "Engine": "redis",
                             "AccessString": "off -@all", "NoPasswordRequired": true}}}}
            """;
        cloudFormation(stack, "CreateStack", template.replace("@@ID@@", "cfn-it-named-default"));
        describeStacks(stack, "CREATE_COMPLETE");

        // a new UserId replaces the user, and the built-in default already holds that id
        cloudFormation(stack, "UpdateStack", template.replace("@@ID@@", "default"));
        describeStacks(stack, "UPDATE_ROLLBACK_COMPLETE");

        try (ElastiCacheClient client = client()) {
            assertEquals("on ~* +@all", client.describeUsers(r -> r.userId("default")).users().getFirst()
                    .accessString());
            assertEquals("off -@all", client.describeUsers(r -> r.userId("cfn-it-named-default")).users()
                    .getFirst().accessString());
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void parameterGroupIsUpdatedInPlaceReplacedOnAFamilyChangeAndDeleted() {
        String stack = "elasticache-cfn-parameter-group-it";
        String template = """
            {"Resources": {"Params": {"Type": "AWS::ElastiCache::ParameterGroup",
              "Properties": {"CacheParameterGroupFamily": "@@FAMILY@@", "Description": "@@DESCRIPTION@@",
                             "Properties": @@PARAMETERS@@, "Tags": [{"Key": "env", "Value": "test"}]}}},
             "Outputs": {"Ref": {"Value": {"Ref": "Params"}},
                         "Name": {"Value": {"Fn::GetAtt": ["Params", "CacheParameterGroupName"]}}}}
            """;
        cloudFormation(stack, "CreateStack", template.replace("@@FAMILY@@", "valkey7")
                .replace("@@DESCRIPTION@@", "first")
                .replace("@@PARAMETERS@@", "{\"maxmemory-policy\": \"allkeys-lru\", \"timeout\": 30}"));
        String created = describeStacks(stack, "CREATE_COMPLETE");
        String name = outputValue(created, "Ref");
        assertEquals(name, outputValue(created, "Name"));

        try (ElastiCacheClient client = client()) {
            assertEquals(Map.of("maxmemory-policy", "allkeys-lru", "timeout", "30"), userParameters(client, name));
            String arn = client.describeCacheParameterGroups(r -> r.cacheParameterGroupName(name))
                    .cacheParameterGroups().getFirst().arn();
            assertEquals(List.of(Tag.builder().key("env").value("test").build()),
                    client.listTagsForResource(r -> r.resourceName(arn)).tagList());

            cloudFormation(stack, "UpdateStack", template.replace("@@FAMILY@@", "valkey7")
                    .replace("@@DESCRIPTION@@", "second").replace("@@PARAMETERS@@", "{\"timeout\": 60}"));
            assertEquals(name, outputValue(describeStacks(stack, "UPDATE_COMPLETE"), "Ref"));
            assertEquals(Map.of("timeout", "60"), userParameters(client, name));
            assertEquals("second", client.describeCacheParameterGroups(r -> r.cacheParameterGroupName(name))
                    .cacheParameterGroups().getFirst().description());

            cloudFormation(stack, "UpdateStack", template.replace("@@FAMILY@@", "valkey8")
                    .replace("@@DESCRIPTION@@", "second").replace("@@PARAMETERS@@", "{\"timeout\": 60}"));
            String replaced = outputValue(describeStacks(stack, "UPDATE_COMPLETE"), "Ref");
            assertNotEquals(name, replaced);
            assertThrows(CacheParameterGroupNotFoundException.class,
                    () -> client.describeCacheParameterGroups(r -> r.cacheParameterGroupName(name)));

            cloudFormation(stack, "DeleteStack", null);
            CfnStackWaits.awaitStackDeleted(stack);
            assertThrows(CacheParameterGroupNotFoundException.class,
                    () -> client.describeCacheParameterGroups(r -> r.cacheParameterGroupName(replaced)));
        }
    }

    @Test
    void aMemcachedClusterKeepsItsParameterGroupWhenAFamilyChangeReplacesIt() {
        String stack = "elasticache-cfn-memcached-parameter-group-it";
        String template = """
            {"Resources": {
              "Params": {"Type": "AWS::ElastiCache::ParameterGroup",
                "Properties": {"CacheParameterGroupFamily": "@@FAMILY@@", "Description": "memcached"}},
              "Cluster": {"Type": "AWS::ElastiCache::CacheCluster",
                "Properties": {"ClusterName": "cfn-it-memcached-pg", "Engine": "memcached",
                               "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1,
                               "CacheParameterGroupName": {"Ref": "Params"}}}},
             "Outputs": {"Ref": {"Value": {"Ref": "Params"}}}}
            """;
        cloudFormation(stack, "CreateStack", template.replace("@@FAMILY@@", "memcached1.5"));
        String name = outputValue(describeStacks(stack, "CREATE_COMPLETE"), "Ref");

        cloudFormation(stack, "UpdateStack", template.replace("@@FAMILY@@", "memcached1.6"));
        assertNotEquals(name, outputValue(describeStacks(stack, "UPDATE_COMPLETE"), "Ref"));

        try (ElastiCacheClient client = client()) {
            assertEquals(name, client.describeCacheClusters(r -> r.cacheClusterId("cfn-it-memcached-pg"))
                    .cacheClusters().getFirst().cacheParameterGroup().cacheParameterGroupName());
            assertEquals("memcached1.5", client.describeCacheParameterGroups(r -> r.cacheParameterGroupName(name))
                    .cacheParameterGroups().getFirst().cacheParameterGroupFamily());

            cloudFormation(stack, "DeleteStack", null);
            CfnStackWaits.awaitStackDeleted(stack);
            client.deleteCacheParameterGroup(r -> r.cacheParameterGroupName(name));
        }
    }

    private static Map<String, String> userParameters(ElastiCacheClient client, String group) {
        return client.describeCacheParameters(r -> r.cacheParameterGroupName(group).source("user")).parameters()
                .stream().collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }

    @Test
    void userGroupCanListTheBuiltInDefaultUser() {
        String stack = "elasticache-cfn-builtin-member-it";
        cloudFormation(stack, "CreateStack", """
            {"Resources": {"UserGroup": {"Type": "AWS::ElastiCache::UserGroup",
              "Properties": {"UserGroupId": "cfn-it-builtin-members", "Engine": "redis",
                             "UserIds": ["default"]}}}}
            """);
        describeStacks(stack, "CREATE_COMPLETE");

        try (ElastiCacheClient client = client()) {
            assertEquals(List.of("default"), client.describeUserGroups(r -> r.userGroupId("cfn-it-builtin-members"))
                    .userGroups().getFirst().userIds());
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void cacheClusterExposesEndpoints() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the cache data plane");
        cloudFormation(DATA_STACK, "CreateStack", DATA_TEMPLATE);
        String stacks = describeStacks(DATA_STACK, "CREATE_COMPLETE");

        assertEquals("cfn-it-cluster", outputValue(stacks, "ClusterRef"));
        assertFalse(outputValue(stacks, "ClusterAddress").contains("Cluster.RedisEndpoint"),
                "an unset attribute resolves to the literal LogicalId.Attr");

        try (ElastiCacheClient client = client()) {
            CacheCluster cluster = client.describeCacheClusters(r -> r.cacheClusterId("cfn-it-cluster").showCacheNodeInfo(true))
                    .cacheClusters().getFirst();
            assertEquals(outputValue(stacks, "ClusterPort"),
                    String.valueOf(cluster.cacheNodes().getFirst().endpoint().port()));
            assertEquals(Boolean.FALSE, cluster.autoMinorVersionUpgrade());
        }

        cloudFormation(DATA_STACK, "DeleteStack", null);
        awaitDeleted(DATA_STACK);
    }

    @Test
    void cacheClusterAppliesTheTopicLogDeliveryAndNodeZones() {
        String stack = "elasticache-cfn-placement-it";
        String topic = "arn:aws:sns:us-east-1:000000000000:cfn-it-alerts";
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Placed": {"Type": "AWS::ElastiCache::CacheCluster",
                           "Properties": {"ClusterName": "cfn-it-placed", "Engine": "memcached",
                                          "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 2,
                                          "AZMode": "cross-az",
                                          "PreferredAvailabilityZones": ["us-east-1c", "us-east-1a"],
                                          "NotificationTopicArn": "%s"}},
                "Logged": {"Type": "AWS::ElastiCache::CacheCluster",
                           "Properties": {"ClusterName": "cfn-it-logged", "Engine": "redis",
                                          "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1,
                                          "NotificationTopicArn": "%s",
                                          "LogDeliveryConfigurations": [
                                            {"LogType": "slow-log", "LogFormat": "json",
                                             "DestinationType": "kinesis-firehose",
                                             "DestinationDetails": {"KinesisFirehoseDetails":
                                               {"DeliveryStream": "cfn-it-stream"}}}]}}
              }
            }
            """.formatted(topic, topic));
        describeStacks(stack, "CREATE_COMPLETE");

        try (ElastiCacheClient client = client()) {
            CacheCluster placed = client.describeCacheClusters(
                    r -> r.cacheClusterId("cfn-it-placed").showCacheNodeInfo(true)).cacheClusters().getFirst();
            assertEquals(topic, placed.notificationConfiguration().topicArn());
            assertEquals("Multiple", placed.preferredAvailabilityZone());
            assertEquals(List.of("us-east-1c", "us-east-1a"), placed.cacheNodes().stream()
                    .map(node -> node.customerAvailabilityZone()).toList());

            CacheCluster logged = client.describeCacheClusters(r -> r.cacheClusterId("cfn-it-logged"))
                    .cacheClusters().getFirst();
            assertEquals(topic, logged.notificationConfiguration().topicArn());
            LogDeliveryConfiguration delivery = logged.logDeliveryConfigurations().getFirst();
            assertEquals("slow-log", delivery.logTypeAsString());
            assertEquals("cfn-it-stream", delivery.destinationDetails().kinesisFirehoseDetails().deliveryStream());
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void replicationGroupAppliesDataTieringAndTheNodeZones() {
        String stack = "elasticache-cfn-tiered-it";
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Tiered": {"Type": "AWS::ElastiCache::ReplicationGroup",
                           "Properties": {"ReplicationGroupId": "cfn-it-tiered",
                                          "ReplicationGroupDescription": "cache", "Engine": "redis",
                                          "CacheNodeType": "cache.r6gd.xlarge", "NumCacheClusters": 2,
                                          "DataTieringEnabled": true,
                                          "PreferredCacheClusterAZs": ["us-east-1b", "us-east-1c"]}}
              }
            }
            """);
        describeStacks(stack, "CREATE_COMPLETE");

        try (ElastiCacheClient client = client()) {
            ReplicationGroup group = client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-tiered"))
                    .replicationGroups().getFirst();
            assertEquals("enabled", group.dataTieringAsString());
            assertEquals(List.of("us-east-1b", "us-east-1c"), group.nodeGroups().getFirst().nodeGroupMembers()
                    .stream().map(member -> member.preferredAvailabilityZone()).toList());
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void replicationGroupNodeGroupConfigurationSizesAndPlacesTheNodes() {
        String stack = "elasticache-cfn-nodegroup-it";
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Shaped": {"Type": "AWS::ElastiCache::ReplicationGroup",
                           "Properties": {"ReplicationGroupId": "cfn-it-shaped",
                                          "ReplicationGroupDescription": "cache", "Engine": "redis",
                                          "CacheNodeType": "cache.t3.micro",
                                          "NodeGroupConfiguration": [
                                            {"ReplicaCount": 2, "PrimaryAvailabilityZone": "us-east-1a",
                                             "ReplicaAvailabilityZones": ["us-east-1c", "us-east-1b"]}]}}
              }
            }
            """);
        describeStacks(stack, "CREATE_COMPLETE");

        try (ElastiCacheClient client = client()) {
            ReplicationGroup group = client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-shaped"))
                    .replicationGroups().getFirst();
            assertEquals(3, group.memberClusters().size());
            assertEquals(List.of("us-east-1a", "us-east-1c", "us-east-1b"),
                    group.nodeGroups().getFirst().nodeGroupMembers().stream()
                            .map(member -> member.preferredAvailabilityZone()).toList());
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void clusterModeReplicationGroupServesTheSlotsOfEachNodeGroupConfiguration() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the cache data plane");
        String stack = "elasticache-cfn-shards-it";
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Sharded": {"Type": "AWS::ElastiCache::ReplicationGroup",
                            "Properties": {"ReplicationGroupId": "cfn-it-sharded",
                                           "ReplicationGroupDescription": "cache", "Engine": "redis",
                                           "CacheNodeType": "cache.t3.micro", "NumNodeGroups": 2,
                                           "NodeGroupConfiguration": [
                                             {"NodeGroupId": "0001", "Slots": "0-4095", "ReplicaCount": 0},
                                             {"NodeGroupId": "0002", "Slots": "4096-16383", "ReplicaCount": 1,
                                              "PrimaryAvailabilityZone": "us-east-1a",
                                              "ReplicaAvailabilityZones": ["us-east-1b"]}]}}
              }
            }
            """);
        describeStacks(stack, "CREATE_COMPLETE");

        try (ElastiCacheClient client = client()) {
            ReplicationGroup group = client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-sharded"))
                    .replicationGroups().getFirst();
            assertEquals(List.of("0001", "0002"), group.nodeGroups().stream().map(ng -> ng.nodeGroupId()).toList());
            assertEquals(List.of("0-4095", "4096-16383"), group.nodeGroups().stream().map(ng -> ng.slots()).toList());
            assertEquals(List.of(1, 2),
                    group.nodeGroups().stream().map(ng -> ng.nodeGroupMembers().size()).toList());
            assertEquals(List.of("us-east-1a", "us-east-1b"), group.nodeGroups().get(1).nodeGroupMembers().stream()
                    .map(member -> member.preferredAvailabilityZone()).toList());
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void aReplicationGroupTakesTheUserGroupsSnapshotSettingsAndReplicasOfAnUpdateOrKeepsItsOwnWhenItFails() {
        String stack = "elasticache-cfn-group-update-it";
        String before = "\"UserGroupIds\": [{\"Ref\": \"Readers\"}], \"SnapshotRetentionLimit\": 1,"
                + " \"NumCacheClusters\": 2";
        String after = "\"UserGroupIds\": [{\"Ref\": \"Writers\"}], \"SnapshotRetentionLimit\": 5,"
                + " \"NumCacheClusters\": 3";
        cloudFormation(stack, "CreateStack", groupTemplate(before, false));
        describeStacks(stack, "CREATE_COMPLETE");
        try (ElastiCacheClient client = client()) {
            assertUpdatedGroup(client, List.of("cfn-it-readers"), 1, 2);

            cloudFormation(stack, "UpdateStack", groupTemplate(after, true));
            describeStacks(stack, "UPDATE_ROLLBACK_COMPLETE");
            assertUpdatedGroup(client, List.of("cfn-it-readers"), 1, 2);

            cloudFormation(stack, "UpdateStack", groupTemplate(after, false));
            describeStacks(stack, "UPDATE_COMPLETE");
            assertUpdatedGroup(client, List.of("cfn-it-writers"), 5, 3);

            cloudFormation(stack, "UpdateStack", groupTemplate("\"NumCacheClusters\": 3", false));
            describeStacks(stack, "UPDATE_COMPLETE");
            assertUpdatedGroup(client, List.of(), 0, 3);
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    /** A replication group with {@code properties}, and beside it a cluster that cannot be created if it is to fail. */
    private static String groupTemplate(String properties, boolean fails) {
        return """
            {
              "Resources": {
                "Readers": {"Type": "AWS::ElastiCache::UserGroup",
                            "Properties": {"UserGroupId": "cfn-it-readers", "Engine": "redis",
                                           "UserIds": ["default"]}},
                "Writers": {"Type": "AWS::ElastiCache::UserGroup",
                            "Properties": {"UserGroupId": "cfn-it-writers", "Engine": "redis",
                                           "UserIds": ["default"]}},
                "Group": {"Type": "AWS::ElastiCache::ReplicationGroup", "DependsOn": ["Readers", "Writers"],
                          "Properties": {"ReplicationGroupId": "cfn-it-updated", "Engine": "redis",
                                         "ReplicationGroupDescription": "cache", "CacheNodeType": "cache.t3.micro",
                                         "TransitEncryptionEnabled": true, @@PROPERTIES@@}}@@FAILING@@
              }
            }
            """.replace("@@PROPERTIES@@", properties).replace("@@FAILING@@", fails ? """
            ,
                "Failing": {"Type": "AWS::ElastiCache::CacheCluster", "DependsOn": "Group",
                            "Properties": {"ClusterName": "cfn-it-failing", "Engine": "redis", "NumCacheNodes": 1,
                                           "CacheNodeType": "cache.t3.micro",
                                           "CacheSubnetGroupName": "cfn-it-no-such-group"}}""" : "");
    }

    private static void assertUpdatedGroup(ElastiCacheClient client, List<String> userGroups, int retention,
                                           int nodes) {
        ReplicationGroup group = client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-updated"))
                .replicationGroups().getFirst();
        assertEquals(userGroups, group.userGroupIds());
        assertEquals(retention, group.snapshotRetentionLimit());
        assertEquals(nodes, group.memberClusters().size());
    }

    @Test
    void aReplicationGroupUsesTheParameterGroupOfItsStackAndIsDeletedBeforeIt() {
        String stack = "elasticache-cfn-parameters-it";
        String template = """
            {
              "Resources": {
                "Params": {"Type": "AWS::ElastiCache::ParameterGroup",
                           "Properties": {"CacheParameterGroupFamily": "valkey8", "Description": "cache parameters",
                                          "Properties": {"maxmemory-policy": "allkeys-lru"}}},
                "Cache": {"Type": "AWS::ElastiCache::ReplicationGroup",
                          "Properties": {"ReplicationGroupId": "cfn-it-params", "ReplicationGroupDescription": "cache",
                                         "Engine": "valkey", "CacheNodeType": "cache.t4g.small",
                                         "NumCacheClusters": 1, "AutomaticFailoverEnabled": false,
                                         "CacheParameterGroupName": {"Ref": "Params"}}}
              },
              "Outputs": {"Params": {"Value": {"Ref": "Params"}}}
            }
            """;
        cloudFormation(stack, "CreateStack", template);
        String name = outputValue(describeStacks(stack, "CREATE_COMPLETE"), "Params");
        try (ElastiCacheClient client = client()) {
            assertParameterGroupOfTheCache(client, name, "allkeys-lru");

            cloudFormation(stack, "UpdateStack", template.replace("allkeys-lru", "volatile-lru"));
            assertEquals(name, outputValue(describeStacks(stack, "UPDATE_COMPLETE"), "Params"));
            assertParameterGroupOfTheCache(client, name, "volatile-lru");

            // A parameter group that a cache still uses cannot be deleted, so the other order fails the deletion.
            cloudFormation(stack, "DeleteStack", null);
            awaitDeleted(stack);
            assertThrows(ReplicationGroupNotFoundException.class,
                    () -> client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-params")));
            assertThrows(CacheParameterGroupNotFoundException.class,
                    () -> client.describeCacheParameterGroups(r -> r.cacheParameterGroupName(name)));
        }
    }

    private static void assertParameterGroupOfTheCache(ElastiCacheClient client, String name, String policy) {
        String member = client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-params"))
                .replicationGroups().getFirst().memberClusters().getFirst();
        assertEquals(name, client.describeCacheClusters(r -> r.cacheClusterId(member)).cacheClusters().getFirst()
                .cacheParameterGroup().cacheParameterGroupName());
        assertEquals(List.of(policy), client.describeCacheParameters(r -> r.cacheParameterGroupName(name))
                .parameters().stream().map(parameter -> parameter.parameterValue()).toList());
    }

    @Test
    void cacheClusterWithAnUnknownSnapshotNameRollsTheStackBackAndCreatesNothing() {
        String stack = "elasticache-cfn-nosnapshot-it";
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Restored": {"Type": "AWS::ElastiCache::CacheCluster",
                             "Properties": {"ClusterName": "cfn-it-nosnapshot", "Engine": "redis",
                                            "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1,
                                            "SnapshotName": "cfn-it-no-such-snapshot"}}
              }
            }
            """);
        describeStacks(stack, "ROLLBACK_COMPLETE");

        try (ElastiCacheClient client = client()) {
            assertThrows(CacheClusterNotFoundException.class,
                    () -> client.describeCacheClusters(r -> r.cacheClusterId("cfn-it-nosnapshot")));
        }

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void aStackDeleteUnderSnapshotKeepsACacheThatCannotBeSnapshot() throws Exception {
        String stack = "elasticache-cfn-final-refused-it";
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Cache": {"Type": "AWS::ElastiCache::CacheCluster", "DeletionPolicy": "Snapshot",
                          "Properties": {"ClusterName": "cfn-it-final-memcached", "Engine": "memcached",
                                         "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1}}
              }
            }
            """);
        describeStacks(stack, "CREATE_COMPLETE");

        cloudFormation(stack, "DeleteStack", null);
        describeStacks(stack, "DELETE_FAILED");

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stack)
        .when().post("/").then().statusCode(200)
            .body(containsString("ElastiCache cache cluster cfn-it-final-memcached, so it was not deleted: Cache cluster"
                    + " cfn-it-final-memcached runs Memcached, of which there are no snapshots."));
        try (ElastiCacheClient client = client()) {
            assertEquals(1, client.describeCacheClusters(r -> r.cacheClusterId("cfn-it-final-memcached"))
                    .cacheClusters().size());
            client.deleteCacheCluster(r -> r.cacheClusterId("cfn-it-final-memcached"));
        }
        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void aStackDeleteUnderSnapshotLeavesSnapshotsOfTheCachesItDeletes() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the cache data plane");
        String stack = "elasticache-cfn-final-snapshot-it";
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Group": {"Type": "AWS::ElastiCache::ReplicationGroup", "DeletionPolicy": "Snapshot",
                          "Properties": {"ReplicationGroupId": "cfn-it-final-group",
                                         "ReplicationGroupDescription": "cache", "Engine": "redis",
                                         "CacheNodeType": "cache.t3.micro", "NumCacheClusters": 1}},
                "Cluster": {"Type": "AWS::ElastiCache::CacheCluster", "DeletionPolicy": "Snapshot",
                            "Properties": {"ClusterName": "cfn-it-final-cluster", "Engine": "redis",
                                           "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1}}
              }
            }
            """);
        describeStacks(stack, "CREATE_COMPLETE");

        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);

        try (ElastiCacheClient client = client()) {
            List<Snapshot> snapshots = new ArrayList<>(client.describeSnapshots(
                    r -> r.replicationGroupId("cfn-it-final-group")).snapshots());
            snapshots.addAll(client.describeSnapshots(r -> r.cacheClusterId("cfn-it-final-cluster")).snapshots());
            assertEquals(2, snapshots.size());
            snapshots.forEach(snapshot -> client.deleteSnapshot(r -> r.snapshotName(snapshot.snapshotName())));
        }
    }

    @Test
    void anUpdateLeavesASnapshotOfTheCacheItReplacesUnderSnapshot() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the cache data plane");
        String stack = "elasticache-cfn-replaced-snapshot-it";
        String template = """
            {
              "Resources": {
                "Cluster": {"Type": "AWS::ElastiCache::CacheCluster", "UpdateReplacePolicy": "Snapshot",
                            "Properties": {"ClusterName": "cfn-it-replaced-cluster", "Engine": "redis",
                                           "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1}}
              }
            }
            """;
        cloudFormation(stack, "CreateStack", template);
        describeStacks(stack, "CREATE_COMPLETE");

        cloudFormation(stack, "UpdateStack", template.replace("cfn-it-replaced-cluster", "cfn-it-replacing-cluster"));
        describeStacks(stack, "UPDATE_COMPLETE");

        try (ElastiCacheClient client = client()) {
            assertThrows(CacheClusterNotFoundException.class,
                    () -> client.describeCacheClusters(r -> r.cacheClusterId("cfn-it-replaced-cluster")));
            List<Snapshot> snapshots = client.describeSnapshots(r -> r.cacheClusterId("cfn-it-replaced-cluster"))
                    .snapshots();
            assertEquals(1, snapshots.size());
            client.deleteSnapshot(r -> r.snapshotName(snapshots.getFirst().snapshotName()));
        }
        cloudFormation(stack, "DeleteStack", null);
        awaitDeleted(stack);
    }

    @Test
    void cacheClusterIsRestoredFromTheSnapshotItNames() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the cache data plane");
        String source = "elasticache-cfn-snapsource-it";
        String restored = "elasticache-cfn-snaprestored-it";
        cloudFormation(source, "CreateStack", """
            {
              "Resources": {
                "Source": {"Type": "AWS::ElastiCache::ReplicationGroup",
                           "Properties": {"ReplicationGroupId": "cfn-it-snapsource",
                                          "ReplicationGroupDescription": "cache", "Engine": "redis",
                                          "CacheNodeType": "cache.t3.micro", "NumCacheClusters": 1}}
              }
            }
            """);
        describeStacks(source, "CREATE_COMPLETE");

        try (ElastiCacheClient client = client()) {
            client.createSnapshot(r -> r.snapshotName("cfn-it-snap").replicationGroupId("cfn-it-snapsource"));
            cloudFormation(restored, "CreateStack", """
                {
                  "Resources": {
                    "Restored": {"Type": "AWS::ElastiCache::CacheCluster",
                                 "Properties": {"ClusterName": "cfn-it-snaprestored", "Engine": "redis",
                                                "CacheNodeType": "cache.t3.micro", "NumCacheNodes": 1,
                                                "SnapshotName": "cfn-it-snap"}}
                  }
                }
                """);
            describeStacks(restored, "CREATE_COMPLETE");

            assertEquals("cfn-it-snaprestored", client.describeCacheClusters(r -> r.cacheClusterId("cfn-it-snaprestored"))
                    .cacheClusters().getFirst().cacheClusterId());

            cloudFormation(restored, "DeleteStack", null);
            awaitDeleted(restored);
            client.deleteSnapshot(r -> r.snapshotName("cfn-it-snap"));
        }

        cloudFormation(source, "DeleteStack", null);
        awaitDeleted(source);
    }

    @Test
    void replicationGroupWithBuiltInDefaultUserExposesEndpoints() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the cache data plane");
        String stack = "elasticache-cfn-replication-group-it";
        // the property shapes a Serverless Framework template sends: a numeric EngineVersion, string scalars
        cloudFormation(stack, "CreateStack", """
            {
              "Resources": {
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.74.0.0/16"}},
                "Subnet": {"Type": "AWS::EC2::Subnet",
                           "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.74.0.0/24"}},
                "SecurityGroup": {"Type": "AWS::EC2::SecurityGroup",
                                  "Properties": {"GroupDescription": "cache", "VpcId": {"Ref": "Vpc"}}},
                "SubnetGroup": {"Type": "AWS::ElastiCache::SubnetGroup",
                                "Properties": {"Description": "example", "SubnetIds": [{"Ref": "Subnet"}]}},
                "Params": {"Type": "AWS::ElastiCache::ParameterGroup",
                           "Properties": {"CacheParameterGroupFamily": "redis7", "Description": "example",
                                          "Properties": {"maxmemory-policy": "allkeys-lru"}}},
                "AppUser": {"Type": "AWS::ElastiCache::User",
                            "Properties": {"UserId": "cfn-it-rg-app", "UserName": "cfn-it-rg-app", "Engine": "redis",
                                           "AccessString": "on ~* +@all",
                                           "AuthenticationMode": {"Type": "password",
                                                                  "Passwords": ["example-password-0123456789"]}}},
                "UserGroup": {"Type": "AWS::ElastiCache::UserGroup",
                              "Properties": {"UserGroupId": "cfn-it-rg-users", "Engine": "redis",
                                             "UserIds": ["default", {"Ref": "AppUser"}]}},
                "Redis": {"Type": "AWS::ElastiCache::ReplicationGroup",
                          "Properties": {"ReplicationGroupId": "cfn-it-rg", "ReplicationGroupDescription": "cache",
                                         "Engine": "redis", "EngineVersion": 7.1, "Port": 6379,
                                         "CacheNodeType": "cache.t3.micro", "NumCacheClusters": "1",
                                         "AutomaticFailoverEnabled": "false",
                                         "SecurityGroupIds": [{"Ref": "SecurityGroup"}],
                                         "CacheSubnetGroupName": {"Ref": "SubnetGroup"},
                                         "CacheParameterGroupName": {"Ref": "Params"},
                                         "UserGroupIds": [{"Ref": "UserGroup"}],
                                         "TransitEncryptionEnabled": true}}
              },
              "Outputs": {
                "Ref": {"Value": {"Ref": "Redis"}},
                "Address": {"Value": {"Fn::GetAtt": ["Redis", "PrimaryEndPoint.Address"]}},
                "Port": {"Value": {"Fn::GetAtt": ["Redis", "PrimaryEndPoint.Port"]}},
                "ReadPorts": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Redis", "ReadEndPoint.Ports.List"]}]}}
              }
            }
            """);
        String stacks = describeStacks(stack, "CREATE_COMPLETE");

        assertEquals("cfn-it-rg", outputValue(stacks, "Ref"));
        try (ElastiCacheClient client = client()) {
            ReplicationGroup group = client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-rg"))
                    .replicationGroups().getFirst();
            Endpoint primary = group.nodeGroups().getFirst().primaryEndpoint();
            assertEquals(primary.address(), outputValue(stacks, "Address"));
            assertEquals(String.valueOf(primary.port()), outputValue(stacks, "Port"));
            assertEquals(String.valueOf(primary.port()), outputValue(stacks, "ReadPorts"));
            assertEquals(List.of("cfn-it-rg-users"), group.userGroupIds());
            assertTrue(group.transitEncryptionEnabled());

            cloudFormation(stack, "DeleteStack", null);
            awaitDeleted(stack);

            assertThrows(ReplicationGroupNotFoundException.class,
                    () -> client.describeReplicationGroups(r -> r.replicationGroupId("cfn-it-rg")));
        }
    }

    private static void cloudFormation(String stack, String action, String templateBody) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack);
        if (templateBody != null) {
            request.formParam("TemplateBody", templateBody);
        }
        request.when().post("/").then().statusCode(200);
    }

    private static void awaitDeleted(String stack) {
        CfnStackWaits.awaitStackDeleted(stack, null, STACK_WAIT);
    }

    private static String describeStacks(String stack, String expectedStatus) {
        CfnStackWaits.awaitStatusWithin(stack, expectedStatus, CFN_AUTH, STACK_WAIT);
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stack)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    private static String outputValue(String xml, String key) {
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue").get(key);
    }
}
