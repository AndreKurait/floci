package io.floci.aws.core.common;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.apigatewayv2.HttpProxyApiFixtures;
import io.floci.aws.services.appsync.graphql.datasource.AppSyncDataSourceInvokers;
import io.floci.aws.services.appsync.graphql.datasource.OperationCaller;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testing.StepFunctionsExecutions;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ApiDestinationHttpMethod;
import software.amazon.awssdk.services.eventbridge.model.ConnectionAuthorizationType;
import software.amazon.awssdk.services.eventbridge.model.ConnectionHeaderParameter;
import software.amazon.awssdk.services.eventbridge.model.ConnectionHttpParameters;
import software.amazon.awssdk.services.eventbridge.model.ConnectionOAuthHttpMethod;
import software.amazon.awssdk.services.eventbridge.model.CreateConnectionAuthRequestParameters;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Requests with the headers a resource names, as a connection of EventBridge does, where Floci trusts a reverse proxy
 * on its own host: one that leads to Floci itself is a request of Floci's, whatever those headers say of a proxy.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ResourceHeadersToFlociIntegrationTest {

    private enum Sender { API_DESTINATION, OAUTH_TOKEN_REQUEST, HTTP_TASK, HTTP_DATA_SOURCE }

    private static final String REGION = "us-east-1";

    @Inject
    EventBridgeInvoker invoker;

    @Inject
    AppSyncDataSourceInvokers dataSources;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final BlockingQueue<Headers> received = new LinkedBlockingQueue<>();

    /** The HTTP API that is the target says in {@code Forwarded} what it saw, its own caller last. */
    @ParameterizedTest
    @EnumSource(Sender.class)
    void anApiOfThisFlociSeesFlocisRequest(Sender sender) throws Exception {
        String api = HttpProxyApiFixtures.createProxyApi("target", "", "prod", Map.of(), "ANY", backend(), "/orders");
        cleanup.register(() -> given().when().delete("/v2/apis/" + api).then().statusCode(204));

        send(sender, "http://localhost:" + RestAssured.port + "/execute-api/" + api + "/prod/orders");

        String forwarded = received().getFirst("Forwarded");
        assertTrue(forwarded.contains("for=127.0.0.1;by=127.0.0.1;"), forwarded);
        assertTrue(forwarded.endsWith(";proto=http"), forwarded);
    }

    /** One on a port of its own is sent the headers under their own names, and never Floci's. */
    @ParameterizedTest
    @EnumSource(Sender.class)
    void anotherEndpointGetsTheHeadersAsTheyAre(Sender sender) throws Exception {
        send(sender, "http://localhost:" + backend() + "/orders");

        Headers headers = received();
        assertEquals("192.0.2.7", headers.getFirst("X-Forwarded-For"));
        assertEquals("https", headers.getFirst("X-Forwarded-Proto"));
        assertEquals("kept", headers.getFirst("X-Own"));
        assertFalse(headers.containsKey(ForwardedHeaderRelay.HEADER), headers::toString);
    }

    /** A task may name {@code Forwarded} for a REST API, which always answers on Floci's own port. */
    @Test
    void aRestApiTasksHeaderReachesTheApisIntegrationAsSigned() throws Exception {
        String api = given().contentType(ContentType.JSON).body("""
                {"openapi": "3.0.1", "info": {"title": "headers", "version": "1"}, "paths": {"/orders": {"post": {
                  "x-amazon-apigateway-auth": {"type": "AWS_IAM"}, "responses": {"200": {"description": "ok"}},
                  "x-amazon-apigateway-integration": {"type": "http_proxy", "httpMethod": "POST",
                    "uri": "http://127.0.0.1:%d/orders"}}}}}
                """.formatted(backend())).when().post("/restapis?mode=import").then().statusCode(201)
                .extract().path("id");
        cleanup.register(() -> given().when().delete("/restapis/" + api).then().statusCode(202));
        given().contentType(ContentType.JSON).body("{\"stageName\": \"prod\"}").when()
                .post("/restapis/" + api + "/deployments").then().statusCode(201);

        run("""
                "Resource": "arn:aws:states:::apigateway:invoke", "Parameters": {
                  "ApiEndpoint": "%s.execute-api.us-east-1.amazonaws.com", "Stage": "prod", "Path": "orders",
                  "Method": "POST", "AuthType": "IAM_ROLE", "Headers": {"Forwarded": ["for=192.0.2.7"]},
                  "RequestBody": {"a": 1}}""".formatted(api));

        assertEquals("for=192.0.2.7", received().getFirst("Forwarded"));
    }

    private void send(Sender sender, String endpoint) {
        switch (sender) {
            case API_DESTINATION -> invoker.invokeTarget(apiDestination(endpoint, connection(null)), "{}", REGION);
            // The endpoint answers without a token, so the event itself is not sent.
            case OAUTH_TOKEN_REQUEST -> assertThrows(RuntimeException.class, () -> invoker.invokeTarget(
                    apiDestination("http://localhost:1/events", connection(endpoint)), "{}", REGION));
            case HTTP_TASK -> run("""
                    "Resource": "arn:aws:states:::http:invoke", "Parameters": {"ApiEndpoint": "%s", "Method": "POST",
                      "InvocationConfig": {"ConnectionArn": "%s"}}""".formatted(endpoint, connection(null)));
            case HTTP_DATA_SOURCE -> request(endpoint);
        }
    }

    /** A connection that names the headers, for the token request when there is a {@code tokenEndpoint}. */
    private String connection(String tokenEndpoint) {
        EventBridgeClient events = events();
        ConnectionHttpParameters headers = ConnectionHttpParameters.builder().headerParameters(
                header("X-Forwarded-For", "192.0.2.7"), header("X-Forwarded-Proto", "https"),
                header("X-Own", "kept")).build();
        CreateConnectionAuthRequestParameters.Builder parameters = CreateConnectionAuthRequestParameters.builder();
        if (tokenEndpoint == null) {
            parameters.invocationHttpParameters(headers)
                    .apiKeyAuthParameters(key -> key.apiKeyName("X-Key").apiKeyValue("key"));
        } else {
            parameters.oAuthParameters(oauth -> oauth.authorizationEndpoint(tokenEndpoint)
                    .httpMethod(ConnectionOAuthHttpMethod.POST).oAuthHttpParameters(headers)
                    .clientParameters(client -> client.clientID("id").clientSecret("secret")));
        }
        String name = "headers-" + UUID.randomUUID();
        String arn = events.createConnection(request -> request.name(name).authParameters(parameters.build())
                .authorizationType(tokenEndpoint == null ? ConnectionAuthorizationType.API_KEY
                        : ConnectionAuthorizationType.OAUTH_CLIENT_CREDENTIALS)).connectionArn();
        cleanup.register(() -> events.deleteConnection(request -> request.name(name)));
        return arn;
    }

    private static ConnectionHeaderParameter header(String name, String value) {
        return ConnectionHeaderParameter.builder().key(name).value(value).isValueSecret(false).build();
    }

    private Target apiDestination(String endpoint, String connection) {
        EventBridgeClient events = events();
        String name = "headers-" + UUID.randomUUID();
        String arn = events.createApiDestination(request -> request.name(name).connectionArn(connection)
                .invocationEndpoint(endpoint).httpMethod(ApiDestinationHttpMethod.POST)).apiDestinationArn();
        cleanup.register(() -> events.deleteApiDestination(request -> request.name(name)));
        return new Target("headers", arn, null, null);
    }

    private EventBridgeClient events() {
        EventBridgeClient client = AwsTestClients.create(EventBridgeClient.builder(), "test", Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }

    private void request(String endpoint) {
        int path = endpoint.indexOf('/', "http://".length());
        DataSource source = new DataSource();
        source.setName("Http");
        source.setType(DataSourceType.HTTP);
        source.setDataSourceArn("arn:aws:appsync:us-east-1:000000000000:apis/headers/datasources/Http");
        source.setHttpConfig(Map.of("endpoint", endpoint.substring(0, path)));
        dataSources.invoke(source, Map.of("method", "POST", "resourcePath", endpoint.substring(path), "params",
                        Map.of("headers", Map.of("X-Forwarded-For", "192.0.2.7", "X-Forwarded-Proto", "https",
                                "X-Own", "kept"))), REGION, OperationCaller.NOBODY);
    }

    private static void run(String task) {
        Response execution = StepFunctionsExecutions.runInRegion(REGION, """
                {"StartAt": "Call", "States": {"Call": {"Type": "Task", "End": true, %s}}}
                """.formatted(task));
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"), execution::asString);
    }

    /** The port of an endpoint that answers every request and keeps its headers for {@link #received}. */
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
        assertNotNull(headers, "the endpoint received no request");
        return headers;
    }
}
