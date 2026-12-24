package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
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
 * Authorizes a SageMaker training job's or endpoint's private ECR image pull with the execution role it was created
 * with, as SageMaker pulls with that role: it must trust SageMaker and hold the ECR pull permissions, and a resource
 * whose role is missing is refused rather than run from whatever the image cache holds.
 */
@ApplicationScoped
public class SageMakerImagePullService {
    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer roles;
    private final EcrWorkloadImagePull pulls;

    @Inject
    public SageMakerImagePullService(EmulatorConfig config, ServiceRoleAuthorizer roles, EcrWorkloadImagePull pulls) {
        this.config = config;
        this.roles = roles;
        this.pulls = pulls;
    }

    /**
     * Runs {@code operation} with the credentials of the pull, or with none for an image no ECR authorization applies
     * to.
     *
     * @param accountId the account that owns the training job or endpoint, and the role
     * @param roleArn the execution role it was created with
     * @param sourceArn the source ARN the role is assumed with, the training job's or the one of an endpoint's account
     */
    public <T> T pull(String accountId, String roleArn, String sourceArn, String imageUri,
                      Function<Supplier<AuthConfig>, T> operation) {
        if (!config.services().iam().enforcementEnabled() || EcrRegistryManager.ecrImage(imageUri, config).isEmpty()) {
            return operation.apply(null);
        }
        if (!AwsArnUtils.isArnFor(sourceArn, "sagemaker")
                || accountId == null || !AwsArnUtils.parse(sourceArn).accountId().equals(accountId)) {
            throw denied("The resource identity is unavailable.");
        }
        if (roleArn == null || roleArn.isBlank()) {
            throw denied("The execution role is unavailable: a SageMaker resource pulling an image from a private "
                    + "ECR repository needs a role.");
        }
        Optional<String> refusal = roles.refusal(roleArn, accountId, ServicePrincipals.of("sagemaker"), sourceArn,
                List.of());
        if (refusal.isPresent()) {
            throw denied(refusal.get());
        }
        return pulls.withAuthenticatedRolePull(imageUri, roleArn, sourceArn, operation);
    }

    private static AwsException denied(String reason) {
        return new AwsException("AccessDeniedException", "Unable to pull image: " + reason, 403);
    }
}
