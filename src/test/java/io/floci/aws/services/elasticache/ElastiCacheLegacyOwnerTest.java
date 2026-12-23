package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheParameterGroup;
import io.floci.aws.services.elasticache.model.CacheSubnetGroup;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ElastiCacheUserGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ServerlessCache;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.LegacyOwnerContract;
import jakarta.enterprise.event.Event;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ElastiCache records saved before stores kept accounts apart. A parameter group and a subnet group name no account,
 * so they go where the caches that name them are.
 */
class ElastiCacheLegacyOwnerTest extends LegacyOwnerContract {

    private static final String GROUPS = "elasticache-groups.json";
    private static final String MEMCACHED = "elasticache-cache-clusters.json";
    private static final String PARAMETER_GROUPS = "elasticache-parameter-groups.json";
    private static final String SUBNET_GROUPS = "elasticache-subnet-groups.json";

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn(GROUPS, "sessions", "elasticache", "replicationgroup:sessions",
                        arn -> group(arn, "tuned", null)),
                Saved.byArn("elasticache-redis-clusters.json", "single", "elasticache", "cluster:single",
                        arn -> cluster(arn, null, "private")),
                Saved.byArn(MEMCACHED, "pages", "elasticache", "cluster:pages", arn -> cluster(arn, null, null)),
                Saved.byArn("elasticache-users.json", "app", "elasticache", "user:app",
                        ElastiCacheLegacyOwnerTest::user),
                Saved.byArn("elasticache-user-groups.json", "apps", "elasticache", "usergroup:apps",
                        ElastiCacheLegacyOwnerTest::userGroup),
                Saved.byArn("elasticache-serverless-caches.json", "burst", "elasticache", "serverlesscache:burst",
                        ElastiCacheLegacyOwnerTest::serverless),
                Saved.byArn("elasticache-snapshots.json", "nightly", "elasticache", "snapshot:nightly",
                        ElastiCacheLegacyOwnerTest::snapshot));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower("elasticache-snapshot-data.json", "nightly", "archive"));
    }

    @Override
    protected Set<String> ownerless() {
        return Set.of(PARAMETER_GROUPS, SUBNET_GROUPS);
    }

    @Override
    protected void start(StorageFactory stores) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elasticache().proxyBasePort()).thenReturn(16379);
        when(config.services().elasticache().proxyMaxPort()).thenReturn(16399);
        new ElastiCacheService(mock(ElastiCacheContainerManager.class),
                mock(ElastiCacheMemcachedContainerManager.class), mock(ElastiCacheProxyManager.class),
                mock(ValkeyClusterFormation.class), stores, config, mock(Ec2Service.class), regions,
                mock(KmsService.class), mock(CloudWatchLogsService.class), new ElastiCacheProvisioningIds(),
                mock(Event.class)).migrateLegacyRecords();
    }

    @Test
    void aClusterWithoutAnArnGoesToTheAccountIdItKeeps() {
        CacheCluster cluster = new CacheCluster();
        cluster.setOwnerAccountId(OWNER);
        raw(MEMCACHED).put("pages", cluster);

        start();

        assertEquals(Set.of(OWNER + "/pages"), raw(MEMCACHED).keys());
    }

    /** A parameter group, saved with no Region, is kept in the default one and in that of the caches naming it. */
    @Test
    void aGroupGoesToTheAccountWhoseCachesNameIt() {
        saveCacheOf(OWNER, "eu-west-1");
        raw(MEMCACHED).put("pages", cluster(arn(OWNER, "eu-west-1", "cluster:pages"), null, "public"));
        saveGroups();
        raw(SUBNET_GROUPS).put("public", subnetGroup("public"));

        start();

        assertEquals(Set.of(OWNER + "/" + REGION + "::tuned", OWNER + "/eu-west-1::tuned"),
                raw(PARAMETER_GROUPS).keys());
        assertEquals(Set.of(OWNER + "/private", OWNER + "/public"), raw(SUBNET_GROUPS).keys());
    }

    @Test
    void aGroupThatCachesOfNoOrOfTwoAccountsNameStaysTheDefaultAccounts() {
        for (List<String> accounts : List.of(List.<String>of(), List.of(OWNER, OTHER))) {
            accounts.forEach(account -> saveCacheOf(account, REGION));
            saveGroups();

            start();

            assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + REGION + "::tuned"), raw(PARAMETER_GROUPS).keys());
            assertEquals(Set.of(DEFAULT_ACCOUNT + "/private"), raw(SUBNET_GROUPS).keys());
        }
    }

    @Test
    void aGroupIsNotTakenForTheNamesakeAnotherAccountMadeForItsCaches() {
        saveCacheOf(OWNER, REGION);
        saveGroups();
        CacheParameterGroup ownParameters = parameterGroup("tuned");
        CacheSubnetGroup ownSubnets = subnetGroup("private");
        raw(PARAMETER_GROUPS).put(OWNER + "/" + REGION + "::tuned", ownParameters);
        raw(SUBNET_GROUPS).put(OWNER + "/private", ownSubnets);

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + REGION + "::tuned", OWNER + "/" + REGION + "::tuned"),
                raw(PARAMETER_GROUPS).keys());
        assertEquals(Set.of(DEFAULT_ACCOUNT + "/private", OWNER + "/private"), raw(SUBNET_GROUPS).keys());
        assertSame(ownParameters, raw(PARAMETER_GROUPS).get(OWNER + "/" + REGION + "::tuned").orElseThrow());
        assertSame(ownSubnets, raw(SUBNET_GROUPS).get(OWNER + "/private").orElseThrow());
    }

    /** Saves a replication group of {@code account} that names both groups, under a key with no account. */
    private void saveCacheOf(String account, String region) {
        String id = "sessions-" + account;
        ReplicationGroup group = group(arn(account, region, "replicationgroup:" + id), "tuned", "private");
        group.setRegion(region);
        raw(GROUPS).put(id, group);
    }

    /** As saved before accounts, when a parameter group had no Region either. */
    private void saveGroups() {
        raw(PARAMETER_GROUPS).clear();
        raw(PARAMETER_GROUPS).put("tuned", parameterGroup("tuned"));
        raw(SUBNET_GROUPS).clear();
        raw(SUBNET_GROUPS).put("private", subnetGroup("private"));
    }

    private static String arn(String account, String region, String resource) {
        return "arn:aws:elasticache:" + region + ":" + account + ":" + resource;
    }

    private static ReplicationGroup group(String arn, String parameterGroup, String subnetGroup) {
        ReplicationGroup group = new ReplicationGroup();
        group.setArn(arn);
        group.setCacheParameterGroupName(parameterGroup);
        group.setCacheSubnetGroupName(subnetGroup);
        return group;
    }

    private static CacheCluster cluster(String arn, String parameterGroup, String subnetGroup) {
        CacheCluster cluster = new CacheCluster();
        cluster.setArn(arn);
        cluster.setCacheParameterGroupName(parameterGroup);
        cluster.setCacheSubnetGroupName(subnetGroup);
        return cluster;
    }

    private static ElastiCacheUser user(String arn) {
        ElastiCacheUser user = new ElastiCacheUser();
        user.setArn(arn);
        return user;
    }

    private static ElastiCacheUserGroup userGroup(String arn) {
        ElastiCacheUserGroup group = new ElastiCacheUserGroup();
        group.setArn(arn);
        return group;
    }

    private static ServerlessCache serverless(String arn) {
        ServerlessCache cache = new ServerlessCache();
        cache.setArn(arn);
        return cache;
    }

    private static ElastiCacheSnapshot snapshot(String arn) {
        ElastiCacheSnapshot snapshot = new ElastiCacheSnapshot();
        snapshot.setArn(arn);
        return snapshot;
    }

    private static CacheParameterGroup parameterGroup(String name) {
        CacheParameterGroup group = new CacheParameterGroup();
        group.setName(name);
        return group;
    }

    private static CacheSubnetGroup subnetGroup(String name) {
        CacheSubnetGroup group = new CacheSubnetGroup();
        group.setName(name);
        return group;
    }
}
