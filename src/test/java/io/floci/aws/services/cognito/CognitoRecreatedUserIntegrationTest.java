package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.SesMailbox;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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
 * A user deleted and created again under the same name does not inherit the deleted user's tokens: an access token
 * names the deleted user's {@code sub}, and a refresh token issued before the deletion is refused once the name is
 * taken again. While no user of the name exists, the answers are the ones they always were.
 */
@QuarkusTest
class CognitoRecreatedUserIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @InjectMock
    LambdaService lambdaService;

    private static final String PASSWORD = "Perm1234!";
    private static final String CHOSEN_PASSWORD = "Other-Passw0rd!";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aDeletedUsersTokensAreRefusedOnceAUserOfTheSameNameExistsAgain() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"RecreatedUserPool"}
                """).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app",
                 "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH","ALLOW_REFRESH_TOKEN_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        String username = "user-" + System.nanoTime();
        createUser(poolId, username);
        JsonNode first = signIn(poolId, clientId, username);
        String oldAccess = first.path("AccessToken").asString();
        String oldRefresh = first.path("RefreshToken").asString();

        cognitoAction("AdminDeleteUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(poolId, username)).then().statusCode(200);
        cognitoAction("GetUser", """
                {"AccessToken":"%s"}
                """.formatted(oldAccess))
                .then()
                .statusCode(400)
                .body("__type", equalTo("UserNotFoundException"))
                .body("message", equalTo("User does not exist."));

        createUser(poolId, username);
        cognitoAction("GetUser", """
                {"AccessToken":"%s"}
                """.formatted(oldAccess))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid Access Token"));
        refreshWith(clientId, oldRefresh)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Refresh Token has been revoked"));

        JsonNode second = signIn(poolId, clientId, username);
        cognitoAction("GetUser", """
                {"AccessToken":"%s"}
                """.formatted(second.path("AccessToken").asString()))
                .then()
                .statusCode(200)
                .body("Username", equalTo(username));
        refreshWith(clientId, second.path("RefreshToken").asString())
                .then()
                .statusCode(200)
                .body("AuthenticationResult.AccessToken", notNullValue());
    }

    /** A reset code the deleted user was sent does not set the password of a user of the same name. */
    @Test
    void aDeletedUsersPasswordResetCodeDoesNotSetTheNewUsersPassword() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"RecreatedResetPool"}
                """).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app","ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        String username = "reset-" + System.nanoTime();
        String email = username + "@example.com";
        createUser(poolId, username, email);
        cognitoAction("AdminUpdateUserAttributes", """
                {"UserPoolId":"%s","Username":"%s","UserAttributes":[{"Name":"email_verified","Value":"true"}]}
                """.formatted(poolId, username)).then().statusCode(200);
        cognitoAction("ForgotPassword", """
                {"ClientId":"%s","Username":"%s"}
                """.formatted(clientId, username)).then().statusCode(200);
        String code = CognitoCodes.sixDigitCode(
                SesMailbox.messagesTo(email).get(0).path("Body").path("text_part").asString());

        cognitoAction("AdminDeleteUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(poolId, username)).then().statusCode(200);
        createUser(poolId, username, email);

        cognitoAction("ConfirmForgotPassword", """
                {"ClientId":"%s","Username":"%s","ConfirmationCode":"%s","Password":"Other-Passw0rd!"}
                """.formatted(clientId, username, code))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ExpiredCodeException"));
        cognitoAction("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(clientId, username, PASSWORD)).then().statusCode(200);
    }

    /** A NEW_PASSWORD_REQUIRED session of a deleted user does not answer for a new user who has a password. */
    @Test
    void aDeletedUsersNewPasswordSessionDoesNotAnswerForTheNewUser() throws Exception {
        NewPasswordChallenge challenge = newPasswordChallenge();
        deleteUser(challenge);
        createUser(challenge.poolId(), challenge.username());

        answer(challenge)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid session for the user."));
    }

    /**
     * As AWS's evaluation suite records it, the session signs in a user made again under the name who has to choose
     * a password as well, and the chosen one is this user's.
     */
    @Test
    void aNewPasswordSessionSignsInAUserMadeAgainWithATemporaryPassword() throws Exception {
        NewPasswordChallenge challenge = newPasswordChallenge();
        deleteUser(challenge);
        createTemporaryUser(challenge.poolId(), challenge.username());

        answer(challenge).then().statusCode(200).body("AuthenticationResult.AccessToken", notNullValue());

        cognitoAction("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(challenge.clientId(), challenge.username(), CHOSEN_PASSWORD))
                .then()
                .statusCode(200)
                .body("AuthenticationResult.AccessToken", notNullValue());
    }

    @Test
    void aNewPasswordSessionOfADeletedUserIsAnInvalidSession() throws Exception {
        NewPasswordChallenge challenge = newPasswordChallenge();
        deleteUser(challenge);

        answer(challenge)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid session for the user."));
    }

    /** The session is the username's: a user who only has the name as a preferred username does not answer it. */
    @Test
    void aNewPasswordSessionDoesNotAnswerForAUserWithThePreferredUsername() throws Exception {
        NewPasswordChallenge challenge = newPasswordChallenge();
        deleteUser(challenge);
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"other-%s","TemporaryPassword":"%s","MessageAction":"SUPPRESS",
                 "UserAttributes":[{"Name":"preferred_username","Value":"%s"}]}
                """.formatted(challenge.poolId(), challenge.username(), PASSWORD, challenge.username()))
                .then().statusCode(200);

        answer(challenge)
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid session for the user."));
    }

    private record NewPasswordChallenge(String poolId, String clientId, String username, String session) {}

    /** The first sign-in of a user with a temporary password, in a pool of its own. */
    private static NewPasswordChallenge newPasswordChallenge() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"RecreatedSessionPool","AliasAttributes":["preferred_username"]}
                """).path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app",
                 "ExplicitAuthFlows":["ALLOW_ADMIN_USER_PASSWORD_AUTH","ALLOW_USER_PASSWORD_AUTH"]}
                """.formatted(poolId)).path("UserPoolClient").path("ClientId").asString();
        String username = "session-" + System.nanoTime();
        createTemporaryUser(poolId, username);
        JsonNode challenge = cognitoJson("AdminInitiateAuth", """
                {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"ADMIN_USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(poolId, clientId, username, PASSWORD));
        assertEquals("NEW_PASSWORD_REQUIRED", challenge.path("ChallengeName").asString());
        return new NewPasswordChallenge(poolId, clientId, username, challenge.path("Session").asString());
    }

    private static void deleteUser(NewPasswordChallenge challenge) {
        cognitoAction("AdminDeleteUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(challenge.poolId(), challenge.username())).then().statusCode(200);
    }

    private static Response answer(NewPasswordChallenge challenge) {
        return cognitoAction("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"NEW_PASSWORD_REQUIRED","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"%s","NEW_PASSWORD":"%s"}}
                """.formatted(challenge.clientId(), challenge.session(), challenge.username(), CHOSEN_PASSWORD));
    }

    private static void createTemporaryUser(String poolId, String username) {
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","TemporaryPassword":"%s","MessageAction":"SUPPRESS"}
                """.formatted(poolId, username, PASSWORD)).then().statusCode(200);
    }

    private static void createUser(String poolId, String username, String email) {
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","MessageAction":"SUPPRESS",
                 "UserAttributes":[{"Name":"email","Value":"%s"}]}
                """.formatted(poolId, username, email)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}
                """.formatted(poolId, username, PASSWORD)).then().statusCode(200);
    }

    private static void createUser(String poolId, String username) {
        cognitoAction("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","MessageAction":"SUPPRESS",
                 "UserAttributes":[{"Name":"email","Value":"%s@example.com"}]}
                """.formatted(poolId, username, username)).then().statusCode(200);
        cognitoAction("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}
                """.formatted(poolId, username, PASSWORD)).then().statusCode(200);
    }

    private static JsonNode signIn(String poolId, String clientId, String username) throws Exception {
        return cognitoJson("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(clientId, username, PASSWORD)).path("AuthenticationResult");
    }

    private static Response refreshWith(String clientId, String refreshToken) {
        return cognitoAction("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"REFRESH_TOKEN_AUTH","AuthParameters":{"REFRESH_TOKEN":"%s"}}
                """.formatted(clientId, refreshToken));
    }

    /** A CUSTOM_AUTH challenge session of a deleted user does not answer for a user of the same name. */
    @Test
    void aDeletedUsersCustomChallengeSessionDoesNotAnswerForTheNewUser() throws Exception {
        String id = UUID.randomUUID().toString();
        String define = "arn:aws:lambda:us-east-1:000000000000:function:define-" + id;
        String verify = "arn:aws:lambda:us-east-1:000000000000:function:verify-" + id;
        String poolId = cognitoJson("CreateUserPool", MAPPER.writeValueAsString(Map.of(
                "PoolName", "RecreatedCustomPool-" + id,
                "LambdaConfig", Map.of("DefineAuthChallenge", define, "VerifyAuthChallengeResponse", verify))))
                .path("UserPool").path("Id").asString();
        String clientId = cognitoJson("CreateUserPoolClient", MAPPER.writeValueAsString(Map.of(
                "UserPoolId", poolId, "ClientName", "app", "ExplicitAuthFlows", List.of("ALLOW_CUSTOM_AUTH"))))
                .path("UserPoolClient").path("ClientId").asString();
        String username = "custom-" + System.nanoTime();
        createUser(poolId, username);
        when(lambdaService.invoke(anyString(), eq(define), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, MAPPER.writeValueAsBytes(Map.of(
                        "response", Map.of("challengeName", "CUSTOM_CHALLENGE"))), null, "request"));
        when(lambdaService.invoke(anyString(), eq(verify), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, MAPPER.writeValueAsBytes(Map.of(
                        "response", Map.of("answerCorrect", true))), null, "request"));
        String session = cognitoJson("InitiateAuth", MAPPER.writeValueAsString(Map.of(
                "ClientId", clientId, "AuthFlow", "CUSTOM_AUTH", "AuthParameters", Map.of("USERNAME", username))))
                .path("Session").asString();

        cognitoAction("AdminDeleteUser", MAPPER.writeValueAsString(Map.of(
                "UserPoolId", poolId, "Username", username))).then().statusCode(200);
        createUser(poolId, username);

        cognitoAction("RespondToAuthChallenge", MAPPER.writeValueAsString(Map.of(
                "ClientId", clientId, "ChallengeName", "CUSTOM_CHALLENGE", "Session", session,
                "ChallengeResponses", Map.of("USERNAME", username, "ANSWER", "blue"))))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid session for the user."));
    }
}
