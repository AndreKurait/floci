package io.floci.aws.services.cognito;

import io.floci.aws.testing.EnforcementFixtures;
import io.restassured.response.ValidatableResponse;

import static io.restassured.RestAssured.given;

/** Requests to the user pools API, named as an access key signs them. */
final class CognitoRequests {

    private CognitoRequests() {
    }

    static ValidatableResponse send(String accessKeyId, String operation, String body) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/").then();
    }
}
