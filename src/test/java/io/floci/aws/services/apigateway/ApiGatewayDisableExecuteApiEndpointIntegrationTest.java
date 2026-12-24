package io.floci.aws.services.apigateway;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.apigatewayv2.HttpProxyApiFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.vertx.core.Vertx;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An API that disabled its default execute-api endpoint refuses a call to it, whatever the API's type: the developer
 * guide's page on disabling the default endpoint says "Clients can still connect to your default endpoint, but they
 * will receive a 403 Forbidden status code" and that the setting is for clients that "can access your API only by
 * using a custom domain name". Both addresses of the default endpoint, the execute-api host and Floci's path-style
 * address of the stage, answer {@code 403 {"message":"Forbidden"}}, and {@code 404 {"message":"Not Found"}} for an
 * HTTP API, as AWS does; a custom domain mapped to the API still serves it.
 *
 * <p>The guide says the setting "takes effect when you update any setting on any stage"; Floci enforces it as soon as
 * the API is updated, so a call made between the update and the next deployment is refused, never served.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiGatewayDisableExecuteApiEndpointIntegrationTest {

    private static final String SUFFIX = UUID.randomUUID().toString().substring(0, 8);
    private static final String REST_DOMAIN = "rest-" + SUFFIX + ".example.test";
    private static final String HTTP_DOMAIN = "http-" + SUFFIX + ".example.test";
    private static final String WEBSOCKET_DOMAIN = "ws-" + SUFFIX + ".example.test";
    private static final String HTTP_BODY = "backend-answer";
    private static final String FORBIDDEN = "Forbidden";
    private static final String NOT_FOUND = "Not Found";

    private static HttpServer backend;
    private static int backendPort;
    private static String restApiId;
    private static String httpApiId;
    private static String webSocketApiId;

    @Inject
    Vertx vertx;

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    static void startBackend() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/hello", exchange -> {
            byte[] response = HTTP_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        backend.start();
        backendPort = backend.getAddress().getPort();
    }

    @AfterAll
    static void stopBackend() {
        if (backend != null) {
            backend.stop(0);
        }
    }

    @Test
    @Order(999)
    void cleanup() {
        given().delete("/domainnames/" + REST_DOMAIN);
        given().delete("/v2/domainnames/" + HTTP_DOMAIN);
        given().delete("/v2/domainnames/" + WEBSOCKET_DOMAIN);
        if (restApiId != null) {
            given().delete("/restapis/" + restApiId);
        }
        for (String id : new String[] {httpApiId, webSocketApiId}) {
            if (id != null) {
                given().delete("/v2/apis/" + id);
            }
        }
    }

    @Test
    @Order(10)
    void aRestApiThatDisabledItsDefaultEndpointRefusesBothAddressesOfTheStage() {
        restApiId = createDeployedRestApi("rest-disabled-" + SUFFIX);

        assertRestForbidden();
    }

    @Test
    @Order(11)
    void aRestApiStillServesThroughACustomDomainMappedToIt() {
        given().contentType(ContentType.JSON)
                .body("{\"domainName\":\"" + REST_DOMAIN + "\","
                        + "\"regionalCertificateArn\":\"arn:aws:acm:us-east-1:000000000000:certificate/rest\","
                        + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]}}")
                .when().post("/domainnames")
                .then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"basePath\":\"v1\",\"restApiId\":\"" + restApiId + "\",\"stage\":\"dev\"}")
                .when().post("/domainnames/" + REST_DOMAIN + "/basepathmappings")
                .then().statusCode(201);

        given().header("Host", REST_DOMAIN)
                .when().get("/v1/accounts")
                .then().statusCode(200).body("source", equalTo("rest"));
        assertRestForbidden();
    }

    @Test
    @Order(12)
    void enablingTheDefaultEndpointOfARestApiServesItAgainAndDisablingItRefusesAtOnce() {
        patchRestDisable(false);

        given().when().get("/execute-api/" + restApiId + "/dev/accounts")
                .then().statusCode(200).body("source", equalTo("rest"));
        given().when().get("/restapis/" + restApiId + "/dev/_user_request_/accounts")
                .then().statusCode(200).body("source", equalTo("rest"));
        given().header("Host", restApiId + ".execute-api.localhost.floci.io")
                .when().get("/dev/accounts")
                .then().statusCode(200).body("source", equalTo("rest"));

        patchRestDisable(true);

        assertRestForbidden();
    }

    @Test
    @Order(20)
    void anHttpApiThatDisabledItsDefaultEndpointRefusesBothAddressesOfTheStage() {
        httpApiId = HttpProxyApiFixtures.createProxyApi("http-disabled-" + SUFFIX,
                ",\"disableExecuteApiEndpoint\":true", "$default", backendPort, "/hello");

        given().when().get("/execute-api/" + httpApiId + "/$default/hello")
                .then().statusCode(404).body("message", equalTo(NOT_FOUND));
        given().header("Host", httpApiId + ".execute-api.localhost.floci.io")
                .when().get("/hello")
                .then().statusCode(404).body("message", equalTo(NOT_FOUND));
    }

    @Test
    @Order(21)
    void anHttpApiStillServesThroughACustomDomainMappedToIt() {
        given().contentType(ContentType.JSON)
                .body("""
                        {"domainName":"%s","domainNameConfigurations":[
                            {"certificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/http",
                             "endpointType":"REGIONAL","securityPolicy":"TLS_1_2"}]}
                        """.formatted(HTTP_DOMAIN))
                .when().post("/v2/domainnames")
                .then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"apiId\":\"" + httpApiId + "\",\"stage\":\"$default\"}")
                .when().post("/v2/domainnames/" + HTTP_DOMAIN + "/apimappings")
                .then().statusCode(201);

        given().header("Host", HTTP_DOMAIN)
                .when().get("/hello")
                .then().statusCode(200).body(equalTo(HTTP_BODY));
        given().when().get("/execute-api/" + httpApiId + "/$default/hello")
                .then().statusCode(404).body("message", equalTo(NOT_FOUND));
    }

    @Test
    @Order(30)
    void aWebSocketApiThatDisabledItsDefaultEndpointRefusesTheUpgradeAtBothAddresses() throws Exception {
        webSocketApiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"ws-disabled-" + SUFFIX + "\",\"protocolType\":\"WEBSOCKET\","
                        + "\"routeSelectionExpression\":\"$request.body.action\","
                        + "\"disableExecuteApiEndpoint\":true}")
                .when().post("/v2/apis")
                .then().statusCode(201)
                .extract().path("apiId");
        given().contentType(ContentType.JSON).body("{\"stageName\":\"dev\"}")
                .when().post("/v2/apis/" + webSocketApiId + "/stages")
                .then().statusCode(201);

        assertEquals(403, rejectedStatus(null, "/ws/" + webSocketApiId + "/dev"));
        assertEquals(403, rejectedStatus(webSocketApiId + ".execute-api.localhost.floci.io", "/dev"));
    }

    @Test
    @Order(31)
    void aWebSocketApiStillAcceptsAnUpgradeThroughACustomDomainMappedToIt() throws Exception {
        given().contentType(ContentType.JSON)
                .body("""
                        {"domainName":"%s","domainNameConfigurations":[
                            {"certificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/ws",
                             "endpointType":"REGIONAL","securityPolicy":"TLS_1_2"}]}
                        """.formatted(WEBSOCKET_DOMAIN))
                .when().post("/v2/domainnames")
                .then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"apiId\":\"" + webSocketApiId + "\",\"stage\":\"dev\"}")
                .when().post("/v2/domainnames/" + WEBSOCKET_DOMAIN + "/apimappings")
                .then().statusCode(201);

        connectAndClose(WEBSOCKET_DOMAIN, "/");
        assertEquals(403, rejectedStatus(null, "/ws/" + webSocketApiId + "/dev"));
    }

    @Test
    @Order(32)
    void enablingTheDefaultEndpointOfAWebSocketApiAcceptsTheUpgradeAgain() throws Exception {
        given().contentType(ContentType.JSON).body("{\"disableExecuteApiEndpoint\":false}")
                .when().patch("/v2/apis/" + webSocketApiId)
                .then().statusCode(200).body("disableExecuteApiEndpoint", equalTo(false));

        connectAndClose(null, "/ws/" + webSocketApiId + "/dev");
    }

    private static String createDeployedRestApi(String name) {
        String apiId = given().contentType(ContentType.JSON)
                .body("{\"name\":\"" + name + "\",\"disableExecuteApiEndpoint\":true}")
                .when().post("/restapis")
                .then().statusCode(201).body("disableExecuteApiEndpoint", equalTo(true))
                .extract().path("id");
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String resourceId = given().contentType(ContentType.JSON).body("{\"pathPart\":\"accounts\"}")
                .when().post("/restapis/" + apiId + "/resources/" + rootId)
                .then().statusCode(201).extract().path("id");
        String method = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/GET";
        given().contentType(ContentType.JSON).body("{\"authorizationType\":\"NONE\"}")
                .when().put(method).then().statusCode(201);
        given().contentType(ContentType.JSON).body("{\"responseParameters\":{}}")
                .when().put(method + "/responses/200").then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"type\":\"MOCK\",\"requestTemplates\":{\"application/json\":\"{\\\"statusCode\\\":200}\"}}")
                .when().put(method + "/integration").then().statusCode(201);
        given().contentType(ContentType.JSON)
                .body("{\"selectionPattern\":\"\","
                        + "\"responseTemplates\":{\"application/json\":\"{\\\"source\\\":\\\"rest\\\"}\"}}")
                .when().put(method + "/integration/responses/200").then().statusCode(201);
        String deploymentId = given().contentType(ContentType.JSON).body("{\"description\":\"v1\"}")
                .when().post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        given().contentType(ContentType.JSON)
                .body("{\"stageName\":\"dev\",\"deploymentId\":\"" + deploymentId + "\"}")
                .when().post("/restapis/" + apiId + "/stages")
                .then().statusCode(201);
        return apiId;
    }

    private static void assertRestForbidden() {
        given().when().get("/execute-api/" + restApiId + "/dev/accounts")
                .then().statusCode(403).body("message", equalTo(FORBIDDEN));
        given().when().get("/restapis/" + restApiId + "/dev/_user_request_/accounts")
                .then().statusCode(403).body("message", equalTo(FORBIDDEN));
        given().header("Host", restApiId + ".execute-api.localhost.floci.io")
                .when().get("/dev/accounts")
                .then().statusCode(403).body("message", equalTo(FORBIDDEN));
    }

    private static void patchRestDisable(boolean disabled) {
        given().contentType(ContentType.JSON)
                .body("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/disableExecuteApiEndpoint\","
                        + "\"value\":\"" + disabled + "\"}]}")
                .when().patch("/restapis/" + restApiId)
                .then().statusCode(200).body("disableExecuteApiEndpoint", equalTo(disabled));
    }

    /** The status of the response that refused an upgrade, which must not have succeeded. */
    private int rejectedStatus(String host, String path) throws Exception {
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            ExecutionException failure = assertThrows(ExecutionException.class, () -> connect(client, host, path));
            return assertInstanceOf(UpgradeRejectedException.class, failure.getCause()).getStatus();
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private void connectAndClose(String host, String path) throws Exception {
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocket socket = connect(client, host, path);
            socket.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private WebSocket connect(WebSocketClient client, String host, String path) throws Exception {
        WebSocketConnectOptions options = new WebSocketConnectOptions().setHost("127.0.0.1")
                .setPort(baseUri.getPort()).setURI(path);
        if (host != null) {
            options.addHeader("Host", host);
        }
        return client.connect(options).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
