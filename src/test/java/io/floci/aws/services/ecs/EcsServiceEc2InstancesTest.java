package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.Failure;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.ServiceEvent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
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

    /** The agent of the instance starts, and its role may register it. */
    private static void connect(EcsService service, Instance instance) {
        service.connectInstance(instance, registration(instance), cluster -> Optional.empty());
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

    private static EcsService.StartTaskResult startOn(EcsService service, ContainerInstance host) {
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(CLUSTER);
        request.setTaskDefinition("app");
        request.setContainerInstances(List.of(host.getContainerInstanceArn()));
        return service.startTaskDetailed(request, REGION);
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

        connect(service, instance);

        ContainerInstance host = registered(service, "ACTIVE").getFirst();
        assertEquals("i-1", host.getEc2InstanceId());
        assertTrue(host.isAgentConnected());
        assertEquals(1, service.describeClusters(List.of(CLUSTER), REGION).getFirst().getRegisteredContainerInstancesCount());
        EcsTask task = run(service);
        assertEquals(host.getContainerInstanceArn(), task.getContainerInstanceArn());
        assertEquals(List.of("i-1", "us-east-1c", PROFILE),
                List.of(task.getEc2InstanceId(), task.getAvailabilityZone(), task.getIamInstanceProfileArn()));
        assertTrue(task.isOnSelfRegisteredInstance(), "it may use the network and the directories of its instance");
        assertTrue(host.getAttributes().stream().noneMatch(attribute -> attribute.name().startsWith("floci.")));
    }

    @Test
    void anInstanceWaitsForAClusterThatIsCreatedAfterIt() {
        EcsService service = EcsServiceFixtures.mockModeService();
        Instance waiting = instance("i-1");
        Instance terminated = instance("i-2");
        connect(service, waiting);
        connect(service, terminated);
        service.disconnectInstance(terminated, true);

        service.createCluster("green", REGION);
        service.connectAwaitingInstances();
        service.createCluster(CLUSTER, REGION);
        service.connectAwaitingInstances();

        assertEquals(List.of("i-1"), registered(service, "ACTIVE").stream().map(ContainerInstance::getEc2InstanceId).toList());
    }

    /** On AWS the agent's RegisterContainerInstance is denied, and the agent tries again. */
    @Test
    void anInstanceJoinsOnceItsRoleMayRegisterIt() {
        EcsService service = EcsServiceFixtures.mockModeService();
        String cluster = service.createCluster(CLUSTER, REGION).getClusterArn();
        Instance instance = instance("i-1");
        AtomicReference<Optional<String>> refusal = new AtomicReference<>(Optional.of("not authorized"));
        List<String> asked = new ArrayList<>();
        service.connectInstance(instance, registration(instance), arn -> {
            asked.add(arn);
            return refusal.get();
        });
        service.connectAwaitingInstances();
        assertEquals(List.of(), registered(service, "ACTIVE"));

        refusal.set(Optional.empty());
        service.connectAwaitingInstances();
        service.connectAwaitingInstances();

        assertEquals(1, registered(service, "ACTIVE").size());
        assertEquals(List.of(cluster, cluster, cluster), asked, "nothing is asked for an instance that has joined");
    }

    /** Another Region's cluster is there, and nothing asks whether the role would allow it. */
    @Test
    void anInstanceJoinsNoClusterOfAnotherRegion() {
        EcsService service = EcsServiceFixtures.mockModeService();
        String elsewhere = service.createCluster(CLUSTER, "eu-west-1").getClusterArn();
        Instance instance = instance("i-1");
        RegisterContainerInstanceRequest registration = registration(instance);
        registration.setCluster(elsewhere);

        service.connectInstance(instance, registration, arn -> fail("asked for " + arn));
        service.connectAwaitingInstances();

        assertEquals(List.of(), service.listContainerInstances(CLUSTER, "ACTIVE", "eu-west-1"));

        registration.setCluster(service.createCluster(CLUSTER, REGION).getClusterArn());
        service.connectInstance(instance, registration, arn -> Optional.empty());
        assertEquals(1, registered(service, "ACTIVE").size(), "its own Region's cluster, by ARN");
    }

    /** RegisterContainerInstance can name any instance, so the instance is not taken to agree. */
    @Test
    void anInstanceRegisteredByHandStaysAsThatCallMadeIt() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        Instance instance = instance("i-1");
        ContainerInstance host = service.registerContainerInstance(registration(instance), REGION);

        connect(service, instance);
        EcsTask task = run(service);
        service.disconnectInstance(instance, false);
        service.disconnectInstance(instance, true);

        assertEquals(List.of(host), registered(service, "ACTIVE"));
        assertFalse(host.isSelfRegistered());
        assertTrue(host.isAgentConnected());
        assertFalse(task.isOnSelfRegisteredInstance());
        assertEquals("RUNNING", service.describeTasks(CLUSTER, List.of(task.getTaskArn()), REGION).getFirst().getLastStatus());
    }

    @Test
    void aStoppedInstanceTakesNoTasksUntilItsAgentIsBack() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        Instance instance = instance("i-1");
        connect(service, instance);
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
        assertEquals(List.of("AGENT"), startOn(service, host).failures().stream().map(Failure::reason).toList());

        connect(service, instance);

        assertEquals(List.of(host.getContainerInstanceArn()), service.listContainerInstances(CLUSTER, "ACTIVE", REGION));
        assertEquals(host.getContainerInstanceArn(), run(service).getContainerInstanceArn());
    }

    @Test
    void theAgentDeregistersAnInstanceThatIsTerminatedButNotOneThatWasStoppedBefore() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        Instance running = instance("i-1");
        connect(service, running);
        EcsTask task = run(service);
        Instance stopped = instance("i-2");
        connect(service, stopped);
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
        connect(service, first);
        connect(service, second);
        service.createService(CLUSTER, "agents", "app", 1, LaunchType.EC2, List.of(), null, null, "DAEMON", null, null, REGION);
        service.reconcileServices();
        assertEquals(List.of("i-1", "i-2"), hostsOfRunningTasks(service));

        service.disconnectInstance(first, false);
        service.reconcileServices();
        assertEquals(List.of("i-2"), hostsOfRunningTasks(service));

        connect(service, first);
        service.reconcileServices();
        assertEquals(List.of("i-1", "i-2"), hostsOfRunningTasks(service));
    }

    /**
     * The instances of a cluster often register after its services are created, both by one stack. The service then
     * waits for them, says so in an event, and does not count as one whose tasks cannot start.
     */
    @Test
    void aServiceWaitsForItsFirstInstance() {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        EcsServiceModel web = service.createService(CLUSTER, "web", "app", 2, LaunchType.EC2, List.of(), null, REGION);

        service.reconcileServices();
        service.reconcileServices();

        assertFalse(service.hasLaunchFailure(web.getServiceArn()));
        List<ServiceEvent> events = service.eventsFor(web);
        assertEquals(List.of("(service web) was unable to place a task because no container instance met all of its requirements."
                + " Reason: No Container Instances were found in your cluster."), events.stream().map(ServiceEvent::message).toList());
        service.reconcileServices();
        assertEquals(events, service.eventsFor(web), "one event for the whole wait");

        connect(service, instance("i-1"));

        // Nobody asks for this pass: the registration does.
        await().until(() -> hostsOfRunningTasks(service).equals(List.of("i-1", "i-1")));
        assertEquals(List.of("(service web) has reached a steady state."),
                service.eventsFor(web).stream().map(ServiceEvent::message).toList());
    }

    @Test
    void theWaitForAServiceGoesOnUntilAnInstanceTakesItsTasks() throws Exception {
        EcsService service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        registerDefinition(service);
        EcsServiceModel web = service.createService(CLUSTER, "web", "app", 1, LaunchType.EC2, List.of(), null, REGION);
        String message = assertThrows(AwsException.class,
                () -> service.awaitServiceStable(web, Duration.ofMillis(200))).getMessage();
        assertEquals("Service " + web.getServiceArn() + " did not stabilize. (service web) was unable to place a task because no"
                + " container instance met all of its requirements. Reason: No Container Instances were found in your cluster.", message);

        CompletableFuture<Void> wait = CompletableFuture.runAsync(() -> service.awaitServiceStable(web, Duration.ofSeconds(30)));
        connect(service, instance("i-1"));

        wait.get(30, TimeUnit.SECONDS);
        assertEquals(List.of("i-1"), hostsOfRunningTasks(service));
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
        connect(service, busy);
        run(service);
        run(service);
        Instance idle = instance("i-2");
        connect(service, idle);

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
            connect(service, instance);

            service.disconnectInstance(instance, true);

            verify(containers).instanceTerminated("i-1");
        } finally {
            service.beginTeardown();
        }
    }
}
