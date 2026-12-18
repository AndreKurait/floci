package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.services.ecs.EcsServiceFixtures.ACCOUNT;
import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The four ways a request names a task definition, as the ECS API reference gives them: a full ARN with its
 * revision and {@code family:revision} name that revision, and a family alone or an ARN without a revision
 * name the family's latest {@code ACTIVE} revision. An ARN without a revision names a definition only in its
 * own partition, Region and account. A reference a service already holds, and DeregisterTaskDefinition, keep
 * reading a family alone as its latest revision of any status.
 */
class EcsTaskDefinitionReferenceTest {

    private static final String FAMILY = "ref-fam";
    private static final String CLUSTER = "ref-cluster";
    private static final String REVISIONLESS_ARN =
            "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-definition/" + FAMILY;

    private EcsService service;
    private TaskDefinition first;
    private TaskDefinition second;

    @BeforeEach
    void setUp() {
        service = EcsServiceFixtures.mockModeService();
        service.createCluster(CLUSTER, REGION);
        first = register("arn:aws:iam::" + ACCOUNT + ":role/first");
        second = register("arn:aws:iam::" + ACCOUNT + ":role/second");
    }

    @Test
    void describeTaskDefinition_revisionlessArn_isTheLatestActiveRevision() {
        assertEquals(second.getTaskDefinitionArn(),
                service.describeTaskDefinition(REVISIONLESS_ARN, REGION).getTaskDefinitionArn());
    }

    @Test
    void describeTaskDefinition_revisionlessArn_skipsAnInactiveLatestRevision() {
        service.deregisterTaskDefinition(second.getTaskDefinitionArn(), REGION);

        assertEquals(first.getTaskDefinitionArn(),
                service.describeTaskDefinition(REVISIONLESS_ARN, REGION).getTaskDefinitionArn());
    }

    @Test
    void describeTaskDefinition_familyAlone_isTheLatestActiveRevision() {
        assertEquals(second.getTaskDefinitionArn(),
                service.describeTaskDefinition(FAMILY, REGION).getTaskDefinitionArn());

        service.deregisterTaskDefinition(second.getTaskDefinitionArn(), REGION);

        assertEquals(first.getTaskDefinitionArn(),
                service.describeTaskDefinition(FAMILY, REGION).getTaskDefinitionArn());
    }

    @Test
    void describeTaskDefinition_withoutAnActiveRevision_isAClientException() {
        service.deregisterTaskDefinition(first.getTaskDefinitionArn(), REGION);
        service.deregisterTaskDefinition(second.getTaskDefinitionArn(), REGION);

        assertClientException(REVISIONLESS_ARN);
        assertClientException(FAMILY);
    }

    @Test
    void describeTaskDefinition_aRevision_isThatRevision() {
        assertEquals(first.getTaskDefinitionArn(),
                service.describeTaskDefinition(FAMILY + ":1", REGION).getTaskDefinitionArn());
        assertEquals(first.getTaskDefinitionArn(),
                service.describeTaskDefinition(first.getTaskDefinitionArn(), REGION).getTaskDefinitionArn());
        assertEquals(second.getTaskDefinitionArn(),
                service.describeTaskDefinition(FAMILY + ":2", REGION).getTaskDefinitionArn());
        assertEquals(second.getTaskDefinitionArn(),
                service.describeTaskDefinition(second.getTaskDefinitionArn(), REGION).getTaskDefinitionArn());
    }

    @Test
    void describeTaskDefinition_revisionlessArnOfAnotherAccountRegionOrPartition_isAClientException() {
        assertClientException("arn:aws:ecs:" + REGION + ":123456789012:task-definition/" + FAMILY);
        assertClientException("arn:aws:ecs:eu-west-1:" + ACCOUNT + ":task-definition/" + FAMILY);
        assertClientException("arn:aws-cn:ecs:" + REGION + ":" + ACCOUNT + ":task-definition/" + FAMILY);
        assertClientException("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":service/" + FAMILY);
    }

    @Test
    void describeTaskDefinition_revisionlessArn_isNotFoundFromAnotherRegion() {
        service.registerTaskDefinition(FAMILY, List.of(container()), null, null, null, null, null, List.of(),
                "eu-west-1");

        AwsException e = assertThrows(AwsException.class,
                () -> service.describeTaskDefinition(REVISIONLESS_ARN, "eu-west-1"));

        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void runTask_revisionlessArn_runsTheLatestActiveRevision() {
        EcsTask task = service.runTask(CLUSTER, REVISIONLESS_ARN, 1, LaunchType.FARGATE, null, null,
                List.of(), null, REGION).getFirst();

        assertEquals(second.getTaskDefinitionArn(), task.getTaskDefinitionArn());
    }

    @Test
    void startTask_revisionlessArn_startsTheLatestActiveRevision() {
        ContainerInstance instance = service.registerContainerInstance(CLUSTER, null, null, REGION);

        EcsTask task = service.startTask(CLUSTER, List.of(instance.getContainerInstanceArn()), REVISIONLESS_ARN,
                null, null, REGION).getFirst();

        assertEquals(second.getTaskDefinitionArn(), task.getTaskDefinitionArn());
    }

    @Test
    void runTask_revisionlessArnOfAnotherAccount_isAClientException() {
        AwsException e = assertThrows(AwsException.class, () -> service.runTask(CLUSTER,
                "arn:aws:ecs:" + REGION + ":123456789012:task-definition/" + FAMILY, 1, LaunchType.FARGATE,
                null, null, List.of(), null, REGION));

        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void createAndUpdateService_revisionlessArn_pinTheLatestActiveRevision() {
        EcsServiceModel created = service.createService(CLUSTER, "ref-svc", REVISIONLESS_ARN, 0,
                LaunchType.FARGATE, List.of(), null, REGION);

        assertEquals(second.getTaskDefinitionArn(), created.getTaskDefinition());

        TaskDefinition third = register(null);
        EcsServiceModel updated = service.updateService(CLUSTER, "ref-svc", REVISIONLESS_ARN, null, null, REGION);

        assertEquals(third.getTaskDefinitionArn(), updated.getTaskDefinition());
    }

    @Test
    void createTaskSet_revisionlessArn_usesTheLatestActiveRevision() {
        CreateServiceRequest create = new CreateServiceRequest();
        create.setCluster(CLUSTER);
        create.setServiceName("ref-external");
        create.setTaskDefinition(FAMILY + ":1");
        create.setDesiredCount(0);
        create.setDeploymentControllerType("EXTERNAL");
        service.createService(create, REGION);
        CreateTaskSetRequest request = new CreateTaskSetRequest();
        request.setCluster(CLUSTER);
        request.setService("ref-external");
        request.setTaskDefinition(REVISIONLESS_ARN);
        request.setLaunchType(LaunchType.FARGATE);

        TaskSet taskSet = service.createTaskSet(request, REGION);

        assertEquals(second.getTaskDefinitionArn(), taskSet.getTaskDefinition());
    }

    @Test
    void requestResources_revisionlessArn_areTheLatestActiveRevision() {
        assertEquals(Optional.of(second.getTaskDefinitionArn()),
                service.findByMembers("task-definition", List.of(REVISIONLESS_ARN), REGION));
        assertEquals(List.of("arn:aws:iam::" + ACCOUNT + ":role/second"),
                service.taskDefinitionRoles(REVISIONLESS_ARN, REGION));
        assertEquals(Optional.empty(), service.findByMembers("task-definition",
                List.of("arn:aws:ecs:" + REGION + ":123456789012:task-definition/" + FAMILY), REGION));
        assertEquals(List.of(), service.taskDefinitionRoles(
                "arn:aws:ecs:eu-west-1:" + ACCOUNT + ":task-definition/" + FAMILY, REGION));
    }

    @Test
    void storedServiceReference_familyAlone_isTheLatestRevisionOfAnyStatus() {
        EcsServiceModel svc = service.createService(CLUSTER, "stored-family", FAMILY + ":1", 0,
                LaunchType.FARGATE, List.of(), null, REGION);
        // A service persisted before create pinned the ARN still holds the raw family.
        svc.setTaskDefinition(FAMILY);
        service.deregisterTaskDefinition(second.getTaskDefinitionArn(), REGION);

        service.reconcileServices();

        assertEquals(second.getTaskDefinitionArn(), svc.getTaskDefinition());
    }

    @Test
    void storedServiceReference_revisionlessArn_isTheLatestRevisionOfAnyStatus() {
        EcsServiceModel svc = service.createService(CLUSTER, "stored-arn", FAMILY + ":1", 0,
                LaunchType.FARGATE, List.of(), null, REGION);
        svc.setTaskDefinition(REVISIONLESS_ARN);
        service.deregisterTaskDefinition(second.getTaskDefinitionArn(), REGION);

        service.reconcileServices();

        assertEquals(second.getTaskDefinitionArn(), svc.getTaskDefinition());
    }

    @Test
    void deregisterTaskDefinition_familyAloneRepeated_staysOnTheLatestRevision() {
        for (int call = 1; call <= 3; call++) {
            TaskDefinition deregistered = service.deregisterTaskDefinition(FAMILY, REGION);

            assertEquals(second.getTaskDefinitionArn(), deregistered.getTaskDefinitionArn(), "call " + call);
            assertEquals("INACTIVE", deregistered.getStatus(), "call " + call);
        }
        assertEquals("ACTIVE", service.describeTaskDefinition(FAMILY + ":1", REGION).getStatus());
    }

    @Test
    void deregisterAndDelete_revisionlessArn_areRefused() {
        AwsException deregister = assertThrows(AwsException.class,
                () -> service.deregisterTaskDefinition(REVISIONLESS_ARN, REGION));
        AwsException delete = assertThrows(AwsException.class,
                () -> service.deleteTaskDefinitions(List.of(REVISIONLESS_ARN), REGION));

        assertEquals("ClientException", deregister.getErrorCode());
        assertEquals("Unable to describe task definition: " + REVISIONLESS_ARN, deregister.getMessage());
        assertEquals(400, deregister.getHttpStatus());
        assertEquals("InvalidParameterException", delete.getErrorCode());
        assertEquals("ACTIVE", service.describeTaskDefinition(FAMILY + ":1", REGION).getStatus());
        assertEquals("ACTIVE", service.describeTaskDefinition(FAMILY + ":2", REGION).getStatus());
    }

    @Test
    void deregisterTaskDefinition_anArnWithItsRevision_deregistersThatRevision() {
        TaskDefinition deregistered = service.deregisterTaskDefinition(first.getTaskDefinitionArn(), REGION);

        assertEquals(first.getTaskDefinitionArn(), deregistered.getTaskDefinitionArn());
        assertEquals("INACTIVE", deregistered.getStatus());
        assertEquals("ACTIVE", service.describeTaskDefinition(FAMILY + ":2", REGION).getStatus());
    }

    private void assertClientException(String ref) {
        AwsException e = assertThrows(AwsException.class, () -> service.describeTaskDefinition(ref, REGION), ref);
        assertEquals("ClientException", e.getErrorCode(), ref);
    }

    private TaskDefinition register(String taskRoleArn) {
        return service.registerTaskDefinition(FAMILY, List.of(container()), null, null, null, taskRoleArn, null,
                List.of(), REGION);
    }

    private static ContainerDefinition container() {
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        container.setEssential(true);
        return container;
    }
}
