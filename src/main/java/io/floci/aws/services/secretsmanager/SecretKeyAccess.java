package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;

import java.util.List;

/**
 * What a request's caller may have AWS KMS do with a secret's keys, asked by {@link SecretsManagerService} with the key
 * it is about to use, before it reads or stores anything with it ({@link SecretKeyAuthorizer#access}).
 */
interface SecretKeyAccess {

    /** The value of a secret's version, which any of {@code keys} decrypts, newest first. */
    record EncryptedValue(String secretArn, String versionId, List<String> keys) {
    }

    /** Another service's use of a secret, which that service has checked its own caller for or has none for. */
    SecretKeyAccess UNCHECKED = new SecretKeyAccess() {
        @Override
        public boolean request() {
            return false;
        }

        @Override
        public void establish(String key, String secretArn) {
        }

        @Override
        public void encrypt(String key, String secretArn, String versionId) {
        }

        @Override
        public void decrypt(EncryptedValue value) {
        }

        @Override
        public boolean reencrypts(EncryptedValue value, String toKey, String targetArn) {
            return true;
        }
    };

    /**
     * Whether it is for a request made to Secrets Manager itself, which has refusals of its own for a {@code KmsKeyId}
     * KMS makes no data key with. The use another service makes of a secret has not.
     */
    boolean request();

    /**
     * {@code key}, which the request names for {@code secretArn}, whether or not it carries a value.
     *
     * @throws AwsException when the caller may not use it
     */
    void establish(String key, String secretArn);

    /**
     * A new value of {@code secretArn}, its version {@code versionId}, encrypted with {@code key}.
     *
     * @throws AwsException when the caller may not have it encrypted, or KMS no longer encrypts with the key
     */
    void encrypt(String key, String secretArn, String versionId);

    /**
     * {@code value}, decrypted with any of its keys.
     *
     * @throws AwsException when the caller may not have it decrypted with one KMS still decrypts with
     */
    void decrypt(EncryptedValue value);

    /**
     * Whether {@code value} may be decrypted and encrypted again with {@code toKey}, as that version of
     * {@code targetArn}: the same secret as its key changes, or its replica.
     */
    boolean reencrypts(EncryptedValue value, String toKey, String targetArn);
}
