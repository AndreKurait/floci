package io.floci.aws.services.batch;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.EcrWorkloadImagePull;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Authorizes a Batch job's private ECR image pull with the role AWS Batch pulls with: the container's execution role on
 * Fargate, the compute environment's instance role on EC2. The identity was fixed when the job was submitted, and a job
 * whose role cannot be resolved is refused rather than pulled with whatever the image cache holds.
 */
@ApplicationScoped
public class BatchImagePullService {
    private final EmulatorConfig config;
    private final IamService iam;
    private final ServiceRoleAuthorizer roles;
    private final EcrWorkloadImagePull pulls;

    @Inject
    public BatchImagePullService(EmulatorConfig config, IamService iam, ServiceRoleAuthorizer roles,
                                 EcrWorkloadImagePull pulls) {
        this.config = config;
        this.iam = iam;
        this.roles = roles;
        this.pulls = pulls;
    }

    /**
     * Runs {@code operation} with the credentials of the job's image pull, or with none for an image no ECR
     * authorization applies to.
     *
     * @param executionRoleArn the execution role of the container that runs the image, which a multi-node job holds
     *        per node; null takes the one the job was submitted with
     */
    public <T> T pull(BatchJob job, String executionRoleArn, String imageUri,
                      Function<Supplier<AuthConfig>, T> operation) {
        if (!config.services().iam().enforcementEnabled() || EcrRegistryManager.ecrImage(imageUri, config).isEmpty()) {
            return operation.apply(null);
        }
        String jobArn = job.getJobArn();
        if (!AwsArnUtils.isArnFor(jobArn, "batch")) {
            throw denied("The job identity is unavailable.");
        }
        AwsArnUtils.Arn source = AwsArnUtils.parse(jobArn);
        boolean fargate = "FARGATE".equals(job.getPullPlatform());
        String roleArn = fargate ? executionRole(job, executionRoleArn) : instanceRole(job, source);
        Optional<String> refusal = roles.refusal(roleArn, source.accountId(),
                ServicePrincipals.of(fargate ? "ecs-tasks" : "ec2"), jobArn, List.of());
        if (refusal.isPresent()) {
            throw denied(refusal.get());
        }
        return pulls.withAuthenticatedRolePull(imageUri, roleArn, jobArn, operation);
    }

    private static String executionRole(BatchJob job, String nodeRole) {
        String role = nodeRole != null && !nodeRole.isBlank() ? nodeRole : job.getExecutionRoleArn();
        if (role == null || role.isBlank()) {
            throw denied("The job's execution role is unavailable: a Fargate job pulling an image from a private "
                    + "ECR repository needs an executionRoleArn.");
        }
        return role;
    }

    private String instanceRole(BatchJob job, AwsArnUtils.Arn source) {
        String profile = job.getInstanceProfile();
        if (profile == null || profile.isBlank()) {
            throw denied("The compute environment's instance role is unavailable: an EC2 job pulling an image from a "
                    + "private ECR repository needs a compute environment with an instanceRole.");
        }
        String name = profile;
        if (AwsArnUtils.isArnFor(profile, "iam")) {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(profile);
            if (!parsed.resource().startsWith(IamResourceType.INSTANCE_PROFILE.prefix())
                    || !parsed.accountId().equals(source.accountId()) || !parsed.partition().equals(source.partition())) {
                throw denied("The compute environment's instance profile is unavailable.");
            }
            name = parsed.resource().substring(parsed.resource().lastIndexOf('/') + 1);
        } else if (profile.contains(":")) {
            throw denied("The compute environment's instance profile is unavailable.");
        }
        InstanceProfile found = iam.findInstanceProfile(source.accountId(), name)
                .orElseThrow(() -> denied("The compute environment's instance profile is unavailable."));
        if (found.getRoleNames().size() != 1) {
            throw denied("The compute environment's instance profile is unavailable.");
        }
        IamRole role = iam.findRole(source.accountId(), found.getRoleNames().getFirst())
                .orElseThrow(() -> denied("The compute environment's instance role is unavailable."));
        return role.getArn();
    }

    private static AwsException denied(String reason) {
        return new AwsException("AccessDeniedException", "Unable to pull job image: " + reason, 403);
    }
}
