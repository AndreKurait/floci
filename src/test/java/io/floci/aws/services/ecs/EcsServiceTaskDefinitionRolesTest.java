package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.TaskDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.services.ecs.EcsServiceFixtures.ACCOUNT;
import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EcsServiceTaskDefinitionRolesTest {

    private static final String TASK_ROLE = "arn:aws:iam::000000000000:role/web-task";
    private static final String EXECUTION_ROLE = "arn:aws:iam::000000000000:role/web-execution";

    /** As a template does it with a Ref to the role. Only the ARN tells whose credentials the task is to get. */
    @Test
    void aRoleGivenByItsNameIsKeptAsItsArn() {
        EcsService service = EcsServiceFixtures.mockModeService();

        TaskDefinition named = register(service, "web-task", "/service/web-execution");

        assertEquals(TASK_ROLE, named.getTaskRoleArn());
        assertEquals("arn:aws:iam::000000000000:role/service/web-execution", named.getExecutionRoleArn());
        assertNull(register(service, null, null).getTaskRoleArn());
    }

    /**
     * A name the caller gives is the role IAM holds under it, with its path: a Deny of the role's ARN, or an allow of
     * PassRole on it, is read against that ARN and not against one the name alone makes.
     */
    @Test
    void aRoleGivenByItsNameIsKeptAsTheArnIamHoldsItUnder() {
        EcsService service = EcsServiceFixtures.mockModeService();
        ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
        when(roles.heldRoleArn(ACCOUNT, "web-task"))
                .thenReturn(Optional.of("arn:aws:iam::000000000000:role/team/web-task"));
        when(roles.heldRoleArn(ACCOUNT, "/team/web-execution"))
                .thenReturn(Optional.of("arn:aws:iam::000000000000:role/team/web-execution"));
        service.roleAuthorizer = roles;

        TaskDefinition named = register(service, "web-task", "/team/web-execution");

        assertEquals("arn:aws:iam::000000000000:role/team/web-task", named.getTaskRoleArn());
        assertEquals("arn:aws:iam::000000000000:role/team/web-execution", named.getExecutionRoleArn());
        assertEquals(List.of("arn:aws:iam::000000000000:role/team/web-task",
                        "arn:aws:iam::000000000000:role/team/web-execution"),
                service.taskDefinitionRoles("task-definition", "web:1", REGION));
    }

    @Test
    void aRoleNameThatIamHoldsNoRoleUnderIsKeptAsTheArnTheNameGives() {
        EcsService service = EcsServiceFixtures.mockModeService();
        ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
        when(roles.heldRoleArn(ACCOUNT, "web-task")).thenReturn(Optional.empty());
        when(roles.heldRoleArn(ACCOUNT, "/service/web-execution")).thenReturn(Optional.empty());
        service.roleAuthorizer = roles;

        TaskDefinition named = register(service, "web-task", "/service/web-execution");

        assertEquals(TASK_ROLE, named.getTaskRoleArn());
        assertEquals("arn:aws:iam::000000000000:role/service/web-execution", named.getExecutionRoleArn());
    }

    @Test
    void aRoleGivenByItsArnIsNotLookedUp() {
        EcsService service = EcsServiceFixtures.mockModeService();
        ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
        service.roleAuthorizer = roles;

        TaskDefinition named = register(service, TASK_ROLE, EXECUTION_ROLE);

        assertEquals(TASK_ROLE, named.getTaskRoleArn());
        assertEquals(EXECUTION_ROLE, named.getExecutionRoleArn());
        verifyNoInteractions(roles);
    }

    @Test
    void aTaskDefinitionsRolesAreTheOnesItsReferencePasses() {
        EcsService service = EcsServiceFixtures.mockModeService();
        TaskDefinition web = register(service);

        for (String reference : List.of("web", "web:1", web.getTaskDefinitionArn())) {
            assertEquals(List.of(TASK_ROLE, EXECUTION_ROLE),
                    service.taskDefinitionRoles("task-definition", reference, REGION), reference);
        }
    }

    @Test
    void aDaemonTaskDefinitionNamesNoTaskDefinitionOfTheSameName() {
        // Floci keeps no daemon task definitions, and a daemon's reference never names a task definition.
        EcsService service = EcsServiceFixtures.mockModeService();
        TaskDefinition web = register(service);

        for (String reference : List.of("web:1", web.getTaskDefinitionArn(),
                "arn:aws:ecs:us-east-1:000000000000:daemon-task-definition/web:1")) {
            assertEquals(List.of(), service.taskDefinitionRoles("daemon-task-definition", reference, REGION), reference);
        }
    }

    /** {@code registeredBy} is an IAM principal, and an IAM ARN names no Region. */
    @Test
    void aTaskDefinitionIsRegisteredByAnIamPrincipalWithNoRegion() {
        TaskDefinition web = register(EcsServiceFixtures.mockModeService());

        assertEquals(new AwsArnUtils.Arn("aws", "iam", "", ACCOUNT, "root"),
                AwsArnUtils.parse(web.getRegisteredBy()));
    }

    private static TaskDefinition register(EcsService service) {
        return register(service, TASK_ROLE, EXECUTION_ROLE);
    }

    private static TaskDefinition register(EcsService service, String taskRole, String executionRole) {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:latest");
        return service.registerTaskDefinition("web", List.of(app), NetworkMode.bridge, null, null, taskRole,
                executionRole, null, REGION);
    }
}
