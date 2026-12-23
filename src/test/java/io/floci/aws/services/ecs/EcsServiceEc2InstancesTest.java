package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** EC2 instances whose agent joins a cluster by itself: they come, stop and go as container instances with their tasks. */
class EcsServiceEc2InstancesTest {

    private static final String REGION = EcsServiceFixtures.REGION;
    private static final String CLUSTER = "blue";
    private static final String PROFILE = "arn:aws:iam::000000000000:instance-profile/hosts";

    private static Instance instance(String id) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setOwnerId(EcsServiceFixtures.ACCOUNT);
        instance.setRegion(REGION);
        instance.setIamInstanceProfileArn(PROFILE);
        return instance;
    }

    private static RegisterContainerInstanceRequest registration(Instance instance) {
        RegisterContainerInstanceRequest registration = new RegisterContainerInstanceRequest();
        registration.setCluster(CLUSTER);
        registration.setInstanceIdentityDocument("{\"instanceId\":\"" + instance.getInstanceId()
                + "\",\"availabilityZone\":\"us-east-1c\",\"instanceType\":\"m5.large\"}");
        return registration;
    }

    private static List<ContainerInstance> registered(EcsService service, String status) {
        return service.describeContainerInstances(CLUSTER, service.listContainerInstances(CLUSTER, status, REGION), REGION);
    }

    private static void registerDefinition(EcsService service) {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        service.registerTaskDefinition("app", List.of(app), null, null, null, null, null, List.of("EC2"), REGION);
    }

    /** A task of the definition, once it runs. */
    private static EcsTask run(EcsService service) {
        String arn = service.runTask(CLUSTER, "app", 1, LaunchType.EC2, null, null, List.of(), null, REGION)
                .getFirst().getTaskArn();
        return await().until(() -> service.describeTasks(CLUSTER, List.of(arn), REGION).getFirst(),
                task -> "RUNNING".equals(task.getLastStatus()));
    }

    @Test
    void anInstanceJoinsItsClusterAndGivesItsTasksItsZoneAndProfile() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        Instance instance = instance("i-1");

        service.connectInstance(instance, registration(instance));

        ContainerInstance host = registered(service, "ACTIVE").getFirst();
        assertEquals("i-1", host.getEc2InstanceId());
        assertTrue(host.isAgentConnected());
        assertEquals(1, service.describeClusters(List.of(CLUSTER), REGION).getFirst().getRegisteredContainerInstancesCount());
        EcsTask task = run(service);
        assertEquals(host.getContainerInstanceArn(), task.getContainerInstanceArn());
        assertEquals(List.of("i-1", "us-east-1c", PROFILE),
                List.of(task.getEc2InstanceId(), task.getAvailabilityZone(), task.getIamInstanceProfileArn()));
        assertTrue(host.getAttributes().stream().noneMatch(attribute -> attribute.name().startsWith("floci.")));
    }

    @Test
    void anInstanceWaitsForAClusterThatIsCreatedAfterIt() {
        EcsService service = EcsServiceFixtures.mockModeService();
        Instance waiting = instance("i-1");
        Instance terminated = instance("i-2");
        service.connectInstance(waiting, registration(waiting));
        service.connectInstance(terminated, registration(terminated));
        service.disconnectInstance(terminated, true);

        service.createCluster("green", REGION);
        service.createCluster(CLUSTER, REGION);

        assertEquals(List.of("i-1"), registered(service, "ACTIVE").stream().map(ContainerInstance::getEc2InstanceId).toList());
    }

    @Test
    void aStoppedInstanceTakesNoTasksUntilItsAgentIsBack() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        Instance instance = instance("i-1");
        service.connectInstance(instance, registration(instance));
        ContainerInstance host = registered(service, "ACTIVE").getFirst();
        EcsTask task = run(service);

        service.disconnectInstance(instance, false);

        EcsTask stopped = service.describeTasks(CLUSTER, List.of(task.getTaskArn()), REGION).getFirst();
        assertEquals("STOPPED", stopped.getLastStatus());
        assertEquals("Host EC2 (instance i-1) stopped.", stopped.getStoppedReason());
        assertFalse(host.isAgentConnected());
        assertEquals("ACTIVE", host.getStatus());
        assertEquals("No Container Instances were found in your cluster.",
                assertThrows(AwsException.class, () -> run(service)).getMessage());

        service.connectInstance(instance, registration(instance));

        assertEquals(List.of(host.getContainerInstanceArn()), service.listContainerInstances(CLUSTER, "ACTIVE", REGION));
        assertEquals(host.getContainerInstanceArn(), run(service).getContainerInstanceArn());
    }

    @Test
    void theAgentDeregistersAnInstanceThatIsTerminatedButNotOneThatWasStoppedBefore() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        Instance running = instance("i-1");
        service.connectInstance(running, registration(running));
        EcsTask task = run(service);
        Instance stopped = instance("i-2");
        service.connectInstance(stopped, registration(stopped));
        service.disconnectInstance(stopped, false);

        service.disconnectInstance(running, true);
        service.disconnectInstance(stopped, true);

        EcsTask ended = service.describeTasks(CLUSTER, List.of(task.getTaskArn()), REGION).getFirst();
        assertEquals(List.of("STOPPED", "Host EC2 (instance i-1) terminated.", "TerminationNotice"),
                List.of(ended.getLastStatus(), ended.getStoppedReason(), ended.getStopCode()));
        assertEquals("i-1", registered(service, "INACTIVE").getFirst().getEc2InstanceId());
        assertEquals("i-2", registered(service, "ACTIVE").getFirst().getEc2InstanceId());
        assertEquals(1, service.describeClusters(List.of(CLUSTER), REGION).getFirst().getRegisteredContainerInstancesCount());
    }

    @Test
    void aDaemonFollowsTheInstancesWhoseAgentsAreConnected() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        Instance first = instance("i-1");
        Instance second = instance("i-2");
        service.connectInstance(first, registration(first));
        service.connectInstance(second, registration(second));
        service.createService(CLUSTER, "agents", "app", 1, LaunchType.EC2, List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        assertEquals(List.of("i-1", "i-2"), hostsOfRunningTasks(service));

        service.disconnectInstance(first, false);
        service.reconcileServices();
        assertEquals(List.of("i-2"), hostsOfRunningTasks(service));

        service.connectInstance(first, registration(first));
        service.reconcileServices();
        assertEquals(List.of("i-1", "i-2"), hostsOfRunningTasks(service));
    }

    @Test
    void aHostTaskGoesWhereItsPortIsFree() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        ContainerDefinition web = new ContainerDefinition();
        web.setName("web");
        web.setImage("web:1");
        web.setPortMappings(List.of(new PortMapping(8080, 8080, "tcp")));
        service.registerTaskDefinition("web", List.of(web), NetworkMode.host, null, null, null, null, List.of("EC2"), REGION);
        Instance busy = instance("i-1");
        service.connectInstance(busy, registration(busy));
        run(service);
        run(service);
        Instance idle = instance("i-2");
        service.connectInstance(idle, registration(idle));

        // The second task finds fewer tasks on the instance of the first one, but also its port.
        service.createService(CLUSTER, "web", "web", 2, LaunchType.EC2, List.of(), null, REGION);
        service.reconcileServices();

        assertEquals(List.of("i-1", "i-2"), service.describeTasks(CLUSTER,
                service.listTasks(CLUSTER, "web", "RUNNING", null, REGION), REGION).stream()
                .map(EcsTask::getEc2InstanceId).sorted().toList());
    }

    private static List<String> hostsOfRunningTasks(EcsService service) {
        return service.describeTasks(CLUSTER, service.listTasks(CLUSTER, null, "RUNNING", null, REGION), REGION).stream()
                .map(EcsTask::getEc2InstanceId).sorted().toList();
    }

    @Test
    void whatATerminatedInstanceOfferedItsTasksGoesWithIt() {
        EcsContainerManager containers = mock(EcsContainerManager.class);
        when(containers.removeLeftoverContainers()).thenReturn(true);
        when(containers.startTask(any(), any(), any(), eq(REGION))).thenAnswer(call ->
                new EcsTaskHandle(call.<EcsTask>getArgument(0).getTaskArn(), Map.of("app", "cid"), Map.of()));
        EcsService service = EcsServiceFixtures.builder().dockerMode().containerManager(containers).build();
        try {
            service.createCluster(CLUSTER, REGION);
            Instance instance = instance("i-1");
            service.connectInstance(instance, registration(instance));
            assertFalse(service.placesTasksOnInstances(REGION), "it does not run in a container");
            when(containers.runningInstance(EcsServiceFixtures.ACCOUNT, REGION, "i-1")).thenReturn(Optional.of(instance));
            assertTrue(service.placesTasksOnInstances(REGION));
            assertFalse(service.placesTasksOnInstances("eu-west-1"));

            service.disconnectInstance(instance, true);

            verify(containers).instanceTerminated("i-1");
            assertFalse(service.placesTasksOnInstances(REGION));
        } finally {
            service.beginTeardown();
        }
    }
}
