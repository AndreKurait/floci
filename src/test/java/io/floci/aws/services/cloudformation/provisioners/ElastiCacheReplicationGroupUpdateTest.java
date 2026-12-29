package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedService;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.AuthTokenUpdate;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.LogDeliveryConfiguration;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.model.ReplicationGroupStatus;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which calls a stack update of a cache makes, what undoes them, and which changes replace the cache. */
class ElastiCacheReplicationGroupUpdateTest {

    private static final String GROUP = "AWS::ElastiCache::ReplicationGroup";
    private static final String CLUSTER = "AWS::ElastiCache::CacheCluster";
    private static final String NAMED = "\"ReplicationGroupId\":\"app-redis\",";
    private static final ReplicationGroupSettings NO_SETTINGS = ReplicationGroupSettings.unchanged();

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ElastiCacheService cache = mock(ElastiCacheService.class);
    private final ElastiCacheMemcachedService memcached = mock(ElastiCacheMemcachedService.class);
    private final ElastiCacheCfnProvisioner provisioner = new ElastiCacheCfnProvisioner(cache, memcached,
            mock(ElastiCacheKeyAccess.class), mock(CfnOperationCaller.class));
    private final ReplicationGroup group = new ReplicationGroup("app-redis", "d", ReplicationGroupStatus.AVAILABLE,
            AuthMode.NO_AUTH, new Endpoint("localhost", 6420), Instant.now(), 6420);

    @BeforeEach
    void holdTheGroup() {
        group.setNumCacheClusters(2);
        when(cache.getReplicationGroup("app-redis")).thenReturn(group);
        when(cache.modifyReplicationGroup(any(), any(), any(), anyBoolean(), any(AuthTokenUpdate.class), any(),
                any(), any()))
                .thenReturn(group);
        when(cache.changeReplicaCount(any(), anyInt(), any(), anyBoolean())).thenAnswer(call -> {
            group.setNumCacheClusters(call.<Integer>getArgument(1) + 1);
            return group;
        });
        when(cache.createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class)))
                .thenAnswer(call -> new ReplicationGroup("new", "d", ReplicationGroupStatus.AVAILABLE,
                        AuthMode.NO_AUTH, new Endpoint("localhost", 6421), Instant.now(), 6421));
    }

    private static String group(String properties) {
        return "{\"ReplicationGroupDescription\":\"d\"" + (properties.isBlank() ? "" : ",") + properties + "}";
    }

    private CfnResourceDispatcher dispatcher(CfnResourceAccess access) {
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, access);
    }

    private static CfnResourceAccess allowing(String... actions) {
        return CfnResourceAccesses.enforcing("""
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(
                Stream.of(actions).map(action -> "\"elasticache:" + action + "\"").collect(Collectors.joining(","))));
    }

    private StackResource update(CfnResourceAccess access, String type, String before, String after, String policy) {
        JsonNode updatePolicy = policy == null ? null : mapper.readTree(policy);
        return dispatcher(access).provision("Cache", type, mapper.readTree(after),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack", mapper,
                        value -> value),
                "us-east-1", "000000000000", "my-stack", "app-redis", Map.of(), event -> { }, mapper.readTree(before),
                updatePolicy, updatePolicy);
    }

    private StackResource update(String before, String after) {
        return update(CfnResourceAccesses.unchecked(), GROUP, group(before), group(after), null);
    }

    private StackResource updated(String before, String after) {
        StackResource resource = update(before, after);
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        assertEquals("app-redis", resource.getPhysicalId());
        return resource;
    }

    private void verifyModified(List<String> add, List<String> remove, ReplicationGroupSettings settings,
                                List<String> securityGroupIds, List<LogDeliveryConfiguration> logDelivery) {
        verify(cache).modifyReplicationGroup("app-redis", add, remove, false, AuthTokenUpdate.NONE, settings,
                securityGroupIds, logDelivery);
    }

    private void verifyNothingModified() {
        verify(cache, never()).modifyReplicationGroup(any(), any(), any(), anyBoolean(),
                any(AuthTokenUpdate.class), any(), any(), any());
    }

    private void verifyCreated(boolean created) {
        verify(cache, times(created ? 1 : 0))
                .createReplicationGroup(any(ElastiCacheService.CreateReplicationGroupRequest.class));
    }

    @Test
    void theUserGroupsAreAddedAndRemovedAndPutBack() {
        group.setUserGroupIds(new LinkedHashSet<>(List.of("readers", "writers")));

        StackResource resource = updated("\"UserGroupIds\":[\"readers\",\"writers\"]",
                "\"UserGroupIds\":[\"Writers\",\"Admins\"]");
        verifyModified(List.of("admins"), List.of("readers"), NO_SETTINGS, null, null);

        assertTrue(provisioner.rollbackUpdate(resource));
        verifyModified(List.of("readers"), List.of("admins"), NO_SETTINGS, null, null);
    }

    @Test
    void theSnapshotSettingsAndTheSecurityGroupsAreChangedAndPutBack() {
        group.setSecurityGroupIds(List.of("sg-1"));
        group.setSnapshotRetentionLimit(1);
        group.setSnapshotWindow("03:00-04:00");

        StackResource resource = updated("""
                "SecurityGroupIds":["sg-1"],"SnapshotRetentionLimit":1,"SnapshotWindow":"03:00-04:00"\
                """, """
                "SecurityGroupIds":["sg-2"],"SnapshotRetentionLimit":"5","SnapshotWindow":"05:00-06:00"\
                """);
        verifyModified(null, null, new ReplicationGroupSettings(null, null, 5, "05:00-06:00"), List.of("sg-2"), null);

        assertTrue(provisioner.rollbackUpdate(resource));
        verifyModified(null, null, new ReplicationGroupSettings(null, null, 1, "03:00-04:00"), List.of("sg-1"), null);
    }

    @Test
    void whatATemplateDropsGoesBackToWhatACreatedGroupHas() {
        group.setTransitEncryptionEnabled(true);
        group.setTransitEncryptionMode("preferred");
        group.setUserGroupIds(new LinkedHashSet<>(List.of("readers")));
        group.setSecurityGroupIds(List.of("sg-1"));
        group.setSnapshotRetentionLimit(5);
        group.setSnapshotWindow("05:00-06:00");
        group.setAutoMinorVersionUpgrade(false);
        group.setPreferredMaintenanceWindow("sun:23:00-mon:01:30");
        group.setNotificationTopicArn("arn:aws:sns:us-east-1:000000000000:cache-alerts");
        group.setIpDiscovery("ipv6");
        group.setLogDeliveryConfigurations(List.of(new LogDeliveryConfiguration("slow-log", "cloudwatch-logs",
                "/cache/slow", null, "json", "active", null)));

        updated("""
                "TransitEncryptionEnabled":true,"TransitEncryptionMode":"preferred","UserGroupIds":["readers"],
                "SecurityGroupIds":["sg-1"],"SnapshotRetentionLimit":5,"SnapshotWindow":"05:00-06:00",
                "AutoMinorVersionUpgrade":false,"PreferredMaintenanceWindow":"sun:23:00-mon:01:30",
                "NotificationTopicArn":"arn:aws:sns:us-east-1:000000000000:cache-alerts","IpDiscovery":"ipv6",
                "LogDeliveryConfigurations":[{"LogType":"slow-log","LogFormat":"json",
                 "DestinationType":"cloudwatch-logs",
                 "DestinationDetails":{"CloudWatchLogsDetails":{"LogGroup":"/cache/slow"}}}]
                """, "\"TransitEncryptionEnabled\":true");

        verifyModified(null, List.of("readers"), new ReplicationGroupSettings(null, null, 0, "00:00-01:00", "required",
                null, true, "mon:00:00-mon:03:00", "", "ipv4", null), List.of(), List.of());
    }

    @Test
    void aDroppedEncryptionInTransitIsAskedToBeTurnedOff() {
        group.setTransitEncryptionEnabled(true);
        group.setTransitEncryptionMode("required");

        updated("\"TransitEncryptionEnabled\":true", "");

        // The service refuses it, which fails the update.
        verifyModified(null, null, new ReplicationGroupSettings(null, null, null, null, null, false), null, null);
    }

    @Test
    void whatTheUpdateLeavesIsNotWrittenThoughTheGroupHasAnother() {
        group.setUserGroupIds(new LinkedHashSet<>(List.of("added-outside")));
        group.setSnapshotRetentionLimit(9);
        group.setNumCacheClusters(3);
        String same = "\"UserGroupIds\":[\"readers\"],\"SnapshotRetentionLimit\":1,\"NumCacheClusters\":2";

        updated(same, same);

        verifyNothingModified();
        verify(cache, never()).changeReplicaCount(any(), anyInt(), any(), anyBoolean());
    }

    @ParameterizedTest
    @CsvSource({"2, 4, true", "4, 2, false"})
    void theNumberOfNodesIsAReplicaCount(int before, int after, boolean increase) {
        group.setNumCacheClusters(before);

        StackResource resource = updated("\"NumCacheClusters\":" + before, "\"NumCacheClusters\":" + after);
        verifyNothingModified();
        verify(cache).changeReplicaCount("app-redis", after - 1, true, increase);

        assertTrue(provisioner.rollbackUpdate(resource));
        verify(cache).changeReplicaCount("app-redis", before - 1, true, !increase);
        assertEquals(before, group.getNumCacheClusters());
    }

    @Test
    void aChangeWhoseTagsCannotBeMovedIsUndone() {
        doThrow(new AwsException("InvalidARN", "no tags today", 400)).when(cache).addTagsToResource(any(), any(), any());

        StackResource resource = update("\"SnapshotRetentionLimit\":0", """
                "SnapshotRetentionLimit":5,"NumCacheClusters":3,"Tags":[{"Key":"team","Value":"cache"}]
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        verifyModified(null, null, new ReplicationGroupSettings(null, null, 5, null), null, null);
        verifyModified(null, null, new ReplicationGroupSettings(null, null, 0, null), null, null);
        assertEquals(2, group.getNumCacheClusters());
    }

    @Test
    void anUndoThatFailsIsNotReportedAsRolledBack() {
        StackResource resource = updated("\"SnapshotRetentionLimit\":0", "\"SnapshotRetentionLimit\":5");
        when(cache.modifyReplicationGroup(any(), any(), any(), anyBoolean(), any(AuthTokenUpdate.class), any(),
                any(), any()))
                .thenThrow(new AwsException("InvalidReplicationGroupState", "busy", 400)).thenReturn(group);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
        // What puts it back is kept for the next attempt.
        assertTrue(provisioner.rollbackUpdate(resource));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'\"UserGroupIds\":[\"readers\"]' | CreateReplicationGroup | ModifyReplicationGroup",
        "'\"NumCacheClusters\":3' | ModifyReplicationGroup | IncreaseReplicaCount",
        "'\"NumCacheClusters\":1' | ModifyReplicationGroup | DecreaseReplicaCount"})
    void aCallerWithoutThePermissionOfTheCallChangesNothing(String after, String allowed, String needed) {
        StackResource refused = update(allowing(allowed), GROUP, group("\"NumCacheClusters\":2"), group(after), null);

        assertEquals("AccessDenied", refused.getErrorCode(), refused.getStatusReason());
        assertTrue(refused.getStatusReason().contains("elasticache:" + needed), refused.getStatusReason());
        verifyNothingModified();
        verify(cache, never()).changeReplicaCount(any(), anyInt(), any(), anyBoolean());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"AuthToken\":\"a-token-of-sixteen-or-more\"", "\"NumNodeGroups\":3",
        "\"NodeGroupConfiguration\":[{\"NodeGroupId\":\"0001\",\"Slots\":\"0-16383\"}],\"ReplicasPerNodeGroup\":2"})
    void aChangeThatAwsAnswersWithAnotherGroupReplacesIt(String after) {
        StackResource replaced = update("", after);
        assertEquals("CREATE_COMPLETE", replaced.getStatus(), replaced.getStatusReason());
        assertTrue(provisioner.hasReplacementUpdate(replaced));
        verifyCreated(true);

        StackResource refused = update(NAMED + "\"Port\":6379", NAMED + "\"Port\":6379," + after);
        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("requires a new ReplicationGroupId"), refused.getStatusReason());
        verifyCreated(true);
        verifyNothingModified();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'\"NumNodeGroups\":2' | '\"NumNodeGroups\":3' | NumNodeGroups",
        "'\"ReplicasPerNodeGroup\":1' | '\"ReplicasPerNodeGroup\":2' | ReplicasPerNodeGroup",
        "'\"AutomaticFailoverEnabled\":true' | '' | AutomaticFailoverEnabled",
        "'\"CacheNodeType\":\"cache.t3.micro\"' | '' | CacheNodeType",
        "'\"NumCacheClusters\":2' | '' | NumCacheClusters"})
    void aChangeThatNeitherAppliesNorReplacesIsNamed(String before, String after, String ignored) {
        List<String> warnings = LogCapture.formattedFromThisThread(ElastiCacheCfnProvisioner.class, () -> {
            StackResource resource = update(CfnResourceAccesses.unchecked(), GROUP, group(before), group(after),
                    "{\"UseOnlineResharding\":\"true\"}");
            assertEquals("app-redis", resource.getPhysicalId(), resource.getStatusReason());
        });

        assertEquals(List.of("ElastiCache replication group app-redis: in-place modification is not supported, "
                + "changes to " + ignored + " are ignored"), warnings);
        verifyCreated(false);
        verifyNothingModified();
    }

    @ParameterizedTest
    @ValueSource(strings = {GROUP, CLUSTER})
    void theRollbackOfAnUpdateThatChangedNothingHasNothingToUndo(String type) {
        CacheCluster cluster = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        when(cache.findCacheClusters("app-redis")).thenReturn(List.of(cluster));
        String before = "{\"ReplicationGroupDescription\":\"d\",\"Engine\":\"redis\",\"NumCacheNodes\":1,"
                + "\"CacheNodeType\":\"cache.t3.micro\"}";

        StackResource resource = update(CfnResourceAccesses.unchecked(), type, before,
                before.replace("micro", "small"), null);

        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        assertTrue(provisioner.rollbackUpdate(resource));
        verifyNothingModified();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"'' | true", "'\"PreferredAvailabilityZone\":\"us-east-1a\"' | false"})
    void anotherNumberOfCacheNodesReplacesAClusterThatNamesNoZone(String zone, boolean replaces) {
        CacheCluster cluster = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        cluster.setNumCacheNodes(1);
        when(cache.findCacheClusters("app-redis")).thenReturn(List.of(cluster));
        when(cache.createCacheCluster(any())).thenReturn(cluster);
        ObjectNode before = (ObjectNode) mapper.readTree("{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\"}");
        mapper.readTree("{" + zone + "}").properties().forEach(p -> before.set(p.getKey(), p.getValue()));
        String after = before.deepCopy().put("NumCacheNodes", 2).toString();

        StackResource resource = update(CfnResourceAccesses.unchecked(), CLUSTER,
                before.put("NumCacheNodes", 1).toString(), after, null);

        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        assertEquals(replaces, provisioner.hasReplacementUpdate(resource));
        assertEquals(replaces ? Map.of("NumCacheNodes", CfnReplacement.ALWAYS) : Map.of(),
                provisioner.conditionalReplacements(CLUSTER, before, mapper.readTree(after)));
    }

    /** A cluster with the security group {@code sg-1}, which the service that {@code engine} has finds. */
    private CacheCluster holdCluster(String engine) {
        CacheCluster cluster = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, engine, "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        cluster.setNumCacheNodes(1);
        cluster.setSecurityGroupIds(List.of("sg-1"));
        boolean served = "memcached".equals(engine);
        when(cache.findCacheClusters("app-redis")).thenReturn(served ? List.of() : List.of(cluster));
        when(memcached.getCacheCluster("app-redis")).thenReturn(served ? cluster : null);
        return cluster;
    }

    private StackResource updateCluster(CfnResourceAccess access, String engine, String before, String after) {
        String template = "{\"Engine\":\"" + engine + "\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":1%s}";
        return update(access, CLUSTER, template.formatted(before), template.formatted(after), null);
    }

    private static String groups(String... ids) {
        return Stream.of(ids).map(id -> "\"" + id + "\"")
                .collect(Collectors.joining(",", ",\"VpcSecurityGroupIds\":[", "]"));
    }

    private void verifyClusterGroups(String engine, int times, String... ids) {
        boolean served = "memcached".equals(engine);
        verify(cache, times(served ? 0 : times)).setCacheClusterSecurityGroups("app-redis", List.of(ids));
        verify(memcached, times(served ? times : 0)).setSecurityGroups("app-redis", List.of(ids));
    }

    private void verifyNoClusterGroups() {
        verify(cache, never()).setCacheClusterSecurityGroups(any(), any());
        verify(memcached, never()).setSecurityGroups(any(), any());
    }

    // Catches: a stack update that reports other security groups while the old ones go on deciding who connects.
    @ParameterizedTest
    @ValueSource(strings = {"redis", "valkey", "memcached"})
    void theSecurityGroupsOfAClusterAreChangedAndPutBack(String engine) {
        holdCluster(engine);

        StackResource resource = updateCluster(CfnResourceAccesses.unchecked(), engine, groups("sg-1"),
                groups("sg-2", "sg-3"));
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        verifyClusterGroups(engine, 1, "sg-2", "sg-3");
        verifyClusterGroups(engine, 0, "sg-1");

        assertTrue(provisioner.rollbackUpdate(resource));
        verifyClusterGroups(engine, 1, "sg-1");
        assertTrue(provisioner.rollbackUpdate(resource));
        verifyClusterGroups(engine, 1, "sg-1");
    }

    @Test
    void aClusterWhoseTemplateDropsItsSecurityGroupsHasNoneOfItsOwn() {
        holdCluster("redis");

        updateCluster(CfnResourceAccesses.unchecked(), "redis", groups("sg-1"), "");

        verifyClusterGroups("redis", 1);
    }

    @Test
    void theSecurityGroupsOfAClusterThatTheUpdateLeavesAreNotWritten() {
        holdCluster("redis").setSecurityGroupIds(List.of("sg-given-outside"));

        StackResource resource = updateCluster(CfnResourceAccesses.unchecked(), "redis", groups("sg-1"),
                groups("sg-1") + ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"cache\"}]");
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        verify(cache).addTagsToResource(any(), any(), any());

        assertTrue(provisioner.rollbackUpdate(resource));
        verifyNoClusterGroups();
    }

    @Test
    void aClusterWhoseTagsCannotBeMovedGetsItsSecurityGroupsBack() {
        holdCluster("redis");
        doThrow(new AwsException("InvalidARN", "no tags today", 400))
                .when(cache).addTagsToResource(any(), any(), any());

        StackResource resource = updateCluster(CfnResourceAccesses.unchecked(), "redis", groups("sg-1"),
                groups("sg-2") + ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"cache\"}]");

        assertEquals("CREATE_FAILED", resource.getStatus());
        verifyClusterGroups("redis", 1, "sg-2");
        verifyClusterGroups("redis", 1, "sg-1");
    }

    @Test
    void anUndoOfAClustersSecurityGroupsThatFailsIsKeptForTheNextAttempt() {
        holdCluster("redis");
        StackResource resource = updateCluster(CfnResourceAccesses.unchecked(), "redis", groups("sg-1"),
                groups("sg-2"));
        doThrow(new AwsException("InvalidCacheClusterState", "busy", 400)).doNothing()
                .when(cache).setCacheClusterSecurityGroups("app-redis", List.of("sg-1"));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
        assertTrue(provisioner.rollbackUpdate(resource));
        verifyClusterGroups("redis", 2, "sg-1");
    }

    @Test
    void aCallerWithoutModifyCacheClusterChangesNoSecurityGroups() {
        holdCluster("redis");

        StackResource refused = updateCluster(allowing("CreateCacheCluster", "AddTagsToResource"), "redis",
                groups("sg-1"), groups("sg-2"));
        assertEquals("AccessDenied", refused.getErrorCode(), refused.getStatusReason());
        assertTrue(refused.getStatusReason().contains("elasticache:ModifyCacheCluster"), refused.getStatusReason());
        verifyNoClusterGroups();

        StackResource allowed = updateCluster(allowing("ModifyCacheCluster"), "redis", groups("sg-1"),
                groups("sg-2"));
        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verifyClusterGroups("redis", 1, "sg-2");
    }

    /** The previous properties include what the failed update tried to give, and the group has one shard. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'\"NumNodeGroups\":1' | '\"NumNodeGroups\":1' | false",
        "'\"NumNodeGroups\":3' | '\"NumNodeGroups\":3' | false",
        "'\"NodeGroupConfiguration\":[{\"NodeGroupId\":\"0001\"}]' "
                + "| '\"NodeGroupConfiguration\":[{\"NodeGroupId\":\"0001\"}]' | false",
        "'\"NumNodeGroups\":3' | '' | false",
        "'\"NumNodeGroups\":1' | '\"NumNodeGroups\":3' | true",
        "'' | '\"AuthToken\":\"a-token-of-sixteen-or-more\"' | true"})
    void theUpdateAfterOneThatIsNotUndoneReplacesTheGroupOnlyForAnotherValue(String before, String after,
                                                                            boolean replaces) {
        List<String> warnings = LogCapture.formattedFromThisThread(ElastiCacheCfnProvisioner.class, () -> {
            StackResource resource = updateAfterOneNotUndone(GROUP, group(before), group(after));
            assertEquals(replaces, provisioner.hasReplacementUpdate(resource));
        });

        verifyCreated(replaces);
        assertEquals(before.equals(after) || replaces ? List.of() : List.of("ElastiCache replication group app-redis: "
                + "in-place modification is not supported, changes to NumNodeGroups are ignored"), warnings);
        if (before.equals(after)) {
            updateAfterOneNotUndone(GROUP, group(NAMED + before), group(NAMED + after));
            verifyCreated(false);
        }
    }

    @ParameterizedTest
    @CsvSource({"1, 1, false", "2, 1, false", "1, 2, true"})
    void theUpdateAfterOneThatIsNotUndoneReplacesTheClusterOnlyForAnotherNumber(int before, int after,
                                                                               boolean replaces) {
        CacheCluster cluster = new CacheCluster("app-redis", CacheClusterStatus.AVAILABLE, "redis", "7.1",
                new Endpoint("localhost", 6400), Instant.now());
        cluster.setNumCacheNodes(1);
        when(cache.findCacheClusters("app-redis")).thenReturn(List.of(cluster));
        when(cache.createCacheCluster(any())).thenReturn(cluster);
        String template = "{\"Engine\":\"redis\",\"CacheNodeType\":\"cache.t3.micro\",\"NumCacheNodes\":%d}";

        StackResource resource = updateAfterOneNotUndone(CLUSTER, template.formatted(before),
                template.formatted(after));

        assertEquals(replaces, provisioner.hasReplacementUpdate(resource));
    }

    /** The engine says that every property changed when the update before failed and was not undone. */
    private StackResource updateAfterOneNotUndone(String type, String before, String after) {
        JsonNode prior = mapper.readTree(before);
        JsonNode properties = mapper.readTree(after);
        StackResource resource = dispatcher(CfnResourceAccesses.unchecked()).provision("Cache", type, properties,
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack", mapper,
                        value -> value),
                "us-east-1", "000000000000", "my-stack", "app-redis",
                Map.of("__FlociHandlerUndoOwed", "true"), event -> { }, prior,
                PropertyChanges.between(type, true, prior, properties).withMoved(change -> true));
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        return resource;
    }
}
