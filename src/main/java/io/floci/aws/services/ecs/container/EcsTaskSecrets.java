package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ecs.EcsResourceType;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.RoleParameterReader;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Reads what a task's containers name in {@code secrets} and {@code secretOptions} as the task execution role, whatever
 * the launch type. The Amazon ECS developer guide's task execution role page gives the role
 * {@code secretsmanager:GetSecretValue} "if you are referencing a Secrets Manager secret either directly or if your
 * Systems Manager Parameter Store parameter is referencing a Secrets Manager secret in a task definition", and
 * {@code ssm:GetParameters} "if you are referencing a Systems Manager Parameter Store parameter in a task definition".
 * The config file of a FireLens log router in S3 is read as that role too, which "must include the s3:GetObject
 * permission for the configuration file".
 */
@ApplicationScoped
public class EcsTaskSecrets {

    private final RoleSecretReader secrets;
    private final RoleParameterReader parameters;
    private final ServiceRoleS3Access s3;

    @Inject
    public EcsTaskSecrets(RoleSecretReader secrets, RoleParameterReader parameters, ServiceRoleS3Access s3) {
        this.secrets = secrets;
        this.parameters = parameters;
        this.s3 = s3;
    }

    /** @throws AwsException when the task execution role may not read the secret, or there is none */
    SecretVersion secret(EcsTask task, TaskDefinition definition, SecretsManagerSelector selector, String region) {
        return secrets.readVersion(executionRole(task, definition), selector.secretId(), selector.versionId(),
                selector.versionStage(), region);
    }

    /** @throws AwsException when the task execution role may not read the parameter, or there is none */
    String parameter(EcsTask task, TaskDefinition definition, String nameOrArn, String region) {
        return parameters.read(executionRole(task, definition), nameOrArn, region);
    }

    /** @throws AwsException when the task execution role may not read the object, or there is none */
    S3Object routerConfig(EcsTask task, TaskDefinition definition, String bucket, String key) {
        ServiceRole role = executionRole(task, definition);
        return s3.read(role, AwsArnUtils.parse(task.getTaskArn()).region(), bucket, key, null);
    }

    private static ServiceRole executionRole(EcsTask task, TaskDefinition definition) {
        String role = EcsImagePullService.executionRoleArn(task, definition);
        if (role == null || role.isBlank()) {
            throw denied("The task execution role is unavailable.");
        }
        if (!AwsArnUtils.isArnFor(task.getTaskArn(), "ecs")
                || !AwsArnUtils.parse(task.getTaskArn()).resource().startsWith(EcsResourceType.TASK.prefix())) {
            throw denied("The task identity is unavailable.");
        }
        return new ServiceRole(role, AwsArnUtils.parse(task.getTaskArn()).accountId(),
                ServicePrincipals.of("ecs-tasks"), task.getTaskArn());
    }

    private static AwsException denied(String reason) {
        return new AwsException("AccessDeniedException", reason, 400);
    }
}
