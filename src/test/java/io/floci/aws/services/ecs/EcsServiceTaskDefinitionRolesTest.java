package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.TaskDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.services.ecs.EcsServiceFixtures.ACCOUNT;
import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
