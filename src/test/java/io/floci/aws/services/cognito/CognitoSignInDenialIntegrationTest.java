package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The error a sign-in denial puts on the wire, which the AWS SDKs map to the exception class
 * named by {@code __type}: a disabled user is {@code NotAuthorizedException}, and a
 * PreAuthentication function that raised is {@code UserLambdaValidationException}, as on AWS.
 */
@QuarkusTest
class CognitoSignInDenialIntegrationTest {

    private static final String PASSWORD = "Perm1234!";
    private static final String PRE_AUTHENTICATION_ARN = "arn:aws:lambda:::pre-authentication";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @InjectMock
    LambdaService lambdaService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disabledUserIsNotAuthorized(boolean adminAuth) throws Exception {
        Pool pool = newPool(Map.of());
        cognitoAction("AdminDisableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(pool.poolId(), pool.username())).then().statusCode(200);

        signIn(pool, adminAuth)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("User is disabled."));
    }

    /**
     * AWS refuses to renew a disabled user's tokens with "User is disabled." on InitiateAuth and AdminInitiateAuth
     * with REFRESH_TOKEN_AUTH and on GetTokensFromRefreshToken. A refresh token issued before the disable stays revoked
     * once the user is enabled again, and one issued after it renews.
     */
    @ParameterizedTest
    @ValueSource(strings = {"InitiateAuth", "AdminInitiateAuth", "GetTokensFromRefreshToken"})
    void aDisabledUsersRefreshTokenIsRefusedAndStaysRevokedAfterReEnable(String way) throws Exception {
        Pool pool = newPool(Map.of());
        String before = signIn(pool, false).then().statusCode(200)
                .extract().path("AuthenticationResult.RefreshToken");
        cognitoAction("AdminDisableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(pool.poolId(), pool.username())).then().statusCode(200);

        refresh(pool, way, before)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("User is disabled."));

        cognitoAction("AdminEnableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(pool.poolId(), pool.username())).then().statusCode(200);
        refresh(pool, way, before)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Refresh Token has been revoked"));

        String after = signIn(pool, false).then().statusCode(200)
                .extract().path("AuthenticationResult.RefreshToken");
        refresh(pool, way, after)
                .then()
                .statusCode(200)
                .body("AuthenticationResult.AccessToken", notNullValue());
    }

    /**
     * AWS refuses a disabled user's access token with "User is disabled." while the user is disabled, and once the user
     * is enabled again the token stays revoked. Access tokens carry whole seconds, so a token issued in the second the
     * user was disabled is revoked with the earlier ones; the positive control waits out that second.
     */
    @Test
    void anAccessTokenOfADisabledUserIsDeniedAndStaysRevokedAfterReEnable() throws Exception {
        Pool pool = newPool(Map.of());
        String before = signIn(pool, false).then().statusCode(200)
                .extract().path("AuthenticationResult.AccessToken");
        cognitoAction("AdminDisableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(pool.poolId(), pool.username())).then().statusCode(200);

        cognitoAction("GetUser", """
                {"AccessToken":"%s"}
                """.formatted(before))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("User is disabled."));

        cognitoAction("AdminEnableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(pool.poolId(), pool.username())).then().statusCode(200);
        cognitoAction("GetUser", """
                {"AccessToken":"%s"}
                """.formatted(before))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Access Token has been revoked"));

        Thread.sleep(1100);
        String after = signIn(pool, false).then().statusCode(200)
                .extract().path("AuthenticationResult.AccessToken");
        cognitoAction("GetUser", """
                {"AccessToken":"%s"}
                """.formatted(after))
                .then()
                .statusCode(200)
                .body("Username", equalTo(pool.username()));
    }

    /** A user disabled while its NEW_PASSWORD_REQUIRED challenge is open gets no tokens once it is answered. */
    @Test
    void aUserDisabledDuringTheNewPasswordChallengeGetsNoTokens() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"ChallengeDisablePool"}
                """).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app","ExplicitAuthFlows":["ALLOW_ADMIN_USER_PASSWORD_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        String username = "challenge-" + System.nanoTime();
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","TemporaryPassword":"%s","MessageAction":"SUPPRESS"}
                """.formatted(poolId, username, PASSWORD)).then().statusCode(200);
        JsonNode challenge = cognitoJson("AdminInitiateAuth", """
                {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"ADMIN_USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(poolId, clientId, username, PASSWORD));
        assertEquals("NEW_PASSWORD_REQUIRED", challenge.path("ChallengeName").asString());
        String session = challenge.path("Session").asString();
        cognitoAction("AdminDisableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(poolId, username)).then().statusCode(200);

        cognitoAction("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"NEW_PASSWORD_REQUIRED","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"%s","NEW_PASSWORD":"Other-Passw0rd!"}}
                """.formatted(clientId, session, username))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid session for the user."));
    }

    private static Response refresh(Pool pool, String way, String refreshToken) {
        return switch (way) {
            case "InitiateAuth" -> cognitoAction("InitiateAuth", """
                    {"ClientId":"%s","AuthFlow":"REFRESH_TOKEN_AUTH","AuthParameters":{"REFRESH_TOKEN":"%s"}}
                    """.formatted(pool.clientId(), refreshToken));
            case "AdminInitiateAuth" -> cognitoAction("AdminInitiateAuth", """
                    {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"REFRESH_TOKEN_AUTH",
                     "AuthParameters":{"REFRESH_TOKEN":"%s"}}
                    """.formatted(pool.poolId(), pool.clientId(), refreshToken));
            default -> cognitoAction("GetTokensFromRefreshToken", """
                    {"ClientId":"%s","RefreshToken":"%s"}
                    """.formatted(pool.clientId(), refreshToken));
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preAuthenticationFunctionErrorIsAUserLambdaValidationException(boolean adminAuth) throws Exception {
        Pool pool = newPool(Map.of("PreAuthentication", PRE_AUTHENTICATION_ARN));
        when(lambdaService.invoke(anyString(), eq(PRE_AUTHENTICATION_ARN), any(), any()))
                .thenReturn(new InvokeResult(200, "Unhandled", MAPPER.writeValueAsBytes(Map.of(
                        "errorMessage", "Org requires SSO login through IdP",
                        "errorType", "ForbiddenError")), null, "req-id"));

        signIn(pool, adminAuth)
                .then()
                .statusCode(400)
                .body("__type", equalTo("UserLambdaValidationException"))
                .body("message", equalTo(
                        "PreAuthentication failed with error Org requires SSO login through IdP."));
    }

    private record Pool(String poolId, String clientId, String username) {
    }

    private static Pool newPool(Map<String, String> lambdaConfig) throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"SignInDenialPool","LambdaConfig":%s}
                """.formatted(MAPPER.writeValueAsString(lambdaConfig))).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app",
                 "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH","ALLOW_ADMIN_USER_PASSWORD_AUTH","ALLOW_REFRESH_TOKEN_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        String username = "user-" + System.nanoTime();
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","UserAttributes":[{"Name":"email","Value":"%s@example.com"}]}
                """.formatted(poolId, username, username)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}
                """.formatted(poolId, username, PASSWORD)).then().statusCode(200);
        return new Pool(poolId, clientId, username);
    }

    private static Response signIn(Pool pool, boolean adminAuth) {
        if (adminAuth) {
            return cognitoAction("AdminInitiateAuth", """
                    {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"ADMIN_USER_PASSWORD_AUTH",
                     "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                    """.formatted(pool.poolId(), pool.clientId(), pool.username(), PASSWORD));
        }
        return cognitoAction("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(pool.clientId(), pool.username(), PASSWORD));
    }

    /** A user disabled while its CUSTOM_CHALLENGE is open gets no tokens once the challenge is answered. */
    @Test
    void aUserDisabledDuringACustomChallengeGetsNoTokens() throws Exception {
        String id = UUID.randomUUID().toString();
        String define = "arn:aws:lambda:us-east-1:000000000000:function:define-" + id;
        String verify = "arn:aws:lambda:us-east-1:000000000000:function:verify-" + id;
        String poolId = cognitoJson("CreateUserPool", MAPPER.writeValueAsString(Map.of(
                "PoolName", "custom-disabled-" + id,
                "LambdaConfig", Map.of("DefineAuthChallenge", define, "VerifyAuthChallengeResponse", verify))))
                .path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", MAPPER.writeValueAsString(Map.of(
                "UserPoolId", poolId, "ClientName", "app", "ExplicitAuthFlows", List.of("ALLOW_CUSTOM_AUTH"))))
                .path("UserPoolClient").path("ClientId").asString();
        String username = "custom-" + System.nanoTime();
        cognitoAction("AdminCreateUser", MAPPER.writeValueAsString(Map.of(
                "UserPoolId", poolId, "Username", username, "MessageAction", "SUPPRESS")))
                .then().statusCode(200);
        cognitoAction("AdminSetUserPassword", MAPPER.writeValueAsString(Map.of(
                "UserPoolId", poolId, "Username", username, "Password", PASSWORD, "Permanent", true)))
                .then().statusCode(200);
        when(lambdaService.invoke(anyString(), eq(define), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, MAPPER.writeValueAsBytes(Map.of(
                        "response", Map.of("challengeName", "CUSTOM_CHALLENGE"))), null, "request"));
        when(lambdaService.invoke(anyString(), eq(verify), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, MAPPER.writeValueAsBytes(Map.of(
                        "response", Map.of("answerCorrect", true))), null, "request"));
        String session = cognitoJson("InitiateAuth", MAPPER.writeValueAsString(Map.of(
                "ClientId", clientId, "AuthFlow", "CUSTOM_AUTH", "AuthParameters", Map.of("USERNAME", username))))
                .path("Session").asString();
        cognitoAction("AdminDisableUser", MAPPER.writeValueAsString(Map.of(
                "UserPoolId", poolId, "Username", username))).then().statusCode(200);

        cognitoAction("RespondToAuthChallenge", MAPPER.writeValueAsString(Map.of(
                "ClientId", clientId, "ChallengeName", "CUSTOM_CHALLENGE", "Session", session,
                "ChallengeResponses", Map.of("USERNAME", username, "ANSWER", "blue"))))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("User is disabled."));
    }

    /**
     * A user disabled while its NEW_PASSWORD_REQUIRED challenge is open keeps its password: the answer is refused
     * before the new password is stored, so the temporary one still gives the same challenge once the user is enabled.
     */
    @Test
    void aUserDisabledDuringTheNewPasswordChallengeKeepsItsPassword() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"ChallengeKeepsPasswordPool"}
                """).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app",
                 "ExplicitAuthFlows":["ALLOW_ADMIN_USER_PASSWORD_AUTH","ALLOW_USER_PASSWORD_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        String username = "pending-" + System.nanoTime();
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","TemporaryPassword":"%s","MessageAction":"SUPPRESS"}
                """.formatted(poolId, username, PASSWORD)).then().statusCode(200);
        JsonNode challenge = cognitoJson("AdminInitiateAuth", """
                {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"ADMIN_USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(poolId, clientId, username, PASSWORD));
        assertEquals("NEW_PASSWORD_REQUIRED", challenge.path("ChallengeName").asString());
        String session = challenge.path("Session").asString();
        cognitoAction("AdminDisableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(poolId, username)).then().statusCode(200);

        cognitoAction("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"NEW_PASSWORD_REQUIRED","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"%s","NEW_PASSWORD":"Other-Passw0rd!"}}
                """.formatted(clientId, session, username))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid session for the user."));

        cognitoAction("AdminEnableUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(poolId, username)).then().statusCode(200);
        JsonNode again = cognitoJson("AdminInitiateAuth", """
                {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"ADMIN_USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(poolId, clientId, username, PASSWORD));
        assertEquals("NEW_PASSWORD_REQUIRED", again.path("ChallengeName").asString(),
                "the temporary password must still be the user's: the refused answer stored nothing");
    }
}
