package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Checks the AWS KMS requests Secrets Manager makes for a secret's value: "When Secrets Manager uses a KMS key in
 * cryptographic operations, it acts on behalf of the user who is accessing or updating the secret value." Which
 * requests an operation makes and the encryption context they carry come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); the key and the version are those {@link SecretsManagerService} is about to
 * use. A refusal is an {@code AccessDeniedException} in KMS's words. A key KMS no longer uses refuses the request with
 * IAM enforcement on or off, once the caller is allowed it.
 */
@ApplicationScoped
public class SecretKeyAuthorizer {

    private static final String READ = "GetSecretValue";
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

    @Inject
    public SecretKeyAuthorizer(ForwardedRequestAuthorizer forwarded, SecretsManagerService service) {
        this.forwarded = forwarded;
        this.service = service;
    }

    /**
     * Reads a secret's value for another service as {@code caller}, checked for the key it is encrypted with as
     * GetSecretValue checks it. The service has checked the caller's {@code secretsmanager:GetSecretValue}.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code DecryptionFailure} when KMS no longer decrypts with the key, and what reading the secret throws
     */
    public SecretVersion getSecretValue(Caller caller, String secretId, String versionId, String versionStage,
                                        String region) {
        return service.getSecretValue(secretId, versionId, versionStage, region, access(caller, READ));
    }

    /**
     * Checks {@code caller} as GetSecretValue does for a value another service has read for it: the version
     * of {@code secretId} under {@code selector}, a version ID or a staging label, or the current one for null. A
     * secret or version that is not there is left to that read.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller's policies or the key's refuse it,
     *         {@code DecryptionFailure} when KMS no longer decrypts with the key
     */
    public void requireSecretReadable(Caller caller, String secretId, String selector, String region) {
        Secret secret;
        try {
            secret = service.describeSecret(secretId, region);
        } catch (AwsException notFound) {
            return;
        }
        service.encryptedValue(secret, selector).ifPresent(access(caller, READ)::decrypt);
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
                        throw new AwsException("AccessDeniedException", refused.message(), 400);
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
