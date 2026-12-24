package io.floci.aws.services.eventbridge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeApiDestinationDeliveryIntegrationTest {

    @Inject
    MutableClock clock;

    @Inject
    TargetDispatcher dispatcher;

    private static final String EB_CT = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void oauthConnectionFetchesTokenAndMergesBodyParameters() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<String> tokenAuthorization = new AtomicReference<>();
        AtomicReference<String> tokenBody = new AtomicReference<>();
        AtomicReference<String> hookAuthorization = new AtomicReference<>();
        AtomicReference<String> hookBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            tokenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, "{\"access_token\":\"tok-123\",\"token_type\":\"Bearer\"}");
        });
        server.createContext("/hook", exchange -> {
            try {
                hookAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                hookBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                reply(exchange, "{}");
            } finally {
                delivered.countDown();
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            String connectionArn = createConnection("oauth-conn", String.format("""
                    {
                      "OAuthParameters": {
                        "AuthorizationEndpoint": "http://127.0.0.1:%d/token",
                        "HttpMethod": "POST",
                        "ClientParameters": {"ClientID": "cid", "ClientSecret": "csecret"}
                      },
                      "InvocationHttpParameters": {
                        "BodyParameters": [{"Key": "tenant", "Value": "alpha", "IsValueSecret": false}]
                      }
                    }
                    """, port), "OAUTH_CLIENT_CREDENTIALS");
            String destinationArn = createDestination("oauth-dest", connectionArn,
                    "http://127.0.0.1:" + port + "/hook");
            routeEventsTo("oauth-rule", "oauth.test", destinationArn);

            putEvent("oauth.test");

            assertTrue(delivered.await(5, TimeUnit.SECONDS), "webhook should receive the delivery");
            assertEquals("Basic Y2lkOmNzZWNyZXQ=", tokenAuthorization.get());
            assertTrue(tokenBody.get().contains("grant_type=client_credentials"), tokenBody.get());
            assertEquals("Bearer tok-123", hookAuthorization.get());
            assertTrue(hookBody.get().contains("\"tenant\":\"alpha\""), hookBody.get());
            assertTrue(hookBody.get().contains("\"source\":\"oauth.test\""), hookBody.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deliveryIsDroppedWhenOauthTokenRequestFails() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger delivered = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.createContext("/hook", exchange -> {
            delivered.incrementAndGet();
            reply(exchange, "{}");
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            String connectionArn = createConnection("oauth-fail-conn", String.format("""
                    {
                      "OAuthParameters": {
                        "AuthorizationEndpoint": "http://127.0.0.1:%d/token",
                        "HttpMethod": "POST",
                        "ClientParameters": {"ClientID": "cid", "ClientSecret": "wrong"}
                      }
                    }
                    """, port), "OAUTH_CLIENT_CREDENTIALS");
            String destinationArn = createDestination("oauth-fail-dest", connectionArn,
                    "http://127.0.0.1:" + port + "/hook");
            routeEventsTo("oauth-fail-rule", "oauth.fail", destinationArn);

            // PutEvents delivers on the calling thread, so the refused token request is over when it returns.
            putEvent("oauth.fail");

            assertEquals(1, tokenRequests.get(), "the delivery asks for a token once");
            assertEquals(0, delivered.get(),
                    "an event must not be sent unauthenticated when the token request fails");

            // Nothing is left to retry: a tick an hour later, past every backoff, sends nothing either.
            clock.advance(Duration.ofHours(1));
            dispatcher.tick();
            assertEquals(1, tokenRequests.get(), "a refused token request is not retried");
            assertEquals(0, delivered.get(),
                    "an event must not be sent unauthenticated when the token request fails");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aTargetCannotOverrideTheConnectionCredentials() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<List<String>> apiKeyValues = new AtomicReference<>();
        AtomicReference<List<String>> tenantValues = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            apiKeyValues.set(exchange.getRequestHeaders().get("X-Api-Key"));
            tenantValues.set(exchange.getRequestHeaders().get("x-tenant"));
            exchange.getRequestBody().readAllBytes();
            reply(exchange, "{}");
            delivered.countDown();
        });
        server.start();

        try {
            String connectionArn = createConnection("override-conn", """
                    {"ApiKeyAuthParameters": {"ApiKeyName": "X-Api-Key", "ApiKeyValue": "from-connection"}}
                    """, "API_KEY");
            String destinationArn = createDestination("override-dest", connectionArn,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
            given()
                    .contentType(EB_CT)
                    .header("X-Amz-Target", "AWSEvents.PutRule")
                    .body("{\"Name\": \"override-rule\", \"EventPattern\": \"{\\\"source\\\":[\\\"override.test\\\"]}\"}")
                    .when().post("/")
                    .then().statusCode(200);
            given()
                    .contentType(EB_CT)
                    .header("X-Amz-Target", "AWSEvents.PutTargets")
                    .body(String.format("""
                            {"Rule": "override-rule", "Targets": [{"Id": "t1", "Arn": "%s",
                              "HttpParameters": {"HeaderParameters": {"x-api-key": "from-target", "x-tenant": "alpha"}}}]}
                            """, destinationArn))
                    .when().post("/")
                    .then().statusCode(200);

            putEvent("override.test");

            assertTrue(delivered.await(5, TimeUnit.SECONDS), "webhook should receive the delivery");
            assertEquals(List.of("from-connection"), apiKeyValues.get());
            assertEquals(List.of("alpha"), tenantValues.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aServerErrorIsRetriedUntilTheEndpointSucceeds() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (requests.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            reply(exchange, "{}");
            delivered.countDown();
        });
        server.start();

        try {
            String connectionArn = createConnection("retry-conn", """
                    {"ApiKeyAuthParameters": {"ApiKeyName": "k", "ApiKeyValue": "v"}}
                    """, "API_KEY");
            String destinationArn = createDestination("retry-dest", connectionArn,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
            routeEventsTo("retry-rule", "retry.test", destinationArn);

            putEvent("retry.test");

            assertTrue(awaitAdvancingClock(delivered), "the failed delivery should be retried");
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /** The retry policy alone would try again after one second. */
    @Test
    void theRetryWaitsAsLongAsTheEndpointAsks() throws Exception {
        CountDownLatch delivered = new CountDownLatch(2);
        List<Instant> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.add(clock.instant());
            exchange.getResponseHeaders().set("Retry-After", "60");
            reply(exchange, requests.size() == 1 ? 503 : 200, "{}");
            delivered.countDown();
        });
        server.start();

        try {
            String connectionArn = createConnection("retry-after-conn", """
                    {"ApiKeyAuthParameters": {"ApiKeyName": "k", "ApiKeyValue": "v"}}
                    """, "API_KEY");
            String destinationArn = createDestination("retry-after-dest", connectionArn,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
            routeEventsTo("retry-after-rule", "retry-after.test", destinationArn);

            putEvent("retry-after.test");

            assertTrue(awaitAdvancingClock(delivered), "the failed delivery should be retried");
            Duration waited = Duration.between(requests.get(0), requests.get(1));
            assertTrue(waited.compareTo(Duration.ofSeconds(60)) >= 0, "retried after " + waited);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aNegativeRetryAfterEndsTheRetries() throws Exception {
        Map<String, String> attributes = deadLetterOf(503, "{}", "-1");

        assertEquals("UNKNOWN", attributes.get("ERROR_CODE"));
        assertNull(attributes.get("EXHAUSTED_RETRY_CONDITION"));
        assertNull(attributes.get("RETRY_ATTEMPTS"));
    }

    /** AWS's codes and message for an endpoint that refuses for good and for one whose only retry fails too. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            403 | INVALID_PARAMETER | - | -
            401 | UNKNOWN | MaximumRetryAttempts | 1
            407 | UNKNOWN | MaximumRetryAttempts | 1
            409 | UNKNOWN | MaximumRetryAttempts | 1
            500 | UNKNOWN | MaximumRetryAttempts | 1
            """)
    void theDeadLetterQuotesTheAnswerOfTheEndpoint(int status, String errorCode, String condition, String retries)
            throws Exception {
        Map<String, String> attributes = deadLetterOf(status, "{\"message\":\"Forbidden\"}");

        assertEquals(errorCode, attributes.get("ERROR_CODE"));
        assertEquals("ApiDestination returned HTTP status " + status
                + " with payload: {\"message\":\"Forbidden\"}", attributes.get("ERROR_MESSAGE"));
        assertEquals(condition, attributes.get("EXHAUSTED_RETRY_CONDITION"));
        assertEquals(retries, attributes.get("RETRY_ATTEMPTS"));
    }

    /** SQS refuses control characters and very long messages, neither of which may cost the dead letter. */
    @Test
    void aLongBinaryAnswerIsQuotedInPart() throws Exception {
        String message = deadLetterOf(400, "\u0000" + "x".repeat(2_000_000)).get("ERROR_MESSAGE");

        assertEquals("ApiDestination returned HTTP status 400 with payload: \uFFFD" + "x".repeat(1023), message);
    }

    /** The answer may repeat the connection's secret. */
    @Test
    void theLogNamesTheStatusOfTheEndpointAndNotItsAnswer() {
        List<String> lines = LogCapture.formatted(TargetDispatcher.class, () -> {
            try {
                deadLetterOf(500, "refused key v-123");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        assertTrue(lines.stream().anyMatch(line -> line.endsWith("UNKNOWN: ApiDestination returned HTTP status 500")),
                lines.toString());
        assertTrue(lines.stream().noneMatch(line -> line.contains("v-123")), lines.toString());
    }

    /** The attributes of the dead letter of one event to an endpoint that answers {@code status} with {@code body}. */
    private Map<String, String> deadLetterOf(int status, String body) throws IOException {
        return deadLetterOf(status, body, "0");
    }

    private Map<String, String> deadLetterOf(int status, String body, String retryAfter) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Retry-After", retryAfter);
            reply(exchange, status, body);
        });
        server.start();
        String name = "answer-" + UUID.randomUUID().toString().substring(0, 8);
        String queueUrl = sqs("CreateQueue", "{\"QueueName\":\"" + name + "\"}").getString("QueueUrl");
        try {
            String queueArn = sqs("GetQueueAttributes", "{\"QueueUrl\":\"" + queueUrl
                    + "\",\"AttributeNames\":[\"QueueArn\"]}").getString("Attributes.QueueArn");
            String connectionArn = createConnection(name, """
                    {"ApiKeyAuthParameters": {"ApiKeyName": "k", "ApiKeyValue": "v"}}
                    """, "API_KEY");
            String destinationArn = createDestination(name, connectionArn,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
            routeEventsTo(name, name, destinationArn, """
                    , "RetryPolicy": {"MaximumRetryAttempts": 1}, "DeadLetterConfig": {"Arn": "%s"}
                    """.formatted(queueArn));

            putEvent(name);
            clock.advance(Duration.ofMinutes(1));
            dispatcher.tick();

            Map<String, Map<String, String>> attributes = sqs("ReceiveMessage", "{\"QueueUrl\":\"" + queueUrl
                    + "\",\"MessageAttributeNames\":[\"All\"]}").getMap("Messages[0].MessageAttributes");
            return attributes.entrySet().stream()
                    .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().get("StringValue")));
        } finally {
            server.stop(0);
            sqs("DeleteQueue", "{\"QueueUrl\":\"" + queueUrl + "\"}");
        }
    }

    private static JsonPath sqs(String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "AmazonSQS." + action)
                .body(body)
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath();
    }

    @Test
    void eventsToARateLimitedDestinationAreEventuallyDelivered() throws Exception {
        CountDownLatch delivered = new CountDownLatch(2);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.incrementAndGet();
            reply(exchange, "{}");
            delivered.countDown();
        });
        server.start();

        try {
            String connectionArn = createConnection("rate-conn", """
                    {"ApiKeyAuthParameters": {"ApiKeyName": "k", "ApiKeyValue": "v"}}
                    """, "API_KEY");
            String destinationArn = given()
                    .contentType(EB_CT)
                    .header("X-Amz-Target", "AWSEvents.CreateApiDestination")
                    .body(String.format("""
                            {"Name": "rate-dest", "ConnectionArn": "%s", "HttpMethod": "POST",
                             "InvocationRateLimitPerSecond": 1, "InvocationEndpoint": "http://127.0.0.1:%d/hook"}
                            """, connectionArn, server.getAddress().getPort()))
                    .when().post("/")
                    .then().statusCode(200)
                    .extract().jsonPath().getString("ApiDestinationArn");
            routeEventsTo("rate-rule", "rate.test", destinationArn);

            given()
                    .contentType(EB_CT)
                    .header("X-Amz-Target", "AWSEvents.PutEvents")
                    .body("""
                            {"Entries": [
                              {"Source": "rate.test", "DetailType": "Test", "Detail": "{}"},
                              {"Source": "rate.test", "DetailType": "Test", "Detail": "{}"}
                            ]}
                            """)
                    .when().post("/")
                    .then().statusCode(200);

            assertTrue(awaitAdvancingClock(delivered), "both events should be delivered eventually");
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void createApiDestinationRejectsNonHttpEndpoint() {
        String connectionArn = createConnection("scheme-conn", """
                {"ApiKeyAuthParameters": {"ApiKeyName": "k", "ApiKeyValue": "v"}}
                """, "API_KEY");

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.CreateApiDestination")
                .body(String.format("""
                        {
                          "Name": "scheme-dest",
                          "ConnectionArn": "%s",
                          "InvocationEndpoint": "file:///etc/passwd",
                          "HttpMethod": "POST"
                        }
                        """, connectionArn))
                .when().post("/")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @Test
    void listApiDestinationsPaginatesWithLimitAndNextToken() {
        String connectionArn = createConnection("page-conn", """
                {"ApiKeyAuthParameters": {"ApiKeyName": "k", "ApiKeyValue": "v"}}
                """, "API_KEY");
        for (String name : new String[] {"page-c", "page-a", "page-b"}) {
            createDestination(name, connectionArn, "https://api.example.com/hook");
        }

        String token = given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.ListApiDestinations")
                .body("{\"NamePrefix\": \"page-\", \"Limit\": 2}")
                .when().post("/")
                .then().statusCode(200)
                .body("ApiDestinations.size()", equalTo(2))
                .body("ApiDestinations[0].Name", equalTo("page-a"))
                .body("ApiDestinations[1].Name", equalTo("page-b"))
                .body("NextToken", equalTo("page-b"))
                .extract().jsonPath().getString("NextToken");

        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.ListApiDestinations")
                .body(String.format("{\"NamePrefix\": \"page-\", \"Limit\": 2, \"NextToken\": \"%s\"}", token))
                .when().post("/")
                .then().statusCode(200)
                .body("ApiDestinations.size()", equalTo(1))
                .body("ApiDestinations[0].Name", equalTo("page-c"))
                .body("NextToken", nullValue());
    }

    // The test profile freezes the clock, so TargetDispatcher's retry backoff only elapses when the test advances it
    private boolean awaitAdvancingClock(CountDownLatch latch) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (latch.await(200, TimeUnit.MILLISECONDS)) {
                return true;
            }
            clock.advance(Duration.ofSeconds(5));
        }
        return false;
    }

    private static void reply(HttpExchange exchange, String body) throws IOException {
        reply(exchange, 200, body);
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String createConnection(String name, String authParameters, String authorizationType) {
        return given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.CreateConnection")
                .body(String.format("""
                        {"Name": "%s", "AuthorizationType": "%s", "AuthParameters": %s}
                        """, name, authorizationType, authParameters))
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("ConnectionArn");
    }

    private static String createDestination(String name, String connectionArn, String endpoint) {
        return given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.CreateApiDestination")
                .body(String.format("""
                        {"Name": "%s", "ConnectionArn": "%s", "InvocationEndpoint": "%s", "HttpMethod": "POST"}
                        """, name, connectionArn, endpoint))
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("ApiDestinationArn");
    }

    private static void routeEventsTo(String rule, String source, String destinationArn) {
        routeEventsTo(rule, source, destinationArn, "");
    }

    private static void routeEventsTo(String rule, String source, String destinationArn, String moreTargetMembers) {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutRule")
                .body(String.format("{\"Name\": \"%s\", \"EventPattern\": \"{\\\"source\\\":[\\\"%s\\\"]}\"}",
                        rule, source))
                .when().post("/")
                .then().statusCode(200);
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutTargets")
                .body(String.format("{\"Rule\": \"%s\", \"Targets\": [{\"Id\": \"t1\", \"Arn\": \"%s\"%s}]}",
                        rule, destinationArn, moreTargetMembers))
                .when().post("/")
                .then().statusCode(200);
    }

    private static void putEvent(String source) {
        given()
                .contentType(EB_CT)
                .header("X-Amz-Target", "AWSEvents.PutEvents")
                .body(String.format("""
                        {"Entries": [{"Source": "%s", "DetailType": "Test", "Detail": "{\\"k\\":\\"v\\"}"}]}
                        """, source))
                .when().post("/")
                .then().statusCode(200);
    }
}
