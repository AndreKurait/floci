package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import software.amazon.awssdk.services.sts.model.Credentials;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AssumeRoleSourceIdentityChainingIntegrationTest {
    private static final String ALL = IamTestPolicies.allow("\"sts:*\"", "*");
    private static final String ORIGINAL = IamTestPolicies.equal("sts:SourceIdentity", "original");
    private static final String BOTH_KEYS =
            "{\"StringEquals\":{\"sts:SourceIdentity\":\"original\",\"aws:SourceIdentity\":\"original\"}}";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @Inject
    IamService iam;

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            // Scenario, the source identity asked for, and the status and code of the refusal.
            "direct, original, -, -", "absent, -, -, -", "trust-condition, original, -, -",
            "identity-condition, original, -, -", "downstream-deny, original, -, -",
            "trust-missing, original, 403, AccessDenied", "identity-missing, original, 403, AccessDenied",
            "required-missing, -, 403, AccessDenied", "invalid-value, bad value, 400, ValidationError"})
    void signedIssuancePreservesSourceIdentity(String scenario, String source, Integer status, String code) {
        StsClient user = account.userClient(StsClient.builder(), switch (scenario) {
            case "identity-missing" -> IamTestPolicies.allow("\"sts:AssumeRole\"", "*");
            case "identity-condition" -> IamTestPolicies.allowIf(ORIGINAL, "\"sts:*\"");
            default -> ALL;
        });
        Role role = account.role(switch (scenario) {
            case "trust-missing" -> trust("\"sts:AssumeRole\"");
            case "trust-condition", "required-missing" -> IamTestPolicies.trustIf(ORIGINAL, account.id(), "\"sts:*\"");
            default -> trust("\"sts:*\"");
        }, reads(switch (scenario) {
            case "absent" -> "{\"Null\":{\"aws:SourceIdentity\":\"true\"}}";
            case "downstream-deny" -> IamTestPolicies.equal("aws:SourceIdentity", "other");
            default -> IamTestPolicies.equal("aws:SourceIdentity", "original");
        }));
        if (status != null) {
            AwsSdkErrors.assertAwsError(code, status, () -> assume(user, role, source));
            return;
        }
        SsmClient session = account.client(SsmClient.builder(), issued(assume(user, role, source), source));
        if ("downstream-deny".equals(scenario)) {
            AwsSdkErrors.assertAwsError("AccessDeniedException", 400, session::describeParameters);
        } else {
            session.describeParameters();
        }
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "chain, -, -, -", "chain-same, original, -, -", "chain-both-keys, -, -, -",
            "chain-changed, changed, 400, ValidationError", "chain-trust-missing, -, 403, AccessDenied",
            "chain-identity-missing, -, 403, AccessDenied", "wrong-token, -, 403, InvalidClientTokenId"})
    void signedChainingPreservesSourceIdentity(String scenario, String asked, Integer status, String code) {
        Role first = account.role(trust("\"sts:*\""), "chain-identity-missing".equals(scenario)
                ? IamTestPolicies.allow("\"sts:AssumeRole\"", "*") : ALL);
        Role second = account.role(switch (scenario) {
            case "chain-trust-missing" -> trust("\"sts:AssumeRole\"");
            case "chain-both-keys" -> IamTestPolicies.trustIf(BOTH_KEYS, account.id(), "\"sts:*\"");
            default -> trust("\"sts:*\"");
        }, reads(IamTestPolicies.equal("aws:SourceIdentity", "original")));
        Credentials session = issued(
                assume(account.userClient(StsClient.builder(), ALL), first, "original"), "original");
        StsClient chained = account.client(StsClient.builder(), "wrong-token".equals(scenario)
                ? session.toBuilder().sessionToken("wrong").build() : session);
        if (status != null) {
            AwsSdkErrors.assertAwsError(code, status, () -> assume(chained, second, asked));
            return;
        }
        account.client(SsmClient.builder(), issued(assume(chained, second, asked), "original")).describeParameters();
    }

    private String trust(String actions) {
        return IamTestPolicies.trust(account.id(), actions);
    }

    private static String reads(String condition) {
        return IamTestPolicies.allowIf(condition, "\"ssm:DescribeParameters\"");
    }

    private static AssumeRoleResponse assume(StsClient caller, Role role, String source) {
        return caller.assumeRole(request -> request.roleArn(role.arn()).roleSessionName("source")
                .sourceIdentity(source));
    }

    /** The credentials in {@code response}, whose session has {@code source}. */
    private Credentials issued(AssumeRoleResponse response, String source) {
        assertEquals(source, response.sourceIdentity());
        Credentials credentials = response.credentials();
        assertEquals(source, iam.findSourceIdentity(credentials.accessKeyId(), credentials.sessionToken()));
        assertNull(iam.findSourceIdentity(credentials.accessKeyId(), "wrong"));
        return credentials;
    }
}
