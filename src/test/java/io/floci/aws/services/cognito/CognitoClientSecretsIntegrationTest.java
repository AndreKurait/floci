package io.floci.aws.services.cognito;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.floci.aws.services.cognito.CognitoSecretHashTestHelper.secretHash;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/** An app client with a secret is served with any secret it has now, and with nothing else. */
@QuarkusTest
class CognitoClientSecretsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String PASSWORD = "Perm1234!";
    private static final String USER = "alice";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String pool;
    private String client;
    /** The secret the client was created with, and its ID. */
    private String first;
    private String firstId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTheClient() {
        pool = send("CreateUserPool", "{\"PoolName\":\"client-secrets\"}").statusCode(200)
                .extract().path("UserPool.Id");
        cleanup.register(() -> send("DeleteUserPool", "{\"UserPoolId\":\"" + pool + "\"}").statusCode(200));
        ValidatableResponse created = send("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"server","GenerateSecret":true,
                "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH","ALLOW_REFRESH_TOKEN_AUTH"]}""".formatted(pool))
                .statusCode(200);
        client = created.extract().path("UserPoolClient.ClientId");
        first = created.extract().path("UserPoolClient.ClientSecret");
        firstId = send("ListUserPoolClientSecrets", ofTheClient("")).statusCode(200)
                .extract().path("ClientSecrets[0].ClientSecretId");
        send("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","MessageAction":"SUPPRESS"}""".formatted(pool, USER))
                .statusCode(200);
        send("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}""".formatted(pool, USER, PASSWORD))
                .statusCode(200);
    }

    @Test
    void aSignInTakesTheHashOfEitherSecretAndNoneOfTheDeletedOne() {
        String second = addSecret();
        signIn(hash(first)).statusCode(200);
        signIn(hash(second)).statusCode(200);

        deleteTheFirstSecret();

        signIn(hash(second)).statusCode(200).body("AuthenticationResult.AccessToken", notNullValue());
        hashRefused(signIn(hash(first)));
        hashMissing(signIn(null));
    }

    @Test
    void aRefreshGrantAndARevocationTakeEitherSecretAndNotTheDeletedOne() {
        String refreshToken = signIn(hash(first)).statusCode(200).extract().path("AuthenticationResult.RefreshToken");
        String second = addSecret();
        refreshGrant(refreshToken, first).statusCode(200);
        refreshGrant(refreshToken, second).statusCode(200);

        deleteTheFirstSecret();

        refreshGrant(refreshToken, second).statusCode(200).body("access_token", notNullValue());
        refreshGrant(refreshToken, first).statusCode(400).body("error", equalTo("invalid_client"));
        refreshGrant(refreshToken, null).statusCode(400).body("error", equalTo("invalid_client"));
        revoke(refreshToken, first).statusCode(403);
        revoke(refreshToken, null).statusCode(403);
        refreshGrant(refreshToken, second).statusCode(200);
        revoke(refreshToken, second).statusCode(200);
        refreshGrant(refreshToken, second).statusCode(400).body("error", equalTo("invalid_grant"));
    }

    private String addSecret() {
        return send("AddUserPoolClientSecret", ofTheClient("")).statusCode(200)
                .extract().path("ClientSecretDescriptor.ClientSecretValue");
    }

    private void deleteTheFirstSecret() {
        send("DeleteUserPoolClientSecret", ofTheClient(",\"ClientSecretId\":\"" + firstId + "\"")).statusCode(200);
    }

    private String ofTheClient(String more) {
        return "{\"UserPoolId\":\"" + pool + "\",\"ClientId\":\"" + client + "\"" + more + "}";
    }

    private String hash(String secret) {
        return secretHash(client, secret, USER);
    }

    private ValidatableResponse signIn(String hash) {
        return send("InitiateAuth", """
                {"AuthFlow":"USER_PASSWORD_AUTH","ClientId":"%s",
                "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"%s}}"""
                .formatted(client, USER, PASSWORD, member("SECRET_HASH", hash)));
    }

    private ValidatableResponse revoke(String refreshToken, String secret) {
        return send("RevokeToken", """
                {"ClientId":"%s","Token":"%s"%s}""".formatted(client, refreshToken, member("ClientSecret", secret)));
    }

    private ValidatableResponse refreshGrant(String refreshToken, String secret) {
        return given().formParam("grant_type", "refresh_token").formParam("client_id", client)
                .formParam("refresh_token", refreshToken).formParam("client_secret", secret == null ? "" : secret)
                .when().post("/cognito-idp/oauth2/token").then();
    }

    private void hashMissing(ValidatableResponse response) {
        response.statusCode(400).body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Client " + client
                        + " is configured with secret but SECRET_HASH was not received"));
    }

    private void hashRefused(ValidatableResponse response) {
        response.statusCode(400).body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("Unable to verify secret hash for client " + client));
    }

    private static String member(String name, String value) {
        return value == null ? "" : ",\"" + name + "\":\"" + value + "\"";
    }

    private static ValidatableResponse send(String operation, String body) {
        return CognitoRequests.send(ACCOUNT, operation, body);
    }
}
