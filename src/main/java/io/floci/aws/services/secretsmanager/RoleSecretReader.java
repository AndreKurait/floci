package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ServiceCaller;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    /** The key of the external ID an assume request carries. */
    private static final String EXTERNAL_ID = "sts:ExternalId";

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
     * The full ARN of the secret {@code secretId} names in the role's account, or by a full ARN in another, once the
     * service may assume {@code role} and the role has {@code secretsmanager:GetSecretValue} on it. A secret
     * that does not exist is reported to a role allowed to read one of that name alone.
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
     * when both are null, as {@code role}, in the Region its ARN names, else {@code fallbackRegion}. The service has to
     * be allowed to assume the role, and the role to have {@code secretsmanager:GetSecretValue} on the secret and
     * {@code kms:Decrypt} on the key the version read is encrypted with.
     *
     * @throws AwsException as Secrets Manager answers the role: {@code AccessDeniedException} when it may not read the
     *         secret, {@code DecryptionFailure} when KMS no longer decrypts with its key,
     *         {@code ResourceNotFoundException} when there is no such secret or version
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
     * As {@link #read(String, String, String, String, String)}, for a service whose call says more of itself: the
     * several principals it may call as, the one naming its Region, and the external ID its assume request carries. The
     * read is allowed once the role trusts the service as any one of them.
     *
     * @throws SecretReadException as above; also with {@link Failure#ACCESS_DENIED} when the call names a source
     *         account other than {@code accountId} or a request key other than the external ID, which the check of a
     *         role here does not take
     */
    public RoleSecret read(String roleArn, String accountId, ServiceCaller caller, String secretId,
                           String fallbackRegion) {
        SecretReadException refused = null;
        for (ServiceRole role : assumedAs(roleArn, accountId, caller)) {
            try {
                return read(role, secretId, fallbackRegion);
            } catch (SecretReadException e) {
                if (e.failure() != Failure.ACCESS_DENIED) {
                    throw e;
                }
                refused = refused == null ? e : refused;
            }
        }
        throw refused;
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

    /**
     * The roles a role's check here knows {@code caller} as: one for each principal it may call as, then the one
     * naming its Region, each with the source of the call and its external ID.
     */
    private static List<ServiceRole> assumedAs(String roleArn, String accountId, ServiceCaller caller) {
        if (caller.sourceAccount() != null && !caller.sourceAccount().equals(accountId)) {
            throw new SecretReadException(Failure.ACCESS_DENIED, "The role " + roleArn
                    + " cannot be checked for a call that comes from the account " + caller.sourceAccount()
                    + " for the account " + accountId + ".");
        }
        Map<String, List<String>> keys = caller.requestKeys();
        List<String> externalIds = keys.getOrDefault(EXTERNAL_ID, List.of());
        if (keys.size() > (externalIds.isEmpty() ? 0 : 1) || externalIds.size() > 1) {
            throw new SecretReadException(Failure.ACCESS_DENIED, "The role " + roleArn
                    + " cannot be checked for a call whose assume request carries " + keys.keySet() + ".");
        }
        String externalId = externalIds.isEmpty() ? null : externalIds.getFirst();
        List<ServiceRole> roles = new ArrayList<>();
        for (String principal : caller.principals()) {
            roles.add(new ServiceRole(roleArn, accountId, principal, caller.sourceArn(), externalId));
        }
        if (caller.regionalPrincipal() != null) {
            roles.add(new ServiceRole(roleArn, accountId, caller.regionalPrincipal(), caller.sourceArn(), externalId));
        }
        if (roles.isEmpty()) {
            throw new SecretReadException(Failure.ACCESS_DENIED, "The role " + roleArn
                    + " cannot be checked for a call that names no service.");
        }
        return roles;
    }
}
