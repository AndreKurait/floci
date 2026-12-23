package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsException;

/** The codes CodeDeploy gives a deployment that fails on its service role, and the error that carries them. */
final class CodeDeployRoleErrors {
    static final String PERMISSIONS = "IAM_ROLE_PERMISSIONS";
    static final String MISSING = "IAM_ROLE_MISSING";

    private CodeDeployRoleErrors() {
    }

    /** The role a deployment group names does not exist, or the group names none. */
    static AwsException missing(String roleArn) {
        return new AwsException(MISSING, roleArn == null || roleArn.isBlank()
                ? "The deployment group has no service role."
                : "The service role of the deployment group does not exist: " + roleArn, 400);
    }

    /** The code a failed deployment reports: that of a refused service role, or {@code otherwise}. */
    static String failureCode(Throwable failure, String otherwise) {
        return failure instanceof AwsException aws && isRoleCode(aws.getErrorCode()) ? aws.getErrorCode() : otherwise;
    }

    static boolean isRoleCode(String code) {
        return PERMISSIONS.equals(code) || MISSING.equals(code);
    }
}
