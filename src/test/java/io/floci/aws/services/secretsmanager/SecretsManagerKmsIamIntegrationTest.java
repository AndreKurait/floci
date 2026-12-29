package io.floci.aws.services.secretsmanager;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.BatchGetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.ReplicationStatusType;
import software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Secrets Manager call on a secret encrypted with a customer managed key is checked for the AWS KMS request Secrets
 * Manager makes as the caller on that key, as AWS's pages give it: GetSecretValue's "If the secret is encrypted using a
 * customer-managed key instead of the AWS managed key aws/secretsmanager, then you also need kms:Decrypt permissions
 * for that key", and the encryption page's operations calling GenerateDataKey ("CreateSecret - If the new secret
 * includes a secret value, Secrets Manager requests a new data key to encrypt it"). Each is made with
 * {@code kms:ViaService} {@code secretsmanager.<Region>.amazonaws.com} and the encryption context naming the secret
 * and the version ({@code SecretARN}, {@code SecretVersionId}).
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SecretsManagerKmsIamIntegrationTest {

    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"secretsmanager:*\",\"kms:*\"],"
            + "\"Resource\":\"*\"}";
    private static final String ALLOWED = "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + "]}";
    private static final String SECRETS_ONLY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"secretsmanager:*\",\"Resource\":\"*\"}]}";
    private static final Region REPLICA = Region.EU_WEST_1;

    /** The account holding the secret, the key and the alias another account's user reads the secret through. */
    private static final String OWNER = "000000004812";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Test
    void aDecryptDenyOnTheKeyRefusesReadingTheSecret() throws Exception {
        String key = key();
        String secret = secret(key);
        asUser(denied("kms:Decrypt", key), user -> {
            SecretsManagerException refused = assertThrows(SecretsManagerException.class,
                    () -> user.getSecretValue(r -> r.secretId(secret)));
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        });
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesThatSecretOfABatch() throws Exception {
        String key = key();
        String secret = secret(key);
        String other = secret(null);
        asUser(denied("kms:Decrypt", key), user -> {
            BatchGetSecretValueResponse batch = user.batchGetSecretValue(r -> r.secretIdList(secret, other));
            assertEquals(1, batch.secretValues().size(), batch.toString());
            assertEquals(other, batch.secretValues().getFirst().arn());
            assertEquals("AccessDeniedException", batch.errors().getFirst().errorCode(), batch.toString());
        });
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesThatSecretOfAFilteredBatch() throws Exception {
        String key = key();
        String secret = secret(key);
        String name = secret.substring(secret.indexOf(":secret:") + 8, secret.lastIndexOf('-'));
        asUser(denied("kms:Decrypt", key), user -> {
            BatchGetSecretValueResponse batch = user.batchGetSecretValue(r -> r.filters(f -> f.key("name")
                    .values(name)));
            assertEquals(0, batch.secretValues().size(), batch.toString());
            assertEquals(secret, batch.errors().getFirst().secretId(), batch.toString());
            assertEquals("AccessDeniedException", batch.errors().getFirst().errorCode(), batch.toString());
        });
    }

    @Test
    void aGenerateDataKeyDenyRefusesStoringAValueUnderTheKey() throws Exception {
        String key = key();
        String existing = secret(key);
        String refused = "cmk-" + UUID.randomUUID();
        asUser(denied("kms:GenerateDataKey", key), user -> {
            assertDenied(() -> user.createSecret(r -> r.name(refused).kmsKeyId(key).secretString("value")));
            assertDenied(() -> user.putSecretValue(r -> r.secretId(existing).secretString("next")));
            assertDenied(() -> user.updateSecret(r -> r.secretId(existing).secretString("next")));
            assertEquals("ResourceNotFoundException", assertThrows(SecretsManagerException.class,
                    () -> user.describeSecret(r -> r.secretId(refused))).awsErrorDetails().errorCode());
        });
        assertEquals("value", asAdmin(admin -> admin.getSecretValue(r -> r.secretId(existing)).secretString()));
    }

    /**
     * Naming a key takes kms:GenerateDataKey and kms:Decrypt on it, with a value or without one: "When you establish or
     * change the KMS key for a secret, Secrets Manager sends GenerateDataKey and Decrypt requests to AWS KMS to
     * validate that the caller has permission to use the KMS key for these operations."
     */
    @Test
    void aDenyOnTheKeyRefusesCreatingASecretUnderIt() throws Exception {
        String key = key();
        for (String action : List.of("kms:GenerateDataKey", "kms:Decrypt")) {
            asUser(denied(action, key), user -> {
                assertDenied(() -> user.createSecret(r -> r.name("cmk-" + UUID.randomUUID()).kmsKeyId(key)
                        .secretString("value")));
                assertDenied(() -> user.createSecret(r -> r.name("cmk-" + UUID.randomUUID()).kmsKeyId(key)));
            });
        }
    }

    /**
     * The requests validating a key carry {@code RequestToValidateKeyAccess} as their {@code SecretVersionId}, those
     * for a value its version's ID.
     */
    @Test
    void theRequestCarriesTheVersionInItsEncryptionContext() throws Exception {
        String key = key();
        String secret = secret(key);
        String version = asAdmin(admin -> admin.describeSecret(r -> r.secretId(secret))).versionIdsToStages().keySet()
                .iterator().next();
        asUser(allowedForVersions(key, version), user -> {
            assertEquals("value", user.getSecretValue(r -> r.secretId(secret)).secretString());
            assertDenied(() -> user.putSecretValue(r -> r.secretId(secret).secretString("next")));
            assertDenied(() -> user.createSecret(r -> r.name("cmk-" + UUID.randomUUID()).kmsKeyId(key)));
        });
        String token = UUID.randomUUID().toString();
        asUser(allowedForVersions(key, "RequestToValidateKeyAccess", token), user -> {
            user.createSecret(r -> r.name("cmk-" + UUID.randomUUID()).kmsKeyId(key));
            user.createSecret(r -> r.name("cmk-" + UUID.randomUUID()).kmsKeyId(key).secretString("value")
                    .clientRequestToken(token));
            assertDenied(() -> user.createSecret(r -> r.name("cmk-" + UUID.randomUUID()).kmsKeyId(key)
                    .secretString("value")));
            assertDenied(() -> user.getSecretValue(r -> r.secretId(secret)));
        });
    }

    /** A CreateSecret repeating a token answers a caller who may not read the value the same whatever it sends. */
    @Test
    void aDecryptDenyOnTheKeyRefusesRepeatingACreatesToken() throws Exception {
        String key = key();
        String name = "cmk-" + UUID.randomUUID();
        String token = UUID.randomUUID().toString();
        asAdmin(admin -> admin.createSecret(r -> r.name(name).kmsKeyId(key).secretString("value")
                .clientRequestToken(token)));
        asUser(denied("kms:Decrypt", key), user -> {
            for (String value : List.of("value", "a guess")) {
                assertDenied(() -> user.createSecret(r -> r.name(name).secretString(value).clientRequestToken(token)));
            }
        });
    }

    /**
     * Repeating a version's token has Secrets Manager compare the value sent with the one stored ("Secrets Manager
     * decrypts the existing secret value and compares it to the secret value in the request").
     */
    @Test
    void aDecryptDenyOnTheKeyRefusesRepeatingAVersionsToken() throws Exception {
        String key = key();
        String secret = secret(key);
        String token = UUID.randomUUID().toString();
        asAdmin(admin -> admin.putSecretValue(r -> r.secretId(secret).secretString("next").clientRequestToken(token)));
        asUser(denied("kms:Decrypt", key), user -> {
            assertDenied(() -> user.putSecretValue(r -> r.secretId(secret).secretString("next")
                    .clientRequestToken(token)));
            assertDenied(() -> user.putSecretValue(r -> r.secretId(secret).secretString("a guess")
                    .clientRequestToken(token)));
            for (String value : List.of("next", "a guess")) {
                assertDenied(() -> user.updateSecret(r -> r.secretId(secret).secretString(value)
                        .clientRequestToken(token)));
            }
            user.putSecretValue(r -> r.secretId(secret).secretString("another"));
        });
    }

    @Test
    void aDecryptDenyOnTheNewKeyRefusesMovingTheSecretToIt() throws Exception {
        String secret = secret(null);
        String key = key();
        asUser(denied("kms:Decrypt", key), user ->
                assertDenied(() -> user.updateSecret(r -> r.secretId(secret).kmsKeyId(key))));
    }

    /**
     * Changing the key encrypts the existing versions again only where the caller may have them decrypted and encrypted
     * ("If you don't have kms:Encrypt permission to the new key, Secrets Manager does not re-encrypt existing secret
     * versions with the new key"): a version it may not read stays under its key, and so unreadable to it.
     */
    @Test
    void changingTheKeyLeavesAValueTheCallerMayNotDecryptUnderItsOwnKey() throws Exception {
        String key = key();
        String secret = secret(key);
        String next = key();
        asUser(denied("kms:Decrypt", key), user -> {
            for (String to : List.of(next, "")) {
                user.updateSecret(r -> r.secretId(secret).kmsKeyId(to));
                assertDenied(() -> user.getSecretValue(r -> r.secretId(secret)));
            }
            user.putSecretValue(r -> r.secretId(secret).secretString("next"));
            assertEquals("next", user.getSecretValue(r -> r.secretId(secret)).secretString());
            assertDenied(() -> user.getSecretValue(r -> r.secretId(secret).versionStage("AWSPREVIOUS")));
        });
    }

    /**
     * "Secrets Manager re-encrypts AWSCURRENT, AWSPENDING, and AWSPREVIOUS versions with the new key. To avoid locking
     * you out of the secret, Secrets Manager keeps all existing versions encrypted with the previous key." Only a new
     * version is encrypted with the new key alone.
     */
    @Test
    void changingTheKeyLetsEitherKeyReadTheLabelledVersionsForACallerAllowedBothKeys() throws Exception {
        String key = key();
        String secret = secret(key);
        String next = key();
        asUser(denied("kms:Encrypt", next), user -> user.updateSecret(r -> r.secretId(secret).kmsKeyId(next)));
        asUser(denied("kms:Decrypt", key), user -> assertDenied(() -> user.getSecretValue(r -> r.secretId(secret))));

        asAdmin(admin -> admin.updateSecret(r -> r.secretId(secret).kmsKeyId(next)));

        for (String unreadable : List.of(key, next)) {
            asUser(denied("kms:Decrypt", unreadable), user ->
                    assertEquals("value", user.getSecretValue(r -> r.secretId(secret)).secretString()));
        }

        asAdmin(admin -> admin.putSecretValue(r -> r.secretId(secret).secretString("next")));

        asUser(denied("kms:Decrypt", key), user ->
                assertEquals("next", user.getSecretValue(r -> r.secretId(secret)).secretString()));
        asUser(denied("kms:Decrypt", next), user -> {
            assertDenied(() -> user.getSecretValue(r -> r.secretId(secret)));
            assertEquals("value", user.getSecretValue(r -> r.secretId(secret).versionStage("AWSPREVIOUS"))
                    .secretString());
        });
    }

    /** UpdateSecret naming a key and a value stores the value under that key, as one change. */
    @Test
    void anUpdateRefusedTheValuesKeyChangesNothing() throws Exception {
        String key = key();
        String secret = secret(key);
        String next = key();
        asUser(denied("kms:GenerateDataKey", next), user -> assertDenied(() -> user.updateSecret(
                r -> r.secretId(secret).kmsKeyId(next).description("changed").secretString("next"))));

        assertEquals("value", asAdmin(admin -> admin.getSecretValue(r -> r.secretId(secret))).secretString());
        assertEquals(key, asAdmin(admin -> admin.describeSecret(r -> r.secretId(secret))).kmsKeyId());
        assertNull(asAdmin(admin -> admin.describeSecret(r -> r.secretId(secret))).description());

        asUser(ALLOWED, user -> user.updateSecret(r -> r.secretId(secret).kmsKeyId(next).secretString("next")));
        asUser(denied("kms:Decrypt", next), user -> assertDenied(() -> user.getSecretValue(r -> r.secretId(secret))));
        asUser(denied("kms:Decrypt", key), user ->
                assertEquals("next", user.getSecretValue(r -> r.secretId(secret)).secretString()));
    }

    /** A secret naming its key by an alias keeps each value under the key the alias pointed at as it was stored. */
    @Test
    void anAliasPointedElsewhereOrDeletedLeavesTheValueUnderItsKey() throws Exception {
        String key = key();
        String other = key();
        String alias = "alias/sm-kms-" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(key)));
        String secret = secret(alias);
        asUser(denied("kms:Decrypt", key), user -> {
            assertDenied(() -> user.getSecretValue(r -> r.secretId(secret)));
            kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(other)));
            assertDenied(() -> user.getSecretValue(r -> r.secretId(secret)));
            user.putSecretValue(r -> r.secretId(secret).secretString("next"));
            assertEquals("next", user.getSecretValue(r -> r.secretId(secret)).secretString());
            kms(kms -> kms.deleteAlias(r -> r.aliasName(alias)));
            assertDenied(() -> user.getSecretValue(r -> r.secretId(secret).versionStage("AWSPREVIOUS")));
            assertEquals("EncryptionFailure", assertThrows(SecretsManagerException.class,
                    () -> user.putSecretValue(r -> r.secretId(secret).secretString("last"))).awsErrorDetails()
                    .errorCode());
        });
    }

    /**
     * Replicating decrypts the secret with its key and encrypts the copy with the one the target Region names, each as
     * the caller; AWS reports a key it may not use as that Region's failure, in these words.
     */
    @Test
    void replicatingNeedsTheSecretsKeyAndTheReplicasKey() throws Exception {
        String key = key();
        String secret = secret(key);
        String replicaKey;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", REPLICA, endpoint)) {
            replicaKey = kms.createKey().keyMetadata().arn();
        }
        for (String denied : List.of(denied("kms:Decrypt", key), denied("kms:GenerateDataKey", replicaKey),
                denied("kms:Encrypt", replicaKey))) {
            asUser(denied, user -> {
                ReplicationStatusType status = user.replicateSecretToRegions(r -> r.secretId(secret)
                        .addReplicaRegions(to -> to.region(REPLICA.id()).kmsKeyId(replicaKey))).replicationStatus()
                        .getFirst();
                assertEquals("Failed", status.statusAsString());
                assertEquals("No permissions available on the KMS key to complete the replication",
                        status.statusMessage());
            });
        }
        // One naming no key is encrypted with the AWS managed key of its Region, but still read with the secret's.
        asUser(denied("kms:Decrypt", key), user -> assertEquals("Failed", user.replicateSecretToRegions(
                r -> r.secretId(secret).addReplicaRegions(to -> to.region(REPLICA.id()))).replicationStatus()
                .getFirst().statusAsString()));

        asAdmin(admin -> {
            assertEquals("InProgress", admin.replicateSecretToRegions(r -> r.secretId(secret).addReplicaRegions(
                    to -> to.region(REPLICA.id()).kmsKeyId(replicaKey))).replicationStatus().getFirst()
                    .statusAsString());
            assertInSync(replicaKey, admin, secret);
            return null;
        });
        String replica = secret.replace("us-east-1", REPLICA.id());
        asUser(denied("kms:Decrypt", key), REPLICA, user ->
                assertEquals("value", user.getSecretValue(r -> r.secretId(replica)).secretString()));
        asUser(denied("kms:Decrypt", replicaKey), REPLICA, user ->
                assertDenied(() -> user.getSecretValue(r -> r.secretId(replica))));
    }

    /** Refusing one caller, or a key KMS doesn't use, must not stop the replica the secret already has. */
    @Test
    void aRefusedReplicationLeavesTheReplicaTheRegionHasInSync() throws Exception {
        String key = key();
        String secret = secret(key);
        String replica = secret.replace("us-east-1", REPLICA.id());
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", REPLICA, endpoint)) {
            String replicaKey = kms.createKey().keyMetadata().arn();
            String disabled = kms.createKey().keyMetadata().arn();
            kms.disableKey(r -> r.keyId(disabled));
            asAdmin(admin -> admin.replicateSecretToRegions(r -> r.secretId(secret).addReplicaRegions(
                    to -> to.region(REPLICA.id()).kmsKeyId(replicaKey))));

            asUser(denied("kms:Decrypt", key), user -> {
                user.replicateSecretToRegions(r -> r.secretId(secret).addReplicaRegions(
                        to -> to.region(REPLICA.id())));
                assertInSync(replicaKey, user, secret);
            });
            asAdmin(admin -> {
                admin.replicateSecretToRegions(r -> r.secretId(secret).addReplicaRegions(
                        to -> to.region(REPLICA.id()).kmsKeyId(disabled)));
                assertInSync(replicaKey, admin, secret);
                return admin.putSecretValue(r -> r.secretId(secret).secretString("next"));
            });

            asUser(denied("kms:Decrypt", key), REPLICA, user ->
                    assertEquals("next", user.getSecretValue(r -> r.secretId(replica)).secretString()));
            asUser(denied("kms:Decrypt", replicaKey), REPLICA, user ->
                    assertDenied(() -> user.getSecretValue(r -> r.secretId(replica))));
        }
    }

    private static void assertInSync(String key, SecretsManagerClient client, String secret) {
        List<ReplicationStatusType> statuses = client.describeSecret(r -> r.secretId(secret)).replicationStatus();
        assertEquals(1, statuses.size());
        assertEquals("InSync", statuses.getFirst().statusAsString());
        assertEquals(key, statuses.getFirst().kmsKeyId());
    }

    /** A replica naming its key by an alias keeps the values it holds under the key the alias pointed at. */
    @Test
    void aReplicasAliasPointedElsewhereLeavesItsValuesUnderTheirKey() throws Exception {
        String secret = secret(null);
        String alias = "alias/sm-kms-" + UUID.randomUUID();
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", REPLICA, endpoint)) {
            String key = kms.createKey().keyMetadata().arn();
            String other = kms.createKey().keyMetadata().arn();
            kms.createAlias(r -> r.aliasName(alias).targetKeyId(key));
            asAdmin(admin -> admin.replicateSecretToRegions(r -> r.secretId(secret).addReplicaRegions(
                    to -> to.region(REPLICA.id()).kmsKeyId(alias))));
            kms.updateAlias(r -> r.aliasName(alias).targetKeyId(other));
            asAdmin(admin -> admin.updateSecret(r -> r.secretId(secret).description("changed")));
            String replica = secret.replace("us-east-1", REPLICA.id());
            asUser(denied("kms:Decrypt", key), REPLICA, user ->
                    assertDenied(() -> user.getSecretValue(r -> r.secretId(replica))));

            asAdmin(admin -> admin.putSecretValue(r -> r.secretId(secret).secretString("next")));
            asUser(denied("kms:Decrypt", key), REPLICA, user -> {
                assertEquals("next", user.getSecretValue(r -> r.secretId(replica)).secretString());
                assertDenied(() -> user.getSecretValue(r -> r.secretId(replica).versionStage("AWSPREVIOUS")));
            });
        }
    }

    /**
     * The policy of the AWS managed key lets every principal of its account use it through Secrets Manager, so a secret
     * on it needs no KMS permission of the caller's own; an explicit Deny overrides that, as it does any allow.
     */
    @Test
    void aSecretOnTheAwsManagedKeyNeedsNoPermissionButHonoursADeny() throws Exception {
        String secret = secret(null);
        String named = secret("alias/aws/secretsmanager");
        asUser(SECRETS_ONLY, user -> {
            assertEquals("value", user.getSecretValue(r -> r.secretId(secret)).secretString());
            assertEquals("value", user.getSecretValue(r -> r.secretId(named)).secretString());
            user.putSecretValue(r -> r.secretId(named).secretString("next"));
            user.createSecret(r -> r.name("managed-" + UUID.randomUUID()).secretString("value"));
        });
        asUser(denied("kms:*", "*"), user -> {
            assertDenied(() -> user.getSecretValue(r -> r.secretId(secret)));
            assertDenied(() -> user.getSecretValue(r -> r.secretId(named)));
        });
    }

    @Test
    void aSecretOnACustomerManagedKeyNeedsThePermission() throws Exception {
        String secret = secret(key());
        asUser(SECRETS_ONLY, user -> assertDenied(() -> user.getSecretValue(r -> r.secretId(secret))));
    }

    /**
     * A key KMS no longer uses, disabled or pending deletion, refuses reading and storing the secret's value whatever
     * the policies allow, as Secrets Manager answers it: GetSecretValue with a DecryptionFailure, PutSecretValue with
     * an EncryptionFailure, each with KMS's own refusal.
     */
    @Test
    void aKeyKmsNoLongerUsesRefusesReadingAndStoringTheValue() throws Exception {
        String disabled = key();
        String secret = secret(disabled);
        String doomed = key();
        String scheduled = secret(doomed);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            kms.disableKey(r -> r.keyId(disabled));
            kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
        }
        asUser(ALLOWED, user -> {
            AwsErrorDetails read = assertThrows(SecretsManagerException.class,
                    () -> user.getSecretValue(r -> r.secretId(secret))).awsErrorDetails();
            assertEquals("DecryptionFailure", read.errorCode());
            assertTrue(read.errorMessage().startsWith("Secrets Manager can't decrypt the secret value: " + disabled
                    + " is disabled. (Service: AWSKMS; Status Code: 400; Error Code: DisabledException; Request ID: "),
                    read.errorMessage());
            assertEquals("EncryptionFailure", assertThrows(SecretsManagerException.class,
                    () -> user.putSecretValue(r -> r.secretId(secret).secretString("next"))).awsErrorDetails()
                    .errorCode());
            BatchGetSecretValueResponse batch = user.batchGetSecretValue(r -> r.secretIdList(scheduled));
            assertEquals(0, batch.secretValues().size(), batch.toString());
            assertEquals("DecryptionFailure", batch.errors().getFirst().errorCode(), batch.toString());
        });
    }

    /** Recorded for CreateSecret, and for UpdateSecret with a disabled key. */
    @Test
    void aRequestNamingAKeyKmsMakesNoDataKeyWithIsRefused() throws Exception {
        String key = key();
        String secret = secret(key);
        String disabled = key();
        String doomed = key();
        String asymmetric;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            kms.disableKey(r -> r.keyId(disabled));
            kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
            asymmetric = kms.createKey(r -> r.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.ENCRYPT_DECRYPT))
                    .keyMetadata().arn();
        }
        asUser(ALLOWED, user -> {
            assertKeyRefused(user, secret, disabled, "InvalidParameterException",
                    "The operation failed because the specified KMS key is disabled.");
            assertKeyRefused(user, secret, doomed, "PreconditionNotMetException", doomed + " is pending deletion.");
            assertKeyRefused(user, secret, asymmetric, "InvalidRequestException",
                    "You cannot generate a data key with an asymmetric CMK");
            assertEquals(key, user.describeSecret(r -> r.secretId(secret)).kmsKeyId());
        });
    }

    private static void assertKeyRefused(SecretsManagerClient user, String secret, String key, String code,
                                         String message) {
        for (Executable request : List.<Executable>of(
                () -> user.createSecret(r -> r.name("refused-" + UUID.randomUUID()).secretString("v").kmsKeyId(key)),
                () -> user.updateSecret(r -> r.secretId(secret).kmsKeyId(key)))) {
            AwsErrorDetails refused = assertThrows(SecretsManagerException.class, request).awsErrorDetails();
            assertEquals(code, refused.errorCode());
            assertEquals(message, refused.errorMessage());
        }
    }

    @Test
    void theRequestCarriesTheSecretsArnAsItsEncryptionContext() throws Exception {
        String key = key();
        String secret = secret(key);
        String other = secret(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"secretsmanager:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"StringEquals\":{\"kms:EncryptionContext:SecretARN\":\"" + secret + "\"}}}]}";
        asUser(policy, user -> {
            assertEquals("value", user.getSecretValue(r -> r.secretId(secret)).secretString());
            assertDenied(() -> user.getSecretValue(r -> r.secretId(other)));
        });
    }

    /** A create's requests carry the ARN the new secret gets. */
    @Test
    void aCreatesRequestCarriesTheNewSecretsArn() throws Exception {
        String key = key();
        String prefix = "ctx-" + UUID.randomUUID();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"secretsmanager:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"StringLike\":{\"kms:EncryptionContext:SecretARN\":\"*:secret:" + prefix
                + "*\"}}}]}";
        asUser(policy, user -> {
            user.createSecret(r -> r.name(prefix + "-a").kmsKeyId(key).secretString("value"));
            assertDenied(() -> user.createSecret(r -> r.name("other-" + prefix).kmsKeyId(key).secretString("value")));
        });
    }

    @Test
    void theRequestIsMadeViaSecretsManager() throws Exception {
        String key = key();
        String secret = secret(key);
        String viaAnother = "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + ",{\"Effect\":\"Deny\","
                + "\"Action\":\"kms:*\",\"Resource\":\"*\",\"Condition\":{\"ForAllValues:StringNotEquals\":{"
                + "\"aws:CalledVia\":\"%s.amazonaws.com\"}}}]}";
        asUser(viaAnother.formatted("secretsmanager"), user ->
                assertEquals("value", user.getSecretValue(r -> r.secretId(secret)).secretString()));
        asUser(viaAnother.formatted("dynamodb"), user ->
                assertDenied(() -> user.getSecretValue(r -> r.secretId(secret))));
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"secretsmanager:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"secretsmanager.us-east-1.amazonaws.com\"}}}]}";
        asUser(policy, user -> assertEquals("value", user.getSecretValue(r -> r.secretId(secret)).secretString()));
    }

    /**
     * A user of another account a secret's resource policy lets read it needs the secret's key too, which the secret
     * names by an alias of its own account, from the key policy and the user's own.
     */
    @Test
    void anotherAccountsSecretNeedsItsKey() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "sm-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        String alias = "alias/sm-kms-" + UUID.randomUUID();
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                    owner.getSecretAccessKey(), Region.US_EAST_1, endpoint);
                SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(),
                        owner.getAccessKeyId(), owner.getSecretAccessKey(), Region.US_EAST_1, endpoint)) {
            String key = kms.createKey(r -> r.description("shared")).keyMetadata().arn();
            kms.createAlias(r -> r.aliasName(alias).targetKeyId(key));
            String shared = shared(secrets, alias);
            asUser(ALLOWED, user -> assertDenied(() -> user.getSecretValue(r -> r.secretId(shared))));

            kms.putKeyPolicy(r -> r.keyId(key).policy("{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"arn:aws:iam::" + OWNER + ":root\","
                    + "\"arn:aws:iam::000000000000:root\"]},\"Action\":\"kms:*\",\"Resource\":\"*\"}]}"));
            asUser(ALLOWED, user -> assertEquals("value", user.getSecretValue(r -> r.secretId(shared)).secretString()));
            asUser(denied("kms:Decrypt", key), user -> {
                assertDenied(() -> user.getSecretValue(r -> r.secretId(shared)));
                assertEquals("AccessDeniedException", user.batchGetSecretValue(r -> r.secretIdList(shared)).errors()
                        .getFirst().errorCode());
            });

            // "You can't use the AWS managed key (aws/secretsmanager) for cross-account access."
            String unshareable = shared(secrets, null);
            asUser(ALLOWED, user -> assertDenied(() -> user.getSecretValue(r -> r.secretId(unshareable))));
        }
    }

    /**
     * A Deny on the KMS key a CreateSecret or UpdateSecret names, by {@code secretsmanager:KmsKeyArn}, "the key ARN of
     * the KMS key in the request", refuses it whichever way it names the key, and by {@code secretsmanager:KmsKeyId},
     * "the key identifier of the KMS key in the request", as it names it; the same request naming another key is
     * served.
     */
    @Test
    void aDenyOnTheKeyARequestNamesRefusesCreatingAndUpdatingASecretUnderIt() throws Exception {
        String key = key();
        String other = key();
        String alias = "alias/sm-kms-" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(key)));
        String existing = secret(null);
        String keyId = key.substring(key.lastIndexOf('/') + 1);
        for (String named : List.of(key, keyId, alias, key.substring(0, key.indexOf(":key/") + 1) + alias)) {
            for (String condition : List.of(equal("KmsKeyArn", key), equal("KmsKeyId", named))) {
                String refused = "cmk-" + UUID.randomUUID();
                asUser(deniedWhen("secretsmanager:*", condition), user -> {
                    assertRefused("secretsmanager:CreateSecret",
                            () -> user.createSecret(r -> r.name(refused).kmsKeyId(named).secretString("value")));
                    assertRefused("secretsmanager:UpdateSecret",
                            () -> user.updateSecret(r -> r.secretId(existing).kmsKeyId(named)));
                    assertEquals("ResourceNotFoundException", assertThrows(SecretsManagerException.class,
                            () -> user.describeSecret(r -> r.secretId(refused))).awsErrorDetails().errorCode());
                    assertNull(user.describeSecret(r -> r.secretId(existing)).kmsKeyId());

                    String served = user.createSecret(r -> r.name(refused).kmsKeyId(other).secretString("value")).arn();
                    user.updateSecret(r -> r.secretId(served).kmsKeyId(other).description("served"));
                    assertEquals(other, user.describeSecret(r -> r.secretId(served)).kmsKeyId());
                });
            }
        }
        // The key a replica Region is given is not the secret's.
        asUser(deniedWhen("secretsmanager:*", equal("KmsKeyArn", key)), user -> user.createSecret(r -> r
                .name("cmk-" + UUID.randomUUID()).kmsKeyId(other).secretString("value")
                .addReplicaRegions(to -> to.region(REPLICA.id()).kmsKeyId(key))));
    }

    /**
     * The Secrets Manager User Guide's policy requiring secrets to be encrypted with a customer managed key: it denies
     * naming the AWS managed key, by its ARN, and creating a secret naming none.
     */
    @Test
    void thePolicyRequiringACustomerManagedKeyRefusesTheAwsManagedKeyAndNone() throws Exception {
        String managed = "alias/aws/secretsmanager";
        String[] arn = new String[1];
        kms(kms -> arn[0] = kms.describeKey(r -> r.keyId(managed)).keyMetadata().arn());
        String key = key();
        String existing = secret(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL
                + ",{\"Effect\":\"Deny\",\"Action\":[\"secretsmanager:CreateSecret\",\"secretsmanager:UpdateSecret\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"StringLikeIfExists\":{\"secretsmanager:KmsKeyArn\":\"" + arn[0]
                + "\"}}},{\"Effect\":\"Deny\",\"Action\":\"secretsmanager:CreateSecret\",\"Resource\":\"*\","
                + "\"Condition\":{\"Null\":{\"secretsmanager:KmsKeyArn\":\"true\"}}}]}";
        asUser(policy, user -> {
            assertRefused("secretsmanager:CreateSecret", () -> user.createSecret(r -> r.name("cmk-" + UUID.randomUUID())
                    .kmsKeyId(managed).secretString("value")));
            assertRefused("secretsmanager:CreateSecret", () -> user.createSecret(r -> r.name("cmk-" + UUID.randomUUID())
                    .secretString("value")));
            for (String none : List.of(managed, "")) {
                assertRefused("secretsmanager:UpdateSecret",
                        () -> user.updateSecret(r -> r.secretId(existing).kmsKeyId(none)));
            }
            String created = user.createSecret(r -> r.name("cmk-" + UUID.randomUUID()).kmsKeyId(key)
                    .secretString("value")).arn();
            user.updateSecret(r -> r.secretId(created).kmsKeyId(key));
        });
    }

    /** An alias names the key of the account the secret is in, which the condition holds the ARN of. */
    @Test
    void aDenyOnAnotherAccountsKeyRefusesMovingItsSecretToTheKeyByAlias() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "sm-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        String alias = "alias/sm-kms-" + UUID.randomUUID();
        String mine = key();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(mine)));
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                    owner.getSecretAccessKey(), Region.US_EAST_1, endpoint);
                SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(),
                        owner.getAccessKeyId(), owner.getSecretAccessKey(), Region.US_EAST_1, endpoint)) {
            String key = kms.createKey(r -> r.description("shared").policy("{\"Version\":\"2012-10-17\","
                    + "\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":["
                    + "\"arn:aws:iam::" + OWNER + ":root\",\"arn:aws:iam::000000000000:root\"]},"
                    + "\"Action\":\"kms:*\",\"Resource\":\"*\"}]}")).keyMetadata().arn();
            kms.createAlias(r -> r.aliasName(alias).targetKeyId(key));
            String shared = shared(secrets, key);
            asUser(deniedWhen("secretsmanager:UpdateSecret", equal("KmsKeyArn", key)), user -> assertRefused(
                    "secretsmanager:UpdateSecret", () -> user.updateSecret(r -> r.secretId(shared).kmsKeyId(alias))));
            asUser(deniedWhen("secretsmanager:UpdateSecret", equal("KmsKeyArn", mine)), user ->
                    user.updateSecret(r -> r.secretId(shared).kmsKeyId(alias)));
        }
    }

    /**
     * {@code secretsmanager:AddReplicaRegions} holds "the list of Regions in which to replicate the secret", and
     * {@code secretsmanager:ModifyRotationRules} "whether the rotation rules of the secret are to be modified".
     */
    @Test
    void aDenyOnAReplicaRegionOrOnModifyingTheRotationRulesRefusesTheRequest() throws Exception {
        String existing = secret(null);
        asUser(deniedWhen("secretsmanager:*", "{\"ForAnyValue:StringEquals\":{\"secretsmanager:AddReplicaRegions\":\""
                + REPLICA.id() + "\"}}"), user -> {
            assertRefused("secretsmanager:CreateSecret", () -> user.createSecret(r -> r.name("cmk-" + UUID.randomUUID())
                    .secretString("value").addReplicaRegions(to -> to.region("us-west-2"),
                            to -> to.region(REPLICA.id()))));
            assertRefused("secretsmanager:ReplicateSecretToRegions", () -> user.replicateSecretToRegions(
                    r -> r.secretId(existing).addReplicaRegions(to -> to.region(REPLICA.id()))));
            user.replicateSecretToRegions(r -> r.secretId(existing).addReplicaRegions(to -> to.region("us-west-2")));
        });
        asUser(deniedWhen("secretsmanager:*", "{\"Bool\":{\"secretsmanager:ModifyRotationRules\":\"true\"}}"), user -> {
            assertRefused("secretsmanager:RotateSecret", () -> user.rotateSecret(r -> r.secretId(existing)
                    .rotationRules(rules -> rules.automaticallyAfterDays(30L))));
            // One leaving the rules as they are reaches Secrets Manager, which refuses it for want of a function.
            assertEquals("InvalidRequestException", assertThrows(SecretsManagerException.class,
                    () -> user.rotateSecret(r -> r.secretId(existing))).awsErrorDetails().errorCode());
        });
    }

    /** A secret holding "value" under {@code key} that every account may read. */
    private static String shared(SecretsManagerClient owner, String key) {
        String secret = owner.createSecret(r -> r.name("shared-" + UUID.randomUUID()).kmsKeyId(key)
                .secretString("value")).arn();
        owner.putResourcePolicy(r -> r.secretId(secret).resourcePolicy("{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"secretsmanager:*\",\"Resource\":\"*\"}]}"));
        return secret;
    }

    /** A policy allowing every Secrets Manager and KMS action, and denying {@code action} on {@code resource}. */
    private static String denied(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\""
                + action + "\",\"Resource\":\"" + resource + "\"}]}";
    }

    /** A policy allowing every KMS action on {@code key} for the encryption context of {@code versions} alone. */
    private static String allowedForVersions(String key, String... versions) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"secretsmanager:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"StringEquals\":{\"kms:EncryptionContext:SecretVersionId\":[\""
                + String.join("\",\"", versions) + "\"]}}}]}";
    }

    /** A policy allowing every Secrets Manager and KMS action, and denying {@code action} under {@code condition}. */
    private static String deniedWhen(String action, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\""
                + action + "\",\"Resource\":\"*\",\"Condition\":" + condition + "}]}";
    }

    /** The condition that Secrets Manager's own key {@code key} is {@code value}. */
    private static String equal(String key, String value) {
        return "{\"StringEquals\":{\"secretsmanager:" + key + "\":\"" + value + "\"}}";
    }

    /** Refused {@code action} by the policy's Deny. */
    private static void assertRefused(String action, Runnable call) {
        SecretsManagerException refused = assertThrows(SecretsManagerException.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertTrue(refused.getMessage().contains(action) && refused.getMessage().contains("with an explicit deny"),
                refused.getMessage());
    }

    private static void assertDenied(Runnable call) {
        SecretsManagerException refused = assertThrows(SecretsManagerException.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertEquals("Access to KMS is not allowed", refused.awsErrorDetails().errorMessage());
    }

    private void asUser(String policy, Consumer<SecretsManagerClient> body) throws Exception {
        asUser(policy, Region.US_EAST_1, body);
    }

    private void asUser(String policy, Region region, Consumer<SecretsManagerClient> body) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "sm-kms-", "p", policy);
                SecretsManagerClient client = AwsTestClients.create(SecretsManagerClient.builder(), user.accessKeyId(),
                        user.secretAccessKey(), region, endpoint)) {
            body.accept(client);
        }
    }

    private <T> T asAdmin(Function<SecretsManagerClient, T> body) {
        try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            return body.apply(admin);
        }
    }

    private void kms(Consumer<KmsClient> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            body.accept(kms);
        }
    }

    private String key() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            return kms.createKey(r -> r.description("secret key")).keyMetadata().arn();
        }
    }

    /** A secret of the account holding "value", under {@code key}, or the AWS managed key for null. */
    private String secret(String key) {
        return asAdmin(admin -> admin.createSecret(r -> r.name("sm-kms-" + UUID.randomUUID()).kmsKeyId(key)
                .secretString("value")).arn());
    }
}
