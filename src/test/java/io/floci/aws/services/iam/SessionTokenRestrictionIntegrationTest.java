package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testing.VirtualMfaFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SessionTokenRestrictionIntegrationTest {
    private static final String ALL = IamTestPolicies.allow("\"*\"", "*");

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final IamClient admin = account.client(IamClient.builder());
    private final AccessKey user = account.user(ALL);
    private final StsClient issuer = account.client(StsClient.builder(), user);

    @ParameterizedTest
    @CsvSource({"false,read", "false,write", "false,sts", "true,read", "true,write", "true,sts"})
    void sessionTokenRestrictsIamAndStsButAllowsOtherServices(boolean mfa, String operation) {
        Credentials session = mfa ? mfaSession() : issuer.getSessionToken().credentials();
        IamClient iam = account.client(IamClient.builder(), session);
        StsClient sts = account.client(StsClient.builder(), session);
        switch (operation) {
            case "read" -> {
                if (mfa) {
                    assertEquals(user.userName(), read(iam));
                    String denied = IamTestPolicies.deny(IamTestPolicies.allow("\"iam:GetUser\"", "*"));
                    account.setPolicy(user, IamTestPolicies.both(ALL, denied));
                }
                assertDenied(() -> read(iam));
            }
            case "write" -> {
                if (mfa) {
                    assertEquals("child", iam.createUser(request -> request.userName("child")).user().userName());
                } else {
                    assertDenied(() -> iam.createUser(request -> request.userName("child")));
                    AwsSdkErrors.assertAwsError("NoSuchEntity", 404,
                            () -> admin.getUser(request -> request.userName("child")));
                }
            }
            default -> assertDenied(() -> sts.getAccessKeyInfo(request -> request.accessKeyId(user.accessKeyId())));
        }
        assertEquals(account.id(), sts.getCallerIdentity().account());
        account.client(SsmClient.builder(), session).describeParameters();
        assertDenied(sts::getSessionToken);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sessionTokenMayAssumeRoleAndRoleCredentialsDoNotInheritItsApiRestrictions(boolean temporary) {
        Role role = account.role(IamTestPolicies.trust(
                admin.getUser(request -> request.userName(user.userName())).user().arn(), "\"sts:AssumeRole\""), ALL);
        StsClient caller = temporary
                ? account.client(StsClient.builder(), issuer.getSessionToken().credentials()) : issuer;
        Credentials assumed = caller.assumeRole(request -> request.roleArn(role.arn())
                .roleSessionName("session-restriction")).credentials();
        assertEquals(user.userName(), read(account.client(IamClient.builder(), assumed)));
        StsClient sts = account.client(StsClient.builder(), assumed);
        assertEquals(account.id(),
                sts.getAccessKeyInfo(request -> request.accessKeyId(user.accessKeyId())).account());
        assertTrue(sts.getCallerIdentity().arn().endsWith("/" + role.roleName() + "/session-restriction"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrong"})
    void invalidTokensPrecedeSessionTypeRestriction(String token) {
        Credentials issued = issuer.getSessionToken().credentials();
        IamClient iam = account.client(IamClient.builder(), "missing".equals(token)
                ? AwsBasicCredentials.create(issued.accessKeyId(), issued.secretAccessKey())
                : AwsSessionCredentials.create(issued.accessKeyId(), issued.secretAccessKey(), "invalid-token"));
        AwsSdkErrors.assertAwsError("InvalidClientTokenId", 403, () -> read(iam));
    }

    private Credentials mfaSession() {
        VirtualMfaFixtures.Device device = VirtualMfaFixtures.create(admin);
        VirtualMfaFixtures.enable(admin, device, user.userName());
        return issuer.getSessionToken(request -> request.serialNumber(device.serialNumber())
                .tokenCode(VirtualMfaFixtures.nextCode(device.seed()))).credentials();
    }

    private String read(IamClient caller) {
        return caller.getUser(request -> request.userName(user.userName())).user().userName();
    }

    private static void assertDenied(Executable call) {
        AwsSdkErrors.assertAwsError("AccessDenied", 403, call);
    }
}
