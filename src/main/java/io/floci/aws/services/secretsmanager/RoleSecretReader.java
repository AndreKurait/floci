package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

/**
 * Reads a Secrets Manager secret the way a service does when it assumes a customer's role to read one: Redshift
 * for a federated query's {@code SECRET_ARN}, DMS for an endpoint's {@code SecretsManagerSecretId}. A secret named
 * by its name or a partial ARN is first resolved to its full ARN, against which the role's
 * {@code secretsmanager:GetSecretValue} permission is checked, by its policies and the secret's own, and its
 * {@code kms:Decrypt} on the key the value is encrypted with ({@link SecretKeyAuthorizer}), before the value is read. A
 * failure of {@link #read} carries its {@link Failure} so each caller reports it in its own terms.
 */
@ApplicationScoped
public class RoleSecretReader {

    /** Why a secret could not be read. */
    public enum Failure {
        /** The role may not assume or may not read the secret. */
        ACCESS_DENIED,
        /** Secrets Manager could not find or return the secret. */
        UNREADABLE,
        /** The secret's value is not a JSON object. */
        NOT_A_JSON_OBJECT,
        /** The secret's JSON object has no username and password. */
        NO_CREDENTIALS
    }

    /** The secret could not be read; the message says why, in words a caller can pass on. */
    public static final class SecretReadException extends RuntimeException {
        private final Failure failure;

        public SecretReadException(Failure failure, String message) {
            super(message);
            this.failure = failure;
        }

        public Failure failure() {
            return failure;
        }
    }

    /** A secret read as a role: its full ARN and its value. */
    public record RoleSecret(String arn, JsonNode value) {

        /**
         * The {@code username} (or {@code user}) and {@code password} the secret holds.
         *
         * @throws SecretReadException with {@link Failure#NO_CREDENTIALS} when it holds no such pair
         */
        public DatabaseSecretCredentials credentials() {
            return DatabaseSecretCredentials.parse(value)
                    .orElseThrow(() -> new SecretReadException(Failure.NO_CREDENTIALS,
                            "Secret '" + arn + "' does not contain username and password"));
        }

        @Override
        public String toString() {
            return "RoleSecret[arn=" + arn + "]";
        }
    }

    /** The error Secrets Manager answers a caller that may not read a secret with. */
    private static final String ACCESS_DENIED = "AccessDeniedException";

    private final SecretsManagerService secretsManager;
    private final ServiceRoleRequestAuthorizer authorizer;
    private final ObjectMapper mapper;
    private final SecretKeyAuthorizer keys;

    @Inject
    public RoleSecretReader(SecretsManagerService secretsManager, ServiceRoleRequestAuthorizer authorizer,
                            ObjectMapper mapper, SecretKeyAuthorizer keys) {
        this.secretsManager = secretsManager;
        this.authorizer = authorizer;
        this.mapper = mapper;
        this.keys = keys;
    }

    /**
     * The full ARN of the secret {@code secretId} names in the role's account, in the Region its ARN names, else
     * {@code fallbackRegion}, once {@code role} may read the version of it the request selects: the service may assume
     * the role, and the role has {@code secretsmanager:GetSecretValue} on the secret and {@code kms:Decrypt} on the key
     * that version is encrypted with. A caller that reads the value another way, as through a Parameter Store
     * reference, has so checked all that {@link #readVersion} checks.
     *
     * @throws AwsException as Secrets Manager answers the role: {@code AccessDeniedException} when it may not read the
     *         secret, {@code DecryptionFailure} when KMS no longer decrypts with its key,
     *         {@code ResourceNotFoundException} when there is no such secret or version
     */
    public String requireReadable(ServiceRole role, String secretId, String versionId, String versionStage,
                                  String fallbackRegion) {
        String region = AwsArnUtils.regionOrDefault(secretId, fallbackRegion);
        String secretArn = permittedSecret(role, secretId, versionId, versionStage, region);
        RequestScopes.callAsService(ownerAccount(secretArn, role), region, () -> {
            keys.requireDecryptable(Caller.role(role.arn()), secretArn, versionId, versionStage, region);
            return null;
        });
        return secretArn;
    }

    /**
     * The full ARN of the secret {@code secretId} names, once the service may assume {@code role} and the role may read
     * it. A secret that does not exist is reported to a role allowed to read one of that name alone.
     */
    private String permittedSecret(ServiceRole role, String secretId, String versionId, String versionStage,
                                   String region) {
        String secretArn;
        try {
            secretArn = RequestScopes.callAsService(role.accountId(), region,
                    () -> secretsManager.describeSecret(secretId, region).getArn());
        } catch (AwsException missing) {
            if (!AwsArnUtils.looksLikeArn(secretId) || AwsArnUtils.isArnFor(secretId, "secretsmanager")) {
                requireAllowed(role, secretId, versionId, versionStage, region);
            }
            throw missing;
        }
        requireAllowed(role, secretArn, versionId, versionStage, region);
        return secretArn;
    }

    private void requireAllowed(ServiceRole role, String secretId, String versionId, String versionStage,
                                String region) {
        Optional<String> refusal = authorizer.refusal(role, SecretKeyAuthorizer.GET_SECRET_VALUE,
                SecretKeyAuthorizer.readRequest(secretId, versionId, versionStage), ownerAccount(secretId, role),
                region);
        if (refusal.isPresent()) {
            throw new AwsException(ACCESS_DENIED, refusal.get(), 400);
        }
    }

    private static String ownerAccount(String secretId, ServiceRole role) {
        String named = AwsArnUtils.isArn(secretId) ? AwsArnUtils.parse(secretId).accountId() : "";
        return named.isBlank() ? role.accountId() : named;
    }

    /**
     * Reads the version of {@code secretId} that {@code versionId} and {@code versionStage} select, the current one
     * when both are null, as {@code role}, checked as {@link #requireReadable} checks it, and for the key of the very
     * version read.
     *
     * @throws AwsException as Secrets Manager answers the role
     */
    public SecretVersion readVersion(ServiceRole role, String secretId, String versionId, String versionStage,
                                     String fallbackRegion) {
        String region = AwsArnUtils.regionOrDefault(secretId, fallbackRegion);
        return readPermitted(role, permittedSecret(role, secretId, versionId, versionStage, region), versionId,
                versionStage, region);
    }

    private SecretVersion readPermitted(ServiceRole role, String secretArn, String versionId, String versionStage,
                                        String region) {
        return RequestScopes.callAsService(ownerAccount(secretArn, role), region,
                () -> keys.getSecretValue(Caller.role(role.arn()), secretArn, versionId, versionStage, region));
    }

    /**
     * Reads {@code secretId} in {@code accountId} as {@code roleArn}, assumed by {@code servicePrincipal}, in the
     * Region its ARN names, else {@code fallbackRegion}.
     *
     * @throws SecretReadException when the role may not read it, it cannot be found, or it is not a JSON object
     */
    public RoleSecret read(String roleArn, String accountId, String servicePrincipal, String secretId,
                           String fallbackRegion) {
        return read(new ServiceRole(roleArn, accountId, servicePrincipal, null), secretId, fallbackRegion);
    }

    /**
     * Reads {@code secretId}, whose value is a JSON object, as {@code role}, in the Region its ARN names, else
     * {@code fallbackRegion}.
     *
     * @throws SecretReadException when the role may not read it, it cannot be found, or it is not a JSON object
     */
    public RoleSecret read(ServiceRole role, String secretId, String fallbackRegion) {
        String region = AwsArnUtils.regionOrDefault(secretId, fallbackRegion);
        String secretArn;
        SecretVersion version;
        try {
            secretArn = permittedSecret(role, secretId, null, null, region);
            version = readPermitted(role, secretArn, null, null, region);
        } catch (AwsException e) {
            if (ACCESS_DENIED.equals(e.getErrorCode())) {
                throw new SecretReadException(Failure.ACCESS_DENIED, e.getMessage());
            }
            throw new SecretReadException(Failure.UNREADABLE,
                    "Failed to read secret '" + secretId + "': " + e.getMessage());
        }
        JsonNode value;
        try {
            value = version.getSecretString() == null ? null : mapper.readTree(version.getSecretString());
        } catch (JacksonException notJson) {
            // Reported below in the same words as a secret that is JSON but not an object.
            value = null;
        }
        if (value == null || !value.isObject()) {
            throw new SecretReadException(Failure.NOT_A_JSON_OBJECT,
                    "Secret '" + secretArn + "' is not a JSON object");
        }
        return new RoleSecret(secretArn, value);
    }
}
