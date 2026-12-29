package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedService;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.AuthTokenUpdate;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.CacheSubnetGroup;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ElastiCacheUserGroup;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.LogDeliveryConfiguration;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.model.ReplicationGroupStatus;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElastiCacheCfnProvisionerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ElastiCacheService cache = mock(ElastiCacheService.class);
    private final ElastiCacheMemcachedService memcached = mock(ElastiCacheMemcachedService.class);
    private final ElastiCacheKeyAccess keyAccess = mock(ElastiCacheKeyAccess.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final ElastiCacheCfnProvisioner provisioner = new ElastiCacheCfnProvisioner(cache, memcached, keyAccess,
            operationCaller);

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            List<String> values = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(item -> values.add(item.asString()));
            }
            return values;
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorPhysicalId);
    }

    /** An update context that carries the previous template's properties, as the stack engine's does. */
    private ProvisionContext ctx(String priorPhysicalId, String priorProperties) throws Exception {
        ProvisionContext base = ctx(priorPhysicalId);
        return new ProvisionContext(base.engine(), "us-east-1", "000000000000", "my-stack", priorPhysicalId,
                event -> { }, mapper.readTree(priorProperties));
    }

    private ObjectNode props(String json) throws Exception {
        return (ObjectNode) mapper.readTree(json);
    }

    @Test
    void redisCacheClusterExposesRedisEndpointAttributes() throws Exception {
        CacheCluster created = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.createCacheCluster(any())).thenReturn(created);
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        provisioner.provision(r, props("""
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """), ctx(null));

        assertEquals("app-cache", r.getPhysicalId());
        assertEquals("localhost", r.getAttributes().get("RedisEndpoint.Address"));
        assertEquals("6400", r.getAttributes().get("RedisEndpoint.Port"));
        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertEquals("cache.t3.micro", request.getValue().cacheNodeType());
        assertEquals(1, request.getValue().numCacheNodes());
        verify(memcached, never()).createCacheCluster(any());
    }

    @Test
    void cacheClusterPassesAutoMinorVersionUpgradeAndTransitEncryptionToTheService() throws Exception {
        CacheCluster created = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.createCacheCluster(any())).thenReturn(created);
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        provisioner.provision(r, props("""
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "AutoMinorVersionUpgrade":false,"TransitEncryptionEnabled":"true"}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertEquals(Boolean.FALSE, request.getValue().autoMinorVersionUpgrade());
        assertEquals(Boolean.TRUE, request.getValue().transitEncryptionEnabled());
    }

    @Test
    void cacheClusterPassesSnapshotNameAndSnapshotArnsToTheService() throws Exception {
        CacheCluster created = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.createCacheCluster(any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::CacheCluster", "Cluster"), props("""
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "SnapshotName":"nightly","SnapshotArns":["arn:aws:s3:::seeds/data.rdb"]}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertEquals("nightly", request.getValue().snapshotName());
        assertEquals(List.of("arn:aws:s3:::seeds/data.rdb"), request.getValue().snapshotArns());
    }

    @Test
    void cacheClusterWithoutASnapshotPassesNoneToTheService() throws Exception {
        CacheCluster created = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.createCacheCluster(any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::CacheCluster", "Cluster"), props("""
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertNull(request.getValue().snapshotName());
        assertTrue(request.getValue().snapshotArns().isEmpty());
    }

    @Test
    void cacheClusterWithoutTheTwoFlagsLeavesThemUnset() throws Exception {
        CacheCluster created = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.createCacheCluster(any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::CacheCluster", "Cluster"), props("""
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertNull(request.getValue().autoMinorVersionUpgrade());
        assertNull(request.getValue().transitEncryptionEnabled());
    }

    @Test
    void memcachedCacheClusterPassesAutoMinorVersionUpgradeToTheMemcachedService() throws Exception {
        CacheCluster created = new CacheCluster("mc", CacheClusterStatus.AVAILABLE, "memcached", "1.6",
                new Endpoint("localhost", 6410), Instant.now());
        when(memcached.createCacheCluster(any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::CacheCluster", "Mc"), props("""
                {"ClusterName":"mc","Engine":"memcached","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "AutoMinorVersionUpgrade":"false"}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(memcached).createCacheCluster(request.capture());
        assertEquals(Boolean.FALSE, request.getValue().autoMinorVersionUpgrade());
    }

    @Test
    void cacheClusterUpdateNamesTheFlagChangesItIgnores() throws Exception {
        CacheCluster existing = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        existing.setCacheNodeType("cache.t3.micro");
        existing.setNumCacheNodes(1);
        when(cache.findCacheClusters("app-redis")).thenReturn(List.of(existing));

        List<String> warnings = ignoredChangeWarnings(resource("AWS::ElastiCache::CacheCluster", "Cluster"), """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "AutoMinorVersionUpgrade":false,"TransitEncryptionEnabled":true}
                """, """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """);

        verify(cache, never()).createCacheCluster(any());
        assertEquals(List.of("ElastiCache cache cluster app-redis: in-place modification is not supported, "
                + "changes to AutoMinorVersionUpgrade, TransitEncryptionEnabled are ignored"), warnings);
    }

    @Test
    void cacheClusterUpdateWithTheFlagsAsStoredWarnsNothing() throws Exception {
        CacheCluster existing = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        existing.setCacheNodeType("cache.t3.micro");
        existing.setNumCacheNodes(1);
        existing.setAutoMinorVersionUpgrade(false);
        existing.setTransitEncryptionEnabled(true);
        when(cache.findCacheClusters("app-redis")).thenReturn(List.of(existing));

        List<String> warnings = ignoredChangeWarnings(resource("AWS::ElastiCache::CacheCluster", "Cluster"), """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "AutoMinorVersionUpgrade":false,"TransitEncryptionEnabled":true,"Tags":[{"Key":"a","Value":"b"}]}
                """, """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "AutoMinorVersionUpgrade":false,"TransitEncryptionEnabled":true}
                """);

        assertEquals(List.of(), warnings);
    }

    @Test
    void cacheClusterPassesTheTopicAndLogDeliveryToTheService() throws Exception {
        CacheCluster created = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.createCacheCluster(any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::CacheCluster", "Cluster"), props("""
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:cache-events",
                 "LogDeliveryConfigurations":[
                  {"LogType":"slow-log","LogFormat":"json","DestinationType":"cloudwatch-logs",
                   "DestinationDetails":{"CloudWatchLogsDetails":{"LogGroup":"/cache/slow"}}}]}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertEquals("arn:aws:sns:us-east-1:000000000000:cache-events", request.getValue().notificationTopicArn());
        assertEquals(List.of(new LogDeliveryConfiguration("slow-log", "cloudwatch-logs", "/cache/slow", null, "json",
                "active", null)), request.getValue().logDeliveryConfigurations());
    }

    @Test
    void memcachedClusterPassesTheZoneModeAndZonesToTheMemcachedService() throws Exception {
        CacheCluster created = new CacheCluster("mc", CacheClusterStatus.AVAILABLE, "memcached", "1.6",
                new Endpoint("localhost", 6410), Instant.now());
        when(memcached.createCacheCluster(any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::CacheCluster", "Mc"), props("""
                {"ClusterName":"mc","Engine":"memcached","CacheNodeType":"cache.t3.micro","NumCacheNodes":2,
                 "AZMode":"cross-az","PreferredAvailabilityZones":["us-east-1a","us-east-1b"]}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(memcached).createCacheCluster(request.capture());
        assertEquals("cross-az", request.getValue().azMode());
        assertEquals(List.of("us-east-1a", "us-east-1b"), request.getValue().preferredAvailabilityZones());
    }

    @Test
    void cacheClusterWithoutTheTopicLogDeliveryAndZonesLeavesThemEmpty() throws Exception {
        CacheCluster created = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.createCacheCluster(any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::CacheCluster", "Cluster"), props("""
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertNull(request.getValue().notificationTopicArn());
        assertNull(request.getValue().azMode());
        assertEquals(List.of(), request.getValue().logDeliveryConfigurations());
        assertEquals(List.of(), request.getValue().preferredAvailabilityZones());
    }

    @Test
    void cacheClusterUpdateNamesTheTopicLogDeliveryAndZoneChangesItIgnores() throws Exception {
        CacheCluster existing = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        existing.setCacheNodeType("cache.t3.micro");
        existing.setNumCacheNodes(1);
        existing.setPreferredAvailabilityZone("us-east-1a");
        existing.setNotificationTopicArn("arn:aws:sns:us-east-1:000000000000:old-events");
        when(cache.findCacheClusters("app-redis")).thenReturn(List.of(existing));

        List<String> warnings = ignoredChangeWarnings(resource("AWS::ElastiCache::CacheCluster", "Cluster"), """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:new-events",
                 "LogDeliveryConfigurations":[
                  {"LogType":"slow-log","LogFormat":"json","DestinationType":"cloudwatch-logs",
                   "DestinationDetails":{"CloudWatchLogsDetails":{"LogGroup":"/cache/slow"}}}],
                 "PreferredAvailabilityZones":["us-east-1b"]}
                """, """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """);

        assertEquals(List.of("ElastiCache cache cluster app-redis: in-place modification is not supported, "
                + "changes to NotificationTopicArn, LogDeliveryConfigurations, PreferredAvailabilityZones "
                + "are ignored"), warnings);
    }

    @Test
    void cacheClusterUpdateWithTheTopicLogDeliveryAndZonesAsStoredWarnsNothing() throws Exception {
        CacheCluster existing = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        existing.setCacheNodeType("cache.t3.micro");
        existing.setNumCacheNodes(1);
        existing.setPreferredAvailabilityZone("us-east-1a");
        existing.setNotificationTopicArn("arn:aws:sns:us-east-1:000000000000:cache-events");
        existing.setLogDeliveryConfigurations(List.of(new LogDeliveryConfiguration("slow-log", "cloudwatch-logs",
                "/cache/slow", null, "json", "failed", "The log group does not exist")));
        when(cache.findCacheClusters("app-redis")).thenReturn(List.of(existing));

        List<String> warnings = ignoredChangeWarnings(resource("AWS::ElastiCache::CacheCluster", "Cluster"), """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,
                 "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:cache-events",
                 "LogDeliveryConfigurations":[
                  {"LogType":"slow-log","LogFormat":"json","DestinationType":"cloudwatch-logs",
                   "DestinationDetails":{"CloudWatchLogsDetails":{"LogGroup":"/cache/slow"}}}],
                 "PreferredAvailabilityZones":["us-east-1a"]}
                """, """
                {"ClusterName":"app-redis","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """);

        assertEquals(List.of(), warnings);
    }

    private ReplicationGroup replicationGroup(String id, int numCacheClusters) {
        ReplicationGroup group = new ReplicationGroup(id, "d", ReplicationGroupStatus.AVAILABLE, AuthMode.NO_AUTH,
                new Endpoint("localhost", 6420), Instant.now(), 6420);
        group.setNumCacheClusters(numCacheClusters);
        return group;
    }

    @Test
    void replicationGroupTakesLooseScalarsAndExposesItsEndpoints() throws Exception {
        ReplicationGroup created = replicationGroup("app-redis", 2);
        when(cache.createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class)))
                .thenReturn(created);
        when(cache.memberCacheClusters(created)).thenReturn(List.of(
                new ElastiCacheService.MemberCacheCluster(created, "app-redis-001", 6420, true),
                new ElastiCacheService.MemberCacheCluster(created, "app-redis-002", 6420, false)));
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");

        // EngineVersion as a number, NumCacheClusters and AutomaticFailoverEnabled as strings
        provisioner.provision(r, props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","Engine":"redis",
                 "EngineVersion":7.1,"Port":6379,"CacheNodeType":"cache.t3.micro","NumCacheClusters":"2",
                 "AutomaticFailoverEnabled":"false","SecurityGroupIds":["sg-1"],"CacheSubnetGroupName":"sng",
                 "UserGroupIds":["users"],"TransitEncryptionEnabled":true}
                """), ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateReplicationGroupRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateReplicationGroupRequest.class);
        verify(cache).createReplicationGroup(request.capture());
        ElastiCacheService.CreateReplicationGroupRequest sent = request.getValue();
        assertEquals("app-redis", sent.replicationGroupId());
        assertEquals("7.1", sent.engineVersion());
        assertEquals(2, sent.numCacheClusters());
        assertEquals(false, sent.automaticFailoverEnabled());
        assertEquals(6379, sent.port());
        assertEquals(true, sent.settings().transitEncryptionEnabled());
        assertEquals(List.of("users"), sent.userGroupIds());
        assertEquals(List.of("sg-1"), sent.securityGroupIds());
        assertEquals("sng", sent.cacheSubnetGroupName());
        assertEquals(AuthMode.NO_AUTH, sent.authMode());

        assertEquals("app-redis", r.getPhysicalId());
        assertEquals("localhost", r.getAttributes().get("PrimaryEndPoint.Address"));
        assertEquals("6420", r.getAttributes().get("PrimaryEndPoint.Port"));
        assertEquals("localhost", r.getAttributes().get("ReaderEndPoint.Address"));
        assertEquals("6420", r.getAttributes().get("ReaderEndPoint.Port"));
        assertEquals("localhost,localhost", r.getAttributes().get("ReadEndPoint.Addresses"));
        assertEquals("6420,6420", r.getAttributes().get("ReadEndPoint.Ports"));
        assertEquals(mapper.readTree("[\"6420\",\"6420\"]"), provisioner.attributeValue(
                "AWS::ElastiCache::ReplicationGroup", "ReadEndPoint.Ports.List",
                r.getAttributes().get("ReadEndPoint.Ports.List")));
        assertNull(r.getAttributes().get("ConfigurationEndPoint.Address"));
    }

    @Test
    void clusterModeReplicationGroupExposesOnlyTheConfigurationEndpoint() throws Exception {
        ReplicationGroup created = replicationGroup("sharded", 1);
        created.setClusterEnabled(true);
        when(cache.createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class)))
                .thenReturn(created);
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");

        provisioner.provision(r, props("""
                {"ReplicationGroupId":"sharded","ReplicationGroupDescription":"d","ClusterMode":"enabled",
                 "NumNodeGroups":2}
                """), ctx(null));

        assertEquals("6420", r.getAttributes().get("ConfigurationEndPoint.Port"));
        assertNull(r.getAttributes().get("PrimaryEndPoint.Address"));
    }

    // Catches: a group made before its key is asked for, or for another caller than the stack's.
    @Test
    void aReplicationGroupUnderAKeyItsCallerMayNotUseIsNotMade() throws Exception {
        Caller caller = Caller.signer("the stack's caller");
        when(operationCaller.caller("us-east-1")).thenReturn(caller);
        doThrow(new AwsException("AccessDenied", "not authorized", 403)).when(keyAccess).require(
                "CreateReplicationGroup", caller, "a-key", ElastiCacheResourceType.REPLICATION_GROUP, "g",
                "us-east-1");
        ObjectNode underAKey = props("""
                {"ReplicationGroupId":"g","ReplicationGroupDescription":"d","KmsKeyId":"a-key"}
                """);

        AwsException refusal = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElastiCache::ReplicationGroup", "Redis"), underAKey, ctx(null)));

        assertEquals("AccessDenied", refusal.getErrorCode());
        verify(cache, never()).createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
    }

    @Test
    void malformedReplicationGroupBooleanIsRejected() throws Exception {
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");
        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"ReplicationGroupDescription":"d","AutomaticFailoverEnabled":"yes"}
                """), ctx(null)));
        verify(cache, never()).createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
    }

    private List<String> ignoredChangeWarnings(StackResource r, String props, String priorProps) {
        return LogCapture.captureFromThisThread(ElastiCacheCfnProvisioner.class, () -> {
            try {
                provisioner.provision(r, props(props), ctx("app-redis", priorProps));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).stream()
                .map(LogCapture::formatted)
                .filter(message -> message.contains("in-place modification is not supported"))
                .toList();
    }

    @Test
    void replicationGroupUpdateWithSameIdNamesTheChangesItIgnores() throws Exception {
        ReplicationGroup existing = replicationGroup("app-redis", 1);
        existing.setCacheNodeType("cache.t3.micro");
        when(cache.getReplicationGroup("app-redis")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");

        List<String> warnings = ignoredChangeWarnings(r, """
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"changed","CacheNodeType":"cache.t3.small",
                 "NumCacheClusters":"1"}
                """, """
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","CacheNodeType":"cache.t3.micro",
                 "NumCacheClusters":"1"}
                """);

        verify(cache, never()).createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
        assertEquals("app-redis", r.getPhysicalId());
        assertEquals("6420", r.getAttributes().get("PrimaryEndPoint.Port"));
        assertEquals(List.of("ElastiCache replication group app-redis: in-place modification is not supported, "
                + "changes to ReplicationGroupDescription, CacheNodeType are ignored"), warnings);
    }

    @Test
    void replicationGroupUpdateWithoutChangesWarnsNothing() throws Exception {
        ReplicationGroup existing = replicationGroup("app-redis", 1);
        existing.setCacheNodeType("cache.t3.micro");
        existing.setEngineVersion("7.1");
        existing.getUserGroupIds().add("users");
        when(cache.getReplicationGroup("app-redis")).thenReturn(existing);
        String template = """
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","CacheNodeType":"cache.t3.micro",
                 "EngineVersion":7.1,"NumCacheClusters":"1","UserGroupIds":["Users"],"Tags":[{"Key":"a","Value":"b"}]}
                """;

        List<String> warnings = ignoredChangeWarnings(resource("AWS::ElastiCache::ReplicationGroup", "Redis"),
                template, template);

        assertEquals(List.of(), warnings);
    }

    private static final String REPLICATION_GROUP_TOPIC = "arn:aws:sns:us-east-1:000000000000:cache-alerts";
    private static final String REPLICATION_GROUP_PRIOR =
            "{\"ReplicationGroupId\":\"app-redis\",\"ReplicationGroupDescription\":\"d\"}";

    private ElastiCacheService.CreateReplicationGroupRequest provisionedReplicationGroupRequest(String props)
            throws Exception {
        ReplicationGroup created = replicationGroup("app-redis", 1);
        when(cache.createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class)))
                .thenReturn(created);
        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props(props), ctx(null));
        ArgumentCaptor<ElastiCacheService.CreateReplicationGroupRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateReplicationGroupRequest.class);
        verify(cache).createReplicationGroup(request.capture());
        return request.getValue();
    }

    private ReplicationGroup storedReplicationGroup() {
        ReplicationGroup existing = replicationGroup("app-redis", 1);
        existing.setCacheNodeType("cache.t3.micro");
        when(cache.getReplicationGroup("app-redis")).thenReturn(existing);
        when(cache.modifyReplicationGroup(any(), any(), any(), anyBoolean(), any(AuthTokenUpdate.class), any(),
                any(), any()))
                .thenReturn(existing);
        return existing;
    }

    @Test
    void replicationGroupPassesTheMaintenanceNotificationAndNetworkSettingsToTheService() throws Exception {
        ElastiCacheService.CreateReplicationGroupRequest sent = provisionedReplicationGroupRequest("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","AutoMinorVersionUpgrade":"false",
                 "PreferredMaintenanceWindow":"sun:23:00-mon:01:30",
                 "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:cache-alerts",
                 "IpDiscovery":"ipv6","NetworkType":"dual_stack"}
                """);

        assertEquals(Boolean.FALSE, sent.settings().autoMinorVersionUpgrade());
        assertEquals("sun:23:00-mon:01:30", sent.settings().preferredMaintenanceWindow());
        assertEquals(REPLICATION_GROUP_TOPIC, sent.settings().notificationTopicArn());
        assertEquals("ipv6", sent.settings().ipDiscovery());
        assertEquals("dual_stack", sent.settings().networkType());
        assertEquals(List.of(), sent.logDeliveryConfigurations());
    }

    @Test
    void replicationGroupWithoutTheSettingsLeavesThemUnset() throws Exception {
        ElastiCacheService.CreateReplicationGroupRequest sent = provisionedReplicationGroupRequest("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d"}
                """);

        assertNull(sent.settings().autoMinorVersionUpgrade());
        assertNull(sent.settings().preferredMaintenanceWindow());
        assertNull(sent.settings().notificationTopicArn());
        assertNull(sent.settings().ipDiscovery());
        assertNull(sent.settings().networkType());
        assertEquals(List.of(), sent.logDeliveryConfigurations());
    }

    @Test
    void replicationGroupMapsLogDeliveryConfigurationsToTheService() throws Exception {
        ElastiCacheService.CreateReplicationGroupRequest sent = provisionedReplicationGroupRequest("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","LogDeliveryConfigurations":[
                 {"LogType":"slow-log","LogFormat":"json","DestinationType":"cloudwatch-logs",
                  "DestinationDetails":{"CloudWatchLogsDetails":{"LogGroup":"/cache/slow"}}},
                 {"LogType":"engine-log","LogFormat":"text","DestinationType":"kinesis-firehose",
                  "DestinationDetails":{"KinesisFirehoseDetails":{"DeliveryStream":"cache-engine"}}}]}
                """);

        assertEquals(List.of(
                new LogDeliveryConfiguration("slow-log", "cloudwatch-logs", "/cache/slow", null, "json", "active",
                        null),
                new LogDeliveryConfiguration("engine-log", "kinesis-firehose", null, "cache-engine", "text",
                        "active", null)), sent.logDeliveryConfigurations());
    }

    @Test
    void replicationGroupPassesDataTieringAndTheNodeZonesToTheService() throws Exception {
        ElastiCacheService.CreateReplicationGroupRequest sent = provisionedReplicationGroupRequest("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","CacheNodeType":"cache.r6gd.xlarge",
                 "DataTieringEnabled":"true","NumCacheClusters":2,
                 "PreferredCacheClusterAZs":["us-east-1b","us-east-1c"]}
                """);

        assertEquals(Boolean.TRUE, sent.dataTieringEnabled());
        assertEquals(List.of("us-east-1b", "us-east-1c"), sent.preferredCacheClusterAzs());
    }

    @Test
    void replicationGroupWithoutDataTieringOrZonesLeavesThemUnset() throws Exception {
        ElastiCacheService.CreateReplicationGroupRequest sent = provisionedReplicationGroupRequest("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d"}
                """);

        assertNull(sent.dataTieringEnabled());
        assertEquals(List.of(), sent.preferredCacheClusterAzs());
    }

    @Test
    void replicationGroupWithASnapshotNameRestoresFromThatSnapshot() throws Exception {
        ReplicationGroup created = replicationGroup("app-redis", 1);
        when(cache.createReplicationGroupFromSnapshot(any(ElastiCacheService.CreateReplicationGroupRequest.class),
                any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","SnapshotName":"nightly"}
                """), ctx(null));

        verify(cache).createReplicationGroupFromSnapshot(any(ElastiCacheService.CreateReplicationGroupRequest.class),
                eq("nightly"));
        verify(cache, never()).createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
    }

    @Test
    void replicationGroupWithSnapshotArnsRestoresFromTheNamedRdbFiles() throws Exception {
        ReplicationGroup created = replicationGroup("app-redis", 1);
        when(cache.createReplicationGroupFromSnapshotArns(any(ElastiCacheService.CreateReplicationGroupRequest.class),
                anyList())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d",
                 "SnapshotArns":["arn:aws:s3:::seed-bucket/dump.rdb"]}
                """), ctx(null));

        verify(cache).createReplicationGroupFromSnapshotArns(any(ElastiCacheService.CreateReplicationGroupRequest.class),
                eq(List.of("arn:aws:s3:::seed-bucket/dump.rdb")));
        verify(cache, never()).createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
    }

    @Test
    void replicationGroupWithBothASnapshotNameAndSnapshotArnsRestoresFromTheName() throws Exception {
        ReplicationGroup created = replicationGroup("app-redis", 1);
        when(cache.createReplicationGroupFromSnapshot(any(ElastiCacheService.CreateReplicationGroupRequest.class),
                any())).thenReturn(created);

        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","SnapshotName":"nightly",
                 "SnapshotArns":["arn:aws:s3:::seed-bucket/dump.rdb"]}
                """), ctx(null));

        verify(cache).createReplicationGroupFromSnapshot(any(ElastiCacheService.CreateReplicationGroupRequest.class),
                eq("nightly"));
        verify(cache, never()).createReplicationGroupFromSnapshotArns(any(), anyList());
    }

    @Test
    void replicationGroupMapsNodeGroupConfigurationToTheService() throws Exception {
        ElastiCacheService.CreateReplicationGroupRequest sent = provisionedReplicationGroupRequest("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","NumNodeGroups":2,
                 "NodeGroupConfiguration":[
                   {"NodeGroupId":"0001","Slots":"0-8191","ReplicaCount":2,"PrimaryAvailabilityZone":"us-east-1a",
                    "ReplicaAvailabilityZones":["us-east-1b","us-east-1c"]},
                   {"Slots":"8192-16383","ReplicaCount":"0"}]}
                """);

        assertEquals(List.of(
                new ElastiCacheService.NodeGroupConfiguration("0001", "0-8191", 2, "us-east-1a",
                        List.of("us-east-1b", "us-east-1c")),
                new ElastiCacheService.NodeGroupConfiguration(null, "8192-16383", 0, null, List.of())),
                sent.nodeGroupConfiguration());
    }

    @Test
    void replicationGroupWithoutNodeGroupConfigurationSendsNoShardLayout() throws Exception {
        ElastiCacheService.CreateReplicationGroupRequest sent = provisionedReplicationGroupRequest("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d"}
                """);

        assertEquals(List.of(), sent.nodeGroupConfiguration());
    }

    @Test
    void replicationGroupUpdateAppliesTheChangedSettingsInPlace() throws Exception {
        storedReplicationGroup();
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");

        provisioner.provision(r, props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","AutoMinorVersionUpgrade":false,
                 "PreferredMaintenanceWindow":"sun:23:00-mon:01:30",
                 "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:cache-alerts","IpDiscovery":"ipv6",
                 "LogDeliveryConfigurations":[{"LogType":"slow-log","LogFormat":"json",
                  "DestinationType":"cloudwatch-logs",
                  "DestinationDetails":{"CloudWatchLogsDetails":{"LogGroup":"/cache/slow"}}}]}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR));

        verify(cache).modifyReplicationGroup("app-redis", null, null, false, AuthTokenUpdate.NONE,
                new ReplicationGroupSettings(null, null, null, null, null, null, false, "sun:23:00-mon:01:30",
                        REPLICATION_GROUP_TOPIC, "ipv6", null),
                null, List.of(new LogDeliveryConfiguration("slow-log", "cloudwatch-logs", "/cache/slow", null, "json",
                        "active", null)));
        verify(cache, never()).createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
        assertEquals("app-redis", r.getPhysicalId());
    }

    @Test
    void replicationGroupUpdateSendsOnlyTheSettingsThatChanged() throws Exception {
        storedReplicationGroup();

        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","AutoMinorVersionUpgrade":true,
                 "PreferredMaintenanceWindow":"MON:00:00-MON:03:00","IpDiscovery":"ipv6"}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR));

        verify(cache).modifyReplicationGroup("app-redis", null, null, false, AuthTokenUpdate.NONE,
                new ReplicationGroupSettings(null, null, null, null, null, null, null, null, null, "ipv6", null),
                null, null);
    }

    @Test
    void replicationGroupUpdateWithAnEmptyTopicTakesTheTopicOff() throws Exception {
        ReplicationGroup existing = storedReplicationGroup();
        existing.setNotificationTopicArn(REPLICATION_GROUP_TOPIC);

        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","NotificationTopicArn":""}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR));

        verify(cache).modifyReplicationGroup("app-redis", null, null, false, AuthTokenUpdate.NONE,
                new ReplicationGroupSettings(null, null, null, null, null, null, null, null, "", null, null),
                null, null);
    }

    @Test
    void replicationGroupUpdateWithAnEmptyLogDeliveryListTurnsLogDeliveryOff() throws Exception {
        ReplicationGroup existing = storedReplicationGroup();
        existing.setLogDeliveryConfigurations(List.of(new LogDeliveryConfiguration("slow-log", "cloudwatch-logs",
                "/cache/slow", null, "json", "active", null)));

        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","LogDeliveryConfigurations":[]}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR));

        verify(cache).modifyReplicationGroup("app-redis", null, null, false, AuthTokenUpdate.NONE,
                new ReplicationGroupSettings(null, null, null, null, null, null, null, null, null, null, null),
                null, List.of());
    }

    @Test
    void replicationGroupUpdateWithTheSettingsAsStoredChangesNothing() throws Exception {
        ReplicationGroup existing = storedReplicationGroup();
        existing.setAutoMinorVersionUpgrade(false);
        existing.setPreferredMaintenanceWindow("sun:23:00-mon:01:30");
        existing.setNotificationTopicArn(REPLICATION_GROUP_TOPIC);
        existing.setIpDiscovery("ipv6");
        existing.setLogDeliveryConfigurations(List.of(new LogDeliveryConfiguration("slow-log", "cloudwatch-logs",
                "/missing", null, "json", "error", "The log group does not exist")));
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");

        provisioner.provision(r, props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","AutoMinorVersionUpgrade":"false",
                 "PreferredMaintenanceWindow":"SUN:23:00-MON:01:30",
                 "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:cache-alerts","IpDiscovery":"ipv6",
                 "LogDeliveryConfigurations":[{"LogType":"slow-log","LogFormat":"json",
                  "DestinationType":"cloudwatch-logs",
                  "DestinationDetails":{"CloudWatchLogsDetails":{"LogGroup":"/missing"}}}]}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR));

        verify(cache, never()).modifyReplicationGroup(any(), any(), any(), anyBoolean(),
                any(AuthTokenUpdate.class), any(), any(), any());
        // Only that the tags are to stay as they are is kept, so that a rollback knows there is nothing to undo.
        assertEquals(Set.of("__FlociMovedTags", "__FlociMovedTagKeys"), r.getAttributes().keySet().stream()
                .filter(key -> key.startsWith("__Floci")).collect(Collectors.toSet()));
        verify(cache, never()).addTagsToResource(any(), any(), any());
        verify(cache, never()).removeTagsFromResource(any(), any(), any());
    }

    @Test
    void replicationGroupUpdateLeavesTheSettingsTheTemplateDropsAsTheyAre() throws Exception {
        ReplicationGroup existing = storedReplicationGroup();
        existing.setAutoMinorVersionUpgrade(false);
        existing.setNotificationTopicArn(REPLICATION_GROUP_TOPIC);
        existing.setLogDeliveryConfigurations(List.of(new LogDeliveryConfiguration("slow-log", "cloudwatch-logs",
                "/cache/slow", null, "json", "active", null)));

        provisioner.provision(resource("AWS::ElastiCache::ReplicationGroup", "Redis"), props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d"}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR));

        verify(cache, never()).modifyReplicationGroup(any(), any(), any(), anyBoolean(),
                any(AuthTokenUpdate.class), any(), any(), any());
    }

    @Test
    void replicationGroupSettingsUpdateCanBeRolledBackFromSnapshot() throws Exception {
        ReplicationGroup existing = storedReplicationGroup();
        existing.setNotificationTopicArn(null);
        existing.setLogDeliveryConfigurations(List.of(new LogDeliveryConfiguration("engine-log",
                "kinesis-firehose", null, "cache-engine", "text", "active", null)));
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");
        provisioner.provision(r, props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","AutoMinorVersionUpgrade":false,
                 "PreferredMaintenanceWindow":"sun:23:00-mon:01:30",
                 "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:cache-alerts","IpDiscovery":"ipv6",
                 "LogDeliveryConfigurations":[]}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(cache).modifyReplicationGroup("app-redis", null, null, false, AuthTokenUpdate.NONE,
                new ReplicationGroupSettings(null, null, null, null, null, null, true, "mon:00:00-mon:03:00", "",
                        "ipv4", null),
                null, List.of(new LogDeliveryConfiguration("engine-log", "kinesis-firehose", null, "cache-engine",
                        "text", "active", null)));
    }

    @Test
    void replicationGroupSettingsUpdateThatFailsCanStillBeRolledBack() throws Exception {
        ReplicationGroup existing = storedReplicationGroup();
        AwsException failure = new AwsException("InvalidParameterValue", "bad topic", 400);
        when(cache.modifyReplicationGroup(any(), any(), any(), anyBoolean(), any(AuthTokenUpdate.class), any(),
                any(), any()))
                .thenThrow(failure).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::ReplicationGroup", "Redis");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"ReplicationGroupId":"app-redis","ReplicationGroupDescription":"d","IpDiscovery":"ipv6"}
                """), ctx("app-redis", REPLICATION_GROUP_PRIOR)));
        assertTrue(provisioner.rollbackUpdate(r));

        verify(cache).modifyReplicationGroup("app-redis", null, null, false, AuthTokenUpdate.NONE,
                new ReplicationGroupSettings(null, null, null, null, null, null, null, null, null, "ipv4", null),
                null, null);
    }

    @Test
    void committedReplicationGroupUpdateClearsRollbackSnapshot() {
        StackResource committed = resource("AWS::ElastiCache::ReplicationGroup", "Redis");
        committed.getAttributes().put("__FlociReplicationGroupUpdateSnapshot", "snapshot-data");
        committed.setStatus("UPDATE_COMPLETE");

        provisioner.completeUpdate(committed);
        assertNull(committed.getAttributes().get("__FlociReplicationGroupUpdateSnapshot"));

        StackResource cleared = resource("AWS::ElastiCache::ReplicationGroup", "Redis");
        cleared.getAttributes().put("__FlociReplicationGroupUpdateSnapshot", "snapshot-data");
        provisioner.clearUpdate(cleared);
        assertNull(cleared.getAttributes().get("__FlociReplicationGroupUpdateSnapshot"));
    }

    @Test
    void replicationGroupDeleteToleratesAGroupAlreadyGone() {
        doThrow(new AwsException("ReplicationGroupNotFoundFault", "gone", 404))
                .when(cache).deleteReplicationGroup("app-redis");

        provisioner.delete("AWS::ElastiCache::ReplicationGroup", "app-redis", "us-east-1");

        verify(cache).deleteReplicationGroup("app-redis");
    }

    @Test
    void memcachedCacheClusterGoesToMemcachedServiceWithConfigurationEndpoint() throws Exception {
        CacheCluster created = new CacheCluster("mc", CacheClusterStatus.AVAILABLE, "memcached", "1.6",
                new Endpoint("localhost", 6410), Instant.now());
        when(memcached.createCacheCluster(any())).thenReturn(created);
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Mc");

        provisioner.provision(r, props("""
                {"ClusterName":"mc","Engine":"memcached","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """), ctx(null));

        assertEquals("6410", r.getAttributes().get("ConfigurationEndpoint.Port"));
        verify(cache, never()).createCacheCluster(any());
    }

    @Test
    void missingCacheNodeTypeIsRejected() throws Exception {
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");
        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"Engine\":\"redis\",\"NumCacheNodes\":1}"), ctx(null)));
        verify(cache, never()).createCacheCluster(any());
        verify(memcached, never()).createCacheCluster(any());
    }

    @Test
    void missingNumCacheNodesIsRejected() throws Exception {
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");
        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\"}"), ctx(null)));
        verify(cache, never()).createCacheCluster(any());
        verify(memcached, never()).createCacheCluster(any());
    }

    @Test
    void missingSubnetGroupDescriptionIsRejected() throws Exception {
        StackResource r = resource("AWS::ElastiCache::SubnetGroup", "Sng");
        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"CacheSubnetGroupName\":\"my-sng\",\"SubnetIds\":[\"s-1\"]}"), ctx(null)));
        verify(cache, never()).createCacheSubnetGroup(any(), any(), any(), any());
    }

    @Test
    void oversizedClusterNameIsRejected() throws Exception {
        String longName = "c".repeat(51);
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");
        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"ClusterName\":\"" + longName + "\",\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"),
                ctx(null)));
        verify(cache, never()).createCacheCluster(any());
    }

    @Test
    void oversizedSubnetGroupNameIsRejected() throws Exception {
        String longName = "s".repeat(256);
        StackResource r = resource("AWS::ElastiCache::SubnetGroup", "Sng");
        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"CacheSubnetGroupName\":\"" + longName + "\",\"Description\":\"d\",\"SubnetIds\":[\"s-1\"]}"),
                ctx(null)));
        verify(cache, never()).createCacheSubnetGroup(any(), any(), any(), any());
    }

    @Test
    void cacheClusterWithoutNameGetsLowercaseGeneratedId() throws Exception {
        when(cache.createCacheCluster(any())).thenAnswer(inv -> {
            ElastiCacheService.CreateCacheClusterRequest req = inv.getArgument(0);
            return new CacheCluster(req.cacheClusterId(), CacheClusterStatus.AVAILABLE, "redis", "7.1",
                    new Endpoint("localhost", 6400), Instant.now());
        });
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "MyCluster");

        provisioner.provision(r, props("{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"), ctx(null));

        assertEquals(r.getPhysicalId().toLowerCase(), r.getPhysicalId());
        assertEquals(true, r.getPhysicalId().length() <= 50);
    }

    @Test
    void cacheClusterUpdateWithSameNameDoesNotCreateAgain() throws Exception {
        CacheCluster existing = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.findCacheClusters("app-cache")).thenReturn(List.of(existing));
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        provisioner.provision(r, props("{\"ClusterName\":\"app-cache\",\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"),
                ctx("app-cache"));

        verify(cache, never()).createCacheCluster(any());
        assertEquals("6400", r.getAttributes().get("RedisEndpoint.Port"));
    }

    @Test
    void explicitClusterNameWithChangedEngineIsRejectedOnUpdate() throws Exception {
        CacheCluster existing = new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.findCacheClusters("app-cache")).thenReturn(List.of(existing));
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"ClusterName\":\"app-cache\",\"Engine\":\"valkey\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"),
                ctx("app-cache", "{\"ClusterName\":\"app-cache\",\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}")));
    }

    @Test
    void unnamedClusterWithChangedEngineIsReplacedUnderANewId() throws Exception {
        CacheCluster existing = new CacheCluster("old-id", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.findCacheClusters("old-id")).thenReturn(List.of(existing));
        when(cache.createCacheCluster(any())).thenAnswer(inv -> {
            ElastiCacheService.CreateCacheClusterRequest req = inv.getArgument(0);
            return new CacheCluster(req.cacheClusterId(), CacheClusterStatus.AVAILABLE, "valkey", "8.0",
                    new Endpoint("localhost", 6401), Instant.now());
        });
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        provisioner.provision(r, props("{\"Engine\":\"valkey\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"),
                ctx("old-id", "{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"));

        assertNotEquals("old-id", r.getPhysicalId());
        assertEquals("6401", r.getAttributes().get("RedisEndpoint.Port"));
    }

    private static final String REDIS_CLUSTER = "{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\","
            + "\"NumCacheNodes\":1%s}";

    private void existingRedisCluster(String id) {
        CacheCluster existing = new CacheCluster(id, CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.findCacheClusters(id)).thenReturn(List.of(existing));
        when(cache.createCacheCluster(any())).thenAnswer(inv -> {
            ElastiCacheService.CreateCacheClusterRequest req = inv.getArgument(0);
            return new CacheCluster(req.cacheClusterId(), CacheClusterStatus.AVAILABLE, "redis", "7.1",
                    new Endpoint("localhost", 6401), Instant.now());
        });
    }

    @Test
    void unnamedClusterWithChangedPortIsReplacedAndTheOldOneDeletedWhenTheUpdateCompletes() throws Exception {
        existingRedisCluster("old-id");
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");
        r.setPhysicalId("old-id");

        r = ProvisionContexts.provisionUpdate(provisioner, r, props(REDIS_CLUSTER.formatted(",\"Port\":6380")),
                ctx("old-id", REDIS_CLUSTER.formatted(",\"Port\":6379")));

        assertNotEquals("old-id", r.getPhysicalId());
        verify(cache).createCacheCluster(any());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old-id", provisioner.updateCleanupPhysicalId(r));
        verify(cache, never()).deleteCacheCluster("old-id");
        provisioner.completeUpdate(r);
        verify(cache).deleteCacheCluster("old-id");
    }

    @Test
    void clusterWithChangedSnapshotNameIsReplaced() throws Exception {
        existingRedisCluster("old-id");
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");
        r.setPhysicalId("old-id");

        r = ProvisionContexts.provisionUpdate(provisioner, r,
                props(REDIS_CLUSTER.formatted(",\"SnapshotName\":\"snap-2\"")),
                ctx("old-id", REDIS_CLUSTER.formatted(",\"SnapshotName\":\"snap-1\"")));

        assertNotEquals("old-id", r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));

        StackResource arns = resource("AWS::ElastiCache::CacheCluster", "Cluster");
        arns.setPhysicalId("old-id");
        arns = ProvisionContexts.provisionUpdate(provisioner, arns,
                props(REDIS_CLUSTER.formatted(",\"SnapshotArns\":[\"arn:aws:s3:::b/2.rdb\"]")),
                ctx("old-id", REDIS_CLUSTER.formatted(",\"SnapshotArns\":[\"arn:aws:s3:::b/1.rdb\"]")));

        assertNotEquals("old-id", arns.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(arns));
    }

    @Test
    void explicitClusterNameWithChangedPortIsRejectedOnUpdate() throws Exception {
        existingRedisCluster("app-cache");
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props(REDIS_CLUSTER.formatted(",\"ClusterName\":\"app-cache\",\"Port\":6380")),
                ctx("app-cache", REDIS_CLUSTER.formatted(",\"ClusterName\":\"app-cache\",\"Port\":6379"))));
        verify(cache, never()).createCacheCluster(any());
    }

    @Test
    void engineSwitchCleansUpDisplacedEndpointAttributes() throws Exception {
        CacheCluster existingRedis = new CacheCluster("cluster-1", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.findCacheClusters("cluster-1")).thenReturn(List.of(existingRedis));

        CacheCluster replacementMemcached = new CacheCluster("cluster-2", CacheClusterStatus.AVAILABLE,
                "memcached", "1.6", new Endpoint("localhost", 6410), Instant.now());
        when(memcached.createCacheCluster(any())).thenReturn(replacementMemcached);

        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");
        r.getAttributes().put("RedisEndpoint.Address", "localhost");
        r.getAttributes().put("RedisEndpoint.Port", "6400");

        provisioner.provision(r, props("""
                {"Engine":"memcached","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}
                """), ctx("cluster-1", "{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"));

        assertEquals("6410", r.getAttributes().get("ConfigurationEndpoint.Port"));
        assertEquals("localhost", r.getAttributes().get("ConfigurationEndpoint.Address"));
        assertNull(r.getAttributes().get("RedisEndpoint.Address"));
        assertNull(r.getAttributes().get("RedisEndpoint.Port"));
    }

    @Test
    void subnetGroupUsesNameAsPhysicalId() throws Exception {
        CacheSubnetGroup group =
                mock(CacheSubnetGroup.class);
        when(group.getName()).thenReturn("my-sng");
        when(cache.createCacheSubnetGroup(eq("my-sng"), eq("d"), eq(List.of("subnet-1")), any())).thenReturn(group);
        StackResource r = resource("AWS::ElastiCache::SubnetGroup", "Sng");

        provisioner.provision(r, props("""
                {"CacheSubnetGroupName":"my-sng","Description":"d","SubnetIds":["subnet-1"]}
                """), ctx(null));

        assertEquals("my-sng", r.getPhysicalId());
    }

    @Test
    void userWithPasswordAuthenticationModeSetsArnAndStatus() throws Exception {
        ElastiCacheUser user = new ElastiCacheUser("app", "app", AuthMode.PASSWORD, List.of("pw-0123456789abcd"),
                "on ~* +@all", "redis", "active", Instant.now());
        user.setArn("arn:aws:elasticache:us-east-1:000000000000:user:app");
        when(cache.createUser(eq("app"), eq("app"), eq(AuthMode.PASSWORD), eq(List.of("pw-0123456789abcd")),
                eq("on ~* +@all"), eq("redis"), eq(Map.of()))).thenReturn(user);
        StackResource r = resource("AWS::ElastiCache::User", "AppUser");

        provisioner.provision(r, props("""
                {"UserId":"app","UserName":"app","Engine":"redis","AccessString":"on ~* +@all",
                 "AuthenticationMode":{"Type":"password","Passwords":["pw-0123456789abcd"]}}
                """), ctx(null));

        assertEquals("app", r.getPhysicalId());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:user:app", r.getAttributes().get("Arn"));
        assertEquals("active", r.getAttributes().get("Status"));
    }

    @Test
    void userWithNoPasswordRequiredUsesNoAuth() throws Exception {
        ElastiCacheUser user = new ElastiCacheUser("d", "default", AuthMode.NO_AUTH, List.of(), "off -@all",
                "redis", "active", Instant.now());
        when(cache.createUser(eq("d"), eq("default"), eq(AuthMode.NO_AUTH), any(), eq("off -@all"), eq("redis"),
                eq(Map.of())))
                .thenReturn(user);
        StackResource r = resource("AWS::ElastiCache::User", "Default");

        provisioner.provision(r, props("""
                {"UserId":"d","UserName":"default","Engine":"redis","AccessString":"off -@all",
                 "NoPasswordRequired":true}
                """), ctx(null));

        assertEquals("d", r.getPhysicalId());
    }

    @Test
    void userRequiresUserIdUserNameAndEngine() throws Exception {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("{\"Engine\":\"redis\"}"), ctx(null)));
        assertThrows(AwsException.class, () -> provisioner.provision(r, props("{\"UserId\":\"u\",\"UserName\":\"u\"}"), ctx(null)));
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsPasswordModeWithoutPasswords() {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserId":"u","UserName":"u","Engine":"redis",
                 "AuthenticationMode":{"Type":"password"}}
                """), ctx(null)));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsPasswordsWithNoPasswordRequiredMode() {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserId":"u","UserName":"u","Engine":"redis",
                 "AuthenticationMode":{"Type":"no-password-required","Passwords":["pw"]}}
                """), ctx(null)));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsPasswordsWithIamAuthenticationMode() {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserId":"u","UserName":"u","Engine":"redis",
                 "AuthenticationMode":{"Type":"iam","Passwords":["pw"]}}
                """), ctx(null)));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsMalformedNoPasswordRequiredFlag() {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserId":"u","UserName":"u","Engine":"redis","NoPasswordRequired":"yes"}
                """), ctx(null)));
        assertEquals("ValidationException", ex.getErrorCode());
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsConflictingNoPasswordRequiredAndPasswords() {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserId":"u","UserName":"u","Engine":"redis","NoPasswordRequired":true,"Passwords":["pw"]}
                """), ctx(null)));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsConflictingNoPasswordRequiredAndAuthenticationModeType() {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserId":"u","UserName":"u","Engine":"redis","NoPasswordRequired":true,
                 "AuthenticationMode":{"Type":"password","Passwords":["pw"]}}
                """), ctx(null)));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userRejectsInvalidAuthenticationModeType() {
        StackResource r = resource("AWS::ElastiCache::User", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserId":"u","UserName":"u","Engine":"redis",
                 "AuthenticationMode":{"Type":"bogus"}}
                """), ctx(null)));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        verify(cache, never()).createUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void userGroupRequiresUserIdsProperty() {
        StackResource r = resource("AWS::ElastiCache::UserGroup", "Bad");
        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserGroupId":"team","Engine":"valkey"}
                """), ctx(null)));
        assertEquals("ValidationException", ex.getErrorCode());
        verify(cache, never()).createUserGroup(any(), any(), any(), any(), any());
    }

    @Test
    void userGroupSetsArnAndStatus() throws Exception {
        ElastiCacheUserGroup group = new ElastiCacheUserGroup();
        group.setUserGroupId("team");
        group.setArn("arn:aws:elasticache:us-east-1:000000000000:usergroup:team");
        group.setStatus("active");
        when(cache.createUserGroup("team", "redis", List.of("d", "app"), "us-east-1", Map.of())).thenReturn(group);
        StackResource r = resource("AWS::ElastiCache::UserGroup", "Group");

        provisioner.provision(r, props("""
                {"UserGroupId":"team","Engine":"redis","UserIds":["d","app"]}
                """), ctx(null));

        assertEquals("team", r.getPhysicalId());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:usergroup:team", r.getAttributes().get("Arn"));
    }

    @Test
    void userGroupUpdateAppliesMembershipDelta() throws Exception {
        ElastiCacheUserGroup existing = new ElastiCacheUserGroup();
        existing.setUserGroupId("team");
        existing.setEngine("redis");
        existing.setUserIds(new LinkedHashSet<>(List.of("d", "old")));
        existing.setArn("arn");
        existing.setStatus("active");
        when(cache.getUserGroup("team")).thenReturn(existing);
        when(cache.setUserGroupMembers(eq("team"), eq(List.of("d", "new")), eq("redis"))).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::UserGroup", "Group");

        provisioner.provision(r, props("""
                {"UserGroupId":"team","Engine":"redis","UserIds":["d","new"]}
                """), ctx("team"));

        verify(cache, never()).createUserGroup(any(), any(), any(), any(), any());
        verify(cache).setUserGroupMembers(eq("team"), eq(List.of("d", "new")), eq("redis"));
    }

    /** UserName is "Update requires: Replacement", and a custom-named replacement under the same UserId is refused. */
    @Test
    void userNameChangeUnderTheSameUserIdIsRefusedAsACustomNamedReplacement() throws Exception {
        when(cache.getUser("app")).thenReturn(new ElastiCacheUser("app", "old-name", AuthMode.NO_AUTH, List.of(),
                "on ~* +@all", "redis", "active", Instant.now()));
        StackResource r = resource("AWS::ElastiCache::User", "AppUser");
        ObjectNode renamed = props("{\"UserId\":\"app\",\"UserName\":\"new-name\",\"Engine\":\"redis\"}");
        ProvisionContext update = ctx("app", "{\"UserId\":\"app\",\"UserName\":\"old-name\",\"Engine\":\"redis\"}");

        for (ProvisionContext context : List.of(update, ctx("app"))) {
            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, renamed, context));

            assertEquals("ValidationError", e.getErrorCode());
            assertTrue(e.getMessage().contains("custom-named"), e.getMessage());
        }
        verify(cache, never()).modifyUser(any(), any(), any(), any(), any(), any());
    }

    @Test
    void userGroupEngineChangeIsAppliedInPlace() throws Exception {
        ElastiCacheUserGroup existing = new ElastiCacheUserGroup();
        existing.setUserGroupId("team");
        existing.setEngine("redis");
        existing.setArn("arn");
        existing.setStatus("active");
        when(cache.getUserGroup("team")).thenReturn(existing);
        when(cache.setUserGroupMembers(eq("team"), eq(List.of()), eq("valkey"))).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::UserGroup", "Group");

        provisioner.provision(r, props("{\"UserGroupId\":\"team\",\"Engine\":\"valkey\",\"UserIds\":[]}"), ctx("team"));

        verify(cache).setUserGroupMembers("team", List.of(), "valkey");
        verify(cache, never()).createUserGroup(any(), any(), any(), any(), any());
    }

    @Test
    void mixedCaseUserGroupIdIsReusedOnUpdateThroughItsLowercaseForm() throws Exception {
        ElastiCacheUserGroup existing = new ElastiCacheUserGroup();
        existing.setUserGroupId("myusers");
        existing.setEngine("redis");
        existing.setArn("arn");
        existing.setStatus("active");
        when(cache.getUserGroup("myusers")).thenReturn(existing);
        when(cache.setUserGroupMembers("myusers", List.of(), "redis")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::UserGroup", "Group");

        provisioner.provision(r, props("{\"UserGroupId\":\"MyUsers\",\"Engine\":\"redis\",\"UserIds\":[]}"),
                ctx("myusers"));

        verify(cache, never()).createUserGroup(any(), any(), any(), any(), any());
        verify(cache).setUserGroupMembers("myusers", List.of(), "redis");
        assertEquals("myusers", r.getPhysicalId());
    }

    @Test
    void transitEncryptionDoesNotTurnOnIamAuthentication() throws Exception {
        when(cache.createCacheCluster(any())).thenReturn(new CacheCluster("tls", CacheClusterStatus.AVAILABLE,
                "redis", "7.1", new Endpoint("localhost", 6400), Instant.now()));
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Tls");

        provisioner.provision(r, props("{\"ClusterName\":\"tls\",\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1,\"TransitEncryptionEnabled\":true}"),
                ctx(null));

        ArgumentCaptor<ElastiCacheService.CreateCacheClusterRequest> request =
                ArgumentCaptor.forClass(ElastiCacheService.CreateCacheClusterRequest.class);
        verify(cache).createCacheCluster(request.capture());
        assertEquals(AuthMode.NO_AUTH, request.getValue().authMode());
    }

    @Test
    void memcachedClusterWithUnchangedNetworkTypeIsNotReplaced() throws Exception {
        CacheCluster existing = new CacheCluster("mc", CacheClusterStatus.AVAILABLE, "memcached", "1.6",
                new Endpoint("localhost", 6410), Instant.now());
        when(cache.findCacheClusters("mc")).thenReturn(List.of());
        when(memcached.getCacheCluster("mc")).thenReturn(existing);
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Mc");

        provisioner.provision(r, props("{\"ClusterName\":\"mc\",\"Engine\":\"memcached\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1,\"NetworkType\":\"ipv4\"}"),
                ctx("mc"));

        verify(memcached, never()).createCacheCluster(any());
        assertEquals("mc", r.getPhysicalId());
    }

    @Test
    void removingANonDefaultNetworkTypeReplacesAnUnnamedCluster() throws Exception {
        CacheCluster existing = new CacheCluster("old-id", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        existing.setNetworkType("dual_stack");
        when(cache.findCacheClusters("old-id")).thenReturn(List.of(existing));
        when(cache.createCacheCluster(any())).thenAnswer(inv -> {
            ElastiCacheService.CreateCacheClusterRequest req = inv.getArgument(0);
            return new CacheCluster(req.cacheClusterId(), CacheClusterStatus.AVAILABLE, "redis", "7.1",
                    new Endpoint("localhost", 6401), Instant.now());
        });
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        provisioner.provision(r, props("{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"),
                ctx("old-id", "{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1,"
                        + "\"NetworkType\":\"dual_stack\"}"));

        assertNotEquals("old-id", r.getPhysicalId());
        verify(cache).createCacheCluster(any());
    }

    @Test
    void subnetGroupUpdateLeavesATagGivenOutsideTheStack() throws Exception {
        CacheSubnetGroup group = mock(CacheSubnetGroup.class);
        when(group.getName()).thenReturn("my-sng");
        when(cache.modifyCacheSubnetGroup(eq("my-sng"), any(), any())).thenReturn(group);
        Map<String, String> held = new HashMap<>(Map.of("env", "dev"));
        String arn = "arn:aws:elasticache:us-east-1:000000000000:subnetgroup:my-sng";
        when(cache.storedTags(arn)).thenAnswer(call -> new HashMap<>(held));
        when(cache.addTagsToResource(eq(arn), any(), any())).thenAnswer(call -> {
            held.putAll(call.getArgument(1));
            return held;
        });
        when(cache.removeTagsFromResource(eq(arn), any(), any())).thenAnswer(call -> {
            held.keySet().removeAll(call.<List<String>>getArgument(1));
            return held;
        });
        StackResource r = resource("AWS::ElastiCache::SubnetGroup", "Sng");
        String template = "{\"CacheSubnetGroupName\":\"my-sng\",\"Description\":\"d\",\"SubnetIds\":[\"s-1\"],"
                + "\"Tags\":[%s]}";

        provisioner.provision(r, props(template.formatted("{\"Key\":\"team\",\"Value\":\"x\"}")), ctx("my-sng"));
        assertEquals(Map.of("env", "dev", "team", "x"), held);
        verify(cache).modifyCacheSubnetGroup("my-sng", "d", List.of("s-1"));
        r.getAttributes().remove(MovedTags.SNAPSHOT_ATTR);

        provisioner.provision(r, props(template.formatted("")), ctx("my-sng"));
        assertEquals(Map.of("env", "dev"), held);

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(Map.of("env", "dev", "team", "x"), held);
    }

    @Test
    void rollbackHookRestoresPriorSubnetGroupConfigurationAfterLaterResourceFails() throws Exception {
        CacheSubnetGroup existing = mock(CacheSubnetGroup.class);
        when(existing.getName()).thenReturn("my-sng");
        when(existing.getDescription()).thenReturn("old-desc");
        when(existing.getSubnetAvailabilityZones()).thenReturn(Map.of("subnet-1", "us-east-1a"));
        when(cache.describeCacheSubnetGroups("my-sng")).thenReturn(List.of(existing));

        CacheSubnetGroup modified = mock(CacheSubnetGroup.class);
        when(modified.getName()).thenReturn("my-sng");
        when(cache.modifyCacheSubnetGroup(eq("my-sng"), eq("new-desc"), eq(List.of("subnet-2"))))
                .thenReturn(modified);

        StackResource r = resource("AWS::ElastiCache::SubnetGroup", "Sng");
        provisioner.provision(r, props("""
                {"CacheSubnetGroupName":"my-sng","Description":"new-desc","SubnetIds":["subnet-2"]}
                """), ctx("my-sng"));

        assertTrue(provisioner.leavesUndoToTheStack(r));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(cache).modifyCacheSubnetGroup("my-sng", "old-desc", List.of("subnet-1"));
    }

    @Test
    void committedSubnetGroupUpdateClearsRollbackSnapshot() {
        StackResource r = resource("AWS::ElastiCache::SubnetGroup", "Sng");
        r.getAttributes().put("__FlociCacheSubnetGroupUpdateSnapshot", "snapshot-data");
        r.setStatus("UPDATE_COMPLETE");

        UpdateCleanupResult result = provisioner.completeUpdate(r);
        assertFalse(result.applicable());
        assertNull(r.getAttributes().get("__FlociCacheSubnetGroupUpdateSnapshot"));
    }

    @Test
    void inPlaceUserUpdateCanBeRolledBackFromSnapshot() throws Exception {
        ElastiCacheUser existing = new ElastiCacheUser("app", "app", AuthMode.PASSWORD, List.of("pw-old"),
                "on ~* +@all", "redis", "active", Instant.now());
        when(cache.getUser("app")).thenReturn(existing);
        ElastiCacheUser modified = new ElastiCacheUser("app", "app", AuthMode.PASSWORD, List.of("pw-new"),
                "off -@all", "redis", "active", Instant.now());
        when(cache.modifyUser(eq("app"), eq(AuthMode.PASSWORD), eq(List.of("pw-new")), eq("off -@all"), any(), eq("redis")))
                .thenReturn(modified);

        StackResource r = resource("AWS::ElastiCache::User", "AppUser");
        provisioner.provision(r, props("""
                {"UserId":"app","UserName":"app","Engine":"redis","AccessString":"off -@all",
                 "AuthenticationMode":{"Type":"password","Passwords":["pw-new"]}}
                """), ctx("app"));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(cache).modifyUser("app", AuthMode.PASSWORD, List.of("pw-old"), "on ~* +@all", null, "redis");
    }

    @Test
    void inPlaceUserGroupUpdateCanBeRolledBackFromSnapshot() throws Exception {
        ElastiCacheUserGroup existing = new ElastiCacheUserGroup();
        existing.setUserGroupId("team");
        existing.setEngine("redis");
        existing.setUserIds(new LinkedHashSet<>(List.of("u1", "u2")));
        existing.setArn("arn");
        existing.setStatus("active");
        when(cache.getUserGroup("team")).thenReturn(existing);

        ElastiCacheUserGroup modified = new ElastiCacheUserGroup();
        modified.setUserGroupId("team");
        modified.setEngine("redis");
        modified.setUserIds(new LinkedHashSet<>(List.of("u1", "u3")));
        modified.setArn("arn");
        modified.setStatus("active");
        when(cache.setUserGroupMembers(eq("team"), eq(List.of("u1", "u3")), eq("redis"))).thenReturn(modified);

        StackResource r = resource("AWS::ElastiCache::UserGroup", "Group");
        provisioner.provision(r, props("""
                {"UserGroupId":"team","Engine":"redis","UserIds":["u1","u3"]}
                """), ctx("team"));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(cache).setUserGroupMembers("team", List.of("u1", "u2"), "redis");
    }

    @Test
    void committedUserAndUserGroupUpdateClearsRollbackSnapshots() {
        StackResource rUser = resource("AWS::ElastiCache::User", "User");
        rUser.getAttributes().put("__FlociUserUpdateSnapshot", "snapshot-data");
        rUser.setStatus("UPDATE_COMPLETE");
        provisioner.completeUpdate(rUser);
        assertNull(rUser.getAttributes().get("__FlociUserUpdateSnapshot"));

        StackResource rGroup = resource("AWS::ElastiCache::UserGroup", "Group");
        rGroup.getAttributes().put("__FlociUserGroupUpdateSnapshot", "snapshot-data");
        rGroup.setStatus("UPDATE_COMPLETE");
        provisioner.completeUpdate(rGroup);
        assertNull(rGroup.getAttributes().get("__FlociUserGroupUpdateSnapshot"));
    }

    @Test
    void clearUpdateClearsUserAndUserGroupSnapshots() {
        StackResource rUser = resource("AWS::ElastiCache::User", "User");
        rUser.getAttributes().put("__FlociUserUpdateSnapshot", "snapshot-data");
        provisioner.clearUpdate(rUser);
        assertNull(rUser.getAttributes().get("__FlociUserUpdateSnapshot"));

        StackResource rGroup = resource("AWS::ElastiCache::UserGroup", "Group");
        rGroup.getAttributes().put("__FlociUserGroupUpdateSnapshot", "snapshot-data");
        provisioner.clearUpdate(rGroup);
        assertNull(rGroup.getAttributes().get("__FlociUserGroupUpdateSnapshot"));
    }

    @Test
    void clusterDeletedOutsideTheStackIsRecreatedOnUpdate() throws Exception {
        when(cache.findCacheClusters("app-cache")).thenReturn(List.of());
        when(memcached.getCacheCluster("app-cache")).thenThrow(new AwsException("CacheClusterNotFound", "gone", 404));
        when(cache.createCacheCluster(any())).thenReturn(new CacheCluster("app-cache", CacheClusterStatus.AVAILABLE,
                "redis", "7.1", new Endpoint("localhost", 6402), Instant.now()));
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Cluster");

        provisioner.provision(r, props("{\"ClusterName\":\"app-cache\",\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1}"), ctx("app-cache"));

        verify(cache).createCacheCluster(any());
        assertEquals("6402", r.getAttributes().get("RedisEndpoint.Port"));
    }

    @Test
    void renamedSubnetGroupReplacesAndDeletesTheOldOneAfterTheUpdate() throws Exception {
        CacheSubnetGroup created = mock(CacheSubnetGroup.class);
        when(created.getName()).thenReturn("new-sng");
        when(cache.createCacheSubnetGroup(eq("new-sng"), any(), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::ElastiCache::SubnetGroup", "Sng");
        r.setPhysicalId("old-sng");

        r = ProvisionContexts.provisionUpdate(provisioner, r,
                props("{\"CacheSubnetGroupName\":\"new-sng\",\"Description\":\"d\",\"SubnetIds\":[\"s-1\"]}"),
                ctx("old-sng"));

        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old-sng", provisioner.updateCleanupPhysicalId(r));
        provisioner.completeUpdate(r);
        verify(cache).deleteCacheSubnetGroup("old-sng");
    }

    @Test
    void renamedUserGroupReplacesAndDeletesTheOldOne() throws Exception {
        ElastiCacheUserGroup created = new ElastiCacheUserGroup();
        created.setUserGroupId("new-team");
        created.setArn("arn");
        created.setStatus("active");
        when(cache.createUserGroup("new-team", "redis", List.of(), "us-east-1", Map.of())).thenReturn(created);
        StackResource r = resource("AWS::ElastiCache::UserGroup", "Group");
        r.setPhysicalId("old-team");

        r = ProvisionContexts.provisionUpdate(provisioner, r,
                props("{\"UserGroupId\":\"new-team\",\"Engine\":\"redis\",\"UserIds\":[]}"), ctx("old-team"));

        assertTrue(provisioner.hasReplacementUpdate(r));
        provisioner.completeUpdate(r);
        verify(cache).deleteUserGroup("old-team");
    }

    @Test
    void deleteToleratesAlreadyDeletedButPropagatesOtherFailures() {
        doThrow(new AwsException("UserNotFound", "gone", 404))
                .when(cache).deleteUser("gone");
        provisioner.delete("AWS::ElastiCache::User", "gone", "us-east-1");

        doThrow(new AwsException("InvalidUserGroupState", "busy", 400))
                .when(cache).deleteUserGroup("busy");
        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::ElastiCache::UserGroup", "busy", "us-east-1"));
    }

    @Test
    void memcachedClusterRejectsNonexistentSubnetGroup() throws Exception {
        when(memcached.createCacheCluster(any())).thenThrow(new AwsException("CacheSubnetGroupNotFoundFault", "not found", 400));
        StackResource r = resource("AWS::ElastiCache::CacheCluster", "Mc");
        assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("""
                {"ClusterName":"mc","Engine":"memcached","CacheNodeType":"cache.t3.micro","NumCacheNodes":1,"CacheSubnetGroupName":"missing-sng"}
                """), ctx(null)));
    }

    private static final Instant CREATED = Instant.ofEpochMilli(1_700_000_000_123L);
    private static final String GROUP = "AWS::ElastiCache::ReplicationGroup";
    private static final String CLUSTER = "AWS::ElastiCache::CacheCluster";
    private static final String FINAL_SNAPSHOT = "app-cache-1700000000123";

    /** Has the service hold {@code app-cache} of {@code type}, and the snapshots {@code taken} of it. */
    private void holdCache(String type, boolean deleting, String... taken) {
        List<ElastiCacheSnapshot> snapshots = Stream.of(taken).map(name -> {
            ElastiCacheSnapshot snapshot = new ElastiCacheSnapshot();
            snapshot.setSnapshotName(name);
            return snapshot;
        }).toList();
        if (GROUP.equals(type)) {
            ReplicationGroup group = mock(ReplicationGroup.class);
            when(group.getCreatedAt()).thenReturn(CREATED);
            when(group.getStatus()).thenReturn(
                    deleting ? ReplicationGroupStatus.DELETING : ReplicationGroupStatus.AVAILABLE);
            when(cache.getReplicationGroup("app-cache")).thenReturn(group);
            when(cache.describeSnapshots(null, "app-cache", null, null)).thenReturn(snapshots);
        } else {
            when(cache.findCacheClusters("app-cache")).thenReturn(List.of(new CacheCluster("app-cache",
                    deleting ? CacheClusterStatus.DELETING : CacheClusterStatus.AVAILABLE, "redis", "7.1",
                    new Endpoint("localhost", 6400), CREATED)));
            when(cache.describeSnapshots(null, null, "app-cache", null)).thenReturn(snapshots);
        }
    }

    /** A stack's delete of {@code app-cache} by a caller whose policy allows {@code actions} alone. */
    private void deleteAs(String type, String deletionPolicy, String... actions) {
        StackResource resource = resource(type, "Cache");
        resource.setPhysicalId("app-cache");
        resource.setDeletionPolicy(deletionPolicy);
        dispatcher(allowing(actions)).delete(resource, "us-east-1");
    }

    private void createSnapshot(ElastiCacheService service, String type, String name) {
        service.createSnapshot(name, GROUP.equals(type) ? "app-cache" : null, GROUP.equals(type) ? null : "app-cache");
    }

    private void deleteCache(ElastiCacheService service, String type) {
        if (GROUP.equals(type)) {
            service.deleteReplicationGroup("app-cache");
        } else {
            service.deleteCacheCluster("app-cache");
        }
    }

    private static final String[] MAY_SNAPSHOT_AND_DELETE = {"elasticache:CreateSnapshot",
            "elasticache:DeleteReplicationGroup", "elasticache:DeleteCacheCluster"};

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aStackDeleteUnderSnapshotSnapshotsTheCacheBeforeItIsDeleted(String type) {
        holdCache(type, false);

        deleteAs(type, "Snapshot", MAY_SNAPSHOT_AND_DELETE);

        InOrder order = inOrder(cache);
        createSnapshot(order.verify(cache), type, FINAL_SNAPSHOT);
        deleteCache(order.verify(cache), type);
        verify(cache, never()).deleteSnapshot(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aStackDeleteKeepsACacheWhoseSnapshotCannotBeTakenAndTheEarlierOne(String type) {
        holdCache(type, false, FINAL_SNAPSHOT);
        when(cache.createSnapshot(any(), any(), any()))
                .thenThrow(new AwsException("InvalidCacheClusterState", "no running backend", 400));

        AwsException failure = assertThrows(AwsException.class,
                () -> deleteAs(type, "Snapshot", MAY_SNAPSHOT_AND_DELETE));

        assertTrue(failure.getMessage().startsWith("Could not take the final snapshot " + FINAL_SNAPSHOT + "-2 of"),
                failure.getMessage());
        assertTrue(failure.getMessage().endsWith("so it was not deleted: no running backend"), failure.getMessage());
        verify(cache, never()).deleteSnapshot(any());
        deleteCache(verify(cache, never()), type);
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aRetriedStackDeleteTakesAFreshSnapshotAndOnlyThenRemovesTheEarlierOne(String type) {
        holdCache(type, false, FINAL_SNAPSHOT, "app-cache-of-the-user");

        deleteAs(type, "Snapshot", MAY_SNAPSHOT_AND_DELETE);

        InOrder order = inOrder(cache);
        createSnapshot(order.verify(cache), type, FINAL_SNAPSHOT + "-2");
        order.verify(cache).deleteSnapshot(FINAL_SNAPSHOT);
        deleteCache(order.verify(cache), type);
        verify(cache, never()).deleteSnapshot("app-cache-of-the-user");
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aRetriedStackDeleteOfACacheBeingDeletedKeepsItsSnapshotAndTakesNoSecondOne(String type) {
        holdCache(type, true, FINAL_SNAPSHOT);

        deleteAs(type, "Snapshot", MAY_SNAPSHOT_AND_DELETE);

        verify(cache, never()).createSnapshot(any(), any(), any());
        verify(cache, never()).deleteSnapshot(any());
        deleteCache(verify(cache), type);
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aStackDeleteIsRefusedBeforeTheSnapshotWhenTheCallerMayNotTakeIt(String type) {
        holdCache(type, false);
        String[] mayDelete = {"elasticache:DeleteReplicationGroup", "elasticache:DeleteCacheCluster"};

        AwsException refused = assertThrows(AwsException.class, () -> deleteAs(type, "Snapshot", mayDelete));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("elasticache:CreateSnapshot"), refused.getMessage());
        deleteCache(verify(cache, never()), type);

        deleteAs(type, null, mayDelete);
        deleteCache(verify(cache), type);
        verify(cache, never()).createSnapshot(any(), any(), any());
    }

    private static CfnResourceAccess allowing(String... actions) {
        return CfnResourceAccesses.enforcing("""
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(","))));
    }

    private CfnResourceDispatcher dispatcher(CfnResourceAccess access) {
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, access);
    }

    /** An update that replaces {@code app-cache} with {@code new-cache} under {@code updateReplacePolicy}. */
    private StackResource replace(String type, String updateReplacePolicy, CfnResourceAccess access) {
        when(cache.createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class)))
                .thenAnswer(call -> replicationGroup("new-cache", 1));
        when(cache.createCacheCluster(any())).thenAnswer(call -> new CacheCluster("new-cache",
                CacheClusterStatus.AVAILABLE, "redis", "7.1", new Endpoint("localhost", 6401), Instant.now()));
        String before = GROUP.equals(type) ? """
                {"ReplicationGroupId":"app-cache","ReplicationGroupDescription":"d","Engine":"redis",
                 "CacheNodeType":"cache.t3.micro","NumCacheClusters":1}""" : """
                {"ClusterName":"app-cache","Engine":"redis","CacheNodeType":"cache.t3.micro","NumCacheNodes":1}""";
        StackResource resource = dispatcher(access).provision("Cache", type,
                mapper.readTree(before.replace("app-cache", "new-cache")),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack", mapper, value -> value),
                "us-east-1", "000000000000", "my-stack", "app-cache", Map.of(), event -> { }, mapper.readTree(before),
                null, null, null, null, null, updateReplacePolicy);
        resource.setUpdateReplacePolicy(updateReplacePolicy);
        return resource;
    }

    private UpdateCleanupResult cleanUpAfterReplacing(String type, String updateReplacePolicy) {
        StackResource resource = replace(type, updateReplacePolicy, CfnResourceAccesses.unchecked());
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        verify(cache, never()).createSnapshot(any(), any(), any());
        deleteCache(verify(cache, never()), type);
        return dispatcher(CfnResourceAccesses.unchecked()).completeUpdate(resource, "us-east-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aReplacedCacheUnderSnapshotIsSnapshotBeforeItIsDeleted(String type) {
        holdCache(type, false);

        assertTrue(cleanUpAfterReplacing(type, "Snapshot").complete());

        InOrder order = inOrder(cache);
        createSnapshot(order.verify(cache), type, FINAL_SNAPSHOT);
        deleteCache(order.verify(cache), type);
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aReplacedCacheWhoseSnapshotCannotBeTakenStaysOwedItsDeleteWithTheEarlierSnapshot(String type) {
        holdCache(type, false, FINAL_SNAPSHOT);
        when(cache.createSnapshot(any(), any(), any()))
                .thenThrow(new AwsException("InvalidCacheClusterState", "no running backend", 400));

        UpdateCleanupResult cleanup = cleanUpAfterReplacing(type, "Snapshot");

        assertFalse(cleanup.complete());
        assertEquals("app-cache", cleanup.previousPhysicalId());
        assertTrue(cleanup.failureReason().contains("so it was not deleted: no running backend"),
                cleanup.failureReason());
        verify(cache, never()).deleteSnapshot(any());
        deleteCache(verify(cache, never()), type);
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aRetriedCleanupTakesAFreshSnapshotAndOnlyThenRemovesTheEarlierOne(String type) {
        holdCache(type, false, FINAL_SNAPSHOT);

        assertTrue(cleanUpAfterReplacing(type, "Snapshot").complete());

        InOrder order = inOrder(cache);
        createSnapshot(order.verify(cache), type, FINAL_SNAPSHOT + "-2");
        order.verify(cache).deleteSnapshot(FINAL_SNAPSHOT);
        deleteCache(order.verify(cache), type);
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aReplacedCacheUnderAnotherPolicyIsNotSnapshot(String type) {
        holdCache(type, false);

        assertTrue(cleanUpAfterReplacing(type, "Retain").complete());
        deleteCache(verify(cache, never()), type);

        assertTrue(cleanUpAfterReplacing(type, "Delete").complete());
        deleteCache(verify(cache), type);
        verify(cache, never()).createSnapshot(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void aReplacementIsRefusedBeforeTheNewCacheIsMadeWhenTheOldOneMayNotBeSnapshotOrDeleted(String type) {
        holdCache(type, false);
        String[] mayCreate = {"elasticache:CreateReplicationGroup", "elasticache:CreateCacheCluster"};
        String[] mayDelete = {mayCreate[0], mayCreate[1], "elasticache:DeleteReplicationGroup",
                "elasticache:DeleteCacheCluster"};

        StackResource noDelete = replace(type, "Snapshot", allowing(mayCreate));
        StackResource noSnapshot = replace(type, "Snapshot", allowing(mayDelete));

        assertEquals("AccessDenied", noDelete.getErrorCode());
        assertTrue(noDelete.getStatusReason().contains("elasticache:Delete"), noDelete.getStatusReason());
        assertEquals("AccessDenied", noSnapshot.getErrorCode());
        assertTrue(noSnapshot.getStatusReason().contains("elasticache:CreateSnapshot"), noSnapshot.getStatusReason());
        verify(cache, never()).createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
        verify(cache, never()).createCacheCluster(any());

        StackResource retained = replace(type, "Retain", allowing(mayCreate));
        assertEquals("CREATE_COMPLETE", retained.getStatus(), retained.getStatusReason());
        StackResource deleted = replace(type, "Delete", allowing(mayDelete));
        assertEquals("CREATE_COMPLETE", deleted.getStatus(), deleted.getStatusReason());
    }
}
