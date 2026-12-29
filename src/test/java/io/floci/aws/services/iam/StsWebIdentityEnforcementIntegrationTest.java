package io.floci.aws.services.iam;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StsWebIdentityEnforcementIntegrationTest {

    @Test
    void rejectsOpaqueTokenWhenIamEnforcementIsEnabled() {
        assumeRole("dummy-token")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidIdentityToken"))
            .body("ErrorResponse.Error.Message", equalTo("The ID Token provided is not a valid JWT."
                    + " (You may see this error if you sent an Access Token)"));
    }

    /** {@code ProviderId} is for two OAuth 2.0 providers' access tokens, and is read before the token. */
    @Test
    void rejectsAProviderThatIsNoneOfTheTwoOAuthProviders() {
        request("dummy-token").formParam("ProviderId", "accounts.google.com")
        .when()
            .post("/")
        .then()
            .statusCode(403)
            .body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
            .body("ErrorResponse.Error.Message", equalTo("Unrecognized OAuth provider. Do not include a provider"
                    + " parameter when submitting OpenIDConnect ID tokens"));
    }

    @Test
    void rejectsUnknownIssuerWhenIamEnforcementIsEnabled() {
        String header = Base64Url.encode("{\"alg\":\"none\"}");
        String payload = Base64Url.encode("{\"iss\":\"https://untrusted.example\",\"aud\":\"sts.amazonaws.com\"}");

        assumeRole(header + "." + payload + ".")
        .then()
            .statusCode(400)
            .body(containsString("InvalidIdentityToken"));
    }

    private static Response assumeRole(String token) {
        return request(token).when().post("/");
    }

    private static RequestSpecification request(String token) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRoleWithWebIdentity")
            .formParam("Version", "2011-06-15")
            .formParam("RoleArn", "arn:aws:iam::000000000000:role/web-identity-role")
            .formParam("RoleSessionName", "enforcement-test-session")
            .formParam("WebIdentityToken", token);
    }
}
