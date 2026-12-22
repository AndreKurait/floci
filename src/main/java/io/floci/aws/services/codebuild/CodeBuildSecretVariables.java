package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.codebuild.BuildspecParser.ParsedBuildspec;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.RoleParameterReader;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Reads the variables a buildspec takes from Parameter Store ({@code env/parameter-store}) and Secrets Manager
 * ({@code env/secrets-manager}) as the build's service role. The CodeBuild user guide's buildspec reference gives the
 * role {@code ssm:GetParameters} for the first, and its troubleshooting page has a build whose role lacks it fail in
 * {@code DOWNLOAD_SOURCE} with "Parameter does not exist".
 */
@ApplicationScoped
public class CodeBuildSecretVariables {

    /** {@code <secret-id>:<json-key>:<version-stage>:<version-id>}, all but the first optional. */
    private record SecretReference(String secretId, String jsonKey, String versionStage, String versionId) {

        static SecretReference parse(String value) {
            String secretId = value;
            String selector = "";
            // A secret's name holds no colon, so one after the name starts the selector.
            int name = AwsArnUtils.isArn(value) ? value.length() - AwsArnUtils.parse(value).resource().length() : 0;
            int separator = value.indexOf(':', name + (name == 0 ? 0 : "secret:".length()));
            if (separator >= 0) {
                secretId = value.substring(0, separator);
                selector = value.substring(separator + 1);
            }
            String[] parts = selector.split(":", -1);
            if (parts.length > 3) {
                throw new AwsException("InvalidParameterException",
                        "The secret reference is not <secret-id>:<json-key>:<version-stage>:<version-id>.", 400);
            }
            return new SecretReference(secretId, part(parts, 0), part(parts, 1), part(parts, 2));
        }

        private static String part(String[] parts, int index) {
            return index < parts.length && !parts[index].isEmpty() ? parts[index] : null;
        }
    }

    private final RoleSecretReader secrets;
    private final RoleParameterReader parameters;

    @Inject
    public CodeBuildSecretVariables(RoleSecretReader secrets, RoleParameterReader parameters) {
        this.secrets = secrets;
        this.parameters = parameters;
    }

    /**
     * The values of the variables {@code buildspec} takes from the two services, by name.
     *
     * @param serviceRole the role the build was started with
     * @throws AwsException when the role may not read one of them, or one cannot be read; the message is the build
     *         phase's
     */
    Map<String, String> read(ParsedBuildspec buildspec, Project project, String serviceRole, String region) {
        String projectArn = project.getArn();
        if (!AwsArnUtils.isArnFor(projectArn, "codebuild")
                || !AwsArnUtils.parse(projectArn).resource().startsWith(CodeBuildResourceType.PROJECT.prefix())) {
            throw new AwsException("AccessDeniedException", "The project identity is unavailable.", 403);
        }
        ServiceRole role = new ServiceRole(serviceRole, AwsArnUtils.parse(projectArn).accountId(),
                ServicePrincipals.of("codebuild"), projectArn);
        Map<String, String> values = new LinkedHashMap<>();
        buildspec.parameterStoreVars().forEach((variable, name) -> values.put(variable,
                named("Parameter does not exist: " + name, () -> parameters.read(role, name, region))));
        buildspec.secretsManagerVars().forEach((variable, reference) -> values.put(variable,
                named(reference, () -> secretValue(role, reference, region))));
        return values;
    }

    private String secretValue(ServiceRole role, String value, String region) {
        SecretReference reference = SecretReference.parse(value);
        SecretVersion version = secrets.readVersion(role, reference.secretId(), reference.versionId(),
                reference.versionStage(), region);
        String secret = version.getSecretString() == null ? "" : version.getSecretString();
        return reference.jsonKey() == null ? secret : member(secret, reference.jsonKey());
    }

    private static String member(String secret, String jsonKey) {
        JsonNode member;
        try {
            member = JacksonConfig.jsonMapper().readTree(secret).path(jsonKey);
        } catch (JacksonException notJson) {
            throw new AwsException("InvalidParameterException", "The secret's value is not JSON.", 400);
        }
        if (member.isMissingNode()) {
            throw new AwsException("ResourceNotFoundException", "The secret has no key " + jsonKey + ".", 400);
        }
        return member.isValueNode() ? JsonNodes.asText(member) : member.toString();
    }

    /** What a failed read reports, which names the parameter or the secret as the buildspec does. */
    private static String named(String subject, Supplier<String> read) {
        try {
            return read.get();
        } catch (AwsException e) {
            throw new AwsException(e.getErrorCode(), subject + ": " + e.getErrorCode() + ": " + e.getMessage(),
                    e.getHttpStatus());
        }
    }
}
