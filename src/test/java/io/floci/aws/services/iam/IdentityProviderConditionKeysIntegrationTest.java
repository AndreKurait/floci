package io.floci.aws.services.iam;

import io.floci.aws.core.common.Digests;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.Base64;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The IAM User Guide's condition keys of identity providers: who may register which issuer, turn trusted identity
 * propagation on or off, and associate or part a provider with IAM Identity Center.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IdentityProviderConditionKeysIntegrationTest {

    private static final String ACCOUNT = "868799000002";
    private static final String INSTANCE = "arn:aws:sso:::instance/ssoins-1111111111111111";
    private static final String REQUESTED = "iam:RequestIdentityProviderIssuers";
    private static final String HELD = "iam:ResourceIdentityProviderIssuers";
    private static final String TIP = "iam:EnableIdentityPropagation";
    private static final String CENTER = "iam:EnableIdentityCenterAssociation";
    private static final String ALL = statement("Allow", "*", "*");
    private static final String NOT = "ForAnyValue:StringNotEquals";
    private static final String SUBJECT = "ContextProvider.SubjectSourceKey";

    private static String approvedCertificate;
    private static String approvedHash;
    private static String otherCertificate;

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void certificates() throws Exception {
        ClientCertificates.Identity approved = ClientCertificates.root("approved");
        approvedCertificate = Base64.getEncoder().encodeToString(approved.certificate().getEncoded());
        approvedHash = Digests.sha384Hex(approved.certificate().getPublicKey().getEncoded());
        otherCertificate = Base64.getEncoder()
                .encodeToString(ClientCertificates.root("other").certificate().getEncoded());
    }

    @Test
    void onlyAnApprovedIssuerIsRegistered() {
        String host = host();
        String denied = caller(ALL, on("Deny", "iam:Create*", condition(NOT, REQUESTED, host + "/own")));
        assertRefused(oidc(denied, host + "/other"), "iam:CreateOpenIDConnectProvider");
        assertRefused(oidc(denied, host + "/own/"), "iam:CreateOpenIDConnectProvider");
        oidc(denied, host + "/own").statusCode(200);

        String allowed = caller(on("Allow", "iam:CreateOpenIDConnectProvider",
                condition("ForAnyValue:StringLike", REQUESTED, host + "/team/*")));
        assertRefused(oidc(allowed, host + "/other"), "iam:CreateOpenIDConnectProvider");
        oidc(allowed, host + "/team/own").statusCode(200);
    }

    @Test
    void eachSigningKeyOfASamlProviderIsAnIssuer() {
        String caller = caller(ALL, on("Deny", "iam:*SAMLProvider", condition(NOT, REQUESTED, approvedHash)));
        String entity = "https://" + host();
        String both = SamlMetadata.withKeys(entity, SamlMetadata.key("signing", approvedCertificate),
                SamlMetadata.key(null, otherCertificate));

        assertRefused(saml(caller, "both", both), "iam:CreateSAMLProvider");
        String arn = saml(caller, "own", SamlMetadata.forEntity(entity, approvedCertificate)).statusCode(200).extract()
                .path("CreateSAMLProviderResponse.CreateSAMLProviderResult.SAMLProviderArn");
        assertRefused(iam(caller, "UpdateSAMLProvider", "SAMLProviderArn", arn, "SAMLMetadataDocument", both),
                "iam:UpdateSAMLProvider");
        iam(caller, "GetSAMLProvider", "SAMLProviderArn", arn).statusCode(200)
                .body("GetSAMLProviderResponse.GetSAMLProviderResult.SAMLKeyHashes.member.IssuerURL", equalTo(entity))
                .body("GetSAMLProviderResponse.GetSAMLProviderResult.SAMLKeyHashes.member.KeyHashes.member",
                        equalTo(approvedHash));

        // The provider's own keys decide on what is done with it.
        String keeper = caller(ALL, on("Deny", "iam:DeleteSAMLProvider",
                condition("ForAnyValue:StringEquals", HELD, approvedHash)));
        assertRefused(iam(keeper, "DeleteSAMLProvider", "SAMLProviderArn", arn), "iam:DeleteSAMLProvider");
        String another = arn(oidc(root(), host()).statusCode(200));
        assertRefused(iam(keeper, "DeleteSAMLProvider", "SAMLProviderArn", arn, "OpenIDConnectProviderArn", another),
                "iam:DeleteSAMLProvider");
        iam(root(), "UpdateSAMLProvider", "SAMLProviderArn", arn, "SAMLMetadataDocument",
                SamlMetadata.forEntity(entity, otherCertificate)).statusCode(200);
        iam(keeper, "DeleteSAMLProvider", "SAMLProviderArn", arn).statusCode(200);
    }

    @Test
    void identityPropagationIsTurnedOnAndOffOnlyByWhoMay() {
        String host = host();
        String noOne = caller(ALL, on("Deny", "iam:*", condition("Bool", TIP, "true")));
        assertRefused(oidc(noOne, host, SUBJECT, "sub"), "iam:CreateOpenIDConnectProvider");
        String arn = arn(oidc(noOne, host).statusCode(200));
        assertRefused(update(noOne, arn, SUBJECT, "sub"), "iam:UpdateOpenIDConnectProvider");

        String keeper = caller(ALL, on("Deny", "iam:*", condition("Bool", TIP, "false")));
        update(keeper, arn, SUBJECT, "sub").statusCode(200);
        assertRefused(update(keeper, arn, "RemoveContextProvider", "true"), "iam:UpdateOpenIDConnectProvider");
        update(noOne, arn, "RemoveContextProvider", "true").statusCode(200);
    }

    @Test
    void theIssuerOfTheProviderDecidesWhereTheRequestGivesNone() {
        String host = host();
        // The guide's example: no propagation for an issuer that isn't approved, of a new or an existing provider.
        String caller = caller(ALL, on("Deny", "iam:*", "{\"Bool\":{\"" + TIP + "\":\"true\"},\"" + NOT + "\":{\""
                + HELD + "\":\"" + host + "/own\"}}"));

        assertRefused(oidc(caller, host + "/other", SUBJECT, "sub"), "iam:CreateOpenIDConnectProvider");
        String other = arn(oidc(caller, host + "/other").statusCode(200));
        String own = arn(oidc(caller, host + "/own").statusCode(200));
        assertRefused(update(caller, other, SUBJECT, "sub"), "iam:UpdateOpenIDConnectProvider");
        update(caller, own, SUBJECT, "sub").statusCode(200);
    }

    @Test
    void aProviderStaysWithItsIdentityCenterInstance() {
        String host = host();
        String arn = arn(oidc(root(), host, SUBJECT, "sub", "IdentityCenterInstanceArn", INSTANCE).statusCode(200));
        String caller = caller(ALL, on("Deny", "iam:UpdateOpenIDConnectProvider", "{\"Bool\":{\"" + CENTER
                + "\":\"false\"},\"ArnEquals\":{\"iam:ResourceIdentityCenterInstanceArn\":\"" + INSTANCE + "\"}}"));

        assertRefused(update(caller, arn, "RemoveIdentityCenterInstance", "true"), "iam:UpdateOpenIDConnectProvider");
        update(caller, arn, SUBJECT, "email").statusCode(200);
        update(caller, arn, "IdentityCenterInstanceArn", "arn:aws:sso:::instance/ssoins-2222222222222222")
                .statusCode(200);
        update(caller, arn, "RemoveIdentityCenterInstance", "true").statusCode(200);
    }

    private String caller(String... statements) {
        String name = EnforcementFixtures.uniqueName("idp-keys-");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), root(), name).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), root(), name, "inline",
                policyOf(String.join(",", statements)));
        return auth(key, "iam");
    }

    private ValidatableResponse oidc(String caller, String issuer, String... parameters) {
        String arn = "arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + issuer;
        cleanup.register(() -> iam(root(), "DeleteOpenIDConnectProvider", "OpenIDConnectProviderArn", arn));
        String[] all = new String[parameters.length + 2];
        all[0] = "Url";
        all[1] = "https://" + issuer;
        System.arraycopy(parameters, 0, all, 2, parameters.length);
        return iam(caller, "CreateOpenIDConnectProvider", all);
    }

    private ValidatableResponse saml(String caller, String name, String metadata) {
        String unique = EnforcementFixtures.uniqueName(name + "-");
        cleanup.register(() -> iam(root(), "DeleteSAMLProvider", "SAMLProviderArn",
                "arn:aws:iam::" + ACCOUNT + ":saml-provider/" + unique));
        return iam(caller, "CreateSAMLProvider", "Name", unique, "SAMLMetadataDocument", metadata);
    }

    private ValidatableResponse update(String caller, String arn, String parameter, String value) {
        return iam(caller, "UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", arn, parameter, value);
    }

    private ValidatableResponse iam(String caller, String action, String... parameters) {
        return EnforcementFixtures.query(baseUri.getPort(), caller, action, parameters);
    }

    private static String arn(ValidatableResponse created) {
        return created.extract()
                .path("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult.OpenIDConnectProviderArn");
    }

    private static String root() {
        return auth(ACCOUNT, "iam");
    }

    private static String host() {
        return EnforcementFixtures.uniqueName("idp-") + ".example.com";
    }

    private static String on(String effect, String action, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":"
                + condition + "}";
    }

    private static void assertRefused(ValidatableResponse response, String action) {
        response.statusCode(403).body(containsString("is not authorized to perform: " + action));
    }
}
