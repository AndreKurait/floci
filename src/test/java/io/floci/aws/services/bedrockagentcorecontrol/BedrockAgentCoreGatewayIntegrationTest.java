package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BedrockAgentCoreGatewayIntegrationTest {

    private static final String CREATE = """
            {"name":"myGateway","authorizerType":"AWS_IAM","roleArn":"arn:aws:iam::000000000000:role/gw"}""";

    private static String gatewayId;
    private static String targetId;

    @Test
    @Order(1)
    void createGateway() {
        gatewayId = given()
                .contentType("application/json")
                .body(CREATE)
                .when()
                .post("/gateways/")
                .then()
                .statusCode(202)
                .body("gatewayId", notNullValue())
                .body("gatewayArn", containsString(":gateway/"))
                .body("status", equalTo("READY"))
                .body("workloadIdentityDetails.workloadIdentityArn", notNullValue())
                .extract()
                .path("gatewayId");
    }

    @Test
    @Order(2)
    void getAndListGateway() {
        given()
                .when()
                .get("/gateways/" + gatewayId + "/")
                .then()
                .statusCode(200)
                .body("name", equalTo("myGateway"))
                .body("protocolType", equalTo("MCP"));

        given()
                .when()
                .get("/gateways/")
                .then()
                .statusCode(200)
                .body("items.gatewayId", hasItem(gatewayId));
    }

    @Test
    @Order(3)
    void listGatewaysAcceptsMaxResultsUpTo1000() {
        given()
                .queryParam("maxResults", 101)
                .when()
                .get("/gateways/")
                .then()
                .statusCode(200)
                .body("items.gatewayId", hasItem(gatewayId));

        given()
                .queryParam("maxResults", 500)
                .when()
                .get("/gateways/")
                .then()
                .statusCode(200)
                .body("items.gatewayId", hasItem(gatewayId));

        given()
                .queryParam("maxResults", 1000)
                .when()
                .get("/gateways/")
                .then()
                .statusCode(200)
                .body("items.gatewayId", hasItem(gatewayId));
    }

    @Test
    @Order(4)
    void listGatewaysRejectsInvalidMaxResults() {
        given()
                .queryParam("maxResults", 0)
                .when()
                .get("/gateways/")
                .then()
                .statusCode(400)
                .body("message",
                        containsString("maxResults must be between 1 and 1000"));

        given()
                .queryParam("maxResults", 1001)
                .when()
                .get("/gateways/")
                .then()
                .statusCode(400)
                .body("message",
                        containsString("maxResults must be between 1 and 1000"));
    }

    @Test
    @Order(5)
    void createAndGetTarget() {
        targetId = given()
                .contentType("application/json")
                .body("""
                        {"name":"t1","targetConfiguration":{"mcp":{"lambda":{}}}}
                        """)
                .when()
                .post("/gateways/" + gatewayId + "/targets/")
                .then()
                .statusCode(202)
                .body("targetId", notNullValue())
                .body("gatewayArn", containsString(":gateway/"))
                .extract()
                .path("targetId");

        given()
                .when()
                .get("/gateways/" + gatewayId + "/targets/" + targetId + "/")
                .then()
                .statusCode(200)
                .body("targetId", equalTo(targetId))
                .body("targetConfiguration.mcp.lambda", notNullValue());

        given()
                .when()
                .get("/gateways/" + gatewayId + "/targets/")
                .then()
                .statusCode(200)
                .body("items.targetId", hasItem(targetId));
    }

    @Test
    @Order(6)
    void listGatewayTargetsAcceptsMaxResultsUpTo1000() {
        given()
                .queryParam("maxResults", 101)
                .when()
                .get("/gateways/" + gatewayId + "/targets/")
                .then()
                .statusCode(200)
                .body("items.targetId", hasItem(targetId));

        given()
                .queryParam("maxResults", 500)
                .when()
                .get("/gateways/" + gatewayId + "/targets/")
                .then()
                .statusCode(200)
                .body("items.targetId", hasItem(targetId));

        given()
                .queryParam("maxResults", 1000)
                .when()
                .get("/gateways/" + gatewayId + "/targets/")
                .then()
                .statusCode(200)
                .body("items.targetId", hasItem(targetId));
    }

    @Test
    @Order(7)
    void listGatewayTargetsRejectsInvalidMaxResults() {
        given()
                .queryParam("maxResults", 0)
                .when()
                .get("/gateways/" + gatewayId + "/targets/")
                .then()
                .statusCode(400)
                .body("message",
                        containsString("maxResults must be between 1 and 1000"));

        given()
                .queryParam("maxResults", 1001)
                .when()
                .get("/gateways/" + gatewayId + "/targets/")
                .then()
                .statusCode(400)
                .body("message",
                        containsString("maxResults must be between 1 and 1000"));
    }

    @Test
    @Order(8)
    void updateGatewayAndTarget() {
        given()
                .contentType("application/json")
                .body("""
                        {
                          "name":"myGateway",
                          "authorizerType":"AWS_IAM",
                          "roleArn":"arn:aws:iam::000000000000:role/gw2",
                          "description":"updated gw"
                        }
                        """)
                .when()
                .put("/gateways/" + gatewayId + "/")
                .then()
                .statusCode(202);

        given()
                .when()
                .get("/gateways/" + gatewayId + "/")
                .then()
                .statusCode(200)
                .body("roleArn",
                        equalTo("arn:aws:iam::000000000000:role/gw2"))
                .body("description", equalTo("updated gw"));

        given()
                .contentType("application/json")
                .body("""
                        {
                          "targetConfiguration":{
                            "mcp":{
                              "lambda":{
                                "arn":"x"
                              }
                            }
                          },
                          "description":"t2"
                        }
                        """)
                .when()
                .put("/gateways/" + gatewayId + "/targets/" + targetId + "/")
                .then()
                .statusCode(202);

        given()
                .when()
                .get("/gateways/" + gatewayId + "/targets/" + targetId + "/")
                .then()
                .statusCode(200)
                .body("description", equalTo("t2"))
                .body("targetConfiguration.mcp.lambda.arn", equalTo("x"));
    }

    @Test
    void aGatewayHasTheSettingsItIsGivenAndLosesThoseAnUpdateLeavesOut() {
        String jwt = """
                "authorizerType": "CUSTOM_JWT", "authorizerConfiguration": {"customJWTAuthorizer": {"discoveryUrl":
                "https://idp.example.com/.well-known/openid-configuration", "allowedClients": ["web"]}},""";
        String id = post("/gateways/", """
                {"name": "configured", "roleArn": "arn:aws:iam::000000000000:role/gw", %s
                 "protocolConfiguration": {"mcp": {"instructions": "use it", "searchType": "SEMANTIC"}},
                 "interceptorConfigurations": [{"interceptor": {"lambda": {"arn":
                   "arn:aws:lambda:us-east-1:000000000000:function:check"}}, "interceptionPoints": ["REQUEST"]}],
                 "exceptionLevel": "DEBUG", "description": "first"}""".formatted(jwt)).statusCode(202)
                .body("name", equalTo("configured"))
                .body("createdAt", notNullValue())
                .body("authorizerConfiguration.customJWTAuthorizer.allowedClients[0]", equalTo("web"))
                .body("interceptorConfigurations[0].interceptionPoints[0]", equalTo("REQUEST"))
                .extract().path("gatewayId");
        gateway(id).body("protocolConfiguration.mcp.instructions", equalTo("use it"))
                .body("exceptionLevel", equalTo("DEBUG"))
                .body("workloadIdentityDetails.workloadIdentityArn", containsString(":workload-identity-directory/"));

        put("/gateways/" + id + "/", """
                {"name": "configured", "roleArn": "arn:aws:iam::000000000000:role/gw", %s
                 "wafConfiguration": {"failureMode": "FAIL_CLOSE"}}""".formatted(jwt)).statusCode(202);
        gateway(id).body("wafConfiguration.failureMode", equalTo("FAIL_CLOSE"))
                .body("authorizerType", equalTo("CUSTOM_JWT"))
                .body("$", not(hasKey("description")))
                .body("$", not(hasKey("protocolConfiguration")))
                .body("$", not(hasKey("exceptionLevel")));
        given().delete("/gateways/" + id + "/").then().statusCode(202);
    }

    @Test
    void aGatewaysNameIsItsOwnAndStays() {
        String token = "0123456789abcdef0123456789abcdef-gw";
        String settings = "\"authorizerType\": \"NONE\", \"roleArn\": \"arn:aws:iam::000000000000:role/gw\"}";
        String named = "{\"name\": \"alone\", " + settings;
        String again = named.replace("{", "{\"clientToken\": \"" + token + "\", ");
        String id = post("/gateways/", again).statusCode(202).extract().path("gatewayId");
        post("/gateways/", again).statusCode(202).body("gatewayId", equalTo(id));
        post("/gateways/", named).statusCode(409).body("__type", equalTo("ConflictException"));
        put("/gateways/" + id + "/", "{\"name\": \"other\", " + settings).statusCode(400);
        put("/gateways/" + id + "/", named.replace("NONE", "CUSTOM_JWT")).statusCode(400)
                .body("message", containsString("authorizerConfiguration"));
        put("/gateways/" + id + "/", named.replace("NONE", "OTHER")).statusCode(400)
                .body("message", containsString("authorizerType"));

        String targets = "/gateways/" + id + "/targets/";
        String target = post(targets, """
                {"name": "web", "targetConfiguration": {"http": {"agentcoreRuntime": {"arn": "x"}}},
                 "credentialProviderConfigurations": [{"credentialProviderType": "GATEWAY_IAM_ROLE"}],
                 "metadataConfiguration": {"allowedRequestHeaders": ["x-trace"]}}""").statusCode(202)
                .body("protocolType", equalTo("HTTP"))
                .body("credentialProviderConfigurations[0].credentialProviderType", equalTo("GATEWAY_IAM_ROLE"))
                .extract().path("targetId");
        String lambda = "{\"name\": \"web\", \"targetConfiguration\": {\"mcp\": {\"lambda\": {}}}}";
        post(targets, lambda).statusCode(409).body("__type", equalTo("ConflictException"));
        put(targets + target + "/", lambda.replace("web", "tools")).statusCode(202)
                .body("name", equalTo("tools"))
                .body("protocolType", equalTo("MCP"))
                .body("metadataConfiguration.allowedRequestHeaders[0]", equalTo("x-trace"));
        given().delete("/gateways/" + id + "/").then().statusCode(202);
    }

    // Catches: a gateway made or changed with a key AWS KMS can't encrypt with. AWS answers a create so for the
    // disabled key, the one waiting for its deletion and the asymmetric one.
    @Test
    void aGatewayIsEncryptedOnlyWithAnEnabledSymmetricKeyThatExists() {
        String id = post("/gateways/", keyed(null)).statusCode(202).extract().path("gatewayId");
        String disabled;
        Map<String, String> refusals = new LinkedHashMap<>();
        try (KmsClient kms = kms()) {
            disabled = kms.createKey().keyMetadata().arn();
            String pending = kms.createKey().keyMetadata().arn();
            String asymmetric = kms.createKey(create -> create.keySpec("ECC_NIST_P256").keyUsage("SIGN_VERIFY"))
                    .keyMetadata().arn();
            String missing = disabled.substring(0, disabled.lastIndexOf('/') + 1)
                    + "00000000-0000-0000-0000-000000000000";
            kms.disableKey(disable -> disable.keyId(disabled));
            kms.scheduleKeyDeletion(schedule -> schedule.keyId(pending).pendingWindowInDays(7));
            refusals.put(disabled, disabled + " is disabled.");
            refusals.put(pending, pending + " is pending deletion.");
            refusals.put(asymmetric,
                    asymmetric + " key usage is SIGN_VERIFY which is not valid for GenerateDataKey.");
            refusals.put(missing, "Key '" + missing + "' does not exist");
        }
        refusals.forEach((key, reason) -> {
            post("/gateways/", keyed(key).replace("keyed", "refused")).statusCode(403)
                    .header("X-Amzn-Errortype", "AccessDeniedException").body("message", equalTo(reason));
            put("/gateways/" + id + "/", keyed(key)).statusCode(403)
                    .header("X-Amzn-Errortype", "AccessDeniedException").body("message", equalTo(reason));
        });
        given().get("/gateways/").then().statusCode(200).body("items.name", not(hasItem("refused")));
        gateway(id).body("kmsKeyArn", nullValue());

        try (KmsClient kms = kms()) {
            kms.enableKey(enable -> enable.keyId(disabled));
            put("/gateways/" + id + "/", keyed(disabled)).statusCode(202);
            kms.disableKey(disable -> disable.keyId(disabled));
        }
        put("/gateways/" + id + "/", keyed(disabled).replace("{", "{\"description\": \"kept\", ")).statusCode(202);
        gateway(id).body("kmsKeyArn", equalTo(disabled)).body("description", equalTo("kept"));
        given().delete("/gateways/" + id + "/").then().statusCode(202);
    }

    private static String keyed(String kmsKeyArn) {
        return "{\"name\": \"keyed\", \"authorizerType\": \"NONE\", \"roleArn\": "
                + "\"arn:aws:iam::000000000000:role/gw\"" + (kmsKeyArn == null ? "}"
                : ", \"kmsKeyArn\": \"" + kmsKeyArn + "\"}");
    }

    private static KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), "000000000000", Region.US_EAST_1);
    }

    private static ValidatableResponse post(String path, String body) {
        return given().contentType("application/json").body(body).post(path).then();
    }

    private static ValidatableResponse put(String path, String body) {
        return given().contentType("application/json").body(body).put(path).then();
    }

    private static ValidatableResponse gateway(String id) {
        return given().get("/gateways/" + id + "/").then().statusCode(200);
    }

    @Test
    @Order(9)
    void deleteTargetAndGateway() {
        given()
                .when()
                .delete("/gateways/" + gatewayId + "/targets/" + targetId + "/")
                .then()
                .statusCode(202)
                .body("status", equalTo("DELETING"));

        given()
                .when()
                .delete("/gateways/" + gatewayId + "/")
                .then()
                .statusCode(202)
                .body("status", equalTo("DELETING"));

        given()
                .when()
                .get("/gateways/" + gatewayId + "/")
                .then()
                .statusCode(404);
    }
}
