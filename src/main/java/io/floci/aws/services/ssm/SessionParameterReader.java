package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.ssm.SsmSecureStringReads.Stored;
import io.floci.aws.services.ssm.SsmService.SecretRead;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;

/**
 * Reads a Parameter Store parameter for a caller IAM resolved as a session, as CloudFormation reads one for a stack with
 * the stack's execution role, or the caller of the operation without one: with {@code ssm:GetParameters} on the
 * parameter, for a {@code SecureString} read with decryption {@code kms:Decrypt} on its key
 * ({@link SsmSecureStringReads}), and for one that references a secret {@code secretsmanager:GetSecretValue} on the
 * secret and {@code kms:Decrypt} on its key ({@link SecretKeyAuthorizer}), each decided as the same read made directly
 * decides it. With IAM enforcement off nothing is checked and a value is read as stored.
 */
@ApplicationScoped
public class SessionParameterReader {

    private static final String OPERATION = "GetParameters";
    private static final String GET_PARAMETERS = "ssm:" + OPERATION;
    private static final String SECURE_STRING = "SecureString";
    /** The status the Systems Manager user guide gives Parameter Store's refusals. */
    private static final int REFUSAL_STATUS = 400;

    /** The type of a parameter, and its value as the read answers it: the plaintext only where it decrypts. */
    public record ParameterValue(String type, String value) {
    }

    private final SsmService ssm;
    private final SsmSecureStringReads secureStrings;
    private final SecretKeyAuthorizer secretKeys;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final RegionResolver regionResolver;

    @Inject
    public SessionParameterReader(SsmService ssm, SsmSecureStringReads secureStrings, SecretKeyAuthorizer secretKeys,
                                  RoleResourceAccessAuthorizer roleAccess, IamEnforcementFilter iamEnforcementFilter,
                                  RegionResolver regionResolver) {
        this.ssm = ssm;
        this.secureStrings = secureStrings;
        this.secretKeys = secretKeys;
        this.roleAccess = roleAccess;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.regionResolver = regionResolver;
    }

    /**
     * The parameter {@code name} names in {@code region}, read as {@code reader}, with decryption where {@code decrypt}:
     * a SecureString's plaintext then, its ciphertext otherwise, and a secret reference's secret then, which a read
     * without decryption refuses as Parameter Store does.
     *
     * @param reader the caller to decide the read as; null where none is known, which is refused
     * @throws AwsException as Parameter Store answers the caller: {@code AccessDeniedException} when it may not read the
     *         parameter or decrypt with its key, or when none is known, {@code InvalidKeyId} when KMS refuses the key
     *         itself, and what reading the secret a reference names, or the parameter, throws
     */
    public ParameterValue read(Caller.Session reader, String name, boolean decrypt, String region) {
        if (!iamEnforcementFilter.enforces()) {
            Parameter parameter = decrypt ? ssm.getParameter(name, region) : ssm.getParameter(name, false, region);
            return new ParameterValue(parameter.getType(), parameter.getValue());
        }
        ObjectNode request = request(name, decrypt);
        authorize(reader, request, region);
        Optional<SecretRead> secret = decrypt ? ssm.secretRead(name, region) : Optional.empty();
        if (secret.isPresent()) {
            SecretRead read = secret.get();
            return new ParameterValue(SECURE_STRING, secretKeys.getSecretValue(reader, read.secretId(),
                    read.versionId(), read.versionStage(), region).getSecretString());
        }
        Parameter parameter = ssm.getParameter(name, decrypt, region);
        if (!decrypt) {
            return new ParameterValue(parameter.getType(), undecrypted(parameter.getValue(),
                    parameter.getEncryptedValue()));
        }
        return new ParameterValue(parameter.getType(), Stored.of(parameter)
                .map(stored -> secureStrings.plaintext(OPERATION, request, reader, stored, region))
                .orElseGet(parameter::getValue));
    }

    /**
     * Version {@code version} of the parameter {@code name}, read as {@code reader} as {@link #read} reads the current
     * one.
     *
     * @throws AwsException as {@link #read}, and {@code ParameterVersionNotFound} when there is no such version
     */
    public ParameterValue readVersion(Caller.Session reader, String name, long version, boolean decrypt,
                                      String region) {
        boolean enforced = iamEnforcementFilter.enforces();
        ObjectNode request = request(name, decrypt);
        if (enforced) {
            authorize(reader, request, region);
        }
        ParameterHistory history = ssm.getParameterHistory(name, region).stream()
                .filter(candidate -> candidate.getVersion() == version)
                .findFirst()
                .orElseThrow(() -> new AwsException("ParameterVersionNotFound",
                        "Parameter version " + version + " not found.", 400));
        if (!enforced) {
            return new ParameterValue(history.getType(), history.getValue());
        }
        String value = decrypt
                ? Stored.of(history, ssm.parameterArn(name, region))
                        .map(stored -> secureStrings.plaintext(OPERATION, request, reader, stored, region))
                        .orElseGet(history::getValue)
                : undecrypted(history.getValue(), history.getEncryptedValue());
        return new ParameterValue(history.getType(), value);
    }

    /** A request for {@code ssm:GetParameters} of {@code name}, the one a direct read of it makes. */
    private static ObjectNode request(String name, boolean decrypt) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("WithDecryption", decrypt);
        request.putArray("Names").add(name);
        return request;
    }

    /**
     * Checks {@code reader} for {@code ssm:GetParameters} on the parameter {@code request} names, as the filter checks
     * the same request made directly.
     */
    private void authorize(Caller.Session reader, ObjectNode request, String region) {
        if (reader == null || reader.policies() == null || reader.session() == null) {
            throw new AwsException("AccessDeniedException", "The request names no caller.", REFUSAL_STATUS);
        }
        roleAccess.requestRefusalAs(GET_PARAMETERS, SentRequest.json(request),
                regionResolver.partitionForRegion(region), region, regionResolver.getAccountId(),
                (check, context) -> roleAccess.sessionRefusal(reader.policies(), reader.session(), check.action(),
                        check.resource(), region, context, request),
                roleAccess.sessionHeldDecision(reader.policies(), reader.session()))
                .ifPresent(refusal -> {
                    throw new AwsException("AccessDeniedException", refusal, REFUSAL_STATUS);
                });
    }

    /** A SecureString read without decryption answers the ciphertext PutParameter stored, as AWS does. */
    private static String undecrypted(String value, String encryptedValue) {
        return encryptedValue == null ? value : encryptedValue;
    }
}
