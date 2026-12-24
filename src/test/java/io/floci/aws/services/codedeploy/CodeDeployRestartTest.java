package io.floci.aws.services.codedeploy;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codedeploy.CodeDeployAgentDeployment.Outcome;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.ssm.SsmCommandService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A deployment that is running when Floci stops ends as failed when Floci starts again. The restart is a second
 * service over a copy of the first one's files, made while the deployment runs.
 */
class CodeDeployRestartTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @TempDir
    Path directory;

    private final List<StorageFactory> storages = new ArrayList<>();
    private Runnable stopFirst = () -> { };

    @AfterEach
    void stop() {
        stopFirst.run();
        storages.forEach(StorageFactory::shutdownAll);
    }

    @Test
    void aLambdaDeploymentInterruptedWhileItShiftsTrafficEndsAsFailed() {
        Floci first = new Floci(directory.resolve("first"));
        first.service.createApplication(REGION, "app", "Lambda", null);
        first.service.createDeploymentGroup(REGION, "app", "group",
                "CodeDeployDefault.LambdaCanary10Percent5Minutes", "arn:role", null, null);
        String id = first.service.createDeployment(REGION, "app", "group", null, appSpec("""
                {"Resources":[{"fn":{"Properties":{"Name":"fn","Alias":"live","CurrentVersion":"1","TargetVersion":"2"}}}]}
                """), null);
        stopFirst = () -> stopAndAwait(first.service, id);
        await().until(() -> storedEvents(id).contains("AllowTraffic:InProgress"));

        Floci second = restart();

        Deployment deployment = second.service.getDeployment(REGION, id);
        assertInterrupted(deployment);
        Map<String, Object> target = target(second.service, id);
        assertEquals("Failed", target.get("status"));
        assertEquals(List.of("AllowTraffic:Failed"), events(second.service, id));
        assertEquals(List.of(id), second.service.listDeployments(REGION, "app", "group", List.of("Failed")));
        assertEquals("Succeeded", second.service.stopDeployment(REGION, id).get("status"));
        assertInterrupted(started("second", "third").service.getDeployment(REGION, id));
    }

    @Test
    void anEcsDeploymentInterruptedAfterItMovedTrafficMovesItBack() {
        Floci first = new Floci(directory.resolve("first"));
        String id = interruptEcsDeployment(first, "AfterAllowTraffic");

        Floci second = restart();

        assertInterrupted(second.service.getDeployment(REGION, id));
        assertEquals(List.of("Install:Succeeded", "TestTraffic:Succeeded", "AllowTraffic:Succeeded",
                "AfterAllowTraffic:Failed"), events(second.service, id));
        verify(second.elb).shiftListenerForward(REGION, "prod", "green", "blue", 100);
        verify(second.elb).shiftListenerForward(REGION, "test", "green", "blue", 100);
        assertEquals(List.of("InProgress", "InProgress"), second.statusWhenMovedBack);
    }

    /** A restart between the two would find the deployment ended and leave the listeners where they are. */
    @Test
    void anEcsDeploymentThatIsStoppedEndsAfterItMovedTrafficBack() {
        Floci first = new Floci(directory.resolve("first"));
        String id = interruptEcsDeployment(first, "AfterAllowTraffic");

        stopAndAwait(first.service, id);

        assertEquals(List.of("InProgress", "InProgress"), first.statusWhenMovedBack);
    }

    @Test
    void anEcsDeploymentInterruptedBeforeItMovedTrafficLeavesTheListeners() {
        String id = interruptEcsDeployment(new Floci(directory.resolve("first")), "AfterInstall");

        Floci second = restart();

        assertInterrupted(second.service.getDeployment(REGION, id));
        verify(second.elb, never()).shiftListenerForward(any(), any(), any(), any(), anyInt());
    }

    /** As a deployment that fails does: the listeners first, so that no request goes to tasks that stop. */
    @Test
    void anEcsDeploymentInterruptedBeforeItsTaskSetWasPrimaryDeletesIt() {
        String id = interruptEcsDeployment(new Floci(directory.resolve("first")), "AfterAllowTraffic");

        Floci second = started("first", "second", floci -> when(floci.ecs.describeTaskSets("cluster", "service", null,
                REGION)).thenReturn(List.of(taskSet("blue-task-set", "PRIMARY", null),
                taskSet("green-task-set", "ACTIVE", id), taskSet("other-task-set", "ACTIVE", "d-other"))));

        assertInterrupted(second.service.getDeployment(REGION, id));
        InOrder order = inOrder(second.elb, second.ecs);
        order.verify(second.elb).shiftListenerForward(REGION, "test", "green", "blue", 100);
        order.verify(second.ecs).deleteTaskSet("cluster", "service", "green-task-set", true, REGION);
        verify(second.ecs, times(1)).deleteTaskSet(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void anEcsDeploymentInterruptedAfterItsTaskSetBecamePrimaryKeepsIt() {
        String id = interruptEcsDeployment(new Floci(directory.resolve("first")), "AfterAllowTraffic");

        Floci second = started("first", "second", floci -> {
            when(floci.ecs.describeTaskSets("cluster", "service", null, REGION))
                    .thenReturn(List.of(taskSet("green-task-set", "PRIMARY", id)));
            when(floci.ecs.settlePrimaryTaskSet("cluster", "service", "green-task-set", REGION)).thenReturn(true);
        });

        assertInterrupted(second.service.getDeployment(REGION, id));
        verify(second.ecs, never()).deleteTaskSet(any(), any(), any(), anyBoolean(), any());
        verify(second.elb, never()).shiftListenerForward(any(), any(), any(), any(), anyInt());
    }

    @Test
    void anEcsDeploymentInterruptedKeepsItsTaskSetWhenAListenerCannotGoBack() {
        String id = interruptEcsDeployment(new Floci(directory.resolve("first")), "AfterAllowTraffic");

        Floci second = started("first", "second", floci -> {
            when(floci.ecs.describeTaskSets("cluster", "service", null, REGION))
                    .thenReturn(List.of(taskSet("green-task-set", "ACTIVE", id)));
            doThrow(new IllegalStateException("not now")).when(floci.elb)
                    .shiftListenerForward(REGION, "prod", "green", "blue", 100);
        });

        assertInterrupted(second.service.getDeployment(REGION, id));
        verify(second.elb).shiftListenerForward(REGION, "test", "green", "blue", 100);
        verify(second.ecs, never()).deleteTaskSet(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void anAgentDeploymentInterruptedResumesTheSuspendedProcessesAndRollsBack() {
        Floci first = new Floci(directory.resolve("first"));
        first.service.createApplication(REGION, "app", "Server", null);
        first.service.createDeploymentGroup(REGION, "app", "group", "CodeDeployDefault.OneAtATime", "arn:role",
                Map.of("autoRollbackConfiguration", Map.of("enabled", true, "events", List.of("DEPLOYMENT_FAILURE"))),
                null);
        String good = first.service.createDeployment(REGION, "app", "group", null, s3Revision("good"), null);
        awaitStatus(first.service, good, "Succeeded");
        String interrupted = first.service.createDeployment(REGION, "app", "group", null, s3Revision("endless"), null);
        await().untilAsserted(() -> verify(first.hooks, times(2)).suspendProcesses(eq(REGION), any()));

        Floci second = restart();

        assertEquals("Succeeded", second.service.getDeployment(REGION, good).getStatus());
        Deployment deployment = second.service.getDeployment(REGION, interrupted);
        assertInterrupted(deployment);
        assertEquals("Failed", target(second.service, interrupted).get("status"));
        String groupId = second.service.getDeploymentGroup(REGION, "app", "group").getDeploymentGroupId();
        verify(second.hooks).resumeProcesses(eq(REGION), argThat(group -> groupId.equals(group.getDeploymentGroupId())));
        String rollback = deployment.getRollbackInfo().get("rollbackDeploymentId");
        assertNotNull(rollback);
        awaitStatus(second.service, rollback, "Succeeded");
        assertEquals(s3Revision("good"), second.service.getDeployment(REGION, rollback).getRevision());
    }

    @Test
    void aDeploymentThatEndedStaysAsItEnded() {
        Floci first = new Floci(directory.resolve("first"));
        first.service.createApplication(REGION, "app", "Lambda", null);
        first.service.createDeploymentGroup(REGION, "app", "group", "CodeDeployDefault.LambdaAllAtOnce", "arn:role",
                null, null);
        String id = first.service.createDeployment(REGION, "app", "group", null, appSpec("""
                {"Resources":[{"fn":{"Properties":{"Name":"fn","Alias":"live","CurrentVersion":"1","TargetVersion":"2"}}}]}
                """), "kept");
        awaitStatus(first.service, id, "Succeeded");
        Deployment ended = first.service.getDeployment(REGION, id);

        Floci second = restart();

        Deployment kept = second.service.getDeployment(REGION, id);
        assertEquals("Succeeded", kept.getStatus());
        assertNull(kept.getErrorInformation());
        assertEquals("kept", kept.getDescription());
        assertEquals(ended.getCompleteTime(), kept.getCompleteTime());
        assertEquals(List.of("AllowTraffic:Succeeded"), events(second.service, id));
    }

    /** Starts an ECS deployment that waits for ever in the named hook. */
    private String interruptEcsDeployment(Floci first, String hook) {
        first.service.createApplication(REGION, "app", "ECS", null);
        first.service.createDeploymentGroup(REGION, "app", "group", "CodeDeployDefault.ECSAllAtOnce", "arn:role",
                Map.of("ecsServices", List.of(Map.of("clusterName", "cluster", "serviceName", "service")),
                        "loadBalancerInfo", Map.of("targetGroupPairInfoList", List.of(Map.of(
                                "targetGroups", List.of(Map.of("name", "blue"), Map.of("name", "green")),
                                "prodTrafficRoute", Map.of("listenerArns", List.of("prod")),
                                "testTrafficRoute", Map.of("listenerArns", List.of("test")))))), null);
        String id = first.service.createDeployment(REGION, "app", "group", null, appSpec("""
                {"Resources":[{"TargetService":{"Properties":{"TaskDefinition":"td:2",
                "LoadBalancerInfo":{"ContainerName":"app","ContainerPort":80}}}}],"Hooks":[{"%s":"hook"}]}
                """.formatted(hook)), null);
        stopFirst = () -> stopAndAwait(first.service, id);
        await().until(() -> storedEvents(id).contains(hook + ":InProgress"));
        return id;
    }

    private static TaskSet taskSet(String arn, String status, String externalId) {
        TaskSet taskSet = new TaskSet();
        taskSet.setId(arn);
        taskSet.setTaskSetArn(arn);
        taskSet.setStatus(status);
        taskSet.setExternalId(externalId);
        return taskSet;
    }

    private static void assertInterrupted(Deployment deployment) {
        assertEquals("Failed", deployment.getStatus());
        assertEquals("INTERNAL_ERROR", deployment.getErrorInformation().get("code"));
        assertNotNull(deployment.getCompleteTime());
    }

    private static void stopAndAwait(CodeDeployService service, String id) {
        service.stopDeployment(REGION, id);
        awaitStatus(service, id, "Stopped");
    }

    private static void awaitStatus(CodeDeployService service, String id, String status) {
        await().atMost(Duration.ofSeconds(10))
                .until(() -> status.equals(service.getDeployment(REGION, id).getStatus()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> target(CodeDeployService service, String id) {
        return (Map<String, Object>) service.batchGetDeploymentTargets(REGION, id, List.of()).getFirst().values()
                .stream().filter(Map.class::isInstance).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<String> events(CodeDeployService service, String id) {
        return ((List<Map<String, Object>>) target(service, id).get("lifecycleEvents")).stream()
                .map(event -> event.get("lifecycleEventName") + ":" + event.get("status")).toList();
    }

    /**
     * The events that a restart would find now. The running deployment shows an event a moment before it is stored, so
     * a restart made on that could miss it.
     */
    private List<String> storedEvents(String id) {
        return events(copied("first", "look-" + storages.size()).service, id);
    }

    private static Map<String, Object> appSpec(String content) {
        return Map.of("revisionType", "AppSpecContent", "appSpecContent", Map.of("content", content));
    }

    private static Map<String, Object> s3Revision(String key) {
        return Map.of("revisionType", "S3",
                "s3Location", Map.of("bucket", "revisions", "key", key, "bundleType", "zip"));
    }

    /** Floci started again on what the first one has on disk now. */
    private Floci restart() {
        return started("first", "second");
    }

    private Floci started(String from, String to) {
        return started(from, to, floci -> { });
    }

    private Floci started(String from, String to, Consumer<Floci> beforeItStarts) {
        Floci floci = copied(from, to);
        beforeItStarts.accept(floci);
        floci.service.endInterruptedDeployments();
        return floci;
    }

    /** Floci over a copy of the files, before it ends the deployments that were interrupted. */
    private Floci copied(String from, String to) {
        Path copy = directory.resolve(to);
        try (Stream<Path> files = Files.list(directory.resolve(from))) {
            Files.createDirectories(copy);
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Files.copy(file, copy.resolve(file.getFileName()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Floci(copy);
    }

    private final class Floci {
        private final LambdaService lambda = mock(LambdaService.class);
        private final EcsService ecs = mock(EcsService.class);
        private final ElbV2Service elb = mock(ElbV2Service.class);
        private final CodeDeployLaunchHooks hooks = mock(CodeDeployLaunchHooks.class);
        private final List<String> statusWhenMovedBack = new CopyOnWriteArrayList<>();
        private final CodeDeployService service;

        private Floci(Path files) {
            when(lambda.invoke(any(), any(), any(), any())).thenReturn(new InvokeResult());
            for (String name : List.of("blue", "green")) {
                TargetGroup group = new TargetGroup();
                group.setTargetGroupArn(name);
                when(elb.getTargetGroupByName(REGION, name)).thenReturn(group);
            }
            EcsLoadBalancer serving = new EcsLoadBalancer();
            serving.setTargetGroupArn("blue");
            serving.setContainerName("app");
            serving.setContainerPort(80);
            EcsServiceModel served = new EcsServiceModel();
            served.setLoadBalancers(List.of(serving));
            when(ecs.describeServices("cluster", List.of("service"), REGION)).thenReturn(List.of(served));
            when(ecs.findServiceTarget("cluster", "service", REGION)).thenReturn(Optional.of(
                    new EcsService.ServiceTarget("cluster", "cluster-arn", "service", "service-arn")));
            TaskSet green = taskSet("green-task-set", "ACTIVE", null);
            when(ecs.createTaskSet(any(), eq(REGION))).thenReturn(green);
            when(ecs.taskSetRunsItsTasks("cluster", "service", "green-task-set", REGION)).thenReturn(true);
            StorageFactory storage = storage(files);
            service = new CodeDeployService(lambda, ecs, elb, mock(SsmCommandService.class), mock(Ec2Service.class),
                    JacksonConfig.jsonMapper(), new RegionResolver(REGION, ACCOUNT), storage, agent(), hooks,
                    CodeDeployTestRoles.allowAll(), allowServiceRoles());
            service.initializeStorage();
            doAnswer(call -> {
                String id = service.listDeployments(REGION, "app", "group", null).getFirst();
                statusWhenMovedBack.add(service.getDeployment(REGION, id).getStatus());
                return null;
            }).when(elb).shiftListenerForward(eq(REGION), any(), eq("green"), eq("blue"), eq(100));
        }

        /** An agent deployment that succeeds at once, or never ends when its revision is {@code endless}. */
        private CodeDeployAgentDeployment agent() {
            CodeDeployAgentDeployment agent = mock(CodeDeployAgentDeployment.class);
            when(agent.prepare(eq(REGION), any(), anyString(), any(), anyString())).thenAnswer(call ->
                    new CodeDeployAgentDeployment.Prepared(ACCOUNT, REGION,
                            call.<DeploymentGroup>getArgument(1).getDeploymentGroupId(), call.getArgument(2), Map.of(),
                            Map.of("i-target", AwsArnUtils.Arn.of("ec2", REGION, ACCOUNT, "instance/i-target")
                                    .toString()), List.of("i-target"), call.getArgument(4), null));
            doAnswer(call -> {
                Deployment deployment = call.getArgument(2);
                deployment.setStatus("InProgress");
                call.<List<Map<String, Object>>>getArgument(3).getFirst().put("status", "InProgress");
                call.<Supplier<Runnable>>getArgument(5).get();
                if (!s3Revision("endless").equals(deployment.getRevision())) {
                    call.<Consumer<Outcome>>getArgument(6).accept(new Outcome("Succeeded", null, null));
                }
                return null;
            }).when(agent).run(any(), any(), any(), any(), any(), any(), any());
            return agent;
        }

        private StorageFactory storage(Path files) {
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.storage().persistentPath()).thenReturn(files.toString());
            when(config.storage().wal().compactionIntervalMs()).thenReturn(30_000L);
            when(config.defaultAccountId()).thenReturn(ACCOUNT);
            ServiceConfigAccess access = mock(ServiceConfigAccess.class);
            when(access.storageMode("codedeploy")).thenReturn("persistent");
            StorageFactory storage = new StorageFactory(config, access);
            storages.add(storage);
            return storage;
        }
    }
}
