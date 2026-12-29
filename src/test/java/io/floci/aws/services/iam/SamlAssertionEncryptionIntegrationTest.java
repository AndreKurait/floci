package io.floci.aws.services.iam;

import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A SAML provider's {@code AssertionEncryptionMode} and private keys: with {@code Required} it takes "only encrypted
 * requests from your IdP" (IAM User Guide, Create a SAML identity provider in IAM). The refusals of the mode are those
 * of https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/iam/check_saml_provider_assertion_encryption_required_without_a_key_rejected.py
 * and of the guide's page on troubleshooting SAML.
 */
@QuarkusTest
class SamlAssertionEncryptionIntegrationTest {

    private static final String ISSUER = "https://idp.example.test/encrypted";
    private static final String NO_KEY =
            "Failed to set assertion encryption mode to Required because no private key is present.";
    private static final KeyPair OLD = EncryptedAssertion.keyPair();
    private static final KeyPair NEW = EncryptedAssertion.keyPair();

    private final String name = "encrypted-" + UUID.randomUUID();
    private final String provider = "arn:aws:iam::000000000000:saml-provider/" + name;

    @BeforeAll
    static void signingCertificate() throws Exception {
        AssumeRoleWithSamlValidationIntegrationTest.createSigningCertificate();
    }

    @Test
    void aProviderThatRequiresEncryptionTakesNoOtherAssertion() {
        create("AssertionEncryptionMode", "Required", "AddPrivateKey", EncryptedAssertion.pem(OLD)).statusCode(200);
        String role = role();
        String assertion = assertion(role, ISSUER, true);
        EncryptedAssertion encrypted = EncryptedAssertion.forKey(OLD.getPublic());

        assertInvalid(assume(role, assertion), SAMLAssertionVerifier.NOT_ENCRYPTED);
        // One beside it that is encrypted does not make up for it.
        assertInvalid(assume(role, encrypted.response(assertion, xml(assertion))), SAMLAssertionVerifier.NOT_ENCRYPTED);
        assume(role, encrypted.response(assertion)).statusCode(200)
                .body("AssumeRoleWithSAMLResponse.AssumeRoleWithSAMLResult.Issuer", equalTo(ISSUER));
    }

    @Test
    void aProviderThatAllowsEncryptionTakesBoth() {
        create("AddPrivateKey", EncryptedAssertion.pem(OLD)).statusCode(200);
        String role = role();
        String assertion = assertion(role, ISSUER, true);

        assume(role, assertion).statusCode(200);
        assume(role, EncryptedAssertion.forKey(OLD.getPublic()).response(assertion)).statusCode(200);
    }

    /** Anyone can encrypt for the provider: its public key is no secret. */
    @Test
    void anEncryptedAssertionIsCheckedAsAnyOther() {
        create("AssertionEncryptionMode", "Required", "AddPrivateKey", EncryptedAssertion.pem(OLD)).statusCode(200);
        String role = role();
        EncryptedAssertion encrypted = EncryptedAssertion.forKey(OLD.getPublic());

        assume(role, encrypted.response(assertion(role, ISSUER, false))).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidIdentityToken"))
                .body("ErrorResponse.Error.Message", startsWith("Response (with optional signature) must contain an"
                        + " assertion with a mandatory signature (Service: AWSOpenIdDiscoveryService;"));
        assertInvalid(assume(role, encrypted.response(assertion(role, "https://other.example.test", true))),
                SAMLAssertionVerifier.ASSERTION_INVALID);
    }

    /** "To rotate private keys, add your new private key and then remove the old key in a separate request." */
    @Test
    void theKeysAreRotated() {
        create("AssertionEncryptionMode", "Required", "AddPrivateKey", EncryptedAssertion.pem(OLD)).statusCode(200);
        String role = role();
        String forOld = EncryptedAssertion.forKey(OLD.getPublic()).response(assertion(role, ISSUER, true));
        String forNew = EncryptedAssertion.forKey(NEW.getPublic()).response(assertion(role, ISSUER, true));
        String oldId = keyIds().getFirst();
        assertInvalid(assume(role, forNew), SAMLAssertionVerifier.ASSERTION_INVALID);

        update("AddPrivateKey", EncryptedAssertion.pem(NEW)).statusCode(200);
        assume(role, forOld).statusCode(200);
        assume(role, forNew).statusCode(200);

        update("RemovePrivateKey", oldId).statusCode(200);
        assertInvalid(assume(role, forOld), SAMLAssertionVerifier.ASSERTION_INVALID);
        assume(role, forNew).statusCode(200);
    }

    @Test
    void theModeAndTheIdsOfTheKeysAreReturned() {
        create().statusCode(200);
        get().body(containsString("<AssertionEncryptionMode>Allowed</AssertionEncryptionMode>"));
        assertEquals(List.of(), keyIds());

        update("AssertionEncryptionMode", "Required", "AddPrivateKey", EncryptedAssertion.pem(OLD)).statusCode(200);

        get().body(containsString("<AssertionEncryptionMode>Required</AssertionEncryptionMode>"))
                .body(not(containsString("PRIVATE KEY")));
        assertEquals(1, keyIds().size());
        // The metadata changes without them.
        update("SAMLMetadataDocument", SamlMetadata.forEntity("https://moved.example.test")).statusCode(200);
        get().body(containsString("https://moved.example.test"))
                .body(containsString("<AssertionEncryptionMode>Required</AssertionEncryptionMode>"));
        assertEquals(1, keyIds().size());
    }

    @Test
    void encryptionIsNotRequiredWithoutAKey() {
        assertRefused(create("AssertionEncryptionMode", "Required"), 400, "InvalidInput", NO_KEY);
        create().statusCode(200);
        assertRefused(update("AssertionEncryptionMode", "Required"), 400, "InvalidInput", NO_KEY);
        get().body(containsString("<AssertionEncryptionMode>Allowed</AssertionEncryptionMode>"));

        update("AssertionEncryptionMode", "Required", "AddPrivateKey", EncryptedAssertion.pem(OLD)).statusCode(200);
        String id = keyIds().getFirst();
        assertRefused(update("RemovePrivateKey", id), 400, "InvalidInput", "Failed to remove private key.");
        assertEquals(List.of(id), keyIds());
        update("RemovePrivateKey", id, "AssertionEncryptionMode", "Allowed").statusCode(200);
        assertEquals(List.of(), keyIds());
    }

    @Test
    void aKeyThatCannotBeTakenOrRemovedChangesNothing() {
        create("AddPrivateKey", EncryptedAssertion.pem(OLD)).statusCode(200);
        String id = keyIds().getFirst();

        assertRefused(update("AddPrivateKey", EncryptedAssertion.pem(NEW), "RemovePrivateKey", id), 400, "InvalidInput",
                "Unable to add and remove private keys in the same request. Set a value for only one of the two"
                        + " parameters.");
        assertRefused(update("RemovePrivateKey", "A".repeat(32)), 400, "InvalidInput",
                "Failed to remove private key because the Key ID does not match a private key.");
        assertRefused(update("AddPrivateKey", "no key"), 400, "InvalidInput",
                "Invalid private key. Key format is not recognized. Private key file must be a .pem file.");
        assertRefused(update("AddPrivateKey", EncryptedAssertion.pem(NEW).replace("PRIVATE", "ENCRYPTED PRIVATE")), 400,
                "InvalidInput", "Invalid private key. Key is encrypted.");
        assertEquals(List.of(id), keyIds());

        update("AddPrivateKey", EncryptedAssertion.pem(NEW)).statusCode(200);
        assertRefused(update("AddPrivateKey", EncryptedAssertion.pem(NEW)), 409, "LimitExceeded",
                "Private key limit of 2 is reached.");
        assertEquals(2, keyIds().size());
    }

    /** "Provider metadata includes the SAML metadata document, assertion encryption mode, private keys". */
    @Test
    void theKeysAndTheContextProviderNeedTwoRequests() {
        create().statusCode(200);

        assertRefused(update("AddPrivateKey", EncryptedAssertion.pem(OLD), "ContextProvider.SubjectSourceKey", "email"),
                400, "InvalidInput",
                "Cannot update both ContextProvider and provider metadata in the same request.");
        assertEquals(List.of(), keyIds());
    }

    private static void assertInvalid(ValidatableResponse answer, String message) {
        assertRefused(answer, 400, "InvalidIdentityToken", message);
    }

    private static void assertRefused(ValidatableResponse answer, int status, String code, String message) {
        answer.statusCode(status).body("ErrorResponse.Error.Code", equalTo(code))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private ValidatableResponse create(String... members) {
        return call("iam", "CreateSAMLProvider", "Name", name, members, "SAMLMetadataDocument",
                SamlMetadata.forEntity(ISSUER, AssumeRoleWithSamlValidationIntegrationTest.certificateBase64));
    }

    private ValidatableResponse update(String... members) {
        return call("iam", "UpdateSAMLProvider", "SAMLProviderArn", provider, members);
    }

    private ValidatableResponse get() {
        return call("iam", "GetSAMLProvider", "SAMLProviderArn", provider, new String[0]).statusCode(200);
    }

    private List<String> keyIds() {
        XmlPath answer = get().extract().xmlPath();
        return answer.getList("GetSAMLProviderResponse.GetSAMLProviderResult.PrivateKeyList.member.KeyId");
    }

    /** A role that trusts the provider. */
    private String role() {
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\""
                + provider + "\"},\"Action\":\"sts:AssumeRoleWithSAML\"}]}";
        call("iam", "CreateRole", "RoleName", name, new String[] {"AssumeRolePolicyDocument", trust}).statusCode(200);
        return "arn:aws:iam::000000000000:role/" + name;
    }

    private ValidatableResponse assume(String role, String assertion) {
        return call("sts", "AssumeRoleWithSAML", "RoleArn", role,
                new String[] {"PrincipalArn", provider, "SAMLAssertion", assertion});
    }

    private static ValidatableResponse call(String service, String action, String member, String value,
                                            String[] members, String... others) {
        RequestSpecification request = given().header("Authorization", "AWS4-HMAC-SHA256 Credential=000000000000/20260907/us-east-1/"
                + service + "/aws4_request, SignedHeaders=host, Signature=test")
                .formParam("Action", action).formParam(member, value);
        for (String[] pairs : new String[][] {members, others}) {
            for (int i = 0; i < pairs.length; i += 2) {
                request.formParam(pairs[i], pairs[i + 1]);
            }
        }
        return request.post("/").then();
    }

    private String assertion(String role, String issuer, boolean signed) {
        return AssumeRoleWithSamlValidationIntegrationTest.assertion(role, provider, Instant.now().plusSeconds(300),
                "urn:amazon:webservices", issuer, signed, false,
                factory -> List.of(AssumeRoleWithSamlValidationIntegrationTest.enveloped(factory)), document -> { });
    }

    private static String xml(String assertion) {
        return new String(Base64.getDecoder().decode(assertion), StandardCharsets.UTF_8);
    }
}
