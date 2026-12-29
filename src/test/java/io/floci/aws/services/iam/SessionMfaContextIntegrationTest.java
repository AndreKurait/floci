package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testing.VirtualMfaFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a session and a request that asks for one have in the condition keys on multi-factor authentication. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SessionMfaContextIntegrationTest {
    private static final String READ = "\"ssm:DescribeParameters\"";
    private static final String READS = IamTestPolicies.allow(READ, "*");
    private static final String ASSUME = "\"sts:AssumeRole\"";
    private static final String ASSUMES = IamTestPolicies.allow(ASSUME, "*");
    private static final String PRESENT = "{\"Bool\":{\"aws:MultiFactorAuthPresent\":\"true\"}}";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount foreign = new TestAccount();
    private final IamClient admin = account.client(IamClient.builder());

    @Inject
    MutableClock clock;

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    @ParameterizedTest
    @CsvSource({
            // The caller's credentials, the statement's effect, its condition, and whether the request is allowed.
            "session, Allow, Bool, MultiFactorAuthPresent, false, true",
            "key, Allow, Bool, MultiFactorAuthPresent, false, false",
            "session, Deny, Bool, MultiFactorAuthPresent, false, false",
            "key, Deny, Bool, MultiFactorAuthPresent, false, true",
            "session, Allow, Null, MultiFactorAuthPresent, true, false",
            "key, Allow, Null, MultiFactorAuthPresent, true, true",
            "session, Deny, BoolIfExists, MultiFactorAuthPresent, false, false",
            "key, Deny, BoolIfExists, MultiFactorAuthPresent, false, false",
            "session, Allow, Bool, MultiFactorAuthPresent, true, false",
            "session, Allow, Null, MultiFactorAuthAge, true, true",
            "key, Allow, Null, MultiFactorAuthAge, true, true",
            "session, Allow, NumericLessThan, MultiFactorAuthAge, 3600, false",
            "mfa-session, Allow, Bool, MultiFactorAuthPresent, true, true",
            "mfa-session, Allow, Bool, MultiFactorAuthPresent, false, false",
            "mfa-session, Deny, Bool, MultiFactorAuthPresent, true, false",
            "mfa-session, Deny, Bool, MultiFactorAuthPresent, false, true",
            "mfa-session, Allow, NumericLessThan, MultiFactorAuthAge, 3600, true",
            "mfa-session, Allow, NumericGreaterThan, MultiFactorAuthAge, 3600, false",
            "mfa-session, Deny, NumericLessThan, MultiFactorAuthAge, 3600, false",
            "mfa-session, Deny, NumericGreaterThan, MultiFactorAuthAge, 3600, true",
            "mfa-session, Allow, Null, MultiFactorAuthAge, false, true",
            "mfa-session, Allow, Null, MultiFactorAuthAge, true, false"})
    void theSessionsMfaDecidesOnItsRequests(String credentials, String effect, String operator, String key,
                                            String value, boolean allowed) {
        String conditional = IamTestPolicies.allowIf(
                "{\"" + operator + "\":{\"aws:" + key + "\":\"" + value + "\"}}", READ);
        AccessKey user = account.user("Deny".equals(effect)
                ? IamTestPolicies.both(READS, IamTestPolicies.deny(conditional)) : conditional);
        StsClient sts = account.client(StsClient.builder(), user);
        SsmClient ssm = switch (credentials) {
            case "key" -> account.client(SsmClient.builder(), user);
            case "session" -> account.client(SsmClient.builder(), sts.getSessionToken().credentials());
            default -> {
                VirtualMfaFixtures.Device device = deviceOf(user);
                yield account.client(SsmClient.builder(), sts.getSessionToken(request -> request
                        .serialNumber(device.serialNumber())
                        .tokenCode(VirtualMfaFixtures.nextCode(device.seed()))).credentials());
            }
        };
        if (allowed) {
            ssm.describeParameters();
        } else {
            AwsSdkErrors.assertAwsError("AccessDeniedException", 400, ssm::describeParameters);
        }
    }

    @ParameterizedTest
    @CsvSource({"trust, true", "identity, true", "age, true", "foreign, true", "omitted-open, true",
            "omitted-required, false", "identity-deny, false", "trust-deny, false"})
    void suppliedMfaAuthenticatesTheAssumeRequestOnly(String scenario, boolean allowed) {
        AccessKey user = account.user(switch (scenario) {
            case "identity" -> IamTestPolicies.allowIf(PRESENT, ASSUME);
            case "identity-deny" -> IamTestPolicies.both(ASSUMES,
                    IamTestPolicies.deny(IamTestPolicies.allowIf(PRESENT, ASSUME)));
            default -> ASSUMES;
        });
        String trust = IamTestPolicies.trust(account.id(), ASSUME);
        String trustWithMfa = IamTestPolicies.trustIf(PRESENT, account.id(), ASSUME);
        Role role = ("foreign".equals(scenario) ? foreign : account).role(switch (scenario) {
            case "trust", "foreign", "omitted-required" -> trustWithMfa;
            case "age" -> IamTestPolicies.trustIf(
                    "{\"NumericEquals\":{\"aws:MultiFactorAuthAge\":\"0\"}}", account.id(), ASSUME);
            case "trust-deny" -> IamTestPolicies.both(trust, IamTestPolicies.deny(trustWithMfa));
            default -> trust;
        }, IamTestPolicies.allowIf(
                "{\"Null\":{\"aws:MultiFactorAuthPresent\":\"true\",\"aws:MultiFactorAuthAge\":\"true\"}}", READ));
        VirtualMfaFixtures.Device device = deviceOf(user);
        AssumeRoleRequest.Builder request = AssumeRoleRequest.builder().roleArn(role.arn()).roleSessionName("mfa");
        if (!scenario.startsWith("omitted")) {
            request.serialNumber(device.serialNumber()).tokenCode(VirtualMfaFixtures.nextCode(device.seed()));
        }
        StsClient sts = account.client(StsClient.builder(), user);
        // IAM notes the authentication by the clock of these tests, and STS counts its age by the system's.
        clock.advance(Duration.between(clock.instant(), Instant.now()));
        if (allowed) {
            account.client(SsmClient.builder(), sts.assumeRole(request.build()).credentials()).describeParameters();
        } else {
            AwsSdkErrors.assertAwsError("AccessDenied", 403, () -> sts.assumeRole(request.build()));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "GetSessionToken, wrong-code", "GetSessionToken, wrong-owner", "GetSessionToken, unassigned",
            "GetSessionToken, missing-code", "GetSessionToken, missing-serial", "GetSessionToken, missing-device",
            "GetSessionToken, malformed-code", "GetSessionToken, malformed-serial",
            "AssumeRole, wrong-code", "AssumeRole, wrong-owner", "AssumeRole, unassigned", "AssumeRole, revoked",
            "AssumeRole, missing-code", "AssumeRole, missing-serial", "AssumeRole, missing-device",
            "AssumeRole, malformed-code", "AssumeRole, malformed-serial"})
    void unverifiedMfaCannotMintCredentials(String operation, String scenario) {
        AccessKey user = account.user(ASSUMES);
        VirtualMfaFixtures.Device device = switch (scenario) {
            case "unassigned" -> VirtualMfaFixtures.create(admin);
            case "wrong-owner" -> deviceOf(account.user(ASSUMES));
            default -> deviceOf(user);
        };
        if ("revoked".equals(scenario)) {
            admin.deactivateMFADevice(request -> request.userName(user.userName())
                    .serialNumber(device.serialNumber()));
        }
        String serial = switch (scenario) {
            case "missing-serial" -> null;
            case "malformed-serial" -> "!";
            case "missing-device" -> device.serialNumber() + "-missing";
            default -> device.serialNumber();
        };
        String code = switch (scenario) {
            case "missing-code" -> null;
            case "malformed-code" -> "not-a-code";
            case "wrong-code" -> VirtualMfaFixtures.codeTheDeviceCannotProduce(device.seed(), 10);
            default -> VirtualMfaFixtures.nextCode(device.seed());
        };
        StsClient sts = account.client(StsClient.builder(), user);
        Executable call = "GetSessionToken".equals(operation)
                ? () -> sts.getSessionToken(request -> request.serialNumber(serial).tokenCode(code))
                : () -> sts.assumeRole(request -> request.roleArn(account.role(
                        IamTestPolicies.trust(account.id(), ASSUME), READS).arn()).roleSessionName("mfa")
                        .serialNumber(serial).tokenCode(code));
        if (scenario.startsWith("malformed")) {
            AwsServiceException refused = AwsSdkErrors.assertAwsError("ValidationError", 400, call);
            assertTrue(refused.awsErrorDetails().errorMessage().startsWith("2 validation errors detected:"));
        } else {
            AwsSdkErrors.assertAwsError("AccessDenied", 403, call);
        }
    }

    private VirtualMfaFixtures.Device deviceOf(AccessKey user) {
        VirtualMfaFixtures.Device device = VirtualMfaFixtures.create(admin);
        VirtualMfaFixtures.enable(admin, device, user.userName());
        return device;
    }
}
