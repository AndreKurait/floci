package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack registers an {@code AWS::IAM::SAMLProvider}, as far as the caller of the stack operation may through IAM. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIamSamlProviderIntegrationTest extends CloudFormationEnforcementFixture {

    private final String arn = "arn:aws:iam::" + account + ":saml-provider/idp-" + suffix;

    @Test
    void theDocumentedPermissionsMakeChangeAndDeleteAProvider() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("iam:CreateSAMLProvider", "iam:TagSAMLProvider",
                "iam:UpdateSAMLProvider", "iam:UntagSAMLProvider", "iam:DeleteSAMLProvider"));

        deploy("CreateStack", caller, template("first"), "CREATE_COMPLETE");
        assertHolds("first", "second");
        XmlPath description = CfnRequests.describe(stack, root.get("Authorization"));
        assertEquals(arn, CfnRequests.output(description, "Ref"));
        String uuid = CfnRequests.output(description, "Uuid");
        assertThat(provider(), containsString("<SAMLProviderUUID>" + uuid + "</SAMLProviderUUID>"));

        deploy("UpdateStack", caller, template("second"), "UPDATE_COMPLETE");
        assertHolds("second", "first");
        assertThat(provider(), containsString(uuid));

        deleteStack(caller);
        iam("GetSAMLProvider", "SAMLProviderArn", arn).statusCode(404);
    }

    @Test
    void aCallerWithoutTheRightRegistersNoProvider() {
        assertCreateRefused(caller(STACKS_ONLY), template("first"), "iam:CreateSAMLProvider", ":saml-provider/idp-");

        iam("GetSAMLProvider", "SAMLProviderArn", arn).statusCode(404);
    }

    /** The metadata has the key that signs the assertions, so another one needs its own permission. */
    @Test
    void anUpdateWithoutTheRightToTheMetadataChangesNothing() {
        deploy("CreateStack", root, template("first"), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:TagSAMLProvider", "iam:UntagSAMLProvider")),
                template("second"), "UPDATE_ROLLBACK_COMPLETE");

        assertHolds("first", "second");
    }

    @Test
    void aFailedUpdatePutsTheProviderBack() {
        deploy("CreateStack", root, template("first"), "CREATE_COMPLETE");

        deploy("UpdateStack", root, template("second").replace("},\"Outputs\"",
                CfnStackWaits.failingResourceAfter("Provider") + "},\"Outputs\""), "UPDATE_ROLLBACK_COMPLETE");

        assertHolds("first", "second");
    }

    @Test
    void aStackGivesAProviderItsContextProviderAndIdentityCenterInstance() {
        String instance = sso("CreateInstance", "{\"Name\": \"idp\"}").extract().path("InstanceArn");
        cleanup.register(() -> sso("DeleteInstance", "{\"InstanceArn\": \"" + instance + "\"}"));
        String first = with(template("first"), "NameID", instance).replace("\"Outputs\":{",
                "\"Outputs\":{\"Store\":{\"Value\":{\"Fn::GetAtt\":[\"Provider\",\"IdentityStoreArn\"]}},");
        Map<String, String> caller = caller(STACKS_ONLY, allow("iam:CreateSAMLProvider", "iam:TagSAMLProvider",
                "iam:UpdateSAMLProvider", "iam:UntagSAMLProvider"));
        deploy("CreateStack", caller, first, "CREATE_COMPLETE");
        assertPropagates("NameID", instance);
        assertThat(CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), "Store"),
                containsString(":identitystore::" + account + ":identitystore/d-"));

        // A failed update puts both back, one that says nothing of them leaves them.
        deploy("UpdateStack", caller, with(template("first"), "sub", "arn:aws:sso:::instance/ssoins-1111111111111111")
                .replace("},\"Outputs\"", CfnStackWaits.failingResourceAfter("Provider") + "},\"Outputs\""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertPropagates("NameID", instance);
        deploy("UpdateStack", caller, template("second"), "UPDATE_COMPLETE");
        assertHolds("second", "first");
        assertPropagates("NameID", instance);
        deploy("UpdateStack", caller, with(template("second"), "sub", instance), "UPDATE_COMPLETE");
        assertPropagates("sub", instance);
    }

    /** The guide: "To remove the context provider, first remove the IAM Identity Center association." */
    @Test
    void aFailedUpdateTakesOffWhatItGaveTheProvider() {
        deploy("CreateStack", root, template("first"), "CREATE_COMPLETE");

        deploy("UpdateStack", root, with(template("first"), "sub", "arn:aws:sso:::instance/ssoins-1111111111111111")
                .replace("},\"Outputs\"", CfnStackWaits.failingResourceAfter("Provider") + "},\"Outputs\""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(provider(), not(containsString("ContextProvider")));
        assertThat(provider(), not(containsString("IdentityCenterInstanceArn")));
    }

    private ValidatableResponse sso(String action, String body) {
        return given().contentType("application/x-amz-json-1.1").header("Authorization", auth(account, "sso"))
                .header("X-Amz-Target", "SWBExternalService." + action).body(body).post("/").then().statusCode(200);
    }

    private void assertPropagates(String subject, String instance) {
        String provider = provider();
        assertThat(provider, containsString("<SubjectSourceKey>" + subject + "</SubjectSourceKey>"));
        assertThat(provider, containsString("<IdentityCenterInstanceArn>" + instance + "</IdentityCenterInstanceArn>"));
    }

    private static String with(String template, String subject, String instance) {
        return template.replace("\"Name\"", "\"ContextProvider\":{\"SubjectSourceKey\":\"" + subject
                + "\"},\"IdentityCenterInstanceArn\":\"" + instance + "\",\"Name\"");
    }

    /** The provider's own template stays the same. */
    @Test
    void metadataChangedAtItsSourceIsTaken() {
        String template = template("any").replace("\"" + document("any") + "\"",
                "{\"Fn::GetAtt\":[\"Source\",\"Value\"]}");
        deploy("CreateStack", root, withSource(template, metadata("first")), "CREATE_COMPLETE");

        deploy("UpdateStack", root, withSource(template, metadata("second")), "UPDATE_COMPLETE");

        assertThat(provider(), containsString("https://second.example.com"));
    }

    @Test
    void aProviderThatRequiresEncryptionNeedsItsPrivateKey() throws Exception {
        deploy("CreateStack", root, encrypted("Required", null), "ROLLBACK_COMPLETE");
        iam("GetSAMLProvider", "SAMLProviderArn", arn).statusCode(404);
        deleteStack(root);

        String key = privateKey();
        deploy("CreateStack", caller(STACKS_ONLY, allow("iam:CreateSAMLProvider", "iam:TagSAMLProvider")),
                encrypted("Required", key), "CREATE_COMPLETE");

        assertThat(provider(), containsString("<AssertionEncryptionMode>Required</AssertionEncryptionMode>"));
        assertThat(provider(), containsString("<KeyId>"));
        assertThat(provider(), not(containsString("PRIVATE KEY")));
    }

    @Test
    void theEncryptionModeChangesInPlaceAndComesBack() throws Exception {
        String key = privateKey();
        deploy("CreateStack", root, encrypted("Required", key), "CREATE_COMPLETE");
        String keyId = keyId();

        deploy("UpdateStack", caller(STACKS_ONLY), encrypted("Allowed", key), "UPDATE_ROLLBACK_COMPLETE");
        assertEncryption("Required", keyId);
        deploy("UpdateStack", root, encrypted("Allowed", key).replace("},\"Outputs\"",
                CfnStackWaits.failingResourceAfter("Provider") + "},\"Outputs\""), "UPDATE_ROLLBACK_COMPLETE");
        assertEncryption("Required", keyId);
        deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:UpdateSAMLProvider")), encrypted("Allowed", key),
                "UPDATE_COMPLETE");
        assertEncryption("Allowed", keyId);
        // Out of the template it stays as it is, as the other properties of the provider do.
        deploy("UpdateStack", root, encrypted("Required", key), "UPDATE_COMPLETE");
        deploy("UpdateStack", root, encrypted(null, key), "UPDATE_COMPLETE");
        assertEncryption("Required", keyId);
    }

    /** The schema has {@code AddPrivateKey} among its createOnlyProperties, and the provider has a name of its own. */
    @Test
    void anotherPrivateKeyNeedsAnotherProvider() throws Exception {
        deploy("CreateStack", root, encrypted("Required", privateKey()), "CREATE_COMPLETE");
        String keyId = keyId();

        deploy("UpdateStack", root, encrypted("Required", privateKey()), "UPDATE_ROLLBACK_COMPLETE");

        assertEncryption("Required", keyId);
    }

    private void assertEncryption(String mode, String keyId) {
        assertThat(provider(), containsString("<AssertionEncryptionMode>" + mode + "</AssertionEncryptionMode>"));
        assertEquals(keyId, keyId());
    }

    private String keyId() {
        return XmlPath.from(provider())
                .getString("GetSAMLProviderResponse.GetSAMLProviderResult.PrivateKeyList.member.KeyId");
    }

    private String encrypted(String mode, String key) {
        return template("first").replace("\"Name\"", (mode == null ? "" : "\"AssertionEncryptionMode\":\"" + mode
                + "\",") + (key == null ? "" : "\"AddPrivateKey\":\"" + key.replace("\n", "\\n") + "\",")
                + "\"Name\"");
    }

    private static String privateKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'})
                .encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    private void assertHolds(String expected, String other) {
        String provider = provider();
        assertThat(provider, containsString("https://" + expected + ".example.com"));
        assertThat(provider, containsString("<Key>" + expected + "</Key>"));
        assertThat(provider, not(containsString(other)));
    }

    private String provider() {
        return iam("GetSAMLProvider", "SAMLProviderArn", arn).statusCode(200).extract().asString();
    }

    private static String metadata(String host) {
        return SamlMetadata.forEntity("https://" + host + ".example.com");
    }

    private static String document(String host) {
        return metadata(host).replace("\"", "\\\"");
    }

    private String template(String value) {
        return "{\"Resources\":{\"Provider\":{\"Type\":\"AWS::IAM::SAMLProvider\",\"Properties\":{\"Name\":\"idp-"
                + suffix + "\",\"SamlMetadataDocument\":\"" + document(value) + "\",\"Tags\":[{\"Key\":\"" + value
                + "\",\"Value\":\"x\"}]}}},\"Outputs\":{\"Ref\":{\"Value\":{\"Ref\":\"Provider\"}},"
                + "\"Uuid\":{\"Value\":{\"Fn::GetAtt\":[\"Provider\",\"SamlProviderUUID\"]}}}}";
    }
}
