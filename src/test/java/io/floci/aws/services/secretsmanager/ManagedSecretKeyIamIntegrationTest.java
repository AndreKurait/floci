package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** A service storing a secret it owns for a caller checks the caller for the secret's key, as Secrets Manager does. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ManagedSecretKeyIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String OWNER = "events";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    SecretKeyAuthorizer keys;

    @Inject
    SecretsManagerService secrets;

    @Inject
    KmsService kms;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String key;
    private Caller allowed;

    @BeforeEach
    void setUp() {
        key = kms.createKey("managed secret", REGION).getArn();
        allowed = user(statement("Allow", "kms:*", "*"));
    }

    @Test
    void creatingASecretNeedsItsKey() {
        String name = uniqueName("managed-");
        for (String action : List.of("kms:GenerateDataKey", "kms:Decrypt")) {
            Caller denied = user(statement("Allow", "kms:*", "*") + "," + statement("Deny", action, key));
            assertRefused(action, () -> create(denied, name, key));
        }
        assertRefused("kms:", () -> create(user(statement("Allow", "secretsmanager:*", "*")), name, key));
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> secrets.describeSecret(name, REGION)).getErrorCode());

        assertEquals("first", value(create(allowed, name, key).getArn()));
    }

    @Test
    void rotatingASecretNeedsItsKeyBeforeTheCredentialsChange() {
        String secret = create(allowed, uniqueName("managed-"), key).getArn();
        Caller denied = user(statement("Allow", "kms:*", "*") + "," + statement("Deny", "kms:GenerateDataKey", key));

        assertRefused("kms:GenerateDataKey", () -> keys.rotateManagedSecretAfter(denied, secret, OWNER, REGION,
                () -> fail("the credentials changed"), () -> { }));
        assertEquals("first", value(secret));

        keys.rotateManagedSecretAfter(allowed, secret, OWNER, REGION, () -> "second", () -> { });
        assertEquals("second", value(secret));
    }

    @Test
    void movingASecretToAnotherKeyNeedsThatKeyBeforeItsOwnerIsStored() {
        String secret = create(allowed, uniqueName("managed-"), key).getArn();
        String next = kms.createKey("next", REGION).getArn();

        for (String action : List.of("kms:GenerateDataKey", "kms:Decrypt")) {
            Caller denied = user(statement("Allow", "kms:*", "*") + "," + statement("Deny", action, next));
            assertRefused(action, () -> keys.updateManagedSecretKey(denied, secret, next, REGION,
                    () -> fail("the owner was stored")));
        }
        assertThrows(IllegalArgumentException.class, () -> keys.updateManagedSecretKey(allowed, secret, null, REGION,
                () -> fail("the owner was stored")));
        assertEquals(key, secrets.describeSecret(secret, REGION).getKmsKeyId());

        keys.updateManagedSecretKey(allowed, secret, next, REGION, () -> { });
        assertEquals(next, secrets.describeSecret(secret, REGION).getKmsKeyId());
    }

    @Test
    void theKeysOwnPolicyRefusesACallerItsPoliciesAllow() {
        String secret = create(allowed, uniqueName("managed-"), key).getArn();
        kms.putKeyPolicy(key, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                  {"Effect":"Deny","Principal":"*","Action":"kms:GenerateDataKey","Resource":"*"}]}"""
                .formatted(ACCOUNT), REGION);

        assertRefused("kms:GenerateDataKey", () -> create(allowed, uniqueName("managed-"), key));
        assertRefused("kms:GenerateDataKey", () -> keys.rotateManagedSecretAfter(allowed, secret, OWNER, REGION,
                () -> fail("the credentials changed"), () -> { }));
        assertEquals("first", value(secret));
    }

    @Test
    void aDisabledKeyRefusesARotationBeforeTheCredentialsChange() {
        String secret = create(allowed, uniqueName("managed-"), key).getArn();
        kms.disableKey(key, REGION);

        AwsException refused = assertThrows(AwsException.class, () -> keys.rotateManagedSecretAfter(allowed, secret,
                OWNER, REGION, () -> fail("the credentials changed"), () -> { }));

        assertEquals("EncryptionFailure", refused.getErrorCode());
        kms.enableKey(key, REGION);
        assertEquals("first", value(secret));
    }

    @Test
    void aRotationStoresItsVersionUnderTheKeyCheckedWhateverTheAliasNamesByThen() {
        String alias = "alias/" + uniqueName("managed-");
        kms.createAlias(alias, key, REGION);
        cleanup.register(() -> kms.deleteAlias(alias, REGION));
        String secret = create(allowed, uniqueName("managed-"), alias).getArn();
        String next = kms.createKey("next", REGION).getArn();

        keys.rotateManagedSecretAfter(allowed, secret, OWNER, REGION, () -> {
            kms.updateAlias(alias, next, REGION);
            return "second";
        }, () -> { });

        assertEquals("second", value(secret));
        assertEquals(key, secrets.getSecretValue(secret, null, null, REGION).getKmsKey());
    }

    private Secret create(Caller caller, String name, String key) {
        Secret secret = keys.createManagedSecret(caller, name, "first", key, List.of(), OWNER, REGION);
        cleanup.register(() -> secrets.deleteSecret(secret.getArn(), null, true, REGION));
        return secret;
    }

    private String value(String secret) {
        return secrets.getSecretValue(secret, null, null, REGION).getSecretString();
    }

    private static void assertRefused(String action, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(action), refused.getMessage());
    }

    private Caller user(String statements) {
        String name = uniqueName("managed-");
        String authorization = auth(ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policyOf(statements));
        return Caller.signer(auth(accessKeyId, OWNER));
    }
}
