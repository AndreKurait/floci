package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SessionParameterReader;
import io.floci.aws.services.ssm.SessionParameterReader.ParameterValue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Reads the secrets and parameters a stack names, as the stack's execution role, or as the caller of the operation
 * being run without one: the values of dynamic references ({@code {{resolve:secretsmanager:...}}},
 * {@code {{resolve:ssm:...}}}, {@code {{resolve:ssm-secure:...}}}) and of parameters of an SSM type. Each read needs
 * what the same read made directly needs: for a secret {@code secretsmanager:GetSecretValue} and {@code kms:Decrypt} on
 * its key, for a parameter {@code ssm:GetParameters} and, for a SecureString read with decryption, {@code kms:Decrypt}.
 * A read where no caller is known is refused, never made as the account's root. With IAM enforcement off nothing is
 * checked.
 */
@ApplicationScoped
public class CfnReadAccess {

    private final GetStackOutputRoleAuthorizer roleAuthorizer;
    private final SecretsManagerService secrets;
    private final SecretKeyAuthorizer secretKeys;
    private final SessionParameterReader parameters;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final RegionResolver regionResolver;

    @Inject
    public CfnReadAccess(GetStackOutputRoleAuthorizer roleAuthorizer, SecretsManagerService secrets,
                         SecretKeyAuthorizer secretKeys, SessionParameterReader parameters,
                         IamEnforcementFilter iamEnforcementFilter, RegionResolver regionResolver) {
        this.roleAuthorizer = roleAuthorizer;
        this.secrets = secrets;
        this.secretKeys = secretKeys;
        this.parameters = parameters;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.regionResolver = regionResolver;
    }

    /**
     * The {@code SecretString} of the secret {@code secretId} finds in {@code region}, the version given or the current
     * one; null for a secret with none.
     *
     * @throws AwsException {@code AccessDeniedException} when the reader's policies or the secret's or key's refuse it, or
     *         when none is known, and what reading the secret throws
     */
    public String secretString(String secretId, String versionId, String versionStage, String region) {
        if (!iamEnforcementFilter.enforces()) {
            return secrets.getSecretValue(secretId, versionId, versionStage, region).getSecretString();
        }
        return secretKeys.getSecretValue(namedReader(region), secretId, versionId, versionStage, region)
                .getSecretString();
    }

    /**
     * The parameter {@code name} names in {@code region}, with its plaintext where {@code decrypt}
     * ({@link SessionParameterReader#read}).
     */
    public ParameterValue parameter(String name, boolean decrypt, String region) {
        return parameters.read(reader(region), name, decrypt, region);
    }

    /** Version {@code version} of the parameter {@code name}, with its plaintext ({@link SessionParameterReader#readVersion}). */
    public ParameterValue parameterVersion(String name, long version, String region) {
        return parameters.readVersion(reader(region), name, version, true, region);
    }

    /** The reader a read is decided as; null with enforcement off, which decides nothing, and where none is known. */
    private Caller.Session reader(String region) {
        if (!iamEnforcementFilter.enforces()) {
            return null;
        }
        return roleAuthorizer.reader(regionResolver.getAccountId(), regionResolver.partitionForRegion(region))
                .orElse(null);
    }

    private Caller.Session namedReader(String region) {
        Caller.Session reader = reader(region);
        if (reader == null || reader.policies() == null || reader.session() == null) {
            throw new AwsException("AccessDeniedException", "The request names no caller.", 400);
        }
        return reader;
    }
}
