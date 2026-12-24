package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.exec.EcsExecSessionRegistry;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import static io.floci.aws.services.ecs.EcsTestExecutors.queuedExecutor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A task of an EC2 capacity provider runs on an instance of the cluster, as a service's does, so the instance's role
 * is the one that writes its awslogs logs when the task has no execution role.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsCapacityProviderPlacementServiceTest {

    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "capacity-placement";
    private static final String PROVIDER = "ec2-provider";
    private static final String AUTO_SCALING_GROUP = "arn:aws:autoscaling:us-east-1:000000000000:"
            + "autoScalingGroup:11111111-2222-3333-4444-555555555555:autoScalingGroupName/asg";

    private final EcsContainerManager manager = mock(EcsContainerManager.class);
    private final Queue<Runnable> launches = new ArrayDeque<>();
    private final Queue<Runnable> stops = new ArrayDeque<>();
    private EcsService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(false);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        service = new EcsService(new RegionResolver(REGION, "000000000000"), manager, config,
                mock(EcsLoadBalancerRegistrar.class), new InMemoryStorageFactory("000000000000"), null,
                new EcsExecSessionRegistry(), mock(EcsServiceDiscoveryRegistrar.class), null, Clock.systemUTC(),
                queuedExecutor(launches), queuedExecutor(stops));
        service.initializeStorage();
        service.createCluster(CLUSTER, REGION);
        when(manager.startTask(any(), any(), any(), anyString(), anyString())).thenAnswer(invocation -> {
            EcsTask task = invocation.getArgument(0);
            return new EcsTaskHandle(task.getTaskArn(), Map.of(), Map.of());
        });
    }

    @AfterEach
    void tearDown() {
        service.stopManagedContainers();
    }

    @Test
    void aCapacityProviderTaskWithoutAnExecutionRoleRunsOnAnInstanceOfTheCluster() {
        service.createCapacityProvider(PROVIDER, CLUSTER, Map.<String, Object>of("autoScalingGroupArn",
                AUTO_SCALING_GROUP), null, null, REGION);
        ContainerInstance instance = service.registerContainerInstance(CLUSTER, null, List.of(), REGION);
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        app.setLogConfiguration(new LogConfiguration("awslogs", Map.of("awslogs-group", "my-app"), null));
        service.registerTaskDefinition("capacity-placement", List.of(app), null, null, null, null, null,
                List.of(), REGION);
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(CLUSTER);
        request.setTaskDefinition("capacity-placement");
        request.setCount(1);
        request.setCapacityProviderStrategy(List.of(new CapacityProviderStrategyItem(PROVIDER, 1, 0)));

        String taskArn = service.runTask(request, REGION).getFirst().getTaskArn();
        launches.remove().run();

        EcsTask task = service.describeTasks(CLUSTER, List.of(taskArn), REGION).getFirst();
        assertEquals(instance.getContainerInstanceArn(), task.getContainerInstanceArn());
        assertEquals(instance.getEc2InstanceId(), task.getEc2InstanceId());
        verify(manager).startTask(any(), any(), any(), eq(REGION), eq(instance.getEc2InstanceId()));
    }

    /** A service's task of the provider is handed its instance, and the instance is what its task then runs on. */
    @Test
    void aServiceTaskOfAnEc2CapacityProviderRunsOnTheInstanceItIsGiven() {
        service.createCapacityProvider(PROVIDER, CLUSTER, Map.<String, Object>of("autoScalingGroupArn",
                AUTO_SCALING_GROUP), null, null, REGION);
        ContainerInstance instance = service.registerContainerInstance(CLUSTER, null, List.of(), REGION);
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        app.setLogConfiguration(new LogConfiguration("awslogs", Map.of("awslogs-group", "my-app"), null));
        service.registerTaskDefinition("capacity-service", List.of(app), null, null, null, null, null,
                List.of(), REGION);
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster(CLUSTER);
        request.setServiceName("capacity-service");
        request.setTaskDefinition("capacity-service");
        request.setDesiredCount(1);
        request.setCapacityProviderStrategy(List.of(new CapacityProviderStrategyItem(PROVIDER, 1, 0)));
        service.createService(request, REGION);

        service.reconcileServices();
        while (!launches.isEmpty()) {
            launches.remove().run();
        }

        EcsTask task = service.describeTasks(CLUSTER,
                service.listTasks(CLUSTER, null, "RUNNING", null, REGION), REGION).getFirst();
        assertEquals(instance.getContainerInstanceArn(), task.getContainerInstanceArn());
        assertEquals(instance.getEc2InstanceId(), task.getEc2InstanceId());
    }
}
