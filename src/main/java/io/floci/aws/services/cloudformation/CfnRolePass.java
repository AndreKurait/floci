package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Has a stack pass a role to a service only where who runs it ({@link CfnOperationCaller}) may, as the service's own
 * API has its caller: {@code iam:PassRole} on the role, with the service as {@code iam:PassedToService}.
 */
@ApplicationScoped
public class CfnRolePass {

    private final CfnOperationCaller operationCaller;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public CfnRolePass(CfnOperationCaller operationCaller, RoleResourceAccessAuthorizer roleAccess) {
        this.operationCaller = operationCaller;
        this.roleAccess = roleAccess;
    }

    /**
     * Refuses the role {@code roleArn} names where it may not be passed to {@code service}, such as {@code apigateway}.
     * An operation that names no caller may pass none. An ARN that names no role passes nothing, and with IAM
     * enforcement off nothing is checked.
     *
     * @throws AwsException {@code AccessDeniedException} when it is refused
     */
    public void require(String roleArn, String service, String region) {
        if (roleArn == null) {
            return;
        }
        for (RequestChecks.Check check : RequestChecks.rolePass(roleArn, ServicePrincipals.of(service))) {
            Caller caller = operationCaller.caller(region);
            if (caller == null) {
                return;
            }
            if (!(caller instanceof Caller.Session session) || session.policies() == null
                    || session.session() == null) {
                throw denied("The request names no caller.");
            }
            roleAccess.sessionRefusal(session.policies(), session.session(), check.action(), check.resource(), region,
                    check.context(), null).ifPresent(reason -> {
                        throw denied(reason);
                    });
        }
    }

    private static AwsException denied(String reason) {
        return new AwsException("AccessDeniedException", reason, 403);
    }
}
