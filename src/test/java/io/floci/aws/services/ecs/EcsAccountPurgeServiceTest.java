package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Permanently closing an account ends its tasks for good, while the records that started them are still stored. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsAccountPurgeServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = "purge-cluster";
    private static final String FAMILY = "purge-fam";
    private static final String DOCUMENT = "{\"instanceId\":\"i-0abc000000000001\","
            + "\"availabilityZone\":\"us-east-1a\",\"instanceType\":\"m5.large\"}";

    private final EcsContainerManager containers = mock(EcsContainerManager.class);
    private EcsService service;

    @AfterEach
    void stopReconciler() {
        service.stopManagedContainers();
    }

    @Test
    void theAccountsTasksStopAndItsServicesStartNoOthers() {
        open(true);
        service.createService(CLUSTER, "svc", FAMILY, 2, LaunchType.FARGATE, List.of(), null, REGION);
        service.registerContainerInstance(CLUSTER, null, List.of(), REGION);
        service.reconcile();
        assertEquals(2, service.listTasks(CLUSTER, null, null, null, REGION).size());

        service.purgeAccount("111111111111");
        assertEquals(2, service.listTasks(CLUSTER, null, null, null, REGION).size());

        service.purgeAccount(ACCOUNT);
        service.reconcile();

        assertEquals(List.of(), service.listTasks(CLUSTER, null, null, null, REGION));
        assertEquals(List.of(), service.listContainerInstances(CLUSTER, null, REGION));
        assertEquals(List.of(), service.listServiceDeployments("svc", CLUSTER, null, REGION));
        EcsServiceModel stored = service.describeServices(CLUSTER, List.of("svc"), REGION).getFirst();
        assertEquals(2, stored.getDesiredCount(), "the stored record is the storage's to delete");
    }

    @Test
    void aTaskWhoseContainersAreStillThereFailsThePurgeUntilTheyAreGone() {
        open(false);
        when(containers.startTask(any(), any(), any(), anyString())).thenAnswer(call ->
                new EcsTaskHandle(call.<EcsTask>getArgument(0).getTaskArn(), Map.of("app", "docker-id"), Map.of()));
        service.registerContainerInstance(CLUSTER, DOCUMENT, null, REGION);
        String task = service.runTask(CLUSTER, FAMILY, 1, LaunchType.EC2, null, null, null, null, REGION).getFirst()
                .getTaskArn();
        awaitLastStatus(() -> service.describeTasks(CLUSTER, List.of(task), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING");
        when(containers.stopTaskAndCollectExitCodes(any())).thenThrow(new IllegalStateException("Docker is away"));

        IllegalStateException left = assertThrows(IllegalStateException.class, () -> service.purgeAccount(ACCOUNT));

        assertEquals("ECS tasks of the closed account are still running: [" + task + "]", left.getMessage());
        doAnswer(call -> {
            EcsTaskHandle handle = call.getArgument(0);
            handle.recordContainerRemoved("app");
            return Map.of("app", 0);
        }).when(containers).stopTaskAndCollectExitCodes(any());
        service.purgeAccount(ACCOUNT);
        assertEquals(List.of(), service.describeTasks(CLUSTER, List.of(task), REGION));
    }

    private void open(boolean mock) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(mock);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        service = new EcsService(new RegionResolver(REGION, ACCOUNT), containers, config,
                mock(EcsLoadBalancerRegistrar.class), storage, null);
        service.initializeStorage();
        service.createCluster(CLUSTER, REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        container.setEssential(true);
        service.registerTaskDefinition(FAMILY, List.of(container), mock ? null : NetworkMode.bridge, null, null, null,
                null, List.of(), REGION);
    }
}
