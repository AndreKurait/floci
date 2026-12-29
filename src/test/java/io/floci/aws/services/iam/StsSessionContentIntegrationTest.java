package io.floci.aws.services.iam;

import io.floci.aws.services.ssooidc.SsoOidcService;
import io.floci.aws.services.ssooidc.model.TokenSession;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/**
 * What a request has its new session carry, a session policy and the contexts it provides, and which refusal comes
 * first when it cannot, as AWS's evaluation suite records them in wire/sts and behavioral/sts.
 */
@QuarkusTest
class StsSessionContentIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CODE = "ErrorResponse.Error.Code";
    private static final String MESSAGE = "ErrorResponse.Error.Message";
    private static final String ENDS_EARLY = "{\"Version\": \"2012-10-17\", \"Statement\": [";
    private static final String ABSENT_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/absent";
    private static final String MALFORMED = "MalformedPolicyDocument";
    private static final String IDENTITY_CENTER = "arn:aws:iam::aws:contextProvider/IdentityCenter";
    private static final String APPLICATION =
            "arn:aws:sso::" + ACCOUNT + ":application/ssoins-7223b02a5d9f7c8e/apl-1111111111111111";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    SsoOidcService tokens;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aPolicyIsReadOnceTheCallerMayAssumeTheRole() {
        assumeRole(role(), "Policy", ENDS_EARLY).statusCode(400).body(CODE, equalTo(MALFORMED))
                .body(MESSAGE, startsWith("Unexpected IOException: Unexpected end-of-input"));
        assumeRole(ABSENT_ROLE, "Policy", ENDS_EARLY).statusCode(403).body(CODE, equalTo("AccessDenied"));
    }

    @Test
    void aFederatedRolesPolicyIsReadBeforeTheIdentity() {
        sts("AssumeRoleWithSAML", "RoleArn", ABSENT_ROLE,
                "PrincipalArn", "arn:aws:iam::" + ACCOUNT + ":saml-provider/absent",
                "SAMLAssertion", "bm90LWEtcmVhbC1zYW1sLWFzc2VydGlvbg==", "Policy", ENDS_EARLY)
                .statusCode(400).body(CODE, equalTo(MALFORMED));
        sts("AssumeRoleWithWebIdentity", "RoleArn", ABSENT_ROLE, "RoleSessionName", "session",
                "WebIdentityToken", "not-a-real-jwt-token-value", "Policy", ENDS_EARLY)
                .statusCode(400).body(CODE, equalTo(MALFORMED));
    }

    @Test
    void aFederatedUsersPolicyIsRead() {
        sts("GetFederationToken", "Name", "user", "Policy", ENDS_EARLY).statusCode(400)
                .body(CODE, equalTo(MALFORMED)).body(MESSAGE, equalTo("Syntax errors in policy."));
    }

    /** A policy that is none is refused as such, and a token size out of range before it, not as too large a token. */
    @Test
    void thePolicyIsReadBeforeTheTokensSize() {
        String role = role();
        assumeRole(role, "Policy", "{}", "MinimumSessionTokenSize", "4096").statusCode(400)
                .body(CODE, equalTo(MALFORMED)).body(MESSAGE, equalTo("Syntax error at position (-1,-1)"));
        assumeRole(role, "Policy", "{}", "MinimumSessionTokenSize", "4097").statusCode(400)
                .body(CODE, equalTo("ValidationError"));
        assumeRole(ABSENT_ROLE, "MinimumSessionTokenSize", "4096", "Tags.member.1.Key", "team",
                "Tags.member.1.Value", "payments").statusCode(403).body(CODE, equalTo("AccessDenied"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:iam::aws:ccc", "arn:aws:iam::aws:contextProvider/Other",
            "arn:aws:iam::" + ACCOUNT + ":contextProvider/IdentityCenter"})
    void aContextOfAnotherProviderIsRefused(String provider) {
        assumeRole(role(), context(provider, context())).statusCode(400)
                .body(CODE, equalTo("ValidationError")).body(MESSAGE, equalTo("Invalid ProviderArn."));
    }

    @Test
    void aContextThatWasNotIssuedIsRefused() {
        String role = role();
        assumeRole(role, context(IDENTITY_CENTER, "c2ltMnJlYWwtY29udGV4dA")).statusCode(400)
                .body(CODE, equalTo("InvalidContextAssertion")).body(MESSAGE, equalTo("Invalid context assertion."));
        assumeRole(role, "ProvidedContexts.member.1.ProviderArn", IDENTITY_CENTER,
                "ProvidedContexts.member.1.ContextAssertion", context(),
                "ProvidedContexts.member.2.ProviderArn", IDENTITY_CENTER,
                "ProvidedContexts.member.2.ContextAssertion", "c2ltMnJlYWwtY29udGV4dA").statusCode(400)
                .body(CODE, equalTo("InvalidContextAssertion"));
        assumeRole(ABSENT_ROLE, context(IDENTITY_CENTER, "c2ltMnJlYWwtY29udGV4dA")).statusCode(403)
                .body(CODE, equalTo("AccessDenied"));
    }

    @Test
    void aContextIdentityCenterIssuedIsTaken() {
        assumeRole(role(), context(IDENTITY_CENTER, context())).statusCode(200);
    }

    /** The signed bytes of the message, in either Base64 alphabet, are what AWS answers one it did not issue with. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "sim2real-probe-corrupted-authorization-message | [-78, 41, -74, -83, -26, -91, -6, -102, -24, 109, -17, "
                    + "-100, -94, -70, -18, -90, -41, -99, -7, -85, -83, -122, -118, -30, -51, -85, 98, -94, 127, "
                    + "-90, 122, -53, 26, -127]",
            "-_-_ | [-5, -1, -65]", "+/+/ | [-5, -1, -65]", "AAAA= | [0, 0, 0]", "AAAAA | [0, 0, 0]", "! | []"})
    void anAuthorizationMessageThatWasNotIssuedIsRefused(String message, String bytes) {
        sts("DecodeAuthorizationMessage", "EncodedMessage", message).statusCode(400)
                .body(CODE, equalTo("InvalidAuthorizationMessageException"))
                .body(MESSAGE, equalTo("Message is not valid: " + bytes));
    }

    private String context() {
        TokenSession session = tokens.issueIamToken(APPLICATION, List.of("openid"), false);
        return tokens.issueIdentityContext(session);
    }

    private static String[] context(String provider, String assertion) {
        return new String[]{"ProvidedContexts.member.1.ProviderArn", provider,
                "ProvidedContexts.member.1.ContextAssertion", assertion};
    }

    private String role() {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", uniqueName("content-"),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT);
    }

    private ValidatableResponse assumeRole(String roleArn, String... more) {
        List<String> params = new ArrayList<>(List.of("RoleArn", roleArn, "RoleSessionName", "session"));
        params.addAll(Arrays.asList(more));
        return sts("AssumeRole", params.toArray(String[]::new));
    }

    private ValidatableResponse sts(String action, String... params) {
        return EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "sts"), action, params);
    }
}
