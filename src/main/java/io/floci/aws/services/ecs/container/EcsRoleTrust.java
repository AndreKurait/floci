package io.floci.aws.services.ecs.container;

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
     * Whether {@code roleArn} can still be assumed for the task, asked before a renewal of the task's credentials mints
     * a session: true when the role's trust still allows it, and always with IAM enforcement off.
     */
    boolean stillAssumable(String taskArn, String roleArn, String accountId) {
        return roles.refusal(roleArn, accountId, ECS_TASKS, taskArn, List.of()).isEmpty();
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
