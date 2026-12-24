package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.SesMailbox;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A user deleted and created again under the same name does not inherit the deleted user's tokens: an access token
 * names the deleted user's {@code sub}, and a refresh token issued before the deletion is refused once the name is
 * taken again. While no user of the name exists, the answers are the ones they always were.
 */
@QuarkusTest
class CognitoRecreatedUserIntegrationTest {

    private static final String PASSWORD = "Perm1234!";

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
                .body("__type", equalTo("CodeMismatchException"));
        cognitoAction("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                 "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"}}
                """.formatted(clientId, username, PASSWORD)).then().statusCode(200);
    }

    /** A NEW_PASSWORD_REQUIRED session of a deleted user does not answer for a user of the same name. */
    @Test
    void aDeletedUsersNewPasswordSessionDoesNotAnswerForTheNewUser() throws Exception {
        String poolId = cognitoJson("CreateUserPool", """
                {"PoolName":"RecreatedSessionPool"}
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
        String session = challenge.path("Session").asString();

        cognitoAction("AdminDeleteUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(poolId, username)).then().statusCode(200);
        createUser(poolId, username);

        cognitoAction("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"NEW_PASSWORD_REQUIRED","Session":"%s",
                 "ChallengeResponses":{"USERNAME":"%s","NEW_PASSWORD":"Other-Passw0rd!"}}
                """.formatted(clientId, session, username))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Invalid session for the user."));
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
}
