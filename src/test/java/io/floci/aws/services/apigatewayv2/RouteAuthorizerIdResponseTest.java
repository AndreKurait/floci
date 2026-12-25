package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.apigatewayv2.ApiGatewayV2DeleteApiCascadeTest.createApi;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    private static final String JWT_PROTOCOL_REFUSAL =
            "Currently, JWT authorization type is restricted to APIs with a protocol type of HTTP";

    @Inject
    ApiGatewayV2Service service;

    @Inject
    EmulatorConfig config;

    @TestHTTPResource("/")
    URI baseUri;

    static String createJwtAuthorizer(String apiId) {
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

    private static String createWebSocketApi(String name) {
        return given()
                .contentType(ContentType.JSON)
                .body(Map.of("name", name, "protocolType", "WEBSOCKET",
                        "routeSelectionExpression", "$request.body.action"))
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");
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

    /**
     * A route CreateRoute and UpdateRoute no longer let through, stored by an earlier version: restoreRoute stores it
     * as it was. Its integration is missing too, so a request the route lets through gets another message.
     */
    @ParameterizedTest
    @CsvSource({"JWT,false,Authorizer not found", "CUSTOM,false,Authorizer not found",
            "CUSTOM,true,Authorizer is not a REQUEST authorizer"})
    void aStoredRouteWithoutAnAuthorizerThatDecidesRefusesItsRequests(String authorizationType,
                                                                      boolean jwtAuthorizer, String message) {
        String apiId = createApi("authz-route-undecided");
        given()
                .contentType(ContentType.JSON)
                .body(Map.of("stageName", "live", "autoDeploy", true))
                .when().post("/v2/apis/" + apiId + "/stages")
                .then().statusCode(201);
        Route route = new Route();
        route.setRouteId("stored1");
        route.setRouteKey("GET /undecided");
        route.setAuthorizationType(authorizationType);
        route.setAuthorizerId(jwtAuthorizer ? createJwtAuthorizer(apiId) : null);
        route.setTarget("integrations/missing");
        service.restoreRoute(config.defaultRegion(), apiId, route);

        given()
                .when().get("/execute-api/" + apiId + "/live/undecided")
                .then().statusCode(500)
                .body("message", equalTo(message));
    }

    /**
     * A stored {@code $connect} route that is {@code CUSTOM} and names no authorizer, or one that is not a REQUEST
     * authorizer, refuses the upgrade with {@code 500}: it does not let the connection through unchecked. So does
     * one that is {@code JWT}, a type a WebSocket API cannot have, although it names a JWT authorizer of its API.
     * The route has no integration, so only its authorizer can refuse.
     */
    @ParameterizedTest
    @CsvSource({"CUSTOM,none", "CUSTOM,jwt", "JWT,jwt"})
    void aStoredConnectRouteWithoutAnAuthorizerThatDecidesRefusesTheUpgrade(String authorizationType, String kind)
            throws Exception {
        String apiId = createWebSocketApi("authz-connect-undecided");
        given()
                .contentType(ContentType.JSON)
                .body(Map.of("stageName", "live"))
                .when().post("/v2/apis/" + apiId + "/stages")
                .then().statusCode(201);
        Route route = new Route();
        route.setRouteId("storedconnect");
        route.setRouteKey("$connect");
        route.setAuthorizationType(authorizationType);
        route.setAuthorizerId("jwt".equals(kind) ? createJwtAuthorizer(apiId) : null);
        service.restoreRoute(config.defaultRegion(), apiId, route);

        ExecutionException refused = assertThrows(ExecutionException.class, () -> HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .buildAsync(URI.create(WebSocketTestSupport.buildWsUrl(baseUri, apiId, "live")),
                        new WebSocket.Listener() {})
                .get(60, TimeUnit.SECONDS));
        WebSocketHandshakeException handshake = assertInstanceOf(WebSocketHandshakeException.class,
                refused.getCause());
        assertEquals(500, handshake.getResponse().statusCode());
    }

    @ParameterizedTest
    @CsvSource({"$connect,none", "$connect,jwt", "lookup,none"})
    void createRouteOnAWebSocketApiRefusesJwt(String routeKey, String kind) {
        String apiId = createWebSocketApi("authz-route-ws-jwt");
        Map<String, String> route = routeRequest("JWT", "jwt".equals(kind) ? createJwtAuthorizer(apiId) : null);
        route.put("routeKey", routeKey);

        given()
                .contentType(ContentType.JSON)
                .body(route)
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(400)
                .body("message", equalTo(JWT_PROTOCOL_REFUSAL));

        given()
                .when().get("/v2/apis/" + apiId + "/routes")
                .then().statusCode(200)
                .body("items", hasSize(0));
    }

    @Test
    void updateRouteOnAWebSocketApiRefusesJwtAndLeavesTheRouteAsItWas() {
        String apiId = createWebSocketApi("authz-route-ws-jwt-update");
        String routeId = given()
                .contentType(ContentType.JSON)
                .body(Map.of("routeKey", "$connect", "authorizationType", "AWS_IAM"))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .contentType(ContentType.JSON)
                .body(Map.of("authorizationType", "JWT", "authorizerId", createJwtAuthorizer(apiId)))
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(400)
                .body("message", equalTo(JWT_PROTOCOL_REFUSAL));

        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("AWS_IAM"))
                .body("authorizerId", nullValue());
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
                .body("items", hasSize(0));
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
}
