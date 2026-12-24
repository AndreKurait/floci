package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.LegacyOwnerContract;
import jakarta.enterprise.event.Event;

import java.util.List;
import java.util.Set;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ElastiCache replication groups and users saved before stores kept accounts apart. The other stores were first
 * created after that, so none of them holds a value under a key with no account.
 */
class ElastiCacheLegacyOwnerTest extends LegacyOwnerContract {

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("elasticache-groups.json", "sessions", "elasticache", "replicationgroup:sessions",
                        ElastiCacheLegacyOwnerTest::group),
                Saved.byArn("elasticache-users.json", "app", "elasticache", "user:app",
                        ElastiCacheLegacyOwnerTest::user));
    }

    @Override
    protected Set<String> createdWithAnAccount() {
        return Set.of("elasticache-redis-clusters.json", "elasticache-cache-clusters.json",
                "elasticache-user-groups.json", "elasticache-serverless-caches.json", "elasticache-snapshots.json",
                "elasticache-snapshot-data.json", "elasticache-parameter-groups.json",
                "elasticache-subnet-groups.json");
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

    private static ReplicationGroup group(String arn) {
        ReplicationGroup group = new ReplicationGroup();
        group.setArn(arn);
        return group;
    }

    private static ElastiCacheUser user(String arn) {
        ElastiCacheUser user = new ElastiCacheUser();
        user.setArn(arn);
        return user;
    }
}
