package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerHandle;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.ServerlessCache;
import io.floci.aws.services.elasticache.model.ServerlessCacheSnapshot;
import io.floci.aws.services.elasticache.proxy.ElastiCacheAuthProxy;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.NamedVpcs;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageJson;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class ElastiCacheServerlessServiceTest {
    private ElastiCacheServerlessService service;
    private ElastiCacheService runtime;
    private ElastiCacheMemcachedService memcached;
    private ElastiCacheContainerManager containers;
    private ElastiCacheProxyManager proxies;
    private StorageFactory factory;
    private EmulatorConfig config;
    private RegionResolver resolver;
    private Ec2Service ec2;
    private KmsService kms;
    private RequestContext context;
    private final Map<String, AccountAwareStorageBackend<?>> stores = new ConcurrentHashMap<>();
    @TempDir
    Path directory;

    @BeforeEach
    void setUp() {
        factory = mock(StorageFactory.class);
        context = new RequestContext();
        context.setAccountId("000000000000");
        context.setRegion("us-east-1");
        Instance<RequestContext> requestInstance = mock(Instance.class);
        when(requestInstance.get()).thenReturn(context);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(invocation -> stores.computeIfAbsent(
                invocation.getArgument(1), file -> {
                    AccountAwareStorageBackend<?> store = new AccountAwareStorageBackend<>(new InMemoryStorage<>(),
                            requestInstance, "000000000000");
                    return "elasticache-serverless-caches.json".equals(file)
                            || "elasticache-serverless-snapshots.json".equals(file)
                            || "elasticache-serverless-snapshot-data.json".equals(file) ? spy(store) : store;
                }));
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig settings = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(settings);
        when(settings.proxyBasePort()).thenReturn(17400);
        when(settings.proxyMaxPort()).thenReturn(17401);
        when(settings.defaultImage()).thenReturn("valkey/valkey:8");
        when(settings.defaultMemcachedImage()).thenReturn("memcached:1.6");
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        resolver = spy(new RegionResolver("us-east-1", "000000000000"));
        doAnswer(invocation -> context.getAccountId()).when(resolver).getAccountId();
        doAnswer(invocation -> context.getRegion()).when(resolver).getRegion();
        containers = mock(ElastiCacheContainerManager.class);
        when(containers.tryStart(anyString(), anyString(), any())).thenReturn(
                new ElastiCacheContainerHandle("container", "backing", "localhost", 6379));
        proxies = mock(ElastiCacheProxyManager.class);
        ec2 = mock(Ec2Service.class);
        when(ec2.describeSubnets(anyString(), anyList(), anyMap())).thenAnswer(invocation -> {
            List<String> ids = invocation.getArgument(1);
            return ids.stream().filter(id -> id.equals("subnet-local")).map(id -> {
                Subnet subnet = new Subnet();
                subnet.setSubnetId(id);
                subnet.setVpcId("vpc-local");
                return subnet;
            }).toList();
        });
        when(ec2.describeSecurityGroups(anyString(), anyList(), anyList(), anyMap())).thenAnswer(invocation -> {
            List<String> ids = invocation.getArgument(1);
            return ids.stream().filter(id -> id.equals("sg-local") || id.equals("sg-new")).map(id -> {
                SecurityGroup group = new SecurityGroup();
                group.setGroupId(id);
                group.setVpcId("vpc-local");
                return group;
            }).toList();
        });
        kms = mock(KmsService.class);
        when(kms.describeKey(anyString(), anyString())).thenThrow(new AwsException("NotFoundException", "Missing key", 400));
        runtime = new ElastiCacheService(containers,
                mock(ElastiCacheMemcachedContainerManager.class), proxies, mock(ValkeyClusterFormation.class), factory,
                config, ec2, resolver, kms, mock(CloudWatchLogsService.class), new ElastiCacheProvisioningIds(), mock(Event.class));
        memcached = new ElastiCacheMemcachedService(mock(ElastiCacheMemcachedContainerManager.class), factory,
                config, new ElastiCacheProvisioningIds(), resolver);
        service = new ElastiCacheServerlessService(factory, resolver, runtime, memcached);
        runtime.createUser("alice", "alice", AuthMode.PASSWORD, List.of("password-a"), "on ~* +@all", "valkey");
        runtime.createUser("bob", "bob", AuthMode.PASSWORD, List.of("password-b"), "on ~* +@all", "valkey");
        runtime.createUserGroup("team", "valkey", List.of("alice"), "us-east-1");
    }

    private ElastiCacheServerlessService.CreateServerlessCacheRequest create(String name, String engine, String group) {
        return new ElastiCacheServerlessService.CreateServerlessCacheRequest(name, engine, null, "description",
                List.of("subnet-local"), List.of("sg-local"), group, null, null, 0, null, List.of(),
                Map.of("team", "local"));
    }

    private ElastiCacheServerlessService.ModifyServerlessCacheRequest modify(String name, String group, Boolean remove) {
        return new ElastiCacheServerlessService.ModifyServerlessCacheRequest(name, "updated", null, null,
                List.of("sg-new"), group, remove, null, null, null);
    }

    private void error(String code, Runnable action) {
        assertEquals(code, assertThrows(AwsException.class, action::run).getErrorCode());
    }

    @Test
    void aTaggingActionFindsOnlyTheServerlessCacheWithThatArn() {
        String arn = service.createServerlessCache(create("tagged", "valkey", null)).getArn();
        assertEquals(Map.of("team", "local"), service.listTagsForResource(arn, "us-east-1"));

        String capitals = arn.replace(":tagged", ":TaGgEd");
        error("ServerlessCacheNotFoundFault", () -> service.listTagsForResource(capitals, "us-east-1"));
        error("ServerlessCacheNotFoundFault", () -> service.addTagsToResource(capitals, Map.of("team", "red"),
                "us-east-1"));
        error("ServerlessCacheNotFoundFault", () -> service.removeTagsFromResource(capitals, List.of("team"),
                "us-east-1"));
        assertEquals(Map.of("team", "local"), service.listTagsForResource(arn, "us-east-1"));
    }

    /**
     * IAM reads the tags of the serverless cache whose ARN it is, as the handlers find it, as a copy; an ARN in another
     * letter case, of another Region, account or kind, or naming no serverless cache, has none.
     */
    @Test
    void storedTagsReadTheServerlessCacheTheArnNames() {
        String arn = service.createServerlessCache(create("tagged", "valkey", null)).getArn();

        assertEquals(Map.of("team", "local"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(":tagged", ":TaGgEd")));
        service.storedTags(arn).put("forged", "yes");
        assertEquals(Map.of("team", "local"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(":us-east-1:", ":eu-west-1:")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":000000000000:", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":serverlesscache:", ":cluster:")));
        assertEquals(Map.of(), service.storedTags(arn + "-missing"));
        assertEquals(Map.of(), service.storedTags("not-an-arn"));
    }

    @Test
    void createsHiddenRuntimeMutatesMetadataAndReleasesPortOnDelete() {
        ServerlessCache cache = service.createServerlessCache(create("cache", "valkey", "team"));
        assertEquals("available", cache.getStatus());
        assertEquals(cache.getEndpoint(), cache.getReaderEndpoint());
        assertTrue(runtime.findCacheClusters(null).isEmpty());
        error("CacheClusterNotFound", () -> runtime.deleteCacheCluster(cache.getBackingCacheClusterId()));
        error("InvalidUserGroupState", () -> runtime.deleteUserGroup("team"));
        ServerlessCache updated = service.modifyServerlessCache(modify("cache", null, null));
        assertEquals(cache.getEndpoint(), updated.getEndpoint());
        assertEquals(cache.getBackingCacheClusterId(), updated.getBackingCacheClusterId());
        assertEquals("updated", updated.getDescription());
        assertEquals(List.of("sg-new"), updated.getSecurityGroupIds());
        error("ServerlessCacheAlreadyExistsFault", () -> service.createServerlessCache(create("cache", "valkey", "team")));
        assertEquals(List.of("us-east-1/cache"), List.copyOf(runtime.getUserGroup("team").getServerlessCacheEngines().keySet()));
        service.deleteServerlessCache("cache");
        assertTrue(service.describeServerlessCaches(null).isEmpty());
        runtime.deleteUserGroup("team");
        ServerlessCache replacement = service.createServerlessCache(create("replacement", "valkey", null));
        assertEquals(cache.getEndpoint().port(), replacement.getEndpoint().port());
    }

    @Test
    void deleteIsRetryableAfterBackingWasAlreadyRemoved() {
        ServerlessCache cache = service.createServerlessCache(create("cache", "valkey", "team"));
        runtime.deleteServerlessBacking(cache.getBackingCacheClusterId());
        service.deleteServerlessCache("cache");
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("cache"));
        runtime.deleteUserGroup("team");
    }

    @Test
    void listingSurvivesACacheWhoseBackingIsMissing() {
        ServerlessCache broken = service.createServerlessCache(create("broken", "valkey", null));
        service.createServerlessCache(create("healthy", "valkey", null));
        runtime.deleteServerlessBacking(broken.getBackingCacheClusterId());
        assertEquals(2, service.describeServerlessCaches(null).size());
    }

    @Test
    void resetReleasesBackingClustersAndUserGroupAttachments() {
        ServerlessCache cache = service.createServerlessCache(create("cache", "valkey", "team"));
        service.clear();
        assertTrue(service.describeServerlessCaches(null).isEmpty());
        error("CacheClusterNotFound", () -> runtime.deleteServerlessBacking(cache.getBackingCacheClusterId()));
        runtime.deleteUserGroup("team");
    }

    @Test
    void credentialsReadLiveMembershipAndUpdatedUserGroup() {
        ServerlessCache cache = service.createServerlessCache(create("cache", "valkey", "team"));
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator = ArgumentCaptor.forClass(
                ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxies).startProxy(eq(cache.getBackingCacheClusterId()), any(), anyInt(), anyString(), anyInt(),
                validator.capture(), eq("cache"));
        assertTrue(validator.getValue().validatePassword("alice", "password-a"));
        assertFalse(validator.getValue().validatePassword("bob", "password-b"));
        runtime.modifyUserGroup("team", List.of("bob"), List.of("alice"), null);
        assertFalse(validator.getValue().validatePassword("alice", "password-a"));
        assertTrue(validator.getValue().validatePassword("bob", "password-b"));
        runtime.modifyUser("bob", AuthMode.PASSWORD, List.of("password-b-updated"), null, null, null);
        assertFalse(validator.getValue().validatePassword("bob", "password-b"));
        assertTrue(validator.getValue().validatePassword("bob", "password-b-updated"));
        runtime.createUserGroup("other", "valkey", List.of("alice"), "us-east-1");
        service.modifyServerlessCache(modify("cache", "other", false));
        assertTrue(validator.getValue().validatePassword("alice", "password-a"));
        assertFalse(validator.getValue().validatePassword("bob", "password-b"));
        assertTrue(List.copyOf(runtime.getUserGroup("team").getServerlessCacheEngines().keySet()).isEmpty());
        service.modifyServerlessCache(modify("cache", null, true));
        assertFalse(validator.getValue().hasMembers());
    }

    @Test
    void modifyUserAccessStringIsAppliedToOpenSessionsOfServerlessCache() {
        ServerlessCache cache = service.createServerlessCache(create("cache", "valkey", "team"));
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator = ArgumentCaptor.forClass(
                ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxies).startProxy(eq(cache.getBackingCacheClusterId()), any(), anyInt(), anyString(), anyInt(),
                validator.capture(), eq("cache"));

        runtime.modifyUser("alice", null, null, "on ~allowed:* -@all +get", null, null);
        verify(proxies).refreshUser(cache.getBackingCacheClusterId(), "alice");
        assertEquals("on ~allowed:* -@all +get", validator.getValue().accessString("alice"));

        runtime.modifyUser("alice", null, null, "off -@all", null, null);
        verify(proxies, times(2)).refreshUser(cache.getBackingCacheClusterId(), "alice");
        assertEquals("off -@all", validator.getValue().accessString("alice"));
        assertFalse(validator.getValue().validatePassword("alice", "password-a"));
        assertNull(validator.getValue().memberAuthMode("alice"));
    }

    @Test
    void validationAndFailedAllocationLeaveNoAssociationOrRecord() {
        error("UserGroupNotFound", () -> service.createServerlessCache(create("missing", "valkey", "absent")));
        error("InvalidParameterCombination", () -> service.createServerlessCache(create("memcached", "memcached", "team")));
        error("InvalidParameterValue", () -> service.createServerlessCache(create("bad_name", "valkey", null)));
        verifyNoInteractions(proxies);
        when(containers.tryStart(anyString(), anyString(), any())).thenThrow(new IllegalStateException("allocation failed"));
        assertThrows(IllegalStateException.class, () -> service.createServerlessCache(create("failed", "valkey", "team")));
        assertTrue(List.copyOf(runtime.getUserGroup("team").getServerlessCacheEngines().keySet()).isEmpty());
        assertTrue(service.describeServerlessCaches(null).isEmpty());
        assertTrue(runtime.findCacheClusters(null).isEmpty());
    }

    @Test
    void failedBackingCleanupStillDetachesTheUserGroupAfterAFailedCreate() {
        IllegalStateException creationFailure = new IllegalStateException("record failed");
        doThrow(creationFailure).when(resolver).buildArn("elasticache", "us-east-1", "serverlesscache:failed");
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(anyString());

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> service.createServerlessCache(create("failed", "valkey", "team")));

        assertSame(creationFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertTrue(runtime.getUserGroup("team").getServerlessCacheEngines().isEmpty());
    }

    @Test
    void failedDeletionKeepsGroupProtectedUntilRetrySucceeds() {
        ServerlessCache cache = service.createServerlessCache(create("cache", "valkey", "team"));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(cache.getBackingCacheClusterId());
        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("cache"));
        error("InvalidUserGroupState", () -> runtime.deleteUserGroup("team"));
        doNothing().when(proxies).stopProxy(cache.getBackingCacheClusterId());
        service.deleteServerlessCache("cache");
        runtime.deleteUserGroup("team");
    }

    @Test
    void rehydratedServiceRetainsRuntimeIdentityAndAssociation() {
        ServerlessCache original = service.createServerlessCache(create("cache", "valkey", "team"));
        ElastiCacheServerlessService reloaded = new ElastiCacheServerlessService(factory, resolver, runtime, memcached);
        assertEquals(original.getBackingCacheClusterId(), reloaded.getServerlessCache("cache").getBackingCacheClusterId());
        error("InvalidUserGroupState", () -> runtime.deleteUserGroup("team"));
        reloaded.deleteServerlessCache("cache");
        runtime.deleteUserGroup("team");
    }

    @Test
    void emptyAttachedGroupRemainsAuthRequiredAndCannotAuthenticate() {
        runtime.createUserGroup("empty", "valkey", List.of(), "us-east-1");
        ServerlessCache cache = service.createServerlessCache(create("empty-cache", "valkey", "empty"));
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator = ArgumentCaptor.forClass(
                ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxies).startProxy(eq(cache.getBackingCacheClusterId()), any(), anyInt(), anyString(), anyInt(),
                validator.capture(), eq("empty-cache"));
        assertTrue(validator.getValue().hasMembers());
        assertNull(validator.getValue().memberAuthMode("default"));
        assertFalse(validator.getValue().validatePassword(null, "password-a"));
    }

    @Test
    void concurrentDuplicateCannotRemoveWinningAssociation() throws Exception {
        CountDownLatch allocating = new CountDownLatch(1);
        CountDownLatch complete = new CountDownLatch(1);
        when(containers.tryStart(anyString(), anyString(), any())).thenAnswer(invocation -> {
            allocating.countDown();
            assertTrue(complete.await(10, TimeUnit.SECONDS));
            return new ElastiCacheContainerHandle("container", "backing", "localhost", 6379);
        });
        CompletableFuture<ServerlessCache> first = CompletableFuture.supplyAsync(() ->
                service.createServerlessCache(create("race", "valkey", "team")));
        assertTrue(allocating.await(10, TimeUnit.SECONDS));
        error("InvalidUserGroupState", () -> runtime.deleteUserGroup("team"));
        CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> {
            AwsException exception = assertThrows(AwsException.class,
                    () -> service.createServerlessCache(create("race", "valkey", "team")));
            return exception.getErrorCode();
        });
        complete.countDown();
        assertEquals("race", first.get(10, TimeUnit.SECONDS).getServerlessCacheName());
        assertEquals("ServerlessCacheAlreadyExistsFault", second.get(10, TimeUnit.SECONDS));
        assertEquals(List.of("us-east-1/race"), List.copyOf(runtime.getUserGroup("team").getServerlessCacheEngines().keySet()));
    }

    @Test
    void snapshotsAndUnsupportedTransitionsFailWithoutMutation() {
        ElastiCacheServerlessService.CreateServerlessCacheRequest base = create("snapshot", "valkey", "team");
        error("InvalidParameterValue", () -> service.createServerlessCache(new ElastiCacheServerlessService.CreateServerlessCacheRequest(
                base.serverlessCacheName(), base.engine(), null, null, null, null, "team", null, null, null, null,
                List.of("arn:aws:elasticache:us-east-1:000000000000:serverlesscachesnapshot:test"), null)));
        assertTrue(List.copyOf(runtime.getUserGroup("team").getServerlessCacheEngines().keySet()).isEmpty());
        service.createServerlessCache(base);
        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("snapshot", "final-snapshot"));
        assertTrue(service.describeServerlessCacheSnapshots(null, null, null).isEmpty());
        error("InvalidParameterValue", () -> service.modifyServerlessCache(new ElastiCacheServerlessService.ModifyServerlessCacheRequest(
                "snapshot", "must-not-change", "redis", null, null, null, null, null, null, null)));
        error("UserGroupNotFound", () -> service.modifyServerlessCache(modify("snapshot", "absent", false)));
        assertEquals("description", service.getServerlessCache("snapshot").getDescription());
        assertEquals("team", service.getServerlessCache("snapshot").getUserGroupId());
    }

    @Test
    void persistentRestartRestoresHiddenRuntimeCredentialsAndPortOwnership() {
        StorageFactory persistent = persistentFactory();
        ElastiCacheService persistedRuntime = newRuntime(persistent);
        ElastiCacheServerlessService persisted = new ElastiCacheServerlessService(persistent, resolver, persistedRuntime, memcached);
        persistedRuntime.createUser("member", "member", AuthMode.PASSWORD, List.of("secret"), "on ~* +@all", "valkey");
        persistedRuntime.createUserGroup("persisted-team", "valkey", List.of("member"), "us-east-1");
        ServerlessCache original = persisted.createServerlessCache(create("persistent", "valkey", "persisted-team"));
        persistent.shutdownAll();
        StorageFactory reloadedFactory = persistentFactory();
        ElastiCacheService reloadedRuntime = newRuntime(reloadedFactory);
        ElastiCacheServerlessService reloaded = new ElastiCacheServerlessService(reloadedFactory, resolver, reloadedRuntime, memcached);
        reloadedFactory.loadAll();
        clearInvocations(proxies);
        reloadedRuntime.restorePersistedRuntime().join();
        ServerlessCache restored = reloaded.getServerlessCache("persistent");
        assertEquals(original.getBackingCacheClusterId(), restored.getBackingCacheClusterId());
        assertEquals(original.getEndpoint(), restored.getEndpoint());
        assertEquals("000000000000", restored.getAccountId());
        assertTrue(reloadedRuntime.findCacheClusters(null).isEmpty());
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator = ArgumentCaptor.forClass(
                ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxies).startProxy(eq(restored.getBackingCacheClusterId()), any(), anyInt(), anyString(), anyInt(),
                validator.capture(), eq("persistent"));
        assertTrue(validator.getValue().validatePassword("member", "secret"));
        assertEquals(List.of("us-east-1/persistent"), List.copyOf(reloadedRuntime.getUserGroup("persisted-team").getServerlessCacheEngines().keySet()));
        reloaded.deleteServerlessCache("persistent");
        reloadedRuntime.deleteUserGroup("persisted-team");
        ServerlessCache replacement = reloaded.createServerlessCache(create("reused", "valkey", null));
        assertEquals(original.getEndpoint().port(), replacement.getEndpoint().port());
        reloaded.deleteServerlessCache("reused");
        reloadedFactory.shutdownAll();
    }

    @Test
    void credentialsAndRestoreUseRecordedOwnerOutsideRequestScope() {
        context.setAccountId("111111111111");
        context.setRegion("cn-north-1");
        runtime.createUser("alice", "alice", AuthMode.PASSWORD, List.of("owner-secret"), "on ~* +@all", "valkey");
        runtime.createUserGroup("team", "valkey", List.of("alice"), "cn-north-1");
        ServerlessCache original = service.createServerlessCache(create("account-cache", "valkey", "team"));
        assertTrue(original.getArn().startsWith("arn:aws-cn:elasticache:cn-north-1:111111111111:"));
        context.setAccountId("000000000000");
        context.setRegion("us-east-1");
        assertTrue(service.describeServerlessCaches(null).isEmpty());
        ElastiCacheService reloadedRuntime = newRuntime(factory);
        clearInvocations(proxies);
        reloadedRuntime.restorePersistedRuntime().join();
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator = ArgumentCaptor.forClass(
                ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxies).startProxy(eq("111111111111_" + original.getBackingCacheClusterId()), any(), anyInt(),
                anyString(), anyInt(), validator.capture(), eq("account-cache"));
        assertTrue(validator.getValue().validatePassword("alice", "owner-secret"));
        assertFalse(validator.getValue().validatePassword("alice", "password-a"));
        assertEquals("111111111111", validator.getValue().ownerAccountId());
        assertEquals("cn-north-1", validator.getValue().region());
        AccountAwareStorageBackend<CacheCluster> backing = factory.create("elasticache", "elasticache-redis-clusters.json", null);
        assertTrue(backing.getForAccount("000000000000", original.getBackingCacheClusterId()).isEmpty());
        assertTrue(backing.getForAccount("111111111111", original.getBackingCacheClusterId()).isPresent());
        context.setAccountId("111111111111");
        context.setRegion("cn-north-1");
        ElastiCacheServerlessService reloaded = new ElastiCacheServerlessService(factory, resolver, reloadedRuntime, memcached);
        assertEquals(original.getEndpoint(), reloaded.getServerlessCache("account-cache").getEndpoint());
        reloaded.deleteServerlessCache("account-cache");
        runtime.deleteUserGroup("team");
    }

    private ElastiCacheService newRuntime(StorageFactory activeFactory) {
        return new ElastiCacheService(containers,
                mock(ElastiCacheMemcachedContainerManager.class), proxies, mock(ValkeyClusterFormation.class), activeFactory,
                config, ec2, resolver, kms, mock(CloudWatchLogsService.class), new ElastiCacheProvisioningIds(), mock(Event.class));
    }

    @Test
    void missingNetworkAndKmsDependenciesAreRejectedBeforeRuntimeAllocation() {
        for (ElastiCacheServerlessService.CreateServerlessCacheRequest request : List.of(
                new ElastiCacheServerlessService.CreateServerlessCacheRequest("missing-subnet", "valkey", null,
                        null, List.of("subnet-absent"), null, "team", null, null, null, null, null, null),
                new ElastiCacheServerlessService.CreateServerlessCacheRequest("missing-sg", "valkey", null,
                        null, null, List.of("sg-absent"), "team", null, null, null, null, null, null),
                new ElastiCacheServerlessService.CreateServerlessCacheRequest("missing-key", "valkey", null,
                        null, null, null, "team", "missing", null, null, null, null, null))) {
            error("InvalidParameterValue", () -> service.createServerlessCache(request));
        }
        verifyNoInteractions(proxies);
        assertTrue(List.copyOf(runtime.getUserGroup("team").getServerlessCacheEngines().keySet()).isEmpty());
        assertTrue(service.describeServerlessCaches(null).isEmpty());
    }

    private StorageFactory persistentFactory() {
        EmulatorConfig persistenceConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(persistenceConfig.defaultAccountId()).thenReturn("000000000000");
        when(persistenceConfig.storage().persistentPath()).thenReturn(directory.toString());
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("persistent");
        when(access.storageFlushInterval(anyString())).thenReturn(60_000L);
        return new StorageFactory(persistenceConfig, access);
    }

    @Test
    void modifyingUserGroupWithDifferentCasePreservesAssociation() {
        service.createServerlessCache(create("case-cache", "valkey", "team"));
        service.modifyServerlessCache(modify("case-cache", "TEAM", null));
        ServerlessCache cache = service.getServerlessCache("case-cache");
        assertEquals("team", cache.getUserGroupId());

        // Deleting the user group should still fail because it is in use by case-cache
        error("InvalidUserGroupState", () -> runtime.deleteUserGroup("team"));

        service.deleteServerlessCache("case-cache");
        assertNotNull(runtime.deleteUserGroup("team"));
    }

    @Test
    void sameNamedServerlessCachesInDifferentRegionsMaintainIndependentGroupTracking() {
        context.setRegion("us-east-1");
        service.createServerlessCache(create("multi-cache", "valkey", "team"));

        context.setRegion("eu-west-1");
        error("UserGroupNotFound", () -> service.createServerlessCache(create("multi-cache", "valkey", "team")));
        runtime.createUserGroup("team-eu", "valkey", List.of(), "eu-west-1");
        service.createServerlessCache(create("multi-cache", "valkey", "team-eu"));

        // Delete cache in eu-west-1
        service.deleteServerlessCache("multi-cache");
        assertNotNull(runtime.deleteUserGroup("team-eu"));

        // The user group should still be associated with the us-east-1 cache
        context.setRegion("us-east-1");
        error("InvalidUserGroupState", () -> runtime.deleteUserGroup("team"));

        service.deleteServerlessCache("multi-cache");

        assertNotNull(runtime.deleteUserGroup("team"));
    }

    @Test
    void modifyWithResetUnsetClearsLimitsAndSnapshotSettingsButOmittedFieldsStayOtherwise() {
        service.createServerlessCache(new ElastiCacheServerlessService.CreateServerlessCacheRequest("reset-cache",
                "valkey", null, "description", List.of("subnet-local"), List.of("sg-local"), null, null,
                new ServerlessCache.CacheUsageLimits(null, new ServerlessCache.EcpuPerSecond(null, 4000)), 7, "05:00",
                List.of(), Map.of()));

        ServerlessCache kept = service.modifyServerlessCache(new ElastiCacheServerlessService.ModifyServerlessCacheRequest(
                "reset-cache", "d", null, null, null, null, null, null, null, null));
        assertEquals(7, kept.getSnapshotRetentionLimit());
        assertEquals("05:00", kept.getDailySnapshotTime());
        assertNotNull(kept.getCacheUsageLimits());

        ServerlessCache reset = service.modifyServerlessCache(new ElastiCacheServerlessService.ModifyServerlessCacheRequest(
                "reset-cache", "d", null, null, null, null, null, null, null, null, true));
        assertEquals(0, reset.getSnapshotRetentionLimit());
        assertNull(reset.getDailySnapshotTime());
        assertNull(reset.getCacheUsageLimits());
    }

    @Test
    void replaceTagsDrivesTheTagsToTheGivenSetAndRejectsMoreThanFifty() {
        service.createServerlessCache(create("tag-cache", "valkey", null));

        assertEquals(Map.of("env", "dev"), service.replaceTags("tag-cache", Map.of("env", "dev")).getTags());
        assertEquals(Map.of("env", "dev"), service.getServerlessCache("tag-cache").getTags());

        Map<String, String> tooMany = new HashMap<>();
        for (int i = 0; i < 51; i++) {
            tooMany.put("k" + i, "v");
        }
        error("TagQuotaPerResourceExceeded", () -> service.replaceTags("tag-cache", tooMany));
        assertEquals(Map.of("env", "dev"), service.getServerlessCache("tag-cache").getTags());
    }

    @Test
    void tagMutationsUseAwsInvalidArnWireCode() {
        error("InvalidARN", () -> service.addTagsToResource("not-an-arn", Map.of("env", "test"), "us-east-1"));
        error("InvalidARN", () -> service.removeTagsFromResource("not-an-arn", List.of("env"), "us-east-1"));
        String wrongTypeAndRegion = "arn:aws:elasticache:eu-west-1:000000000000:cluster:test";
        error("InvalidARN", () -> service.addTagsToResource(wrongTypeAndRegion, Map.of("env", "test"), "us-east-1"));
    }

    @Test
    void tagMutationsKeepUsingTheServerlessCacheArn() {
        ServerlessCache cache = service.createServerlessCache(create("arn-tags-cache", "valkey", null));

        assertEquals(Map.of("team", "local", "env", "test"),
                service.addTagsToResource(cache.getArn(), Map.of("env", "test"), "us-east-1"));
        assertEquals(Map.of("team", "local"),
                service.removeTagsFromResource(cache.getArn(), List.of("env"), "us-east-1"));
    }

    /** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
    @Test
    void aRefusedTagOrUntagWriteLeavesTheStoredTags() {
        ServerlessCache cache = service.createServerlessCache(create("refused-tags", "valkey", null));
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<ServerlessCache> store =
                (AccountAwareStorageBackend<ServerlessCache>) stores.get("elasticache-serverless-caches.json");
        doThrow(new IllegalStateException("the cache store refused the write")).when(store).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.addTagsToResource(cache.getArn(), Map.of("env", "dev", "extra", "x"), "us-east-1"));
        assertEquals(Map.of("team", "local"), service.getServerlessCache("refused-tags").getTags());
        assertThrows(IllegalStateException.class,
                () -> service.removeTagsFromResource(cache.getArn(), List.of("team"), "us-east-1"));
        assertEquals(Map.of("team", "local"), service.getServerlessCache("refused-tags").getTags());
        assertEquals(Map.of("team", "local"), service.storedTags(cache.getArn()));

        doCallRealMethod().when(store).put(any(), any());
        assertEquals(Map.of(), service.removeTagsFromResource(cache.getArn(), List.of("team"), "us-east-1"));
    }

    // Catches: a serverless cache any VPC reaches, or one still reached by its VPC's name once it is deleted.
    @Test
    void aServerlessCacheIsReachedInItsSubnetsVpc() {
        runtime.vpcResources = new NamedVpcs();
        service.createServerlessCache(create("cache", "valkey", "team"));
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxies).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), validator.capture(), any());

        assertEquals(NamedVpcs.named("000000000000", "us-east-1", NamedVpcs.OF_ITS_SUBNETS, "subnet-local"),
                validator.getValue().vpc());

        service.deleteServerlessCache("cache", null);
        assertEquals(VpcResource.UNKNOWN, validator.getValue().vpc());
    }

    private static final String ARCHIVE = "UkVESVMwMDEx";

    @Test
    void aFinalSnapshotIsTakenBeforeTheCacheIsDeleted() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("final-cache", "valkey", null));

        ServerlessCache deleted = service.deleteServerlessCache("final-cache", "Final-One");

        assertEquals("deleting", deleted.getStatus());
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("final-cache"));
        ServerlessCacheSnapshot snapshot = service.describeServerlessCacheSnapshots(null, "FINAL-ONE", null).get(0);
        assertEquals("final-one", snapshot.getServerlessCacheSnapshotName());
        assertEquals("available", snapshot.getStatus());
        assertEquals("manual", snapshot.getSnapshotType());
        assertEquals("final-cache", snapshot.getServerlessCacheName());
        assertEquals("valkey", snapshot.getEngine());
        assertEquals(cache.getArn().replace(":serverlesscache:final-cache", ":serverlesscachesnapshot:final-one"),
                snapshot.getArn());
        assertEquals(1, service.describeServerlessCacheSnapshots("final-cache", null, null).size());
    }

    @Test
    void aDeleteWithoutAFinalSnapshotTakesNone() {
        service.createServerlessCache(create("plain-cache", "valkey", null));

        service.deleteServerlessCache("plain-cache", null);

        assertTrue(service.describeServerlessCacheSnapshots(null, null, null).isEmpty());
        verify(containers, never()).snapshot(anyString(), any());
    }

    @Test
    void aFinalSnapshotNameInUseKeepsTheCacheAndItsBacking() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("kept-cache", "valkey", null));
        service.createServerlessCacheSnapshot("kept-cache", "taken", null, Map.of());

        error("ServerlessCacheSnapshotAlreadyExistsFault", () -> service.deleteServerlessCache("kept-cache", "taken"));

        assertEquals("available", service.getServerlessCache("kept-cache").getStatus());
        verify(proxies, never()).stopProxy(cache.getBackingCacheClusterId());
        assertEquals(1, service.describeServerlessCacheSnapshots(null, null, null).size());
    }

    @Test
    void aFinalSnapshotThatCannotBeReadKeepsTheCache() {
        when(containers.snapshot(anyString(), any())).thenThrow(new IllegalStateException("no data"));
        ServerlessCache cache = service.createServerlessCache(create("unread-cache", "valkey", null));

        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("unread-cache", "final"));

        assertEquals("available", service.getServerlessCache("unread-cache").getStatus());
        verify(proxies, never()).stopProxy(cache.getBackingCacheClusterId());
        assertTrue(service.describeServerlessCacheSnapshots(null, null, null).isEmpty());
    }

    @Test
    void aMemcachedCacheCannotGiveAFinalSnapshotAndStays() {
        service.createServerlessCache(create("memcached-cache", "memcached", null));

        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("memcached-cache", "final"));

        assertEquals("available", service.getServerlessCache("memcached-cache").getStatus());
        assertTrue(service.describeServerlessCacheSnapshots(null, null, null).isEmpty());
    }

    @Test
    void aDeleteThatFailsAfterItsFinalSnapshotKeepsItAndTheRetryCompletes() {
        // Catches: the snapshot dropped with the failed delete, though the delete may have destroyed the data.
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("stuck-cache", "valkey", null));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(cache.getBackingCacheClusterId());

        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("stuck-cache", "final"));

        assertEquals("stuck-cache", service.getServerlessCache("stuck-cache").getServerlessCacheName());
        assertEquals(1, service.describeServerlessCacheSnapshots(null, "final", null).size());
        error("ServerlessCacheSnapshotAlreadyExistsFault",
                () -> service.createServerlessCacheSnapshot("stuck-cache", "final", null, Map.of()));
        doNothing().when(proxies).stopProxy(cache.getBackingCacheClusterId());
        service.deleteServerlessCache("stuck-cache", "final");
        assertEquals(1, service.describeServerlessCacheSnapshots(null, "final", null).size());
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("stuck-cache"));
    }

    @Test
    void aRetryThatCannotReadTheDataAgainSettlesOnTheSnapshotOfTheFirstAttempt() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("gone-cache", "valkey", null));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(cache.getBackingCacheClusterId());
        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("gone-cache", "final"));
        when(containers.snapshot(anyString(), any())).thenReturn(null);
        doNothing().when(proxies).stopProxy(cache.getBackingCacheClusterId());

        service.deleteServerlessCache("gone-cache", "final");

        assertEquals(ARCHIVE, archiveOf("final"));
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("gone-cache"));
    }

    @Test
    void aSettledFinalSnapshotIsNotTakenOverByAnotherDelete() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("first-cache", "valkey", null));
        service.deleteServerlessCache("first-cache", "final");
        service.createServerlessCache(create("first-cache", "valkey", null));

        error("ServerlessCacheSnapshotAlreadyExistsFault", () -> service.deleteServerlessCache("first-cache", "final"));

        assertEquals("available", service.getServerlessCache("first-cache").getStatus());
    }

    @Test
    void aPendingFinalSnapshotIsNotTakenOverByTheDeleteOfAnotherCache() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache stuck = service.createServerlessCache(create("stuck-cache", "valkey", null));
        service.createServerlessCache(create("other-cache", "valkey", null));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(stuck.getBackingCacheClusterId());
        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("stuck-cache", "final"));

        error("ServerlessCacheSnapshotAlreadyExistsFault", () -> service.deleteServerlessCache("other-cache", "final"));

        assertEquals("available", service.getServerlessCache("other-cache").getStatus());
    }

    private static final String NEW_ARCHIVE = "UkVESVMwMDEyZGF0YQ==";

    @SuppressWarnings("unchecked")
    private AccountAwareStorageBackend<ServerlessCacheSnapshot> records() {
        return (AccountAwareStorageBackend<ServerlessCacheSnapshot>) stores.get("elasticache-serverless-snapshots.json");
    }

    @SuppressWarnings("unchecked")
    private AccountAwareStorageBackend<String> archives() {
        return (AccountAwareStorageBackend<String>) stores.get("elasticache-serverless-snapshot-data.json");
    }

    private String archiveOf(String snapshotName) {
        return archives().get("us-east-1/" + snapshotName).orElse(null);
    }

    /** A record as the build before the store of archives saved it, with the archive inside. */
    private ServerlessCacheSnapshot recordWithItsArchive(String name, String archive) {
        ServerlessCacheSnapshot record = new ServerlessCacheSnapshot();
        record.setServerlessCacheSnapshotName(name);
        record.setArn(resolver.buildArn("elasticache", "us-east-1",
                ElastiCacheResourceType.SERVERLESS_CACHE_SNAPSHOT.resource(name)));
        record.setSnapshotType("manual");
        record.setStatus("available");
        record.setCreateTime(Instant.parse("2026-12-01T00:00:00Z"));
        record.setServerlessCacheName("origin");
        record.setEngine("valkey");
        record.setArchive(archive);
        return record;
    }

    private static Thread start(Runnable action, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try {
                action.run();
            } catch (RuntimeException | Error e) {
                failure.set(e);
            }
        });
        thread.start();
        return thread;
    }

    /** Waits until the thread waits for a lock, or has finished because nothing made it wait. */
    private static void awaitBlockedOrDone(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
    }

    @Test
    void twoCachesThatTakeOneSnapshotNameAtOnceKeepTheFirstSnapshot() throws InterruptedException {
        // Catches: both caches finding the name free, the second snapshot replacing the first, and both caches gone.
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        when(containers.snapshot(anyString(), any())).thenAnswer(invocation -> {
            if (reads.incrementAndGet() == 1) {
                reading.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return ARCHIVE;
            }
            return NEW_ARCHIVE;
        });
        service.createServerlessCache(create("first-cache", "valkey", null));
        service.createServerlessCache(create("second-cache", "valkey", null));
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        Thread first = start(() -> service.deleteServerlessCache("first-cache", "shared"), firstFailure);
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        Thread second = start(() -> service.createServerlessCacheSnapshot("second-cache", "shared", null, Map.of()),
                secondFailure);
        awaitBlockedOrDone(second);
        release.countDown();
        first.join(10_000);
        second.join(10_000);

        assertNull(firstFailure.get());
        assertEquals("ServerlessCacheSnapshotAlreadyExistsFault",
                assertInstanceOf(AwsException.class, secondFailure.get()).getErrorCode());
        assertEquals(ARCHIVE, archiveOf("shared"));
        assertEquals("available", service.getServerlessCache("second-cache").getStatus());
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("first-cache"));
    }

    @Test
    void twoCachesDeletedWithOneFinalSnapshotNameAtOnceLeaveTheSecondInPlace() throws InterruptedException {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        when(containers.snapshot(anyString(), any())).thenAnswer(invocation -> {
            if (reads.incrementAndGet() == 1) {
                reading.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return ARCHIVE;
            }
            return NEW_ARCHIVE;
        });
        service.createServerlessCache(create("first-cache", "valkey", null));
        service.createServerlessCache(create("second-cache", "valkey", null));
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        Thread first = start(() -> service.deleteServerlessCache("first-cache", "shared"), firstFailure);
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        Thread second = start(() -> service.deleteServerlessCache("second-cache", "shared"), secondFailure);
        awaitBlockedOrDone(second);
        release.countDown();
        first.join(10_000);
        second.join(10_000);

        assertNull(firstFailure.get());
        assertEquals("ServerlessCacheSnapshotAlreadyExistsFault",
                assertInstanceOf(AwsException.class, secondFailure.get()).getErrorCode());
        assertEquals(ARCHIVE, archiveOf("shared"));
        assertEquals("available", service.getServerlessCache("second-cache").getStatus());
    }

    @Test
    void aFinalSnapshotCannotBeDeletedWhileItsCacheIsBeingDeleted() throws InterruptedException {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("busy-cache", "valkey", null));
        CountDownLatch stopping = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            stopping.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(proxies).stopProxy(cache.getBackingCacheClusterId());
        AtomicReference<Throwable> deleteFailure = new AtomicReference<>();
        AtomicReference<Throwable> removeFailure = new AtomicReference<>();
        Thread delete = start(() -> service.deleteServerlessCache("busy-cache", "final"), deleteFailure);
        assertTrue(stopping.await(10, TimeUnit.SECONDS));
        Thread remove = start(() -> service.deleteServerlessCacheSnapshot("final"), removeFailure);
        awaitBlockedOrDone(remove);

        assertTrue(remove.isAlive());
        assertEquals(ARCHIVE, archiveOf("final"));
        release.countDown();
        delete.join(10_000);
        remove.join(10_000);
        assertNull(deleteFailure.get());
        assertNull(removeFailure.get());
        error("ServerlessCacheSnapshotNotFoundFault", () -> service.describeServerlessCacheSnapshots(null, "final", null));
    }

    @Test
    void aPendingFinalSnapshotIsNotTakenOverByANewCacheOfTheSameName() {
        // Catches: a delete that failed after its snapshot, the cache deleted on its own, and a new cache of that name
        // replacing the snapshot of the old one.
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache stuck = service.createServerlessCache(create("again-cache", "valkey", null));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(stuck.getBackingCacheClusterId());
        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("again-cache", "final"));
        doNothing().when(proxies).stopProxy(stuck.getBackingCacheClusterId());
        service.deleteServerlessCache("again-cache", null);
        service.createServerlessCache(create("again-cache", "valkey", null));
        when(containers.snapshot(anyString(), any())).thenReturn(NEW_ARCHIVE);

        error("ServerlessCacheSnapshotAlreadyExistsFault", () -> service.deleteServerlessCache("again-cache", "final"));

        assertEquals("available", service.getServerlessCache("again-cache").getStatus());
        assertEquals(ARCHIVE, archiveOf("final"));
    }

    @Test
    void aFinalSnapshotWhoseSettlingFailedIsNotTakenOverByANewCacheOfTheSameName() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("settle-cache", "valkey", null));
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<ServerlessCacheSnapshot> store = (AccountAwareStorageBackend<ServerlessCacheSnapshot>)
                stores.get("elasticache-serverless-snapshots.json");
        doCallRealMethod().doThrow(new IllegalStateException("the snapshot store refused the write"))
                .when(store).put(any(), any());
        service.deleteServerlessCache("settle-cache", "final");
        service.createServerlessCache(create("settle-cache", "valkey", null));
        when(containers.snapshot(anyString(), any())).thenReturn(NEW_ARCHIVE);

        error("ServerlessCacheSnapshotAlreadyExistsFault", () -> service.deleteServerlessCache("settle-cache", "final"));

        assertEquals("available", service.getServerlessCache("settle-cache").getStatus());
        assertEquals(ARCHIVE, archiveOf("final"));
    }

    @Test
    void aRetryInTheSameContainerTakesTheSnapshotAgainWithTheCurrentData() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("retry-cache", "valkey", null));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(cache.getBackingCacheClusterId());
        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("retry-cache", "final"));
        service.addTagsToResource(service.describeServerlessCacheSnapshots(null, "final", null).getFirst().getArn(),
                Map.of("kept", "yes"), "us-east-1");
        // The delete failed before it marked the backing cluster, so its data can be read again.
        runtime.getServerlessBacking(cache.getBackingCacheClusterId(), "000000000000")
                .setCacheClusterStatus(CacheClusterStatus.AVAILABLE);
        when(containers.snapshot(anyString(), any())).thenReturn(NEW_ARCHIVE);
        doNothing().when(proxies).stopProxy(cache.getBackingCacheClusterId());

        service.deleteServerlessCache("retry-cache", "final");

        assertEquals(NEW_ARCHIVE, archiveOf("final"));
        assertEquals(Map.of("kept", "yes"), service.describeServerlessCacheSnapshots(null, "final", null).getFirst()
                .getTags());
    }

    @Test
    void aRetryInAnotherContainerKeepsTheSnapshotOfTheFirstAttempt() {
        // Catches: a restart giving the cache a new, empty container, and the retry replacing the good snapshot.
        when(containers.snapshot(eq("container"), any())).thenReturn(ARCHIVE);
        when(containers.snapshot(eq("restarted"), any())).thenReturn(NEW_ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("restart-cache", "valkey", null));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(cache.getBackingCacheClusterId());
        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("restart-cache", "final"));
        // A restart ended the delete before it marked the backing cluster, and started it again in a new container.
        CacheCluster backing = runtime.getServerlessBacking(cache.getBackingCacheClusterId(), "000000000000");
        backing.setContainerId("restarted");
        backing.setCacheClusterStatus(CacheClusterStatus.AVAILABLE);
        when(containers.runs(cache.getBackingCacheClusterId(), "restarted")).thenReturn(true);
        doNothing().when(proxies).stopProxy(cache.getBackingCacheClusterId());

        service.deleteServerlessCache("restart-cache", "final");

        assertEquals(ARCHIVE, archiveOf("final"));
        verify(containers).holdsKeys(eq("restarted"), any());
        verify(containers, never()).snapshot(eq("restarted"), any());
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("restart-cache"));
    }

    @Test
    void aRetryInAnotherContainerThatHoldsKeysIsRefusedAndTheCacheStays() {
        // Catches: keys written after a restart, which no snapshot has, lost to a retry that keeps the older snapshot.
        ServerlessCache cache = failedDeleteThenRestart("keys-cache", "restarted");
        when(containers.holdsKeys(eq("restarted"), any())).thenReturn(true);

        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("keys-cache", "final"));

        assertEquals("available", service.getServerlessCache("keys-cache").getStatus());
        assertEquals(ARCHIVE, archiveOf("final"));
        verify(proxies, times(1)).stopProxy(cache.getBackingCacheClusterId());
        verify(containers, never()).snapshot(eq("restarted"), any());
    }

    @Test
    void aFreeSnapshotNameTakesTheKeysWrittenAfterTheRestartOnceTheRetryIsRefused() {
        failedDeleteThenRestart("other-name-cache", "restarted");
        when(containers.holdsKeys(eq("restarted"), any())).thenReturn(true);
        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("other-name-cache", "final"));
        when(containers.snapshot(eq("restarted"), any())).thenReturn(NEW_ARCHIVE);

        service.deleteServerlessCache("other-name-cache", "second");

        assertEquals(NEW_ARCHIVE, archiveOf("second"));
        assertEquals(ARCHIVE, archiveOf("final"));
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("other-name-cache"));
    }

    @Test
    void aRetryInAnotherContainerWhoseKeysCannotBeReadIsRefused() {
        // Catches: a backend that runs and cannot be asked, taken for an empty one.
        failedDeleteThenRestart("unread-cache", "restarted");
        when(containers.holdsKeys(eq("restarted"), any())).thenThrow(new IllegalStateException("no keyspace"));

        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("unread-cache", "final"));

        assertEquals("available", service.getServerlessCache("unread-cache").getStatus());
        assertEquals(ARCHIVE, archiveOf("final"));
    }

    @Test
    void aRetryForACacheWithNoRunningBackendKeepsTheSnapshotWithoutAskingForKeys() {
        failedDeleteThenRestart("down-cache", null);

        service.deleteServerlessCache("down-cache", "final");

        assertEquals(ARCHIVE, archiveOf("final"));
        verify(containers, never()).holdsKeys(any(), any());
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("down-cache"));
    }

    @Test
    void aRetryInTheSameContainerThatRunsAndCannotBeReadIsRefusedAndTheCacheStays() {
        // Catches: a container that still runs, read again and refused, taken for gone, and the delete going on with
        // the first snapshot while what was written since is in none.
        ServerlessCache cache = failedFinalDelete("same-cache");
        when(containers.runs(cache.getBackingCacheClusterId(), "container")).thenReturn(true);

        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("same-cache", "final"));

        assertEquals("same-cache", service.getServerlessCache("same-cache").getServerlessCacheName());
        assertEquals(ARCHIVE, archiveOf("final"));
        assertNotNull(runtime.getServerlessBacking(cache.getBackingCacheClusterId(), "000000000000"));
    }

    @Test
    void aRetryInTheSameContainerWhoseServerFailsOnTheSecondReadIsRefused() {
        ServerlessCache cache = failedFinalDelete("fails-cache");
        runtime.getServerlessBacking(cache.getBackingCacheClusterId(), "000000000000")
                .setCacheClusterStatus(CacheClusterStatus.AVAILABLE);
        when(containers.runs(cache.getBackingCacheClusterId(), "container")).thenReturn(true);
        when(containers.snapshot(eq("container"), any())).thenThrow(new IllegalStateException("SAVE refused"));

        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("fails-cache", "final"));

        assertEquals("available", service.getServerlessCache("fails-cache").getStatus());
        assertEquals(ARCHIVE, archiveOf("final"));
    }

    @Test
    void aRetryInTheSameContainerThatIsGoneKeepsTheSnapshotOfTheFirstAttempt() {
        failedFinalDelete("gone-cache");

        service.deleteServerlessCache("gone-cache", "final");

        assertEquals(ARCHIVE, archiveOf("final"));
        error("ServerlessCacheNotFoundFault", () -> service.getServerlessCache("gone-cache"));
    }

    @Test
    void aRetryInAnotherContainerThatRunsAndIsMarkedDeletingStillAsksForKeys() {
        // Catches: the status of a second failed delete taken for a cache that holds nothing.
        ServerlessCache cache = failedDeleteThenRestart("second-cache", "restarted");
        runtime.getServerlessBacking(cache.getBackingCacheClusterId(), "000000000000")
                .setCacheClusterStatus(CacheClusterStatus.DELETING);
        when(containers.holdsKeys(eq("restarted"), any())).thenReturn(true);

        error("InvalidServerlessCacheStateFault", () -> service.deleteServerlessCache("second-cache", "final"));

        assertEquals("second-cache", service.getServerlessCache("second-cache").getServerlessCacheName());
        assertEquals(ARCHIVE, archiveOf("final"));
    }

    /**
     * A delete with the final snapshot "final" that fails after its snapshot, and a restart that starts the backing
     * cluster again in {@code restartedContainer}; the stop of the proxy works from then on.
     */
    private ServerlessCache failedDeleteThenRestart(String cacheName, String restartedContainer) {
        ServerlessCache cache = failedFinalDelete(cacheName);
        CacheCluster backing = runtime.getServerlessBacking(cache.getBackingCacheClusterId(), "000000000000");
        backing.setContainerId(restartedContainer);
        backing.setCacheClusterStatus(CacheClusterStatus.AVAILABLE);
        if (restartedContainer != null) {
            when(containers.runs(cache.getBackingCacheClusterId(), restartedContainer)).thenReturn(true);
        }
        return cache;
    }

    /**
     * A delete with the final snapshot "final" that fails after its snapshot, with the backing cluster marked deleting
     * and still in its first container; the stop of the proxy works from then on.
     */
    private ServerlessCache failedFinalDelete(String cacheName) {
        when(containers.snapshot(eq("container"), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create(cacheName, "valkey", null));
        doThrow(new IllegalStateException("stop failed")).when(proxies).stopProxy(cache.getBackingCacheClusterId());
        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache(cacheName, "final"));
        doNothing().when(proxies).stopProxy(cache.getBackingCacheClusterId());
        return cache;
    }

    @Test
    void aSnapshotIsCreatedDescribedTaggedAndDeleted() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("snapped", "valkey", null));
        service.createServerlessCache(create("other", "valkey", null));

        ServerlessCacheSnapshot created = service.createServerlessCacheSnapshot("snapped", "Manual-1", null,
                Map.of("env", "test"));
        service.createServerlessCacheSnapshot("other", "manual-2", null, Map.of());

        assertEquals("manual-1", created.getServerlessCacheSnapshotName());
        assertEquals(List.of("manual-1"), service.describeServerlessCacheSnapshots("snapped", null, null).stream()
                .map(ServerlessCacheSnapshot::getServerlessCacheSnapshotName).toList());
        assertEquals(2, service.describeServerlessCacheSnapshots(null, null, "manual").size());
        assertTrue(service.describeServerlessCacheSnapshots(null, null, "automated").isEmpty());
        error("ServerlessCacheSnapshotAlreadyExistsFault",
                () -> service.createServerlessCacheSnapshot("snapped", "manual-1", null, Map.of()));
        error("ServerlessCacheNotFoundFault",
                () -> service.createServerlessCacheSnapshot("absent", "manual-3", null, Map.of()));

        assertEquals(Map.of("env", "test"), service.listTagsForResource(created.getArn(), "us-east-1"));
        assertEquals(Map.of("env", "test", "team", "red"),
                service.addTagsToResource(created.getArn(), Map.of("team", "red"), "us-east-1"));
        assertEquals(Map.of("team", "red"),
                service.removeTagsFromResource(created.getArn(), List.of("env"), "us-east-1"));
        error("ServerlessCacheSnapshotNotFoundFault", () -> service.listTagsForResource(
                created.getArn().replace(":manual-1", ":absent"), "us-east-1"));

        assertEquals("deleting", service.deleteServerlessCacheSnapshot("MANUAL-1").getStatus());
        error("ServerlessCacheSnapshotNotFoundFault", () -> service.describeServerlessCacheSnapshots(null, "manual-1", null));
        error("ServerlessCacheSnapshotNotFoundFault", () -> service.deleteServerlessCacheSnapshot("manual-1"));
    }

    @Test
    void aFinalSnapshotNameOutsideTheLimitsIsRefusedBeforeAnythingChanges() {
        service.createServerlessCache(create("limits", "valkey", null));

        error("InvalidParameterValue", () -> service.deleteServerlessCache("limits", ""));
        error("InvalidParameterValue", () -> service.deleteServerlessCache("limits", "x".repeat(256)));

        assertEquals("available", service.getServerlessCache("limits").getStatus());
    }

    @Test
    void aSnapshotKeepsItsDataInTheStoreOfItsOwnAndNotInItsRecord() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("apart", "valkey", null));

        service.createServerlessCacheSnapshot("apart", "kept", null, Map.of());

        assertEquals(ARCHIVE, archiveOf("kept"));
        ServerlessCacheSnapshot record = records().get("us-east-1/kept").orElseThrow();
        assertNull(record.getArchive());
        assertFalse(StorageJson.mapper().writeValueAsString(record).contains("archive"));
    }

    @Test
    void aRecordThatStillHoldsItsArchiveReadsAndIsSavedWithIt() {
        // Catches: a record of the earlier form losing its archive when it is saved again before it is moved.
        String json = StorageJson.mapper().writeValueAsString(recordWithItsArchive("earlier", ARCHIVE));

        assertTrue(json.contains("\"archive\""), json);
        assertEquals(ARCHIVE, StorageJson.mapper().readValue(json, ServerlessCacheSnapshot.class).getArchive());
    }

    @Test
    void aRecordOfTheEarlierFormIsMovedOnceAndOnlyOnce() {
        records().put("us-east-1/earlier", recordWithItsArchive("earlier", ARCHIVE));
        records().putForAccount("111122223333", "us-east-1/other", recordWithItsArchive("other", NEW_ARCHIVE));

        service.moveArchivesToTheirStore();

        assertEquals(ARCHIVE, archiveOf("earlier"));
        assertNull(records().get("us-east-1/earlier").orElseThrow().getArchive());
        assertEquals(NEW_ARCHIVE, archives().getForAccount("111122223333", "us-east-1/other").orElseThrow());
        assertNull(records().getForAccount("111122223333", "us-east-1/other").orElseThrow().getArchive());
        assertEquals("earlier", service.describeServerlessCacheSnapshots(null, "earlier", null).getFirst()
                .getServerlessCacheSnapshotName());

        // A later write to the data stands in for anything a second move could overwrite it with.
        archives().put("us-east-1/earlier", NEW_ARCHIVE);
        clearInvocations(records());
        clearInvocations(archives());
        service.moveArchivesToTheirStore();
        new ElastiCacheServerlessService(factory, resolver, runtime, memcached).moveArchivesToTheirStore();

        verify(records(), never()).putForAccount(any(), any(), any());
        verify(archives(), never()).putForAccount(any(), any(), any());
        assertEquals(NEW_ARCHIVE, archiveOf("earlier"));
    }

    @Test
    void aMoveThatStopsBetweenItsTwoWritesLeavesTheSnapshotWithAllItsDataAndTheNextMoveFinishesIt() {
        records().put("us-east-1/earlier", recordWithItsArchive("earlier", ARCHIVE));
        doThrow(new IllegalStateException("the record store refused the write")).when(records())
                .putForAccount(any(), any(), any());

        service.moveArchivesToTheirStore();

        assertEquals(ARCHIVE, archiveOf("earlier"));
        assertEquals(ARCHIVE, records().get("us-east-1/earlier").orElseThrow().getArchive());
        assertEquals(1, service.describeServerlessCacheSnapshots(null, null, null).size());
        doCallRealMethod().when(records()).putForAccount(any(), any(), any());

        service.moveArchivesToTheirStore();

        assertEquals(ARCHIVE, archiveOf("earlier"));
        assertNull(records().get("us-east-1/earlier").orElseThrow().getArchive());
    }

    @Test
    void aMoveWhoseDataWriteFailsLeavesTheRecordWithItsArchive() {
        // Catches: the record rewritten without its archive before the archive is somewhere else.
        records().put("us-east-1/earlier", recordWithItsArchive("earlier", ARCHIVE));
        doThrow(new IllegalStateException("the data store refused the write")).when(archives())
                .putForAccount(any(), any(), any());

        service.moveArchivesToTheirStore();

        assertEquals(ARCHIVE, records().get("us-east-1/earlier").orElseThrow().getArchive());
        verify(records(), never()).putForAccount(any(), any(), any());
        doCallRealMethod().when(archives()).putForAccount(any(), any(), any());

        service.moveArchivesToTheirStore();

        assertEquals(ARCHIVE, archiveOf("earlier"));
        assertNull(records().get("us-east-1/earlier").orElseThrow().getArchive());
    }

    @Test
    void aSnapshotThatStopsBetweenItsDataAndItsRecordIsNotListedAndTheNextOfTheNameReplacesTheData() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("halfway", "valkey", null));
        doThrow(new IllegalStateException("the record store refused the write")).when(records()).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.createServerlessCacheSnapshot("halfway", "half", null, Map.of()));

        assertTrue(service.describeServerlessCacheSnapshots(null, null, null).isEmpty());
        error("ServerlessCacheSnapshotNotFoundFault", () -> service.describeServerlessCacheSnapshots(null, "half", null));
        doCallRealMethod().when(records()).put(any(), any());
        when(containers.snapshot(anyString(), any())).thenReturn(NEW_ARCHIVE);

        service.createServerlessCacheSnapshot("halfway", "half", null, Map.of());

        assertEquals(NEW_ARCHIVE, archiveOf("half"));
        assertEquals(1, service.describeServerlessCacheSnapshots(null, null, null).size());
    }

    @Test
    void aSnapshotWhoseDataCannotBeWrittenIsNotListedAndWritesNoRecord() {
        // Catches: the record written first, so that a stop after it lists a snapshot that has no data.
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("nodata", "valkey", null));
        doThrow(new IllegalStateException("the data store refused the write")).when(archives()).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.createServerlessCacheSnapshot("nodata", "none", null, Map.of()));

        assertTrue(service.describeServerlessCacheSnapshots(null, null, null).isEmpty());
        verify(records(), never()).put(any(), any());
    }

    @Test
    void aFinalSnapshotWhoseDataCannotBeWrittenKeepsTheCacheAndListsNoSnapshot() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        ServerlessCache cache = service.createServerlessCache(create("keep-cache", "valkey", null));
        doThrow(new IllegalStateException("the data store refused the write")).when(archives()).put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.deleteServerlessCache("keep-cache", "final"));

        assertEquals("available", service.getServerlessCache("keep-cache").getStatus());
        verify(proxies, never()).stopProxy(cache.getBackingCacheClusterId());
        assertTrue(service.describeServerlessCacheSnapshots(null, null, null).isEmpty());
    }

    @Test
    void aTagChangeOnASnapshotLeavesItsDataAlone() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("tagged-cache", "valkey", null));
        String arn = service.createServerlessCacheSnapshot("tagged-cache", "tagged", null, Map.of()).getArn();
        clearInvocations(archives());

        service.addTagsToResource(arn, Map.of("team", "red"), "us-east-1");

        verify(archives(), never()).put(any(), any());
        verify(archives(), never()).putForAccount(any(), any(), any());
        assertEquals(ARCHIVE, archiveOf("tagged"));
        assertNull(records().get("us-east-1/tagged").orElseThrow().getArchive());
    }

    @Test
    void deletingASnapshotRemovesItsRecordBeforeItsData() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("deleted-cache", "valkey", null));
        service.createServerlessCacheSnapshot("deleted-cache", "gone", null, Map.of());

        service.deleteServerlessCacheSnapshot("gone");

        InOrder order = inOrder(records(), archives());
        order.verify(records()).delete("us-east-1/gone");
        order.verify(archives()).delete("us-east-1/gone");
        assertNull(archiveOf("gone"));
    }

    @Test
    void aDeleteThatCannotRemoveTheDataStillRemovesTheSnapshotAndTheNextLoadSweepsTheData() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("swept-cache", "valkey", null));
        service.createServerlessCacheSnapshot("swept-cache", "gone", null, Map.of());
        doThrow(new IllegalStateException("the data store refused the removal")).when(archives()).delete(any());

        assertEquals("deleting", service.deleteServerlessCacheSnapshot("gone").getStatus());

        error("ServerlessCacheSnapshotNotFoundFault", () -> service.describeServerlessCacheSnapshots(null, "gone", null));
        assertEquals(ARCHIVE, archiveOf("gone"));
        doCallRealMethod().when(archives()).delete(any());

        service.moveArchivesToTheirStore();

        assertNull(archiveOf("gone"));
    }

    @Test
    void anArchiveWithNoRecordIsRemovedAtLoadAndOneWithARecordStays() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("sweep-cache", "valkey", null));
        service.createServerlessCacheSnapshot("sweep-cache", "kept", null, Map.of());
        archives().put("us-east-1/orphan", ARCHIVE);
        archives().putForAccount("111122223333", "us-east-1/stray", ARCHIVE);

        service.moveArchivesToTheirStore();

        assertNull(archiveOf("orphan"));
        assertTrue(archives().getForAccount("111122223333", "us-east-1/stray").isEmpty());
        assertEquals(ARCHIVE, archiveOf("kept"));
    }

    @Test
    void resetClearsTheDataOfTheSnapshotsToo() {
        when(containers.snapshot(anyString(), any())).thenReturn(ARCHIVE);
        service.createServerlessCache(create("reset-data-cache", "valkey", null));
        service.createServerlessCacheSnapshot("reset-data-cache", "wiped", null, Map.of());

        service.clear();

        assertTrue(records().get("us-east-1/wiped").isEmpty());
        assertNull(archiveOf("wiped"));
    }
}
