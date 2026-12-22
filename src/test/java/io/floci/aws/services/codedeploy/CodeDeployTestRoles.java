package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;

import static org.mockito.Mockito.mock;

final class CodeDeployTestRoles {
    private CodeDeployTestRoles() {}

    /** Allows every call and has enforcement off, as a deployment sees it when its callers' roles are not checked. */
    static ServiceRoleCallAuthorizer allowAll() {
        return mock(ServiceRoleCallAuthorizer.class, invocation ->
                boolean.class.equals(invocation.getMethod().getReturnType()) ? Boolean.FALSE : Decision.ALLOW);
    }
}
