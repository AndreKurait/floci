package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.RoleParameterReader;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.Parameter;

import java.util.function.Supplier;

/**
 * The values of what a container names in {@code secrets}, a Secrets Manager secret or a Parameter Store parameter, as
 * the ECS agent reads them for the containers it starts: those of ECS tasks and, as ECS runs these too, of AWS Batch
 * jobs.
 */
public final class ContainerSecretValues {

    /** Where the values are read: the two stores, for {@link #as} as a role that has to be allowed to. */
    public interface Source {

        SecretVersion secret(String secretId, String versionId, String versionStage, String region);

        String parameter(String nameOrArn, String region);

        /** Whether a refusal is one of the role, whose reason names the error before its message. */
        boolean asRole();
    }

    private ContainerSecretValues() {
    }

    /**
     * The stores as {@code role}, the task execution role, may read them. It is asked for at each read, so one that
     * cannot be told is a refused read.
     */
    public static Source as(Supplier<ServiceRole> role, RoleSecretReader secrets, RoleParameterReader parameters) {
        return new Source() {
            @Override
            public SecretVersion secret(String secretId, String versionId, String versionStage, String region) {
                return secrets.readVersion(role.get(), secretId, versionId, versionStage, region);
            }

            @Override
            public String parameter(String nameOrArn, String region) {
                return parameters.read(role.get(), nameOrArn, region);
            }

            @Override
            public boolean asRole() {
                return true;
            }
        };
    }

    /** The stores as they are, for a deployment without IAM enforcement. */
    public static Source unchecked(SecretsManagerService secrets, SsmService parameters) {
        return new Source() {
            @Override
            public SecretVersion secret(String secretId, String versionId, String versionStage, String region) {
                return secrets.getSecretValue(secretId, versionId, versionStage, region);
            }

            @Override
            public String parameter(String nameOrArn, String region) {
                Parameter parameter = parameters.getParameter(nameOrArn, region);
                return parameter == null ? null : parameter.getValue();
            }

            @Override
            public boolean asRole() {
                return false;
            }
        };
    }

    /**
     * The value {@code valueFrom} names. A full ARN carries its own Region, so a reference to another Region is read
     * there; a bare parameter name is one of {@code containerRegion}.
     *
     * @throws AwsException {@code ResourceInitializationError}, the reason a container that lacks a secret does not
     *         start with. It never reaches a client, who finds the message as the reason the task or job stopped for.
     */
    public static String read(String valueFrom, String containerRegion, Source source) {
        String region = AwsArnUtils.regionOrDefault(valueFrom, containerRegion);
        String value;
        String jsonKey = null;
        try {
            if (AwsArnUtils.isArnFor(valueFrom, "secretsmanager")) {
                // The valueFrom may carry the ECS selector suffix
                // (:json-key:version-stage:version-id); the parser strips it so the base ARN
                // reaches SecretsManagerService intact, keeping its partial-ARN fallback working.
                SecretsManagerSelector selector = SecretsManagerSelector.parse(valueFrom);
                jsonKey = selector.jsonKey();
                SecretVersion secret = source.secret(selector.secretId(), selector.versionId(),
                        selector.versionStage(), region);
                value = secret == null ? null : secret.getSecretString();
            } else {
                value = source.parameter(valueFrom, region);
            }
        } catch (AwsException e) {
            // The agent's reason names the error a refused read is answered with, before its message.
            String detail = source.asRole() && "AccessDeniedException".equals(e.getErrorCode())
                    ? e.getErrorCode() + ": " + e.getMessage() : e.getMessage();
            throw initializationError(valueFrom, detail, e.getHttpStatus());
        }
        if (value == null) {
            // A Secrets Manager secret stored as SecretBinary (no SecretString) has no string
            // value to inject as an env var. Real AWS fails the task launch rather than starting
            // the container with a missing value, so surface the same ResourceInitializationError
            // instead of emitting a literal "NAME=null". Checked before JSON extraction: the real
            // agent nil-derefs on this input, so failing cleanly is a deliberate improvement.
            throw initializationError(valueFrom, "secret value is not a string", 400);
        }
        if (jsonKey != null) {
            try {
                value = SecretsManagerSelector.extractJsonKey(value, jsonKey);
            } catch (AwsException e) {
                throw initializationError(valueFrom, e.getMessage(), e.getHttpStatus());
            }
        }
        return value;
    }

    // EcsService keys off this code to pass the reason through as AWS's exact wording rather than
    // wrapping it in the generic "Failed to start:" prefix.
    private static AwsException initializationError(String valueFrom, String detail, int httpStatus) {
        return new AwsException("ResourceInitializationError",
                "ResourceInitializationError: unable to pull secrets or registry auth: "
                        + valueFrom + ": " + detail,
                httpStatus);
    }
}
