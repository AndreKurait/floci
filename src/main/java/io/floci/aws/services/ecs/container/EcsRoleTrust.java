package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Decides whether a role a task names can be assumed the way Amazon ECS assumes it: the role is in the task's
 * account and its trust policy allows {@code ecs-tasks.amazonaws.com} for the task. The Amazon ECS developer guide
 * says "The IAM task role must have a trust policy that specifies the {@code ecs-tasks.amazonaws.com} service", and
 * gives a role whose trust is wrong as the reason a service cannot keep its tasks: "The IAM role associated with your
 * ECS service or tasks may have an incorrect trust policy". The caller asks only with IAM enforcement on.
 */
@ApplicationScoped
public class EcsRoleTrust {

    private static final String ECS_TASKS = ServicePrincipals.of("ecs-tasks");

    private final ServiceRoleAuthorizer roles;

    @Inject
    public EcsRoleTrust(ServiceRoleAuthorizer roles) {
        this.roles = roles;
    }

    /**
     * Whether {@code roleArn} can be assumed for the task, asked when the task is requested and before a renewal of its
     * credentials mints a session: true when the role's trust still allows it, and always with IAM enforcement off.
     */
    public boolean stillAssumable(String taskArn, String roleArn, String accountId) {
        return roles.refusal(roleArn, accountId, ECS_TASKS, taskArn, List.of()).isEmpty();
    }

    /**
     * Refuses {@code task} as RunTask does, before it exists, when {@code roleArn}, its execution role or its task
     * role, cannot be assumed for it.
     *
     * @throws AwsException {@code ClientException} with the text of Amazon ECS when the role cannot be assumed
     */
    void requireAssumable(EcsTask task, String roleArn) {
        requireAssumable(task.getTaskArn(), roleArn, AwsArnUtils.parse(task.getTaskArn()).accountId());
    }

    /** The same for the task {@code taskArn} that another service of {@code accountId} runs, as AWS Batch a job. */
    public void requireAssumable(String taskArn, String roleArn, String accountId) {
        if (!stillAssumable(taskArn, roleArn, accountId)) {
            throw notAssumable(roleArn);
        }
    }

    /** What Amazon ECS answers when it cannot assume the role a task names. */
    public static AwsException notAssumable(String roleArn) {
        return new AwsException("ClientException", "ECS was unable to assume the role '" + roleArn
                + "' that was provided for this task. Please verify that the role being passed has the proper trust"
                + " relationship and permissions and that your IAM user has permissions to pass this role.", 400);
    }

    /**
     * Stops the launch of {@code task} when {@code roleArn} cannot be assumed for it.
     *
     * @param kind what the role is to the task, as the reason names it
     * @throws AwsException {@code ResourceInitializationError}, which the launch's failure answers as the task's
     *                      stopped reason, when the role cannot be assumed
     */
    void requireAssumable(EcsTask task, String roleArn, String accountId, String kind) {
        Optional<String> refusal = roles.refusal(roleArn, accountId, ECS_TASKS, task.getTaskArn(), List.of());
        if (refusal.isPresent()) {
            throw new AwsException("ResourceInitializationError", "The " + kind
                    + " cannot be assumed: the IAM trust relationship has been misconfigured or changed. "
                    + refusal.get(), 400);
        }
    }
}
