package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import java.util.Map;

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
    void encryptedAssertionsAreNotTaken() {
        deploy("CreateStack", root, template("first").replace("\"Name\"",
                "\"AssertionEncryptionMode\":\"Required\",\"Name\""), "ROLLBACK_COMPLETE");

        iam("GetSAMLProvider", "SAMLProviderArn", arn).statusCode(404);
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
