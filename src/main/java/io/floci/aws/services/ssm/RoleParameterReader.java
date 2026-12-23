package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.ssm.SsmSecureStringReads.Stored;
import io.floci.aws.services.ssm.SsmService.SecretRead;
import io.floci.aws.services.ssm.model.Parameter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;

/**
 * Reads a Parameter Store parameter the way a service does when it assumes a customer's role to read one, as Amazon ECS
 * reads a container's secrets with the task execution role: with {@code ssm:GetParameters} on the parameter, for a
 * {@code SecureString} {@code kms:Decrypt} on its key ({@link SsmSecureStringReads}), and for one that references a
 * secret {@code secretsmanager:GetSecretValue} on the secret ({@link RoleSecretReader}).
 */
@ApplicationScoped
public class RoleParameterReader {

    private static final Logger LOG = Logger.getLogger(RoleParameterReader.class);
    private static final String OPERATION = "GetParameters";
    private static final String GET_PARAMETERS = "ssm:" + OPERATION;

    private final SsmService ssm;
    private final RoleSecretReader secrets;
    private final ServiceRoleRequestAuthorizer authorizer;
    private final SsmSecureStringReads secureStrings;

    @Inject
    public RoleParameterReader(SsmService ssm, RoleSecretReader secrets, ServiceRoleRequestAuthorizer authorizer,
                               SsmSecureStringReads secureStrings) {
        this.ssm = ssm;
        this.secrets = secrets;
        this.authorizer = authorizer;
        this.secureStrings = secureStrings;
    }

    /**
     * The value of the parameter {@code nameOrArn} names, decrypted, read as {@code role}: a name in the role's account
     * and {@code fallbackRegion}, an ARN in the account and Region it names. The one check every read of a parameter as
     * a role goes through, made before the parameter is looked up.
     *
     * @throws AwsException as Parameter Store answers the role: {@code AccessDeniedException} when it may not read the
     *         parameter or decrypt with its key, {@code InvalidKeyId} when KMS refuses the key itself,
     *         {@code ValidationException} when it may not read the secret the parameter references,
     *         {@code ParameterNotFound} when there is none
     */
    public String read(ServiceRole role, String nameOrArn, String fallbackRegion) {
        String region = AwsArnUtils.regionOrDefault(nameOrArn, fallbackRegion);
        String account = ownerAccount(nameOrArn, role);
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("WithDecryption", true);
        request.putArray("Names").add(nameOrArn);
        Optional<String> refusal = authorizer.refusal(role, GET_PARAMETERS, request, account, region);
        if (refusal.isPresent()) {
            throw new AwsException("AccessDeniedException", refusal.get(), 400);
        }
        return RequestScopes.callAsService(account, region, () -> {
            Optional<SecretRead> secret = ssm.secretRead(nameOrArn, region);
            if (secret.isPresent()) {
                return secretValue(role, secret.get(), nameOrArn, account, region);
            }
            Parameter parameter = ssm.getParameter(nameOrArn, region);
            return Stored.of(parameter)
                    .map(stored -> secureStrings.plaintext(OPERATION, request, SsmCaller.role(role.arn()), stored,
                            region))
                    .orElseGet(parameter::getValue);
        });
    }

    /**
     * The value of the secret a parameter of {@code account} references, read as {@code role}. A refusal is worded as
     * Parameter Store words it for a direct caller, which does not name the secret.
     */
    private String secretValue(ServiceRole role, SecretRead secret, String nameOrArn, String account, String region) {
        String secretId = account.equals(role.accountId()) ? secret.secretId()
                : ssm.secretReferenceArn(SsmService.SECRET_REFERENCE_PREFIX + secret.secretId(), region);
        try {
            return secrets.readVersion(role, secretId, secret.versionId(), secret.versionStage(), region)
                    .getSecretString();
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                // Parameter Store answers a missing secret in its own words; one created since is not returned.
                ssm.getParameter(nameOrArn, region);
                throw new AwsException("ParameterNotFound", "Parameter " + nameOrArn + " not found.", 400);
            }
            LOG.infov("Parameter Store cannot read the secret {0} as {1}: {2}", secretId, role.arn(), e.getMessage());
            throw new AwsException("ValidationException",
                    "An error occurred while calling one AWS dependency service.", 400);
        }
    }

    private static String ownerAccount(String nameOrArn, ServiceRole role) {
        String named = AwsArnUtils.isArn(nameOrArn) ? AwsArnUtils.parse(nameOrArn).accountId() : "";
        return named.isBlank() ? role.accountId() : named;
    }
}
