package io.floci.aws.services.elasticache;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ElastiCacheUserGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class ElastiCacheTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String RDB = "UkVESVMwMDEx+gl2YWxrZXktdmVyBTguMC4x/w==";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private ElastiCacheService service;

    @BeforeEach
    void setUp() {
        ElastiCacheServiceFixture fixture = new ElastiCacheServiceFixture(this::refusing);
        service = fixture.service;
        ElastiCacheContainerManager containers = fixture.containerManager;
        doAnswer(inv -> ElastiCacheServiceFixture.containerHandle(inv.getArgument(0)))
                .when(containers).tryStart(anyString(), anyString(), anyString(), any());
        when(containers.snapshot(eq("container-source"), any())).thenReturn(RDB);
    }

    /** The in-memory backend, but a {@code put} while {@link #refuse} is set fails as a storage error would. */
    private AccountAwareStorageBackend<?> refusing(AccountAwareStorageBackend<?> real) {
        return mock(AccountAwareStorageBackend.class, invocation -> {
            if (refuse.get() && "put".equals(invocation.getMethod().getName())) {
                throw new IllegalStateException("the store refused the write");
            }
            try {
                return invocation.getMethod().invoke(real, invocation.getArguments());
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
    }

    @Test
    void aRefusedWriteLeavesAUsersStoredTags() {
        ElastiCacheUser user = service.createUser("tag-user", "tagged", AuthMode.PASSWORD,
                List.of("password"), "on ~* +@all", "redis", Map.of("owner", "platform", "env", "prod"));

        assertRefusedWritesLeaveTags(user.getArn(), Map.of("owner", "platform", "env", "prod"));
    }

    @Test
    void aRefusedWriteLeavesAUserGroupsStoredTags() {
        // A valkey group needs no default user; a redis one must hold the user named default.
        ElastiCacheUser user = service.createUser("tag-member", "member", AuthMode.PASSWORD,
                List.of("password"), "on ~* +@all", "valkey");
        ElastiCacheUserGroup group = service.createUserGroup("tag-group", "valkey", List.of(user.getUserId()),
                REGION, Map.of("owner", "platform", "env", "prod"));

        assertRefusedWritesLeaveTags(group.getArn(), Map.of("owner", "platform", "env", "prod"));
    }

    @Test
    void aRefusedWriteLeavesAReplicationGroupsStoredTags() {
        ReplicationGroup group = service.createReplicationGroup("tag-rg", "tags", AuthMode.PASSWORD, null, REGION);
        service.addTagsToResource(group.getArn(), Map.of("owner", "platform", "env", "prod"), REGION);

        assertRefusedWritesLeaveTags(group.getArn(), Map.of("owner", "platform", "env", "prod"));
    }

    @Test
    void aRefusedWriteLeavesACacheClustersStoredTags() {
        CacheCluster cluster = service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                "tag-cc", "redis", null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                null, null, null, null, null, null, null, null, REGION, Map.of("owner", "platform", "env", "prod")));

        assertRefusedWritesLeaveTags(cluster.getArn(), Map.of("owner", "platform", "env", "prod"));
    }

    @Test
    void aRefusedWriteLeavesAParameterGroupsStoredTags() {
        service.createCacheParameterGroup("tag-pg", "redis7", "tags", Map.of("owner", "platform", "env", "prod"));
        String arn = "arn:aws:elasticache:" + REGION + ":000000000000:"
                + ElastiCacheResourceType.PARAMETER_GROUP.prefix() + "tag-pg";

        assertRefusedWritesLeaveTags(arn, Map.of("owner", "platform", "env", "prod"));
    }

    @Test
    void aRefusedWriteLeavesASnapshotsStoredTags() {
        service.createReplicationGroup("source", "snapshot source", AuthMode.PASSWORD, null, REGION);
        ElastiCacheSnapshot snapshot = service.createSnapshot("tag-snap", "source", null);
        service.addTagsToResource(snapshot.getArn(), Map.of("owner", "platform", "env", "prod"), REGION);

        assertRefusedWritesLeaveTags(snapshot.getArn(), Map.of("owner", "platform", "env", "prod"));
    }

    /**
     * A refused TagResource and a refused RemoveTagsFromResource leave the tags the store holds, which the next
     * authorization reads, and a later write starts from them. The no-op write that reads them back is the service's own
     * view of the stored resource.
     */
    private void assertRefusedWritesLeaveTags(String arn, Map<String, String> stored) {
        refuse.set(true);
        assertThrows(IllegalStateException.class,
                () -> service.addTagsToResource(arn, Map.of("env", "dev", "extra", "x"), REGION));
        assertThrows(IllegalStateException.class,
                () -> service.removeTagsFromResource(arn, List.of("owner", "env"), REGION));
        refuse.set(false);

        assertEquals(stored, service.addTagsToResource(arn, Map.of(), REGION));
        assertEquals(Map.of("env", "prod"), service.removeTagsFromResource(arn, List.of("owner"), REGION));
    }
}
