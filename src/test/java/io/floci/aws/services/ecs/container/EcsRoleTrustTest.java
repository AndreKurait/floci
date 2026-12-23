package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EcsRoleTrustTest {

    private static final String TASK_ARN = "arn:aws:ecs:us-east-1:111122223333:task/cluster/abc123";
    private static final String ROLE_ARN = "arn:aws:iam::111122223333:role/taskRole";
    private static final String ACCOUNT = "111122223333";
    private static final String ECS_TASKS = "ecs-tasks.amazonaws.com";

    private final ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
    private final EcsRoleTrust trust = new EcsRoleTrust(roles);

    @Test
    void asksTheSharedAuthorizerForTheTaskAndAnEmptyPermissionList() {
        trust.requireAssumable(task(), ROLE_ARN, ACCOUNT, "task role");

        verify(roles).refusal(ROLE_ARN, ACCOUNT, ECS_TASKS, TASK_ARN, List.of());
    }

    @Test
    void stopsTheTaskWithTheReasonTheDocumentationGivesAndTheAuthorizersDetail() {
        when(roles.refusal(ROLE_ARN, ACCOUNT, ECS_TASKS, TASK_ARN, List.of()))
                .thenReturn(Optional.of("The role " + ROLE_ARN + " does not trust " + ECS_TASKS + "."));

        AwsException stopped = assertThrows(AwsException.class,
                () -> trust.requireAssumable(task(), ROLE_ARN, ACCOUNT, "task role"));

        assertEquals("ResourceInitializationError", stopped.getErrorCode());
        assertEquals("The task role cannot be assumed: the IAM trust relationship has been misconfigured or changed. "
                + "The role " + ROLE_ARN + " does not trust " + ECS_TASKS + ".", stopped.getMessage());
    }

    @Test
    void namesTheExecutionRoleWhenThatIsTheOneRefused() {
        when(roles.refusal(ROLE_ARN, ACCOUNT, ECS_TASKS, TASK_ARN, List.of()))
                .thenReturn(Optional.of("The role does not exist."));

        AwsException stopped = assertThrows(AwsException.class,
                () -> trust.requireAssumable(task(), ROLE_ARN, ACCOUNT, "task execution role"));

        assertTrue(stopped.getMessage().startsWith("The task execution role cannot be assumed"), stopped.getMessage());
    }

    private static EcsTask task() {
        EcsTask task = new EcsTask();
        task.setTaskArn(TASK_ARN);
        return task;
    }
}
