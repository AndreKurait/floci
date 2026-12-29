package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EcsHealthCheckGracePeriodServiceTest {

    private static final Instant STARTED = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void aTaskIsPastItsGracePeriodOnlyOnceTheGraceHasRun() {
        EcsServiceModel service = new EcsServiceModel();
        service.setHealthCheckGracePeriodSeconds(60);
        EcsTask task = new EcsTask();
        task.setStartedAt(STARTED);

        assertFalse(EcsService.pastHealthCheckGracePeriod(task, service, 0, STARTED.plusSeconds(59)));
        assertTrue(EcsService.pastHealthCheckGracePeriod(task, service, 0, STARTED.plusSeconds(60)));
    }

    @Test
    void aServiceWithoutAGracePeriodReplacesFromTheStartOfTheTask() {
        EcsServiceModel service = new EcsServiceModel();
        EcsTask task = new EcsTask();
        task.setStartedAt(STARTED);

        assertTrue(EcsService.pastHealthCheckGracePeriod(task, service, 0, STARTED));
    }

    @Test
    void aTaskThatNeverStartedIsNotPastAnyGracePeriod() {
        EcsServiceModel service = new EcsServiceModel();
        service.setHealthCheckGracePeriodSeconds(0);

        assertFalse(EcsService.pastHealthCheckGracePeriod(new EcsTask(), service, 0, STARTED.plusSeconds(3600)));
    }

    @Test
    void aServiceKeepsItsOwnGracePeriodWhereItIsLongerThanTheMinimum() {
        EcsServiceModel service = new EcsServiceModel();
        service.setHealthCheckGracePeriodSeconds(300);
        EcsTask task = new EcsTask();
        task.setStartedAt(STARTED);

        assertFalse(EcsService.pastHealthCheckGracePeriod(task, service, 120, STARTED.plusSeconds(299)));
        assertTrue(EcsService.pastHealthCheckGracePeriod(task, service, 120, STARTED.plusSeconds(300)));
    }

    @Test
    void theReconcilerReplacesAFailingTaskOnceTheMinimumGracePeriodHasPassed() {
        ManualClock clock = new ManualClock(STARTED);
        EcsContainerManager containers = mock(EcsContainerManager.class);
        // Mockito answers 0 for an Integer, which reads as "every container exited".
        when(containers.getExitCodeIfStopped(anyString())).thenReturn(null);
        when(containers.startTask(any(), any(), any(), anyString())).thenAnswer(invocation -> new EcsTaskHandle(
                invocation.<EcsTask>getArgument(0).getTaskArn(), Map.of("app", "docker-id"), Map.of()));
        EcsLoadBalancerRegistrar registrar = mock(EcsLoadBalancerRegistrar.class);
        when(registrar.deregisterTask(any(), any(), anyString())).thenReturn(Duration.ZERO);
        when(registrar.anyTargetUnhealthy(any())).thenReturn(true);
        EcsService ecs = EcsServiceFixtures.builder().dockerMode().containerManager(containers)
                .loadBalancerRegistrar(registrar).clock(clock).minHealthCheckGracePeriodSeconds(120).build();
        ecs.createCluster("shop", REGION);
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        app.setPortMappings(List.of(new PortMapping(8080)));
        String definition = ecs.registerTaskDefinition("web", List.of(app), null, null, null, null, null, List.of(),
                REGION).getTaskDefinitionArn();
        EcsLoadBalancer loadBalancer = new EcsLoadBalancer();
        loadBalancer.setTargetGroupArn(
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/1234567890abcdef");
        loadBalancer.setContainerName("app");
        loadBalancer.setContainerPort(8080);
        ecs.createService("shop", "web", definition, 1, LaunchType.FARGATE, List.of(loadBalancer), null, REGION);
        ecs.reconcile();
        String task = ecs.listTasks("shop", null, null, null, REGION).getFirst();

        clock.advance(Duration.ofSeconds(119));
        ecs.reconcile();
        assertEquals("RUNNING", describe(ecs, task).getDesiredStatus());

        clock.advance(Duration.ofSeconds(1));
        ecs.reconcile();
        assertEquals("STOPPED", describe(ecs, task).getDesiredStatus());
        assertEquals("Task failed ELB health checks", describe(ecs, task).getStoppedReason());
    }

    private static EcsTask describe(EcsService ecs, String task) {
        return ecs.describeTasks("shop", List.of(task), REGION).getFirst();
    }
}
