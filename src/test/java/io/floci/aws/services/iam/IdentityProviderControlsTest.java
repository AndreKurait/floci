package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The claims a trust policy has to compare of a provider many organizations share, as the IAM User Guide's page on
 * identity-provider controls lists them and AWS's evaluation suite records the refusal for Amazon Cognito.
 */
class IdentityProviderControlsTest {

    private static final String COGNITO = "cognito-identity.amazonaws.com";
    private static final String GITHUB = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com";
    private static final String ASSUME = "\"sts:AssumeRoleWithWebIdentity\"";
    private static final String GUESTS = "\"ForAnyValue:StringLike\":{\"" + COGNITO + ":amr\":\"unauthenticated\"}";
    private static final String COGNITO_REFUSAL = "Trust policy with trusted principal " + COGNITO
            + " must evaluate, using StringEquals, StringLike or StringEqualsIgnoreCase, " + COGNITO
            + ":aud which is not scoped to all.";

    @ParameterizedTest
    @ValueSource(strings = {GUESTS, "\"StringLike\":{\"" + COGNITO + ":aud\":\"*\"}",
            "\"StringLike\":{\"" + COGNITO + ":aud\":[\"*\",\"**\"]}",
            "\"StringNotEquals\":{\"" + COGNITO + ":aud\":\"us-east-1:one\"}",
            "\"Null\":{\"" + COGNITO + ":aud\":\"false\"}",
            "\"StringEquals\":{\"" + COGNITO + ":sub\":\"us-east-1:one\"}"})
    void aPoolsUsersAreOnlyTrustedByThePool(String condition) {
        assertRefused(COGNITO_REFUSAL, trust(COGNITO, ASSUME, condition));
    }

    @Test
    void aTrustPolicyWithoutAConditionIsRefusedForEachStatementOfItsOwn() {
        String open = trust(COGNITO, ASSUME, null);
        assertRefused(COGNITO_REFUSAL, open);
        String scoped = trust(COGNITO, ASSUME, "\"StringEquals\":{\"" + COGNITO + ":aud\":\"us-east-1:one\"}");
        assertTaken(scoped);
        assertRefused(COGNITO_REFUSAL, scoped.replace("]}", "," + open.substring(open.indexOf('[') + 1)));
    }

    /** So are a qualified operator, one with IfExists, and * beside another value: no source tells AWS's answer. */
    @ParameterizedTest
    @ValueSource(strings = {
            "\"StringEquals\":{\"" + COGNITO + ":aud\":\"us-east-1:one\"}," + GUESTS,
            "\"StringEquals\":{\"Cognito-Identity.amazonaws.com:AUD\":[\"us-east-1:one\",\"us-east-1:two\"]}",
            "\"StringEqualsIgnoreCase\":{\"" + COGNITO + ":aud\":\"us-east-1:one\"}",
            "\"StringLike\":{\"" + COGNITO + ":aud\":\"us-east-1:*\"}",
            "\"StringLike\":{\"" + COGNITO + ":aud\":[\"us-east-1:one\",\"*\"]}",
            "\"ForAnyValue:StringEquals\":{\"" + COGNITO + ":aud\":\"us-east-1:one\"}",
            "\"StringEqualsIfExists\":{\"" + COGNITO + ":aud\":\"us-east-1:one\"}"})
    void aPoolNamedByItsAudienceIsTrusted(String condition) {
        assertTaken(trust(COGNITO, ASSUME, condition));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "token.actions.githubusercontent.com | token.actions.githubusercontent.com:job_workflow_ref",
            "token.actions.githubusercontent.com | token.actions.githubusercontent.com:sub",
            "gitlab.com                          | gitlab.com:sub",
            "app.terraform.io                    | app.terraform.io:sub",
            "api.pulumi.com/oidc                 | api.pulumi.com/oidc:aud",
            "oidc.vercel.com                     | oidc.vercel.com:aud",
            "cognito-identity.cn-north-1.amazonaws.com.cn | cognito-identity.cn-north-1.amazonaws.com.cn:aud",
            "sts.windows.net/33e01921-4d64-4f8c-a055-5bdaffd5e33d | sts:RoleSessionName"})
    void anAccountsProviderIsReadByItsArn(String provider, String key) {
        String principal = "arn:aws:iam::123456789012:oidc-provider/" + provider;
        assertTaken(trust(principal, ASSUME, "\"StringLike\":{\"" + key + "\":\"acme*\"}"));
        assertThrows(AwsException.class, () -> IamPolicyDocuments.checkTrustPolicy(trust(principal, ASSUME, null)));
    }

    @Test
    void anyOfTheKeysAProviderIsListedWithIsEnough() {
        String audienceAlone = "\"StringEquals\":{\"token.actions.githubusercontent.com:aud\":\"sts.amazonaws.com\"}";
        assertRefused("Trust policy with trusted principal " + GITHUB + " must evaluate, using StringEquals, "
                + "StringLike or StringEqualsIgnoreCase, token.actions.githubusercontent.com:sub or "
                + "token.actions.githubusercontent.com:job_workflow_ref which is not scoped to all.",
                trust(GITHUB, ASSUME, audienceAlone));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"Action\":\"sts:*\"", "\"Action\":[\"sts:TagSession\",\"STS:assumerolewithwebidentity\"]",
            "\"Action\":\"*\"", "\"NotAction\":\"sts:TagSession\""})
    void everyStatementLettingThePrincipalAssumeTheRoleIsHeldToIt(String action) {
        assertRefused(COGNITO_REFUSAL, trust(COGNITO, ASSUME, null).replace("\"Action\":" + ASSUME, action));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Federated\":\"arn:aws:iam::123456789012:oidc-provider/idp.example.com\"}",
            "{\"Federated\":\"arn:aws:iam::123456789012:saml-provider/gitlab.com\"}",
            "{\"Federated\":\"accounts.google.com\"}",
            "{\"AWS\":\"123456789012\"}", "\"*\""})
    void aPrincipalNobodySharesNeedsNoClaim(String principal) {
        assertTaken(trust(COGNITO, ASSUME, null).replace("{\"Federated\":\"" + COGNITO + "\"}", principal));
    }

    @Test
    void aStatementThatLetsNobodyAssumeTheRoleNeedsNoClaim() {
        String open = trust(COGNITO, ASSUME, null);
        assertTaken(open.replace("Allow", "Deny"));
        assertTaken(open.replace(ASSUME, "\"sts:TagSession\""));
        assertTaken(open.replace("\"Action\"", "\"NotAction\""));
    }

    @Test
    void aSharedProviderIsRefusedBesideOneThatIsNot() {
        String both = trust(COGNITO, ASSUME, "\"StringEquals\":{\"idp.example.com:sub\":\"app\"}")
                .replace("\"" + COGNITO + "\"}", "[\"arn:aws:iam::123456789012:oidc-provider/idp.example.com\",\""
                        + COGNITO + "\"]}");
        assertRefused(COGNITO_REFUSAL, both);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"identityProviderControls\":[{\"provider\":\"gitlab.com\"}]}",
            "{\"identityProviderControls\":[{\"keys\":[\"gitlab.com:sub\"]}]}",
            "{\"identityProviderControls\":[{\"provider\":\"gitlab.com\",\"keys\":[\"\"]}]}"})
    void aTableWithoutAProviderAndItsKeysIsRefused(String table) {
        JsonNode file = JacksonConfig.jsonMapper().readTree(table);
        assertThrows(IllegalStateException.class, () -> IdentityProviderControls.keys(file));
    }

    @Test
    void theTableGivesEachProviderItsKeys() {
        JsonNode file = JacksonConfig.jsonMapper().readTree("{\"identityProviderControls\":[{\"provider\":"
                + "\"GitLab.com\",\"keys\":[\"gitlab.com:sub\",\"gitlab.com:ref\"]}]}");
        assertEquals(List.of("gitlab.com:sub", "gitlab.com:ref"),
                IdentityProviderControls.keys(file).get("gitlab.com"));
    }

    /** A trust policy of one statement for a federated {@code principal}, with {@code condition} unless it is null. */
    private static String trust(String principal, String action, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\""
                + principal + "\"},\"Action\":" + action
                + (condition == null ? "" : ",\"Condition\":{" + condition + "}") + "}]}";
    }

    private static void assertTaken(String trust) {
        assertDoesNotThrow(() -> IamPolicyDocuments.checkTrustPolicy(trust), trust);
    }

    private static void assertRefused(String message, String trust) {
        AwsException refused = assertThrows(AwsException.class,
                () -> IamPolicyDocuments.checkTrustPolicy(trust), trust);
        assertEquals("MalformedPolicyDocument", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }
}
