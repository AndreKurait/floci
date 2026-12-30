package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a risk configuration needs and refuses, and the modes and addresses under which its blocked ranges count: these
 * requests come from loopback. {@link CognitoRiskConfigurationIntegrationTest} has the settings themselves.
 */
@QuarkusTest
class CognitoThreatProtectionIntegrationTest {

    private static final String PASSWORD = "Password123!";
    private static final String HERE = "\"127.0.0.0/8\", \"::1/128\"";
    private static final String BLOCKED = "Request not allowed due to security reasons.";
    private static final String ELSEWHERE = "\"192.0.2.0/24\"";

    private String pool;
    private String client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void aPoolThatEnforcesThreatProtectionAndAUser() throws Exception {
        pool = cognitoJson("CreateUserPool", "{\"PoolName\": \"risk\", " + mode("ENFORCED") + "}")
                .path("UserPool").path("Id").asString();
        client = client("");
        done("AdminCreateUser", "\"Username\": \"user\", \"MessageAction\": \"SUPPRESS\"");
        done("AdminSetUserPassword", "\"Username\": \"user\", \"Permanent\": true, \"Password\": \"" + PASSWORD + "\"");
    }

    private static String mode(String mode) {
        return "\"UserPoolTier\": \"PLUS\", \"UserPoolAddOns\": {\"AdvancedSecurityMode\": \"" + mode + "\"}";
    }

    private String client(String settings) throws Exception {
        return cognitoJson("CreateUserPoolClient", """
                {"UserPoolId": "%s", "ClientName": "app", "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH",
                 "ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH", "ALLOW_CUSTOM_AUTH"]%s}
                """.formatted(pool, settings)).path("UserPoolClient").path("ClientId").asString();
    }

    @Test
    void aClientsOwnConfigurationStandsBesideThePoolsUntilItIsReset() throws Exception {
        String credentials = "\"CompromisedCredentialsRiskConfiguration\": {\"EventFilter\": [\"SIGN_UP\"], "
                + "\"Actions\": {\"EventAction\": \"BLOCK\"}}";
        String takeover = """
                "AccountTakeoverRiskConfiguration": {
                "Actions": {"HighAction": {"Notify": true, "EventAction": "BLOCK"}},
                "NotifyConfiguration": {"From": "risk-sender@example.com", "BlockEmail": {"Subject": "Blocked",
                "TextBody": "We blocked {username}"}, "SourceArn":
                "arn:aws:ses:us-east-1:000000000000:identity/risk-sender@example.com"}}""";
        given().formParam("Action", "VerifyEmailIdentity").formParam("EmailAddress", "risk-sender@example.com")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260101/us-east-1/email/aws4_request")
                .when().post("/").then().statusCode(200);
        JsonNode set = done("SetRiskConfiguration", credentials + ", " + takeover).path("RiskConfiguration");
        assertEquals(pool, set.path("UserPoolId").asString());
        assertTrue(set.path("ClientId").isMissingNode());
        assertTrue(set.path("LastModifiedDate").isNumber());
        assertEquals("BLOCK", set.at("/AccountTakeoverRiskConfiguration/Actions/HighAction/EventAction").asString());
        assertEquals(set, described(""));
        assertTrue(described(ofClient()).isMissingNode(), "the client has none of its own");

        done("SetRiskConfiguration", ofClient() + ", " + blocked(ELSEWHERE));
        assertEquals("192.0.2.0/24", described(ofClient()).at("/RiskExceptionConfiguration/BlockedIPRangeList/0")
                .asString());
        assertEquals(set, described(""));

        done("UpdateUserPoolClient", ofClient() + ", \"ClientName\": \"renamed\"");
        done("UpdateUserPool", mode("AUDIT"));
        assertEquals(1, described(ofClient()).at("/RiskExceptionConfiguration/BlockedIPRangeList").size());
        done("SetRiskConfiguration", ofClient());
        assertTrue(described(ofClient()).isMissingNode());
        done("SetRiskConfiguration", blocked(ELSEWHERE));
        assertTrue(described("").path("AccountTakeoverRiskConfiguration").isMissingNode(), "a set replaces the whole");
        done("SetRiskConfiguration", "");
        assertTrue(described("").isMissingNode());
    }

    private static String blocked(String ranges) {
        return "\"RiskExceptionConfiguration\": {\"BlockedIPRangeList\": [" + ranges + "]}";
    }

    private JsonNode described(String client) throws Exception {
        return done("DescribeRiskConfiguration", client).path("RiskConfiguration");
    }

    @Test
    void aConfigurationThatCannotStandIsRefused() {
        for (String refused : List.of(blocked("\"192.0.2.1\""), blocked("\"192.0.2.0/33\""), blocked("\"host/24\""),
                "\"RiskExceptionConfiguration\": {\"SkippedIPRangeList\": [\"\"]}",
                "\"CompromisedCredentialsRiskConfiguration\": {}",
                "\"CompromisedCredentialsRiskConfiguration\": {\"Actions\": {\"EventAction\": \"WARN\"}}",
                "\"AccountTakeoverRiskConfiguration\": {\"Actions\": {\"LowAction\": {\"EventAction\": \"BLOCK\"}}}",
                "\"AccountTakeoverRiskConfiguration\": {\"Actions\": {}, \"NotifyConfiguration\": {\"SourceArn\": "
                        + "\"arn:aws:ses:ap-northeast-3:000000000000:identity/risk-sender@example.com\"}}")) {
            assertRefused("InvalidParameterException", call("SetRiskConfiguration", refused));
        }
        assertRefused("ResourceNotFoundException", call("SetRiskConfiguration", "\"ClientId\": \"none\""));
    }

    @Test
    void settingsAreKeptWithoutThreatProtectionAndBlockNobodyUntilItIsOn() throws Exception {
        done("UpdateUserPool", mode("OFF"));
        assertTrue(described("").isMissingNode());
        for (String action : List.of("NO_ACTION", "BLOCK")) {
            done("SetRiskConfiguration", "\"CompromisedCredentialsRiskConfiguration\": {\"Actions\": "
                    + "{\"EventAction\": \"" + action + "\"}}");
            assertEquals(action, described("").at("/CompromisedCredentialsRiskConfiguration/Actions/EventAction")
                    .asString());
        }
        done("SetRiskConfiguration", "\"AccountTakeoverRiskConfiguration\": {\"Actions\": {\"HighAction\": "
                + "{\"Notify\": false, \"EventAction\": \"BLOCK\"}}}");
        assertEquals("BLOCK", described("").at("/AccountTakeoverRiskConfiguration/Actions/HighAction/EventAction")
                .asString());

        done("SetRiskConfiguration", blocked(HERE));
        assertEquals(2, described("").at("/RiskExceptionConfiguration/BlockedIPRangeList").size());
        signIn(client, "").then().statusCode(200);

        done("UpdateUserPool", mode("ENFORCED"));
        assertBlocked(signIn(client, ""));
    }

    @Test
    void anAddressThePoolAlwaysBlocksNeitherSignsInNorUp() throws Exception {
        String refresh = signIn(client, "").then().statusCode(200).extract()
                .path("AuthenticationResult.RefreshToken");
        done("SetRiskConfiguration", blocked(HERE));

        assertBlocked(signIn(client, ""));
        assertRefused("InvalidParameterException", signIn(client, reported("UserContextData", "192.0.2.1")));
        assertBlocked(call("SignUp", ofClient() + ", \"Username\": \"new\", \"Password\": \"" + PASSWORD + "\""));
        assertBlocked(call("RespondToAuthChallenge", ofClient()
                + ", \"ChallengeName\": \"SMS_MFA\", \"Session\": \"" + "s".repeat(20) + "\""));
        assertBlocked(call("AdminRespondToAuthChallenge", ofClient()
                + ", \"ChallengeName\": \"SMS_MFA\", \"Session\": \"" + "s".repeat(20) + "\""));
        call("InitiateAuth", ofClient() + ", \"AuthFlow\": \"REFRESH_TOKEN_AUTH\", \"AuthParameters\": "
                + "{\"REFRESH_TOKEN\": \"" + refresh + "\"}").then().statusCode(200);
        assertRefused("UserNotFoundException", call("AdminGetUser", "\"Username\": \"new\""));

        done("UpdateUserPool", mode("AUDIT"));
        signIn(client, "").then().statusCode(200);
        done("UpdateUserPool", mode("ENFORCED"));
        assertBlocked(signIn(client, ""));
        done("SetRiskConfiguration", ofClient() + ", " + blocked(ELSEWHERE));
        signIn(client, "").then().statusCode(200);
    }

    @Test
    void theAddressIsTheOneTheApplicationMayReport() throws Exception {
        done("SetRiskConfiguration", blocked(ELSEWHERE));
        assertBlocked(adminSignIn(reported("ContextData", "192.0.2.7")));
        assertBlocked(adminSignIn(reported("ContextData", "somewhere")));
        adminSignIn(reported("ContextData", "198.51.100.7")).then().statusCode(200);
        adminSignIn("").then().statusCode(200);
        done("SetRiskConfiguration", ofClient() + ", " + blocked(HERE));
        assertBlocked(adminSignIn(""));
        adminSignIn(reported("ContextData", "192.0.2.7")).then().statusCode(200);
        done("SetRiskConfiguration", ofClient());

        assertRefused("InvalidParameterException", signIn(client, reported("UserContextData", "192.0.2.7")));
        JsonNode reporting = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId": "%s", "ClientName": "server", "GenerateSecret": true,
                 "EnablePropagateAdditionalUserContextData": true, "ExplicitAuthFlows": ["ALLOW_USER_PASSWORD_AUTH"]}
                """.formatted(pool)).path("UserPoolClient");
        String server = reporting.path("ClientId").asString();
        String hash = ", \"SECRET_HASH\": \"" + CognitoSecretHashTestHelper.secretHash(server,
                reporting.path("ClientSecret").asString(), "user") + "\"";
        assertBlocked(signIn(server, hash, reported("UserContextData", "192.0.2.7")));
        signIn(server, hash, reported("UserContextData", "198.51.100.7")).then().statusCode(200);
    }

    @Test
    void customAuthenticationFollowsItsOwnModeWhereThePoolGivesItOne() throws Exception {
        done("SetRiskConfiguration", blocked(HERE));
        String custom = ofClient() + ", \"AuthFlow\": \"CUSTOM_AUTH\", \"AuthParameters\": {\"USERNAME\": \"user\"}";
        assertBlocked(call("InitiateAuth", custom));
        done("UpdateUserPool", "\"UserPoolTier\": \"PLUS\", \"UserPoolAddOns\": {"
                + "\"AdvancedSecurityMode\": \"ENFORCED\", "
                + "\"AdvancedSecurityAdditionalFlows\": {\"CustomAuthMode\": \"AUDIT\"}}");
        // Past the check of the address, the pool has no trigger that defines a challenge.
        assertFalse(call("InitiateAuth", custom).asString().contains(BLOCKED));
        assertBlocked(signIn(client, ""));
    }

    private String ofClient() {
        return "\"ClientId\": \"" + client + "\"";
    }

    private static String reported(String member, String address) {
        return ", \"" + member + "\": {\"IpAddress\": \"" + address + "\"}";
    }

    private Response signIn(String app, String more) {
        return signIn(app, "", more);
    }

    private static Response signIn(String app, String parameter, String more) {
        return cognitoAction("InitiateAuth", "{\"ClientId\": \"" + app + "\", \"AuthFlow\": \"USER_PASSWORD_AUTH\", "
                + "\"AuthParameters\": {\"USERNAME\": \"user\", \"PASSWORD\": \"" + PASSWORD + "\"" + parameter + "}"
                + more + "}");
    }

    private Response adminSignIn(String more) {
        return call("AdminInitiateAuth", ofClient() + ", \"AuthFlow\": \"ADMIN_USER_PASSWORD_AUTH\", "
                + "\"AuthParameters\": {\"USERNAME\": \"user\", \"PASSWORD\": \"" + PASSWORD + "\"}" + more);
    }

    private Response call(String action, String members) {
        return cognitoAction(action, "{\"UserPoolId\": \"" + pool + "\"" + (members.isEmpty() ? "" : ", " + members)
                + "}");
    }

    private JsonNode done(String action, String members) throws Exception {
        return cognitoJson(action, "{\"UserPoolId\": \"" + pool + "\"" + (members.isEmpty() ? "" : ", " + members)
                + "}");
    }

    private static void assertBlocked(Response response) {
        response.then().statusCode(400).body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo(BLOCKED));
    }

    private static void assertRefused(String code, Response response) {
        response.then().statusCode(400).body("__type", equalTo(code)).body("message", notNullValue());
    }
}
