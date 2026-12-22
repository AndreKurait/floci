package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.exec.EcsExecSessionRegistry;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerDependency;
import io.floci.aws.services.ecs.model.ContainerRestartPolicy;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static io.floci.aws.services.ecs.EcsTestExecutors.inlineExecutor;
import static io.floci.aws.services.ecs.EcsTestExecutors.queuedExecutor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the service scheduler makes of a container definition's {@code dependsOn} and {@code restartPolicy}. A task whose
 * containers wait for each other starts in the background, as the wait can last as long as a container runs; a queue
 * stands for that background here. Docker is mocked.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsServiceContainerPoliciesTest {

    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "policies";

    private final EcsContainerManager manager = mock(EcsContainerManager.class);
    private final EcsLoadBalancerRegistrar lbRegistrar = mock(EcsLoadBalancerRegistrar.class);
    private final Queue<Runnable> launches = new ConcurrentLinkedQueue<>();
    private EcsService service;

    @BeforeEach
    void setUp() throws InterruptedException {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(false);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        service = new EcsService(new RegionResolver(REGION, "000000000000"), manager, config, lbRegistrar,
                new InMemoryStorageFactory("000000000000"), null, new EcsExecSessionRegistry(), null, null,
                Clock.systemUTC(), queuedExecutor(launches), inlineExecutor());
        service.initializeStorage();
        service.createCluster(CLUSTER, REGION);
        when(manager.getExitCodeIfStopped(anyString())).thenReturn(null);
        when(manager.startTask(any(), any(), any(), anyString())).thenAnswer(invocation ->
                new EcsTaskHandle(((EcsTask) invocation.getArgument(0)).getTaskArn(), Map.of("app", "app-id"), Map.of()));
    }

    @AfterEach
    void tearDown() {
        service.stopManagedContainers();
    }

    @Test
    void aTaskWhoseContainersWaitStartsInTheBackgroundAndHoldsUpNoOtherService() {
        createService("waiting", 1, ContainerDependency.HEALTHY);
        createService("starting-in-order", 1, ContainerDependency.START);

        service.reconcileServices();

        assertEquals("RUNNING", tasks("starting-in-order", "RUNNING").getFirst().getLastStatus());
        EcsTask waiting = tasks("waiting", "RUNNING").getFirst();
        assertEquals("PENDING", waiting.getLastStatus());
        assertCounts("waiting", 0, 1);
        service.reconcileServices();
        assertEquals(1, launches.size(), "a task that is still starting must not be launched again");

        launches.remove().run();
        service.reconcileServices();

        assertEquals("RUNNING", waiting.getLastStatus());
        assertCounts("waiting", 1, 0);
        assertTrue(launches.isEmpty());
    }

    @Test
    void aStartingTaskThatIsNoLongerWantedIsAskedToStop() {
        createService("waiting", 2, ContainerDependency.SUCCESS);
        service.reconcileServices();
        assertEquals(2, tasks("waiting", "RUNNING").size());

        service.updateService(CLUSTER, "waiting", null, 1, null, REGION);
        service.reconcileServices();
        assertEquals(1, tasks("waiting", "RUNNING").size());
        assertEquals(2, launches.size());

        String replaced = tasks("waiting", "RUNNING").getFirst().getTaskArn();
        registerDefinition("waiting", ContainerDependency.SUCCESS, null);
        service.updateService(CLUSTER, "waiting", "waiting", 1, null, REGION);
        service.reconcileServices();

        assertEquals("STOPPED", service.describeTasks(CLUSTER, List.of(replaced), REGION).getFirst().getDesiredStatus());
        assertEquals(1, tasks("waiting", "RUNNING").size());
        assertEquals(3, launches.size(), "the new deployment must not wait for the old one's task");
    }

    @Test
    void launchesThatFailInTheBackgroundTripTheCircuitBreaker() {
        doThrow(new IllegalStateException("the container waited for exited with code 1"))
                .when(manager).startTask(any(), any(), any(), anyString());
        registerDefinition("failing", ContainerDependency.SUCCESS, null);
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster(CLUSTER);
        request.setServiceName("failing");
        request.setTaskDefinition("failing");
        request.setDesiredCount(1);
        request.setLaunchType(LaunchType.FARGATE);
        request.setDeploymentConfiguration(Map.of("deploymentCircuitBreaker", Map.of("enable", true, "rollback", false,
                "thresholdConfiguration", Map.of("type", "COUNT", "value", 2))));
        service.createService(request, REGION);

        for (int failure = 0; failure < 2; failure++) {
            service.reconcileServices();
            launches.remove().run();
        }
        service.reconcileServices();
        service.reconcileServices();

        assertTrue(launches.isEmpty(), "a failed deployment launches nothing more");
        EcsServiceModel failed = service.describeServices(CLUSTER, List.of("failing"), REGION).getFirst();
        assertEquals("FAILED", service.deploymentsFor(failed).getFirst().getRolloutState());
    }

    @Test
    void anEssentialContainerStartedAgainByItsPolicyKeepsItsTaskRunning() {
        registerDefinition("restarting", null, new ContainerRestartPolicy(true, null, 60));
        service.createService(CLUSTER, "restarting", "restarting", 1, LaunchType.FARGATE, List.of(), null, REGION);
        service.reconcileServices();
        EcsTask task = tasks("restarting", "RUNNING").getFirst();
        when(manager.getExitCodeIfStopped("app-id")).thenReturn(1);
        when(manager.restartByPolicy(eq(task), any(), any(), eq(1), eq(REGION))).thenReturn(true, false);

        service.reconcile();

        assertEquals("RUNNING", task.getLastStatus());
        assertEquals("RUNNING", task.getDesiredStatus());
        verify(lbRegistrar).releaseInstancePorts(task.getTaskArn());

        service.reconcile();

        assertEquals("STOPPED", task.getLastStatus());
        assertEquals("EssentialContainerExited", task.getStopCode());
    }

    private void createService(String name, int desiredCount, String condition) {
        registerDefinition(name, condition, null);
        service.createService(CLUSTER, name, name, desiredCount, LaunchType.FARGATE, List.of(), null, REGION);
    }

    private void registerDefinition(String family, String condition, ContainerRestartPolicy restartPolicy) {
        ContainerDefinition sidecar = new ContainerDefinition();
        sidecar.setName("sidecar");
        sidecar.setImage("sidecar:1");
        sidecar.setEssential(false);
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        app.setRestartPolicy(restartPolicy);
        if (condition != null) {
            app.setDependsOn(List.of(new ContainerDependency("sidecar", condition)));
        }
        service.registerTaskDefinition(family, List.of(sidecar, app), null, null, null, null, null, List.of(), REGION);
    }

    private List<EcsTask> tasks(String serviceName, String desiredStatus) {
        return service.describeTasks(CLUSTER,
                service.listTasks(CLUSTER, null, desiredStatus, serviceName, REGION), REGION);
    }

    private void assertCounts(String serviceName, int running, int pending) {
        EcsServiceModel svc = service.describeServices(CLUSTER, List.of(serviceName), REGION).getFirst();
        assertEquals(running, svc.getRunningCount());
        assertEquals(pending, svc.getPendingCount());
    }
}
