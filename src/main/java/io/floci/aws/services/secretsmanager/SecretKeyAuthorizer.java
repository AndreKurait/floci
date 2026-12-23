package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService.ReplicaRegion;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Checks the AWS KMS requests Secrets Manager makes for a secret's value: "When Secrets Manager uses a KMS key in
 * cryptographic operations, it acts on behalf of the user who is accessing or updating the secret value." Which
 * requests an operation makes and the encryption context they carry come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); the key and the version are those {@link SecretsManagerService} is about to
 * use. A refusal is an {@code AccessDeniedException} in KMS's words. A key KMS no longer uses refuses the request with
 * IAM enforcement on or off, once the caller is allowed it.
 *
 * <p>For another service reading a secret, it checks the caller for the secret itself first ({@link #getSecretValue}).
 * For one storing a secret it owns, it checks the key alone ({@link #createManagedSecret}).
 */
@ApplicationScoped
public class SecretKeyAuthorizer {

    private static final String READ = "GetSecretValue";
    static final String GET_SECRET_VALUE = "secretsmanager:" + READ;
    private static final String ACCESS_DENIED = "AccessDeniedException";
    private static final String REPLICATE = "ReplicateSecretToRegions";
    private static final String DATA_KEY = "kms:GenerateDataKey";
    private static final String DECRYPT = "kms:Decrypt";
    private static final String ENCRYPT = "kms:Encrypt";
    private static final String VERSION_PAIR = "SecretVersionId";
    /**
     * The version pair's value in the requests of {@link SecretKeyAccess#establish}: "When you establish or change the
     * KMS key for a secret, Secrets Manager sends GenerateDataKey and Decrypt requests to AWS KMS to validate that the
     * caller has permission to use the KMS key for these operations."
     */
    private static final String VALIDATION = "RequestToValidateKeyAccess";

    private final ForwardedRequestAuthorizer forwarded;
    private final SecretsManagerService service;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceCallAuthorizer serviceCalls;
    private final RegionResolver regionResolver;

    @Inject
    public SecretKeyAuthorizer(ForwardedRequestAuthorizer forwarded, SecretsManagerService service,
                               IamEnforcementFilter iamEnforcementFilter, RoleResourceAccessAuthorizer roleAccess,
                               ServiceCallAuthorizer serviceCalls, RegionResolver regionResolver) {
        this.forwarded = forwarded;
        this.service = service;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.roleAccess = roleAccess;
        this.serviceCalls = serviceCalls;
        this.regionResolver = regionResolver;
    }

    /**
     * Reads a secret's value for another service as {@code caller}, checked as the same GetSecretValue request it makes
     * itself: for {@code secretsmanager:GetSecretValue} on the full ARN of the secret {@code secretId} finds, be it a
     * name, a partial ARN or that ARN, by the caller's policies and the secret's own, and for the key the version read
     * is encrypted with. A secret that does not exist is reported to a caller allowed to read one of that name alone.
     *
     * @throws AwsException {@code AccessDeniedException} when a policy of the caller, the secret or the key refuses it,
     *         {@code DecryptionFailure} when KMS no longer decrypts with the key, and what reading the secret throws
     */
    public SecretVersion getSecretValue(Caller caller, String secretId, String versionId, String versionStage,
                                        String region) {
        return service.getSecretValue(permittedSecret(caller, secretId, versionId, versionStage, region), versionId,
                versionStage, region, access(caller, READ));
    }

    /**
     * Checks {@code caller}, whose {@code secretsmanager:GetSecretValue} is checked, for the key a version of the
     * secret {@code secretArn} is encrypted with, the one {@link #getSecretValue} would read, without reading it.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code DecryptionFailure} when KMS no longer decrypts with the key, and what reading the secret throws
     *         when it, or that version, is not there
     */
    public void requireDecryptable(Caller caller, String secretArn, String versionId, String versionStage,
                                   String region) {
        service.requireReadable(secretArn, versionId, versionStage, region, access(caller, READ));
    }

    /**
     * Creates a secret {@code owningService} owns for {@code caller}, checked for its key as CreateSecret checks it:
     * {@code kms:GenerateDataKey} and {@code kms:Decrypt} on the key {@code kmsKeyId} names. The service checks the
     * caller's {@code secretsmanager} permissions.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code EncryptionFailure} when KMS no longer encrypts with the key; nothing is stored then
     */
    public Secret createManagedSecret(Caller caller, String name, String secretString, String kmsKeyId,
                                      List<Secret.Tag> tags, String owningService, String region) {
        return createManagedSecret(caller, name, secretString, null, kmsKeyId, tags, owningService, region);
    }

    /** As above, with a {@code description}. */
    public Secret createManagedSecret(Caller caller, String name, String secretString, String description,
                                      String kmsKeyId, List<Secret.Tag> tags, String owningService, String region) {
        return service.createSecret(name, secretString, null, description, kmsKeyId, tags, owningService, null, region,
                access(caller, "CreateSecret"));
    }

    /**
     * {@link SecretsManagerService#rotateManagedSecretAfter} for {@code caller}, checked as PutSecretValue checks it:
     * {@code kms:GenerateDataKey} on the secret's key, before {@code changeCredentials} runs. Reading the value to
     * replace is {@link #getSecretValue}'s to check.
     *
     * @throws AwsException as {@link #createManagedSecret}
     */
    public void rotateManagedSecretAfter(Caller caller, String secretArn, String owningService, String region,
                                         Supplier<String> changeCredentials, Runnable rollbackCredentials) {
        service.rotateManagedSecretAfter(secretArn, owningService, region, changeCredentials, rollbackCredentials,
                access(caller, "PutSecretValue"));
    }

    /**
     * {@link SecretsManagerService#updateManagedSecretKey} for {@code caller}, checked as an UpdateSecret changing the
     * key checks it: {@code kms:GenerateDataKey} and {@code kms:Decrypt} on the new key, before {@code storeOwner}
     * runs. As with UpdateSecret, a version the caller may not have decrypted with its key and encrypted with the new
     * one stays under its own; new versions take the new key.
     *
     * @param kmsKeyId the new key, empty for the AWS managed key; never null
     * @throws AwsException as {@link #createManagedSecret}
     */
    public void updateManagedSecretKey(Caller caller, String secretArn, String kmsKeyId, String region,
                                       Runnable storeOwner) {
        service.updateManagedSecretKey(secretArn, kmsKeyId, region, storeOwner, access(caller, "UpdateSecret"));
    }

    /**
     * {@link SecretsManagerService#replicateSecretToRegions} for {@code caller}, checked for the keys as
     * ReplicateSecretToRegions checks it: a Region whose copy the caller may not make comes back {@code Failed}, and
     * a replica it already holds stays as it is.
     */
    public Secret replicateSecretToRegions(Caller caller, String secretArn, List<ReplicaRegion> targets,
                                           boolean forceOverwrite, String region) {
        return service.replicateSecretToRegions(secretArn, targets, forceOverwrite, region, access(caller, REPLICATE));
    }

    /** The full ARN of the secret {@code secretId} finds, once {@code caller} may read it; the ID where IAM is off. */
    private String permittedSecret(Caller caller, String secretId, String versionId, String versionStage,
                                   String region) {
        if (!iamEnforcementFilter.enforces()) {
            return secretId;
        }
        String secretArn;
        try {
            secretArn = service.describeSecret(secretId, region).getArn();
        } catch (AwsException missing) {
            if (!AwsArnUtils.looksLikeArn(secretId) || AwsArnUtils.isArnFor(secretId, "secretsmanager")) {
                requirePermitted(caller, secretId, versionId, versionStage, region);
            }
            throw missing;
        }
        requirePermitted(caller, secretArn, versionId, versionStage, region);
        return secretArn;
    }

    private void requirePermitted(Caller caller, String secretId, String versionId, String versionStage,
                                  String region) {
        AwsArnUtils.Arn named = AwsArnUtils.isArn(secretId) ? AwsArnUtils.parse(secretId) : null;
        ObjectNode request = readRequest(secretId, versionId, versionStage);
        roleAccess.requestRefusalAs(GET_SECRET_VALUE, SentRequest.json(request),
                named == null ? regionResolver.partitionForRegion(region) : named.partition(), region,
                named == null ? regionResolver.getAccountId() : named.accountId(),
                (check, conditions) -> refusal(caller, check.action(), check.resource(), region, conditions, request))
                .ifPresent(refusal -> {
                    throw new AwsException(ACCESS_DENIED, refusal, 400);
                });
    }

    /** Why the policies refuse {@code caller} the {@code request}'s {@code action} on {@code resource}, or nothing. */
    private Optional<String> refusal(Caller caller, String action, String resource, String region,
                                     Map<String, List<String>> conditions, ObjectNode request) {
        return switch (caller) {
            case null -> Optional.of("The request names no caller.");
            case Caller.Signer signer -> iamEnforcementFilter.entryRefusal(signer.authorization(), action, resource,
                    conditions).map(CallerRefusal::message);
            case Caller.Role role -> roleAccess.refusal(role.roleArn(), action, resource, region, conditions, request);
            case Caller.Session session -> roleAccess.sessionRefusal(session.policies(), session.session(), action,
                    resource, region, conditions, request);
            case Caller.Service own -> serviceCalls.authorize(own.principal(), action, resource, own.sourceArn(),
                    own.sourceAccount(), conditions) == IamPolicyEvaluator.Decision.ALLOW ? Optional.empty()
                    : Optional.of("No resource policy allows " + own.principal() + " to perform " + action + " on "
                            + resource);
        };
    }

    /** The GetSecretValue request for a version of the secret {@code secretId}. */
    static ObjectNode readRequest(String secretId, String versionId, String versionStage) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("SecretId", secretId);
        if (versionId != null) {
            request.put("VersionId", versionId);
        }
        if (versionStage != null) {
            request.put("VersionStage", versionStage);
        }
        return request;
    }

    /** What {@code caller} may have done with a secret's keys for its request for {@code operation}. */
    SecretKeyAccess access(Caller caller, String operation) {
        return new CallerAccess(caller, operation);
    }

    private final class CallerAccess implements SecretKeyAccess {

        private final Caller caller;
        private final String operation;

        private CallerAccess(Caller caller, String operation) {
            this.caller = caller;
            this.operation = operation;
        }

        @Override
        public void establish(String key, String secretArn) {
            require(uses(operation), key, secretArn, VALIDATION, SecretsManagerService::encryptionFailure);
        }

        @Override
        public void encrypt(String key, String secretArn, String versionId) {
            require(only(DATA_KEY, operation), key, secretArn, versionId, SecretsManagerService::encryptionFailure);
            service.requireEncryptable(key, secretArn);
        }

        /**
         * With any of the version's keys: "you can decrypt AWSCURRENT, AWSPENDING, and AWSPREVIOUS versions with the
         * previous key or the new key". One refused with all of them is refused as the newest refuses it.
         */
        @Override
        public void decrypt(EncryptedValue value) {
            AwsException refused = null;
            for (String key : value.keys()) {
                try {
                    // PutSecretValue decrypts only to compare a repeated version's value, which its API reference
                    // names no permission for: it is the read of that value.
                    require(only(DECRYPT, "PutSecretValue".equals(operation) ? READ : operation), key,
                            value.secretArn(), value.versionId(), SecretsManagerService::decryptionFailure);
                    service.requireDecryptable(key, value.secretArn());
                    return;
                } catch (AwsException e) {
                    refused = refused == null ? e : refused;
                }
            }
            throw refused;
        }

        /**
         * Replicating decrypts with the version's key ("you also need kms:Decrypt permission to the key") and encrypts
         * for the replica ("you need kms:GenerateDataKey and kms:Encrypt to the key"); UpdateSecret changing the key
         * "sends an Encrypt request to AWS KMS to re-encrypt" the version, for which it has decrypted it.
         */
        @Override
        public boolean reencrypts(EncryptedValue value, String toKey, String targetArn) {
            List<Forwarded> encrypts = REPLICATE.equals(operation)
                    ? Stream.of(DATA_KEY, ENCRYPT).flatMap(action -> only(action, REPLICATE).stream()).toList()
                    : only(ENCRYPT, REPLICATE);
            return value.keys().stream().filter(key -> !service.unusable(key, value.secretArn()))
                            .anyMatch(key -> allowed(only(DECRYPT, REPLICATE), key, value.secretArn(),
                                    value.versionId()))
                    && allowed(encrypts, toKey, targetArn, value.versionId());
        }

        private void require(List<Forwarded> uses, String key, String secretArn, String versionId,
                             Supplier<AwsException> missingKey) {
            switch (decide(uses, key, secretArn, versionId)) {
                case Decision.Allowed allowed -> { }
                case Decision.Refused refused ->
                        throw new AwsException(ACCESS_DENIED, refused.message(), 400);
                case Decision.NoSuchKey missing -> throw missingKey.get();
            }
        }

        private boolean allowed(List<Forwarded> uses, String key, String secretArn, String versionId) {
            return decide(uses, key, secretArn, versionId) instanceof Decision.Allowed;
        }

        private Decision decide(List<Forwarded> uses, String key, String secretArn, String versionId) {
            return forwarded.decide(caller, uses, key, secretArn, Map.of(VERSION_PAIR, versionId));
        }
    }

    /** What {@code operation} asks of KMS; a table giving one of these operations nothing would leave it unchecked. */
    private static List<Forwarded> uses(String operation) {
        return required(IamAuthorizedActions.forwarded("secretsmanager:" + operation), operation);
    }

    private static List<Forwarded> only(String action, String operation) {
        return required(uses(operation).stream().filter(use -> action.equals(use.action())).toList(),
                action + " of " + operation);
    }

    private static List<Forwarded> required(List<Forwarded> uses, String what) {
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + what);
        }
        return uses;
    }
}
