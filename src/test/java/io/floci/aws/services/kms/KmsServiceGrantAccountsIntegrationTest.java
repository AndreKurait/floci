package io.floci.aws.services.kms;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;

/**
 * {@code floci.services.kms.service-grant-accounts} over the wire: CreateGrant on a listed account's own AWS
 * managed key succeeds, as a service's forward access session does, while another account's stays refused and
 * other administration of the key stays refused for the listed one.
 */
@QuarkusTest
@TestProfile(KmsServiceGrantAccountsIntegrationTest.Profile.class)
class KmsServiceGrantAccountsIntegrationTest {

    private static final String KMS_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String LISTED = "000000000341";
    private static final String UNLISTED = "000000000342";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.kms.service-grant-accounts", LISTED);
        }
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response kmsAs(String account, String operation, String body) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                        + "/20261128/us-east-1/kms/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    /** The account's alias/aws/es key ARN: CreateGrant takes a key id or ARN, not an alias, as on AWS. */
    private static String managedKeyArn(String account) {
        return kmsAs(account, "DescribeKey", "{\"KeyId\":\"alias/aws/es\"}")
                .then().statusCode(200).body("KeyMetadata.KeyManager", equalTo("AWS"))
                .extract().path("KeyMetadata.Arn");
    }

    private static String grant(String keyArn, String account) {
        return "{\"KeyId\":\"" + keyArn + "\",\"GranteePrincipal\":\"arn:aws:iam::" + account
                + ":role/es-service\",\"Operations\":[\"Decrypt\",\"Encrypt\",\"GenerateDataKey\"]}";
    }

    @Test
    void aListedAccountGrantsOnItsAwsManagedKeyAndOthersAreRefused() {
        String listedKey = managedKeyArn(LISTED);
        String grantId = kmsAs(LISTED, "CreateGrant", grant(listedKey, LISTED))
                .then().log().ifValidationFails().statusCode(200).extract().path("GrantId");
        kmsAs(LISTED, "ListGrants", "{\"KeyId\":\"" + listedKey + "\"}")
                .then().statusCode(200)
                .body("Grants.size()", equalTo(1))
                .body("Grants[0].GrantId", equalTo(grantId));

        kmsAs(UNLISTED, "CreateGrant", grant(managedKeyArn(UNLISTED), UNLISTED))
                .then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", endsWith("because it is an AWS managed key."));

        kmsAs(LISTED, "PutKeyPolicy", "{\"KeyId\":\"" + listedKey + "\",\"PolicyName\":\"default\",\"Policy\":\"{}\"}")
                .then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }
}
