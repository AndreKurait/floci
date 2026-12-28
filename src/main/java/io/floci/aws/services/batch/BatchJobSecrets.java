package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.ecs.container.ContainerSecretValues;
import io.floci.aws.services.ecs.container.ContainerSecretValues.Source;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.RoleParameterReader;
import io.floci.aws.services.ssm.SsmService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads what a job's container names in {@code secrets} when the container starts. The AWS Batch user guide: "Sensitive
 * data is injected into your job when the job is initially started", and "To use this feature, you must have the
 * execution role and reference it in your job definition". With IAM enforcement on each value is read as that role,
 * which has to be allowed to, whatever the platform of the job. The values reach the container alone: the job keeps the
 * references.
 */
@ApplicationScoped
public class BatchJobSecrets {

    private final EmulatorConfig config;
    private final RoleSecretReader roleSecrets;
    private final RoleParameterReader roleParameters;
    private final SecretsManagerService secrets;
    private final SsmService parameters;

    @Inject
    public BatchJobSecrets(EmulatorConfig config, RoleSecretReader roleSecrets, RoleParameterReader roleParameters,
                           SecretsManagerService secrets, SsmService parameters) {
        this.config = config;
        this.roleSecrets = roleSecrets;
        this.roleParameters = roleParameters;
        this.secrets = secrets;
        this.parameters = parameters;
    }

    /**
     * The variables of {@code named}, the secrets of a container of {@code job}, as {@code NAME=value}.
     *
     * @param nodeRole the execution role of the container, which a multi-node job holds per node; null takes the one
     *        the job was submitted with
     * @throws AwsException with the reason the job fails for, when a value cannot be read
     */
    List<String> environment(BatchJob job, List<Map<String, Object>> named, String nodeRole) {
        // A job runs outside the request that submitted it, and the stores hold what belongs to its account.
        return RequestScopes.callAsService(job.getAccountId(), job.getRegion(), () -> {
            Source source = config.services().iam().enforcementEnabled()
                    ? ContainerSecretValues.as(() -> executionRole(job, nodeRole), roleSecrets, roleParameters)
                    : ContainerSecretValues.unchecked(secrets, parameters);
            List<String> environment = new ArrayList<>();
            for (Map<String, Object> secret : named) {
                environment.add(secret.get("name") + "="
                        + ContainerSecretValues.read(String.valueOf(secret.get("valueFrom")), job.getRegion(), source));
            }
            return environment;
        });
    }

    private static ServiceRole executionRole(BatchJob job, String nodeRole) {
        String role = nodeRole != null && !nodeRole.isBlank() ? nodeRole : job.getExecutionRoleArn();
        if (role == null || role.isBlank()) {
            throw denied("The job's execution role is unavailable: a job with secrets needs an executionRoleArn.");
        }
        if (!AwsArnUtils.isArnFor(job.getJobArn(), "batch")) {
            throw denied("The job identity is unavailable.");
        }
        return new ServiceRole(role, AwsArnUtils.parse(job.getJobArn()).accountId(),
                ServicePrincipals.of("ecs-tasks"), BatchJobRoleCredentials.taskArn(job));
    }

    private static AwsException denied(String reason) {
        return new AwsException("AccessDeniedException", reason, 400);
    }
}
