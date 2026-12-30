package io.floci.aws.services.bedrockagentcore;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * AgentCore's inbound auth under IAM enforcement. The developer guide: "An AgentCore Runtime can support either IAM
 * SigV4 or JWT Bearer Token based inbound auth, but not both simultaneously". A runtime or harness configured with a
 * {@code customJWTAuthorizer} is invoked with a bearer token, which IAM leaves to it and its authorizer checks; one
 * taking SigV4 is not.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockAgentCoreInboundAuthIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ROLE = "arn:aws:iam::000000000000:role/agent";
    /** A user pool, one of its users' access tokens, and an authorizer that takes the tokens of the pool's client. */
    private static String pool;
    private static String jwtAuthorizer;
    private static String bearer;

    @BeforeEach
    void createUserPool() {
        pool = cognito("CreateUserPool", "{\"PoolName\": \"agentcore-inbound\"}").extract().path("UserPool.Id");
        String client = client("agents");
        cognito("AdminCreateUser", """
                {"UserPoolId": "%s", "Username": "caller", "MessageAction": "SUPPRESS"}""".formatted(pool));
        cognito("AdminSetUserPassword", """
                {"UserPoolId": "%s", "Username": "caller", "Password": "Passw0rd!x", "Permanent": true}"""
                .formatted(pool));
        jwtAuthorizer = authorizer(client);
        bearer = bearer(client);
    }

    @AfterEach
    void deleteUserPool() {
        cognito("DeleteUserPool", "{\"UserPoolId\": \"" + pool + "\"}");
    }

    private static String client(String name) {
        return cognito("CreateUserPoolClient", """
                {"UserPoolId": "%s", "ClientName": "%s", "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH",
                  "ALLOW_REFRESH_TOKEN_AUTH"]}""".formatted(pool, name)).extract().path("UserPoolClient.ClientId");
    }

    private static String authorizer(String client) {
        return """
                {"customJWTAuthorizer": {"discoveryUrl":
                  "https://cognito-idp.us-east-1.amazonaws.com/%s/.well-known/openid-configuration",
                  "allowedClients": ["%s"]}}""".formatted(pool, client);
    }

    private static String bearer(String client) {
        return "Bearer " + cognito("InitiateAuth", """
                {"ClientId": "%s", "AuthFlow": "USER_PASSWORD_AUTH",
                 "AuthParameters": {"USERNAME": "caller", "PASSWORD": "Passw0rd!x"}}""".formatted(client))
                .extract().path("AuthenticationResult.AccessToken");
    }

    private static ValidatableResponse cognito(String operation, String body) {
        return given().contentType("application/x-amz-json-1.1").header("Authorization", auth(ADMIN, "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + operation).body(body)
                .when().post("/").then().statusCode(200);
    }

    @Test
    void aRuntimeTakingJwtBearerTokensIsInvokedWithOne() {
        String arn = createRuntime(jwtAuthorizer);

        invokeRuntime(arn, null, bearer)
                .statusCode(200)
                .body("output", equalTo("yes"));
    }

    /** The guide: the authorizer "validates JSON Web Tokens (JWTs) before allowing access to agents or gateways". */
    @Test
    void aTokenTheAuthorizerDoesNotTakeInvokesNothing() {
        String runtime = createRuntime(jwtAuthorizer);
        String harness = createHarness(jwtAuthorizer);
        String altered = bearer.substring(0, bearer.lastIndexOf('.') + 1) + "c2lnbmF0dXJl";

        for (String refused : List.of(altered, bearer(client("websites")), "Bearer opaque")) {
            invokeRuntime(runtime, null, refused)
                    .statusCode(401)
                    .body("__type", equalTo("UnrecognizedClientException"))
                    .body("message", equalTo("Invalid inbound token"));
            invokeHarness(harness, null, refused)
                    .statusCode(401)
                    .body(containsString("UnrecognizedClientException"), containsString("Invalid inbound token"));
        }
    }

    /** It is no parameter of the operation: the request is DEFAULT's, not version 1's, which has no authorizer. */
    @Test
    void aQualifierInAnotherCaseIsNoneAndTheDefaultEndpointsAuthorizerDecides() {
        String runtime = createRuntime(null);
        pinVersionOneAndUpdateTo(jwtAuthorizer, runtime);
        String harness = createHarness(jwtAuthorizer);

        given().contentType("application/json").header("Authorization", "Bearer opaque")
                .queryParam("Qualifier", "pinned").body("{}")
                .when().post("/runtimes/" + runtime + "/invocations")
                .then().statusCode(401);
        given().contentType("application/json").header("Authorization", bearer)
                .queryParam("Qualifier", "pinned").body("{}")
                .when().post("/runtimes/" + runtime + "/invocations")
                .then().statusCode(200);
        // Sent in both spellings, the one of the operation is pinned's, and what DEFAULT admits is no key to it.
        given().contentType("application/json").header("Authorization", bearer)
                .queryParam("Qualifier", "other").queryParam("qualifier", "pinned").body("{}")
                .when().post("/runtimes/" + runtime + "/invocations")
                .then().statusCode(401);
        given().contentType("application/json").header("Authorization", "Bearer opaque")
                .queryParam("harnessArn", harness).queryParam("Qualifier", "other").body("{}")
                .when().post("/harnesses/invoke")
                .then().statusCode(401);
    }

    @Test
    void aRuntimeTakingSigV4RefusesABearerToken() {
        String arn = createRuntime(null);

        invokeRuntime(arn, null, bearer)
                .statusCode(400)
                .body("__type", equalTo("IncompleteSignatureException"));
    }

    @Test
    void aRuntimeTakingJwtBearerTokensRefusesASignedRequest() {
        String signed = auth(ADMIN, "bedrock-agentcore");
        String arn = createRuntime(null);
        invokeRuntime(arn, null, signed).statusCode(200);
        pinVersionOneAndUpdateTo(jwtAuthorizer, arn);

        invokeRuntime(arn, "pinned", signed).statusCode(200);
        for (String qualifier : new String[]{null, "DEFAULT"}) {
            invokeRuntime(arn, qualifier, signed)
                    .statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", equalTo("Authorization method mismatch"));
        }
    }

    /** Its current version runs, so the name of another endpoint opens it no more than it does to a token. */
    @Test
    void aHarnessTakingJwtBearerTokensRefusesASignedRequest() {
        String signed = auth(ADMIN, "bedrock-agentcore");
        String jwtHarness = createHarness(jwtAuthorizer);

        invokeHarness(createHarness(null), null, signed).statusCode(200);
        for (String qualifier : new String[]{null, "DEFAULT", "other"}) {
            invokeHarness(jwtHarness, qualifier, signed)
                    .statusCode(403)
                    .body(containsString("AccessDeniedException"), containsString("Authorization method mismatch"));
        }
    }

    @Test
    void anUnsignedInvocationIsRefused() {
        String arn = createRuntime(jwtAuthorizer);

        given()
                .contentType("application/json")
                .body("{\"prompt\":\"hi\"}")
        .when()
                .post("/runtimes/" + arn + "/invocations")
        .then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "MissingAuthenticationTokenException");
    }

    @Test
    void theDefaultEndpointServesTheNewestVersionsInboundAuth() {
        // "When you update your AgentCore Runtime, a new version is created but the DEFAULT endpoint automatically
        // updates to reference it", while an endpoint created on version 1 keeps serving version 1.
        String arn = createRuntime(null);
        pinVersionOneAndUpdateTo(jwtAuthorizer, arn);

        invokeRuntime(arn, null, bearer).statusCode(200);
        invokeRuntime(arn, "DEFAULT", bearer).statusCode(200);
        invokeRuntime(arn, "pinned", bearer)
                .statusCode(400)
                .body("__type", equalTo("IncompleteSignatureException"));
    }

    @Test
    void aHarnessTakingJwtBearerTokensIsInvokedWithOne() {
        String jwtHarness = createHarness(jwtAuthorizer);
        String sigV4Harness = createHarness(null);

        invokeHarness(jwtHarness, null).statusCode(200);
        invokeHarness(jwtHarness, "DEFAULT").statusCode(200);
        invokeHarness(sigV4Harness, null)
                .statusCode(400)
                .body(containsString("IncompleteSignatureException"));
    }

    @Test
    void aHarnessEndpointThatServesNoVersionTakesNoBearerToken() {
        String jwtHarness = createHarness(jwtAuthorizer);

        invokeHarness(jwtHarness, "other")
                .statusCode(400)
                .body(containsString("IncompleteSignatureException"));
    }

    private static void pinVersionOneAndUpdateTo(String authorizer, String arn) {
        String id = arn.substring(arn.indexOf("runtime/") + "runtime/".length());
        given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body("{\"name\": \"pinned\", \"agentRuntimeVersion\": \"1\"}")
                .when().put("/runtimes/" + id + "/runtime-endpoints/")
                .then().statusCode(202);
        given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body(runtimeBody(null, authorizer))
                .when().put("/runtimes/" + id + "/")
                .then().statusCode(202);
    }

    private static String createRuntime(String authorizer) {
        return given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body(runtimeBody("inbound_" + UUID.randomUUID().toString().substring(0, 8), authorizer))
                .when().put("/runtimes/")
                .then().statusCode(202)
                .extract().path("agentRuntimeArn");
    }

    private static String runtimeBody(String name, String authorizer) {
        return "{" + (name == null ? "" : "\"agentRuntimeName\": \"" + name + "\", ")
                + "\"agentRuntimeArtifact\": {\"containerConfiguration\": {\"containerUri\": \"x:latest\"}},"
                + " \"networkConfiguration\": {\"networkMode\": \"PUBLIC\"}, \"roleArn\": \"" + ROLE + "\""
                + (authorizer == null ? "" : ", \"authorizerConfiguration\": " + authorizer) + "}";
    }

    private static ValidatableResponse invokeRuntime(String arn, String qualifier, String authorization) {
        return given()
                .header("Authorization", authorization)
                .queryParams(qualifier == null ? Map.of() : Map.of("qualifier", qualifier))
                .contentType("application/json")
                .body("{\"prompt\":\"hi\"}")
        .when()
                .post("/runtimes/" + arn + "/invocations")
        .then();
    }

    private static String createHarness(String authorizer) {
        return given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body("{\"harnessName\": \"inbound_" + UUID.randomUUID().toString().substring(0, 8)
                        + "\", \"executionRoleArn\": \"" + ROLE + "\""
                        + (authorizer == null ? "" : ", \"authorizerConfiguration\": " + authorizer) + "}")
                .when().post("/harnesses")
                .then().statusCode(201)
                .extract().path("harness.arn");
    }

    private static ValidatableResponse invokeHarness(String harnessArn, String qualifier) {
        return invokeHarness(harnessArn, qualifier, bearer);
    }

    private static ValidatableResponse invokeHarness(String harnessArn, String qualifier, String authorization) {
        return given()
                .header("Authorization", authorization)
                .header("X-Amzn-Bedrock-AgentCore-Runtime-Session-Id", "session-0123456789abcdef0123456789abcdef")
                .queryParam("harnessArn", harnessArn)
                .queryParams(qualifier == null ? Map.of() : Map.of("qualifier", qualifier))
                .contentType("application/json")
                .body("{\"messages\": [{\"role\": \"user\", \"content\": [{\"text\": \"Hi\"}]}]}")
        .when()
                .post("/harnesses/invoke")
        .then();
    }
}
