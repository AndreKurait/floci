package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.RoleSecretReader.Failure;
import io.floci.aws.services.secretsmanager.RoleSecretReader.SecretReadException;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RoleSecretFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.OTHER_ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.REGION;
import static io.floci.aws.testing.RoleSecretFixture.principalStatement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** With IAM enforcement on, the policies of the role, the secret and its key decide a role's read of a secret. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RoleSecretReaderIntegrationTest {

    private static final String DMS = "dms.amazonaws.com";
    private static final String GET_SECRET_VALUE = "secretsmanager:GetSecretValue";
    private static final String CREDENTIALS = "{\"username\":\"svc\",\"password\":\"pw\"}";

    @Inject
    IamService iam;

    @Inject
    SecretsManagerService secretsManager;

    @Inject
    SsmService ssm;

    @Inject
    KmsService kms;

    @Inject
    RoleSecretReader reader;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private RoleSecretFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new RoleSecretFixture(cleanup, iam, secretsManager, ssm);
    }

    @Test
    void aSecretWhosePolicyDeniesTheRoleIsNotRead() {
        String secret = fixture.secret(ACCOUNT, CREDENTIALS);
        String role = fixture.role(DMS, statement("Allow", GET_SECRET_VALUE, secret));
        assertEquals("svc", read(role, secret));

        fixture.secretPolicy(ACCOUNT, secret, principalStatement("Deny", role, GET_SECRET_VALUE));

        assertDenied(role, secret);
    }

    @Test
    void aSecretOfAnotherAccountIsReadOnceItsPolicyAndItsKeysAllowTheRole() {
        String key = key(OTHER_ACCOUNT);
        String secret = fixture.secret(OTHER_ACCOUNT, CREDENTIALS, key);
        String role = fixture.role(DMS, statement("Allow", GET_SECRET_VALUE, secret),
                statement("Allow", "kms:Decrypt", key));
        assertDenied(role, secret);

        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", role, GET_SECRET_VALUE));
        assertDenied(role, secret);

        RequestScopes.runAs(OTHER_ACCOUNT, REGION, () -> kms.putKeyPolicy(key,
                policyOf(principalStatement("Allow", role, "kms:Decrypt")), REGION));
        assertEquals("svc", read(role, secret));
        assertEquals(secret, requireReadable(role, secret));
    }

    /** "You can't use the AWS managed key (aws/secretsmanager) for cross-account access." */
    @Test
    void aSecretOfAnotherAccountOnTheAwsManagedKeyIsNotRead() {
        String secret = fixture.secret(OTHER_ACCOUNT, CREDENTIALS);
        String role = fixture.role(DMS, statement("Allow", GET_SECRET_VALUE, secret),
                statement("Allow", "kms:Decrypt", "*"));
        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", role, GET_SECRET_VALUE));

        assertDenied(role, secret);
    }

    /** The check alone refuses what the read does, for a caller that reads the value through another service. */
    @Test
    void theSecretsKeyIsCheckedWithAndWithoutReadingTheValue() {
        String key = key(ACCOUNT);
        String secret = fixture.secret(ACCOUNT, CREDENTIALS, key);
        assertDenied(fixture.role(DMS, statement("Allow", GET_SECRET_VALUE, secret)), secret);
        assertDenied(fixture.role(DMS, statement("Allow", "kms:Decrypt", key)), secret);
        String role = fixture.role(DMS, statement("Allow", GET_SECRET_VALUE, secret),
                statement("Allow", "kms:Decrypt", key));
        String name = secret.substring(secret.lastIndexOf(':') + 1, secret.lastIndexOf('-'));
        assertEquals("svc", read(role, name));
        assertEquals(secret, requireReadable(role, name));

        RequestScopes.runAs(ACCOUNT, REGION, () -> kms.disableKey(key, REGION));
        assertEquals(Failure.UNREADABLE,
                assertThrows(SecretReadException.class, () -> read(role, secret)).failure());
        assertEquals("DecryptionFailure",
                assertThrows(AwsException.class, () -> requireReadable(role, secret)).getErrorCode());
    }

    private String key(String account) {
        return RequestScopes.callAs(account, REGION,
                () -> kms.createKey("role secret", REGION).getArn());
    }

    private String requireReadable(String role, String secret) {
        return reader.requireReadable(new ServiceRole(role, ACCOUNT, DMS, null), secret, null, null, REGION);
    }

    private String read(String role, String secret) {
        return reader.read(new ServiceRole(role, ACCOUNT, DMS, null), secret, REGION).credentials().username();
    }

    private void assertDenied(String role, String secret) {
        assertEquals(Failure.ACCESS_DENIED,
                assertThrows(SecretReadException.class, () -> read(role, secret)).failure());
        assertEquals("AccessDeniedException",
                assertThrows(AwsException.class, () -> requireReadable(role, secret)).getErrorCode());
    }
}
