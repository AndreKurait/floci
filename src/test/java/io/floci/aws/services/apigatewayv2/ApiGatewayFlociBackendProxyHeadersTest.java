package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.ForwardedHeaderRelay;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.vertx.core.Vertx;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.IntegrationType;
import software.amazon.awssdk.services.apigatewayv2.model.ProtocolType;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code HTTP_PROXY} integration whose URL leads to Floci itself, where Floci trusts a reverse proxy on its own
 * host: what Floci serves there sees the request the gateway makes, not what the caller's request says of a proxy.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApiGatewayFlociBackendProxyHeadersTest {

    private enum Gateway { REST, HTTP, WEBSOCKET }

    @Inject
    Vertx vertx;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final BlockingQueue<Headers> received = new LinkedBlockingQueue<>();

    /** The HTTP API that is the target says in {@code Forwarded} what it saw, its own caller last. */
    @ParameterizedTest
    @EnumSource(Gateway.class)
    void anApiOfThisFlociSeesTheGatewaysRequest(Gateway gateway) throws Exception {
        String target = httpApi("target", "ANY", "http://127.0.0.1:" + backend());

        call(gateway, flociScheme() + "://localhost:" + RestAssured.port + "/execute-api/" + target + "/prod");

        String forwarded = received().getFirst("Forwarded");
        assertTrue(forwarded.contains("for=127.0.0.1;by=127.0.0.1;"), forwarded);
        assertTrue(forwarded.endsWith(";proto=" + flociScheme()), forwarded);
    }

    /** What the gateway reaches Floci's port over. */
    String flociScheme() {
        return "http";
    }

    /** The caller's word for itself, which names the other scheme. */
    private Map<String, String> forwarded() {
        return Map.of("X-Forwarded-For", "192.0.2.7",
                "X-Forwarded-Proto", flociScheme().equals("http") ? "https" : "http");
    }

    /** One on a port of its own is sent the headers under their own names, and never Floci's. */
    @ParameterizedTest
    @EnumSource(Gateway.class)
    void anotherBackendGetsTheHeadersAsTheyAre(Gateway gateway) throws Exception {
        call(gateway, "http://127.0.0.1:" + backend());

        Headers headers = received();
        assertEquals(forwarded().get("X-Forwarded-Proto"), headers.getFirst("X-Forwarded-Proto"));
        assertFalse(headers.containsKey(ForwardedHeaderRelay.HEADER), headers::toString);
    }

    private void call(Gateway gateway, String target) throws Exception {
        switch (gateway) {
            case REST -> given().headers(forwarded()).when()
                    .get("/execute-api/" + restApi(target) + "/prod/orders").then().statusCode(200);
            case HTTP -> given().headers(forwarded()).when()
                    .get("/execute-api/" + httpApi("gateway", "GET", target) + "/prod/orders").then().statusCode(200);
            case WEBSOCKET -> connect(webSocketApi(target));
        }
    }

    private void connect(String api) throws Exception {
        WebSocketConnectOptions options = new WebSocketConnectOptions().setHost("127.0.0.1").setPort(RestAssured.port)
                .setURI("/ws/" + api + "/prod");
        forwarded().forEach(options::addHeader);
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            client.connect(options).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private String restApi(String target) {
        ApiGatewayClient apis = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1);
        cleanup.register(apis::close);
        String api = apis.createRestApi(request -> request.name("gateway")).id();
        cleanup.register(() -> apis.deleteRestApi(request -> request.restApiId(api)));
        String root = apis.getResources(request -> request.restApiId(api)).items().getFirst().id();
        String orders = apis.createResource(request -> request.restApiId(api).parentId(root).pathPart("orders")).id();
        apis.putMethod(request -> request.restApiId(api).resourceId(orders).httpMethod("GET")
                .authorizationType("NONE"));
        apis.putIntegration(request -> request.restApiId(api).resourceId(orders).httpMethod("GET").type("HTTP_PROXY")
                .integrationHttpMethod("GET").uri(target + "/orders"));
        apis.createDeployment(request -> request.restApiId(api).stageName("prod"));
        return api;
    }

    String httpApi(String name, String method, String target) {
        ApiGatewayV2Client apis = client();
        String api = apis.createApi(request -> request.name(name).protocolType(ProtocolType.HTTP)).apiId();
        cleanup.register(() -> apis.deleteApi(request -> request.apiId(api)));
        String integration = apis.createIntegration(request -> request.apiId(api)
                .integrationType(IntegrationType.HTTP_PROXY).integrationMethod("ANY").payloadFormatVersion("1.0")
                .integrationUri(target + "/orders")).integrationId();
        apis.createRoute(request -> request.apiId(api).routeKey(method + " /orders")
                .target("integrations/" + integration));
        apis.createStage(request -> request.apiId(api).stageName("prod").autoDeploy(true));
        return api;
    }

    private String webSocketApi(String target) {
        ApiGatewayV2Client apis = client();
        String api = apis.createApi(request -> request.name("gateway").protocolType(ProtocolType.WEBSOCKET)
                .routeSelectionExpression("$request.body.action")).apiId();
        cleanup.register(() -> apis.deleteApi(request -> request.apiId(api)));
        String integration = apis.createIntegration(request -> request.apiId(api)
                .integrationType(IntegrationType.HTTP_PROXY).integrationMethod("POST")
                .integrationUri(target + "/orders")).integrationId();
        apis.createRoute(request -> request.apiId(api).routeKey("$connect").target("integrations/" + integration));
        apis.createStage(request -> request.apiId(api).stageName("prod"));
        return api;
    }

    private ApiGatewayV2Client client() {
        ApiGatewayV2Client client = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }

    /** The port of a backend that answers every request and keeps its headers for {@link #received}. */
    private int backend() throws IOException {
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            received.add(exchange.getRequestHeaders());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        cleanup.register(() -> backend.stop(0));
        return backend.getAddress().getPort();
    }

    private Headers received() throws InterruptedException {
        Headers headers = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(headers, "the backend received no request");
        return headers;
    }
}
