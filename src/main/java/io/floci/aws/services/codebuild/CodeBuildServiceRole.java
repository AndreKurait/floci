package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;

/** The service role of a project's build as the IAM authorizers take it: CodeBuild assumes it for the project. */
final class CodeBuildServiceRole {

    private CodeBuildServiceRole() {
    }

    /**
     * The role {@code roleArn}, which CodeBuild assumes for {@code project}, in the project's account and with the
     * project as the source of the assumption.
     *
     * @throws AwsException {@code AccessDeniedException} when the project's ARN is not a CodeBuild project's
     */
    static ServiceRole of(Project project, String roleArn) {
        String projectArn = project.getArn();
        if (!AwsArnUtils.isArnFor(projectArn, "codebuild")
                || !AwsArnUtils.parse(projectArn).resource().startsWith(CodeBuildResourceType.PROJECT.prefix())) {
            throw new AwsException("AccessDeniedException", "The project identity is unavailable.", 403);
        }
        return new ServiceRole(roleArn, AwsArnUtils.parse(projectArn).accountId(), ServicePrincipals.of("codebuild"),
                projectArn);
    }
}
