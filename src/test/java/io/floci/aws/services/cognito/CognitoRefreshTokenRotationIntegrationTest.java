package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code RefreshTokenRotation} at the user pools API and the token endpoint, as AWS's evaluation suite records it:
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/cognito-idp/check_deep_cognito_idp_2_token_rotation_reuse_exception.py">reuse</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/cognito-idp/check_deep_cognito_idp_2_token_rotation_grace_period.py">the grace period</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/cognito-idp/check_deep_cognito_idp_2_token_rotation_legacy_refresh_flow_rejected.py">REFRESH_TOKEN_AUTH</a>
 * and <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/cognito-idp/check_deep_cognito_idp_2_token_rotation_invalid_config_rejected.py">the settings refused</a>.
 */
@QuarkusTest
class CognitoRefreshTokenRotationIntegrationTest {

    private static final String USERNAME = "alice";
    private static final String PASSWORD = "Sup3r-Secret-Passw0rd!";
    private static final String ROTATING = """
            "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH"],
            "RefreshTokenRotation":{"Feature":"ENABLED","RetryGracePeriodSeconds":%d}""";
    private static final String BOTH = """
            "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH","ALLOW_REFRESH_TOKEN_AUTH"],
            "RefreshTokenRotation":{"Feature":"ENABLED","RetryGracePeriodSeconds":0}""";

    private String poolId;

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createPoolAndUser() throws Exception {
        poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"rotation-%s"}
                """.formatted(UUID.randomUUID())).path("UserPool").path("Id").asString();
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","MessageAction":"SUPPRESS"}
                """.formatted(poolId, USERNAME)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}
                """.formatted(poolId, USERNAME, PASSWORD)).then().statusCode(200);
    }

    @AfterEach
    void deletePool() {
        cognitoAction("DeleteUserPool", """
                {"UserPoolId":"%s"}
                """.formatted(poolId)).then().statusCode(200);
    }

    @Test
    void aRotatedOutRefreshTokenIsRefusedAndItsSuccessorIsGoodOnce() throws Exception {
        String clientId = client(ROTATING.formatted(0));
        String first = signIn(clientId);

        String second = refreshed(clientId, first);

        assertReused(refresh(clientId, first));
        String third = refreshed(clientId, second);
        assertReused(refresh(clientId, second));
        assertReused(refresh(clientId, first));
        refreshed(clientId, third);
    }

    @Test
    void aRetryInTheGracePeriodGetsTokensOfItsOwn() throws Exception {
        String clientId = client(ROTATING.formatted(60));
        String first = signIn(clientId);
        String lost = refreshed(clientId, first);

        String retried = refreshed(clientId, first);

        assertFalse(retried.equals(lost));
        assertReused(refresh(clientId, lost));
        refreshed(clientId, retried);
    }

    @Test
    void theRefreshFlowOfInitiateAuthIsRefusedAndSpendsNothing() throws Exception {
        String clientId = client(ROTATING.formatted(0));
        String token = signIn(clientId);

        assertRefused(cognitoAction("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"REFRESH_TOKEN_AUTH","AuthParameters":{"REFRESH_TOKEN":"%s"}}
                """.formatted(clientId, token)), "UnsupportedOperationException",
                "This API does not support refresh token rotation");
        assertRefused(cognitoAction("AdminInitiateAuth", """
                {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"REFRESH_TOKEN_AUTH",
                 "AuthParameters":{"REFRESH_TOKEN":"%s"}}
                """.formatted(poolId, clientId, token)), "UnsupportedOperationException",
                "This API does not support refresh token rotation");

        refreshed(clientId, token);
    }

    /** "When refresh token rotation is active, the token endpoint returns a new refresh token." */
    @Test
    void theTokenEndpointRotatesToo() throws Exception {
        String clientId = client(ROTATING.formatted(0));
        String first = signIn(clientId);

        String second = tokenEndpoint(clientId, first).then().statusCode(200)
                .body("access_token", notNullValue())
                .body("refresh_token", not(equalTo(first)))
                .extract().path("refresh_token");

        tokenEndpoint(clientId, first).then().statusCode(400).body("error", equalTo("invalid_grant"));
        assertReused(refresh(clientId, first));
        refreshed(clientId, second);
    }

    @Test
    void aClientWithoutRotationKeepsItsRefreshToken() throws Exception {
        String clientId = client("""
                "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH"],"RefreshTokenRotation":{"Feature":"DISABLED"}""");
        String token = signIn(clientId);

        for (int i = 0; i < 2; i++) {
            refresh(clientId, token).then().statusCode(200)
                    .body("AuthenticationResult.AccessToken", notNullValue())
                    .body("AuthenticationResult.RefreshToken", nullValue());
        }
    }

    @Test
    void aClientCannotBothRotateAndAllowTheRefreshFlow() throws Exception {
        String message = "ALLOW_REFRESH_TOKEN_AUTH is not a permitted ExplicitAuthFlow when refresh token rotation "
                + "is enabled.";

        assertRefused(createClient(BOTH), "InvalidParameterException", message);
        assertEquals(0, cognitoJson("ListUserPoolClients", """
                {"UserPoolId":"%s"}
                """.formatted(poolId)).path("UserPoolClients").size());

        String clientId = client(ROTATING.formatted(10));
        assertRefused(cognitoAction("UpdateUserPoolClient", """
                {"UserPoolId":"%s","ClientId":"%s",%s}
                """.formatted(poolId, clientId, BOTH)), "InvalidParameterException", message);
        JsonNode stored = cognitoJson("DescribeUserPoolClient", """
                {"UserPoolId":"%s","ClientId":"%s"}
                """.formatted(poolId, clientId)).path("UserPoolClient");
        assertEquals("[\"ALLOW_USER_PASSWORD_AUTH\"]", stored.path("ExplicitAuthFlows").toString());
        assertEquals(10, stored.path("RefreshTokenRotation").path("RetryGracePeriodSeconds").asInt());
    }

    @Test
    void aGracePeriodOutsideItsRangeMakesNoClient() {
        assertRefused(createClient(ROTATING.formatted(61)), "InvalidParameterException", "1 validation error detected: "
                + "Value '61' at 'refreshTokenRotation.retryGracePeriodSeconds' failed to satisfy constraint: Member "
                + "must have value less than or equal to 60");
        assertRefused(createClient(ROTATING.formatted(-1)), "InvalidParameterException", "1 validation error detected: "
                + "Value '-1' at 'refreshTokenRotation.retryGracePeriodSeconds' failed to satisfy constraint: Member "
                + "must have value greater than or equal to 0");
    }

    private Response createClient(String settings) {
        return cognitoAction("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app",%s}
                """.formatted(poolId, settings));
    }

    private String client(String settings) {
        return createClient(settings).then().statusCode(200).extract().path("UserPoolClient.ClientId");
    }

    private static String signIn(String clientId) throws Exception {
        return cognitoJson("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(clientId, USERNAME, PASSWORD))
                .path("AuthenticationResult").path("RefreshToken").asString();
    }

    private static Response refresh(String clientId, String refreshToken) {
        return cognitoAction("GetTokensFromRefreshToken", """
                {"ClientId":"%s","RefreshToken":"%s"}
                """.formatted(clientId, refreshToken));
    }

    /** The refresh token that a good refresh answers with, beside an access token that works. */
    private static String refreshed(String clientId, String refreshToken) {
        Response answer = refresh(clientId, refreshToken);
        answer.then().statusCode(200).body("AuthenticationResult.RefreshToken", notNullValue())
                .body("AuthenticationResult.IdToken", notNullValue());
        cognitoAction("GetUser", """
                {"AccessToken":"%s"}
                """.formatted(answer.path("AuthenticationResult.AccessToken").toString()))
                .then().statusCode(200).body("Username", equalTo(USERNAME));
        return answer.path("AuthenticationResult.RefreshToken");
    }

    private static Response tokenEndpoint(String clientId, String refreshToken) {
        return given().formParam("grant_type", "refresh_token").formParam("client_id", clientId)
                .formParam("refresh_token", refreshToken).when().post("/cognito-idp/oauth2/token");
    }

    private static void assertReused(Response answer) {
        assertRefused(answer, "RefreshTokenReuseException", "Refresh token reuse detected");
    }

    private static void assertRefused(Response answer, String code, String message) {
        answer.then().statusCode(400).body("__type", containsString(code)).body("message", equalTo(message));
    }
}
