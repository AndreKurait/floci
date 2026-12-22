package io.floci.aws.services.codebuild;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.EcrWorkloadImagePull;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Authorizes a build's private ECR image pull as its environment's {@code imagePullCredentialsType} says: with the
 * project's service role for {@code SERVICE_ROLE}, which must trust CodeBuild and hold the ECR pull permissions, and
 * as CodeBuild's own service principal for {@code CODEBUILD}, the default, which only a repository policy can allow.
 * A build whose pull cannot be authorized is refused rather than run from whatever the image cache holds.
 */
@ApplicationScoped
public class CodeBuildImagePullService {
    private static final String SERVICE_ROLE = "SERVICE_ROLE";
    private static final String CODEBUILD = "CODEBUILD";

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer roles;
    private final EcrWorkloadImagePull pulls;

    @Inject
    public CodeBuildImagePullService(EmulatorConfig config, ServiceRoleAuthorizer roles, EcrWorkloadImagePull pulls) {
        this.config = config;
        this.roles = roles;
        this.pulls = pulls;
    }

    /**
     * Runs {@code operation} with the credentials of the build's image pull, or with none for an image no ECR
     * authorization applies to.
     *
     * @param serviceRole the project's service role as the build was started, for {@code SERVICE_ROLE} credentials
     * @param environment the build's environment, which the start of the build fixed from the project and its overrides
     */
    public <T> T pull(Project project, String serviceRole, ProjectEnvironment environment, String imageUri,
                      Function<Supplier<AuthConfig>, T> operation) {
        if (!config.services().iam().enforcementEnabled() || EcrRegistryManager.ecrImage(imageUri, config).isEmpty()) {
            return operation.apply(null);
        }
        String projectArn = project.getArn();
        if (!AwsArnUtils.isArnFor(projectArn, "codebuild")
                || !AwsArnUtils.parse(projectArn).resource().startsWith(CodeBuildResourceType.PROJECT.prefix())) {
            throw denied("The project identity is unavailable.");
        }
        String type = environment == null || environment.getImagePullCredentialsType() == null
                ? CODEBUILD : environment.getImagePullCredentialsType();
        return switch (type) {
            case CODEBUILD -> pulls.withCodeBuildPull(imageUri, projectArn, operation);
            case SERVICE_ROLE -> serviceRolePull(serviceRole, projectArn, imageUri, operation);
            default -> throw denied("The image pull credentials type " + type + " is not supported.");
        };
    }

    private <T> T serviceRolePull(String roleArn, String projectArn, String imageUri,
                                  Function<Supplier<AuthConfig>, T> operation) {
        if (roleArn == null || roleArn.isBlank()) {
            throw denied("The project's service role is unavailable: a build pulling an image from a private ECR "
                    + "repository with imagePullCredentialsType SERVICE_ROLE needs a serviceRole.");
        }
        Optional<String> refusal = roles.refusal(roleArn, AwsArnUtils.parse(projectArn).accountId(),
                ServicePrincipals.of("codebuild"), projectArn, List.of());
        if (refusal.isPresent()) {
            throw denied(refusal.get());
        }
        return pulls.withAuthenticatedRolePull(imageUri, roleArn, projectArn, operation);
    }

    private static AwsException denied(String reason) {
        return new AwsException("AccessDeniedException", "Unable to pull build image: " + reason, 403);
    }
}
