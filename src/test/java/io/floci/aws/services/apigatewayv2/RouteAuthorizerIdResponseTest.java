package io.floci.aws.services.apigatewayv2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.apigatewayv2.ApiGatewayV2DeleteApiCascadeTest.createApi;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * Regression coverage for the HTTP API v2 management API returning {@code authorizerId}
 * on Route resources. The value is persisted via {@code Route.setAuthorizerId} during
 * create/update and used at runtime (e.g. WebSocketHandler, ApiGatewayExecuteController),
 * so omitting it from the response causes IaC tools like Terraform to perceive drift on
 * every plan.
 */
@QuarkusTest
class RouteAuthorizerIdResponseTest {

    private static final String JWT_REFUSAL =
            "Invalid authorizer ID specified. Setting the authorization type to JWT requires a valid JWT authorizer.";
    private static final String CUSTOM_REFUSAL = "Invalid authorizer ID specified. Setting the authorization type to "
            + "CUSTOM or COGNITO_USER_POOLS requires a valid authorizer.";

    private static String createJwtAuthorizer(String apiId) {
        return given()
                .contentType(ContentType.JSON)
                .body(Map.of("authorizerType", "JWT", "name", "jwt-authz",
                        "identitySource", List.of("$request.header.Authorization"),
                        "jwtConfiguration", Map.of("issuer", "https://example.com", "audience", List.of("api"))))
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then().statusCode(201)
                .extract().path("authorizerId");
    }

    private static String createRequestAuthorizer(String apiId) {
        return given()
                .contentType(ContentType.JSON)
                .body(Map.of("authorizerType", "REQUEST", "name", "request-authz",
                        "identitySource", List.of("$request.header.Authorization"),
                        "authorizerUri", "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                                + "arn:aws:lambda:us-east-1:000000000000:function:decide/invocations",
                        "authorizerPayloadFormatVersion", "2.0"))
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then().statusCode(201)
                .extract().path("authorizerId");
    }

    /**
     * The ID a request names for its authorizer: none, one that was never created, a REQUEST one, or a JWT one
     * of another API.
     */
    private static String authorizerNamed(String apiId, String kind) {
        return switch (kind) {
            case "none" -> null;
            case "unknown" -> "nonexistent123";
            case "other" -> createJwtAuthorizer(createApi("authz-other-api"));
            default -> createRequestAuthorizer(apiId);
        };
    }

    private static Map<String, String> routeRequest(String authorizationType, String authorizerId) {
        Map<String, String> route = new HashMap<>();
        route.put("routeKey", "GET /undecided");
        route.put("authorizationType", authorizationType);
        if (authorizerId != null) {
            route.put("authorizerId", authorizerId);
        }
        return route;
    }

    @Test
    void authorizerIdReturnedFromCreateGetAndList() {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"authz-route-create","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");

        String authorizerId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "authorizerType":"JWT",
                          "name":"jwt-authz",
                          "identitySource":["$request.header.Authorization"],
                          "jwtConfiguration":{"issuer":"https://example.com","audience":["api"]}
                        }
                        """)
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then().statusCode(201)
                .extract().path("authorizerId");

        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "routeKey":"GET /secured",
                          "authorizationType":"JWT",
                          "authorizerId":"%s"
                        }
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .body("authorizationType", equalTo("JWT"))
                .body("authorizerId", equalTo(authorizerId))
                .extract().path("routeId");

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("JWT"))
                .body("authorizerId", equalTo(authorizerId));

        given()
                .when().get("/v2/apis/" + apiId + "/routes")
                .then().statusCode(200)
                .body("items.authorizerId", hasItem(authorizerId));
    }

    @Test
    void authorizationScopesPersistedAndReturned() {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"authz-route-scopes","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");

        String authorizerId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "authorizerType":"JWT",
                          "name":"jwt-authz-scopes",
                          "identitySource":["$request.header.Authorization"],
                          "jwtConfiguration":{"issuer":"https://example.com","audience":["api"]}
                        }
                        """)
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then().statusCode(201)
                .extract().path("authorizerId");

        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "routeKey":"GET /scoped",
                          "authorizationType":"JWT",
                          "authorizerId":"%s",
                          "authorizationScopes":["orders/read","orders/write"]
                        }
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .body("authorizationScopes", equalTo(List.of("orders/read", "orders/write")))
                .extract().path("routeId");

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationScopes", equalTo(List.of("orders/read", "orders/write")));

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationScopes":["orders/admin"]}
                        """)
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationScopes", equalTo(List.of("orders/admin")));
    }

    @Test
    void authorizationScopesNonStringElementsNormalizedToStrings() {
        // Route scopes arrive as a JSON array; a non-string element (legal JSON, invalid input)
        // used to survive the unchecked List<String> cast and blow up with ClassCastException
        // when the response was serialized. They are now normalized to strings at ingestion.
        String apiId = createApi("authz-route-scope-norm");
        String authorizerId = createJwtAuthorizer(apiId);

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "routeKey":"GET /norm",
                          "authorizationType":"JWT",
                          "authorizerId":"%s",
                          "authorizationScopes":["orders/read", 42]
                        }
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .body("authorizationScopes", equalTo(List.of("orders/read", "42")));
    }

    @Test
    void nonArrayAuthorizationScopesRejectedWithoutClearingEnforcement() {
        // A present-but-non-array value must 400, not be treated as absent: silently
        // mapping it to null would create the route without scope enforcement, or
        // clear the scopes of an existing route on update.
        String apiId = createApi("authz-route-scope-badreq");
        String authorizerId = createJwtAuthorizer(apiId);

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "routeKey":"GET /bad",
                          "authorizationType":"JWT",
                          "authorizerId":"%s",
                          "authorizationScopes":"orders/read"
                        }
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(400);

        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "routeKey":"GET /guarded",
                          "authorizationType":"JWT",
                          "authorizerId":"%s",
                          "authorizationScopes":["orders/read"]
                        }
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationScopes":"orders/write"}
                        """)
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(400);

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationScopes", equalTo(List.of("orders/read")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "AWS_IAM", "CUSTOM", "COGNITO_USER_POOLS"})
    void createRouteRefusesScopesThatItsAuthorizationDoesNotCheck(String authorizationType) {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"authz-route-scope-type","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /scoped","authorizationType":"%s","authorizationScopes":["orders/read"]}
                        """.formatted(authorizationType))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(400)
                .body("message", equalTo("Invalid Route authorization type specified. Authorization Scopes are only "
                        + "valid for COGNITO_USER_POOLS and JWT authorization types"));

        given()
                .when().get("/v2/apis/" + apiId + "/routes")
                .then().statusCode(200)
                .body("items.size()", equalTo(0));
    }

    @Test
    void authorizerIdReturnedAfterUpdate() {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"authz-route-update","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");

        String authorizerId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "authorizerType":"JWT",
                          "name":"jwt-authz-2",
                          "identitySource":["$request.header.Authorization"],
                          "jwtConfiguration":{"issuer":"https://example.com","audience":["api"]}
                        }
                        """)
                .when().post("/v2/apis/" + apiId + "/authorizers")
                .then().statusCode(201)
                .extract().path("authorizerId");

        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /open","authorizationType":"NONE"}
                        """)
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationType":"JWT","authorizerId":"%s"}
                        """.formatted(authorizerId))
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("JWT"))
                .body("authorizerId", equalTo(authorizerId));

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizerId", equalTo(authorizerId));
    }

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "AWS_IAM", "CUSTOM"})
    void updateRouteRefusesScopesThatItsAuthorizationDoesNotCheck(String authorizationType) {
        String apiId = createApi("authz-route-update-scope-type");
        String authorizerId = createJwtAuthorizer(apiId);
        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /update-scoped","authorizationType":"JWT","authorizerId":"%s"}
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationType":"%s","authorizerId":"%s","authorizationScopes":["orders/read"]}
                        """.formatted(authorizationType, authorizerId))
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(400)
                .body("message", equalTo("Invalid Route authorization type specified. Authorization Scopes are only "
                        + "valid for COGNITO_USER_POOLS and JWT authorization types"));

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("JWT"));
    }

    @Test
    void updateRouteRefusesScopesGivenToARouteThatIsNotJwt() {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"authz-route-update-scope-only","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");
        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /open","authorizationType":"NONE"}
                        """)
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationScopes":["orders/read"]}
                        """)
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(400);

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("NONE"));
    }

    @Test
    void updateRouteLeavingJwtClearsItsScopesTogether() {
        // The scopes go with the type they are checked for: a route moved off JWT in the same update may drop them.
        String apiId = createApi("authz-route-update-leave-jwt");
        String authorizerId = createJwtAuthorizer(apiId);
        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /leaving","authorizationType":"JWT","authorizerId":"%s",
                         "authorizationScopes":["orders/read"]}
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationType":"NONE","authorizationScopes":[]}
                        """)
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("NONE"));
    }

    @ParameterizedTest
    @CsvSource({"JWT,none", "JWT,request", "JWT,other", "CUSTOM,unknown", "CUSTOM,none"})
    void createRouteRefusesAnAuthorizerThatCannotDecide(String authorizationType, String kind) {
        String apiId = createApi("authz-route-create-refused");

        given()
                .contentType(ContentType.JSON)
                .body(routeRequest(authorizationType, authorizerNamed(apiId, kind)))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(400)
                .body("message", equalTo("JWT".equals(authorizationType) ? JWT_REFUSAL : CUSTOM_REFUSAL));

        given()
                .when().get("/v2/apis/" + apiId + "/routes")
                .then().statusCode(200)
                .body("items.size()", equalTo(0));
    }

    @ParameterizedTest
    @CsvSource({"JWT,none", "JWT,request", "JWT,other", "CUSTOM,unknown", "CUSTOM,none"})
    void updateRouteRefusesAnAuthorizerThatCannotDecide(String authorizationType, String kind) {
        String apiId = createApi("authz-route-update-refused");
        String routeId = given()
                .contentType(ContentType.JSON)
                .body(routeRequest("NONE", null))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");
        Map<String, String> update = routeRequest(authorizationType, authorizerNamed(apiId, kind));
        update.remove("routeKey");

        given()
                .contentType(ContentType.JSON)
                .body(update)
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(400)
                .body("message", equalTo("JWT".equals(authorizationType) ? JWT_REFUSAL : CUSTOM_REFUSAL));

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("NONE"))
                .body("authorizerId", nullValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"COGNITO_USER_POOLS", "custom", "NONSENSE"})
    void createRouteOnHttpApiRefusesAnAuthorizationTypeItDoesNotHave(String authorizationType) {
        String apiId = createApi("authz-route-http-type");
        String authorizerId = createJwtAuthorizer(apiId);

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /typed","authorizationType":"%s","authorizerId":"%s"}
                        """.formatted(authorizationType, authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(400)
                .body("message", startsWith("Invalid Route authorization type specified"));

        given()
                .when().get("/v2/apis/" + apiId + "/routes")
                .then().statusCode(200)
                .body("items.size()", equalTo(0));
    }

    @Test
    void createRouteOnWebSocketApiRefusesJwt() {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"authz-route-ws-jwt","protocolType":"WEBSOCKET",
                         "routeSelectionExpression":"$request.body.action"}
                        """)
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");
        String authorizerId = createJwtAuthorizer(apiId);

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"$connect","authorizationType":"JWT","authorizerId":"%s"}
                        """.formatted(authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(400)
                .body("message", startsWith("Invalid Route authorization type specified"));
    }

    @Test
    void updateRouteRefusesAnAuthorizationTypeTheRouteDoesNotHave() {
        String apiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"authz-route-update-type","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");
        String routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /kept","authorizationType":"NONE"}
                        """)
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationType":"COGNITO_USER_POOLS"}
                        """)
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(400);

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("NONE"));
    }
}
