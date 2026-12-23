package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.LocalOidcIssuer;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scopes a JWT security requirement of an OpenAPI document lists become the {@code authorizationScopes} of the
 * route, whichever way the document is imported, and a call then needs a token with one of them. A document whose
 * scopes no route would check is refused.
 */
@QuarkusTest
class HttpApiImportedScopesIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SCOPES_REFUSED =
            "Authorization Scopes are only valid for COGNITO_USER_POOLS and JWT authorization types";

    private static LocalOidcIssuer issuer;

    private final String name = "imported-scopes-" + UUID.randomUUID();

    @BeforeAll
    static void startIssuer() throws Exception {
        RestAssuredJsonUtils.configureAwsContentTypes();
        issuer = LocalOidcIssuer.start();
    }

    @AfterAll
    static void stopIssuer() {
        issuer.close();
    }

    @Test
    void importAndReimportGiveTheRouteTheScopesOfItsRequirement() throws Exception {
        String apiId = importApi(document("items.read")).statusCode(201).extract().path("apiId");
        given().contentType(ContentType.JSON).body("{\"stageName\":\"live\",\"autoDeploy\":true}")
                .post("/v2/apis/" + apiId + "/stages").then().statusCode(201);
        assertScopesDecide(apiId, "items.read");

        reimportApi(apiId, document("items.list")).statusCode(201);
        assertScopesDecide(apiId, "items.list");
        call(apiId, "/items", token("items.read")).statusCode(403);
        given().delete("/v2/apis/" + apiId).then().statusCode(204);
    }

    @Test
    void aStackBodyGivesTheRouteTheScopesOfItsRequirement() throws Exception {
        createStack(stack(document("items.read")), "CREATE_COMPLETE");
        assertScopesDecide(CfnRequests.physicalIdUnauthenticated(name, "Api"), "items.read");
        CfnStackWaits.deleteStack(name);
    }

    @Test
    void aSamDefinitionBodyGivesTheRouteTheScopesOfItsRequirement() throws Exception {
        createStack("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{"Api":{"Type":"AWS::Serverless::HttpApi",
                  "Properties":{"StageName":"live","DefinitionBody":%s}}}}""".formatted(document("items.read")),
                "CREATE_COMPLETE");
        assertScopesDecide(CfnRequests.physicalIdUnauthenticated(name, "Api"), "items.read");
        CfnStackWaits.deleteStack(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Lambda", "Iam"})
    void scopesOnARequirementThatReadsNoTokenAreRefused(String scheme) throws Exception {
        String refused = document("items.read").replace("[{\"Jwt\":[\"items.any\"]}]",
                "[{\"" + scheme + "\":[\"items.any\"]}]");

        assertRefusedLeavingEverythingAsItWas(refused, SCOPES_REFUSED);

        createStack(stack(refused), "ROLLBACK_COMPLETE");
        assertTrue(CfnStackWaits.failedResourceReason(name).contains(SCOPES_REFUSED),
                CfnStackWaits.failedResourceReason(name));
        CfnStackWaits.deleteStack(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[{\"Jwt\":\"items.any\"}]", "[{\"Jwt\":null}]", "[{\"Jwt\":[{\"items\":\"any\"}]}]", "[\"Jwt\"]",
        "{\"Jwt\":[\"items.any\"]}", "\"not-an-array\"", "null",
    })
    void aRequirementThatCannotBeReadIsRefused(String security) throws Exception {
        for (String requirement : List.of("items.read", "items.write", "items.any")) {
            String readable = document("items.read");
            String refused = readable.replaceFirst("\\[\\{\"Jwt\":\\[\"" + requirement + "\"[^}]*}]", security);
            assertNotEquals(readable, refused);
            assertRefusedLeavingEverythingAsItWas(refused, "must be an array of objects that map the name of a "
                    + "security scheme to an array of strings");
        }
    }

    private void assertRefusedLeavingEverythingAsItWas(String refused, String message) throws Exception {
        importApi(refused).statusCode(400).body("message", containsString(message));
        assertNull(given().get("/v2/apis?maxResults=500").then().extract()
                .path("items.find { it.name == '" + name + "' }"));

        String apiId = importApi(document("items.read")).statusCode(201).extract().path("apiId");
        List<String> routes = routeIds(apiId);
        reimportApi(apiId, refused).statusCode(400).body("message", containsString(message));
        assertEquals(routes, routeIds(apiId));
        given().delete("/v2/apis/" + apiId).then().statusCode(204);
    }

    private static List<String> routeIds(String apiId) {
        return given().get("/v2/apis/" + apiId + "/routes").then().statusCode(200)
                .extract().jsonPath().getList("items.routeId").stream().map(String::valueOf).sorted().toList();
    }

    private static void assertScopesDecide(String apiId, String inherited) throws Exception {
        call(apiId, "/items", null).statusCode(401);
        call(apiId, "/items", token(null)).statusCode(403).body("message", containsString("Forbidden"));
        call(apiId, "/items", token("items.write")).statusCode(403);
        call(apiId, "/items", token("profile " + inherited)).statusCode(200);

        call(apiId, "/own", token(inherited)).statusCode(403);
        call(apiId, "/own", token("items.write")).statusCode(200);
        call(apiId, "/own", token("items.admin")).statusCode(200);

        call(apiId, "/any", token(inherited)).statusCode(403);
        call(apiId, "/any", token("items.any")).statusCode(200);

        call(apiId, "/unscoped", token(null)).statusCode(200);
    }

    private static ValidatableResponse call(String apiId, String path, String token) {
        RequestSpecification request = given();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return request.get("/execute-api/" + apiId + "/live" + path).then();
    }

    private static String token(String scope) throws Exception {
        return issuer.sign("{\"iss\":\"" + issuer.url() + "\",\"aud\":\"client\",\"exp\":9999999999"
                + (scope == null ? "" : ",\"scope\":\"" + scope + "\"") + "}");
    }

    private static ValidatableResponse importApi(String document) throws Exception {
        return given().contentType(ContentType.JSON).body(envelope(document)).put("/v2/apis").then();
    }

    private static ValidatableResponse reimportApi(String apiId, String document) throws Exception {
        return given().contentType(ContentType.JSON).body(envelope(document)).put("/v2/apis/" + apiId).then();
    }

    private static String envelope(String document) throws Exception {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("body", document));
    }

    private void createStack(String template, String expectedStatus) {
        CfnRequests.cfn("CreateStack", name).formParam("Capabilities.member.1", "CAPABILITY_AUTO_EXPAND")
                .formParam("TemplateBody", template).post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(name, expectedStatus);
    }

    private static String stack(String document) {
        return """
                {"Resources":{"Api":{"Type":"AWS::ApiGatewayV2::Api","Properties":{"Body":%s}},
                  "Stage":{"Type":"AWS::ApiGatewayV2::Stage",
                    "Properties":{"ApiId":{"Ref":"Api"},"StageName":"live","AutoDeploy":true}}}}"""
                .formatted(document);
    }

    /** An API whose document asks for {@code scope}, unless an operation asks for something else. */
    private String document(String scope) {
        String integration = """
                "x-amazon-apigateway-integration":{"type":"http_proxy","httpMethod":"GET","uri":"%s/jwks",
                  "payloadFormatVersion":"1.0"}""".formatted(issuer.url());
        return """
                {"openapi":"3.0.1","info":{"title":"%1$s","version":"1.0"},
                 "components":{"securitySchemes":{
                   "Jwt":{"type":"oauth2","x-amazon-apigateway-authorizer":{"type":"jwt",
                     "identitySource":"$request.header.Authorization",
                     "jwtConfiguration":{"issuer":"%2$s","audience":["client"]}}},
                   "Lambda":{"type":"apiKey","name":"Authorization","in":"header",
                     "x-amazon-apigateway-authorizer":{"type":"request","authorizerPayloadFormatVersion":"2.0",
                       "identitySource":"$request.header.Authorization",
                       "authorizerUri":"arn:aws:lambda:us-east-1:000000000000:function:auth"}},
                   "Iam":{"type":"apiKey","name":"Authorization","in":"header",
                     "x-amazon-apigateway-authtype":"awsSigv4"}}},
                 "security":[{"Jwt":["%3$s"]}],
                 "paths":{
                   "/items":{"get":{%4$s}},
                   "/own":{"get":{"security":[{"Jwt":["items.write","items.admin"]}],%4$s}},
                   "/any":{"x-amazon-apigateway-any-method":{"security":[{"Jwt":["items.any"]}],%4$s}},
                   "/unscoped":{"get":{"security":[{"Jwt":[]}],%4$s}}}}"""
                .formatted(name, issuer.url(), scope, integration);
    }
}
