package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.testing.EcsTaskWaits;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsReconcilerMultiAccountServiceTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "000000000001";

    /** With what a container's metadata is answered from: the request for it names no account. */
    @Test
    void aTaskOfANonDefaultAccountIsToldWithItsDefinition() {
        AccountScopedStorageFactory storageFactory = new AccountScopedStorageFactory();
        EcsService service = service(storageFactory);
        ContainerDefinition cd = new ContainerDefinition();
        cd.setName("app");
        cd.setImage("nginx:alpine");
        service.registerTaskDefinition("multi-acct-fam", List.of(cd), null, null, null,
                null, null, List.of(), REGION);
        service.createCluster("multi-acct-cluster", REGION);
        String taskArn = service.runTask("multi-acct-cluster", "multi-acct-fam", 1, LaunchType.FARGATE, null, null,
                List.of(), null, REGION).getFirst().getTaskArn();
        EcsTask task = EcsTaskWaits.awaitLastStatus(
                () -> service.describeTasks("multi-acct-cluster", List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING");
        task.getContainers().getFirst().setMetadataId("id-1");

        AccountAwareStorageBackend<TaskDefinition> store = storageFactory.store("ecs-task-definitions.json");
        String rawKey = store.scanAllAccountsWithRawKeys().keySet().iterator().next();
        TaskDefinition definition = store.scanAllAccountsWithRawKeys().get(rawKey);
        String logicalKey = rawKey.substring(rawKey.indexOf('/') + 1);
        store.deleteForAccount(DEFAULT_ACCOUNT, logicalKey);
        String arn = definition.getTaskDefinitionArn().replace(DEFAULT_ACCOUNT, OTHER_ACCOUNT);
        definition.setTaskDefinitionArn(arn);
        store.putForAccount(OTHER_ACCOUNT, logicalKey, definition);
        task.setTaskDefinitionArn(arn);

        TaskDefinition told = service.findByMetadataId("id-1").orElseThrow().taskDefinition();
        assertEquals("multi-acct-fam", told == null ? null : told.getFamily());
    }

    @Test
    void reconcilerPlacesTasksForAServiceOwnedByANonDefaultAccount() {
        AccountScopedStorageFactory storageFactory = new AccountScopedStorageFactory();
        EcsService service = service(storageFactory);

        ContainerDefinition cd = new ContainerDefinition();
        cd.setName("app");
        cd.setImage("nginx:alpine");
        service.registerTaskDefinition("multi-acct-fam", List.of(cd), null, null, null,
                null, null, List.of(), REGION);
        service.createCluster("multi-acct-cluster", REGION);
        service.createService("multi-acct-cluster", "multi-acct-svc", "multi-acct-fam", 1,
                LaunchType.FARGATE, List.of(), null, REGION);

        AccountAwareStorageBackend<EcsServiceModel> store = storageFactory.store("ecs-services.json");
        Map<String, EcsServiceModel> byRawKey = store.scanAllAccountsWithRawKeys();
        String rawKey = byRawKey.keySet().iterator().next();
        EcsServiceModel stored = byRawKey.get(rawKey);
        store.delete(rawKey);
        String logicalKey = rawKey.contains("/") ? rawKey.substring(rawKey.indexOf('/') + 1) : rawKey;
        store.putForAccount(OTHER_ACCOUNT, logicalKey, stored);

        service.reconcile();

        EcsServiceModel reconciled =
                store.getForAccount(OTHER_ACCOUNT, logicalKey).orElseThrow();
        assertEquals(1, reconciled.getRunningCount(),
                "a service owned by a non-default account must be reconciled too");
    }

    private static EcsService service(AccountScopedStorageFactory storageFactory) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");

        EcsContainerManager containerManager = mock(EcsContainerManager.class);
        when(containerManager.startTask(any(), any(), any(), anyString()))
                .thenReturn(mock(EcsTaskHandle.class));

        EcsService service = new EcsService(
                new RegionResolver(REGION, DEFAULT_ACCOUNT),
                containerManager,
                config,
                mock(EcsLoadBalancerRegistrar.class),
                storageFactory,
                null);
        service.initializeStorage();
        return service;
    }

    private static final class AccountScopedStorageFactory extends StorageFactory {

        private final Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();

        private AccountScopedStorageFactory() {
            super(null, null);
        }

        @SuppressWarnings("unchecked")
        <V> AccountAwareStorageBackend<V> store(String fileName) {
            return (AccountAwareStorageBackend<V>) stores.get(fileName);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                       String fileName,
                                                       TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                    ignored -> AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT));
        }
    }
}