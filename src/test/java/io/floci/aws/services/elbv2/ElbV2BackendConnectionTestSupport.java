package io.floci.aws.services.elbv2;

import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LogCapture;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.impl.HttpClientResponseImpl;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogRecord;

import static io.floci.aws.testing.AlbFixtures.HEALTH_CHECK_PATH;
import static io.floci.aws.testing.AlbFixtures.createListener;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

abstract class ElbV2BackendConnectionTestSupport {

    @Inject
    Vertx vertx;

    int listenerPort;
    HttpServer backend;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;

    void startBackend(Handler<HttpServerRequest> handler) throws Exception {
        backend = vertx.createHttpServer().requestHandler(withHealthCheck(handler))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("backend-connection-lb");
        targetGroupArn = createTargetGroup("backend-connection-tg", "ip", backend.actualPort());
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        listenerArn = createListener(loadBalancerArn, targetGroupArn, listenerPort);
        await().atMost(Duration.ofSeconds(5)).ignoreExceptionsInstanceOf(IOException.class).untilAsserted(() -> {
            try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
                // Probe only the listener socket, without sending a request to the target.
                socket.setSoTimeout(1000);
            }
        });
    }

    @Test
    void healthProbesDoNotReachTheApplicationHandler() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        startBackend(request -> {
            requests.incrementAndGet();
            request.response().end("application");
        });

        given().baseUri("http://127.0.0.1").port(backend.actualPort())
                .get(HEALTH_CHECK_PATH).then().statusCode(200);
        assertEquals(0, requests.get());
        assertEquals("application", given().baseUri("http://127.0.0.1").port(listenerPort)
                .get("/application").asString());
        assertEquals(1, requests.get());
    }

    @Test
    void returnsBadGatewayWhenTargetClosesOnItsFirstRequest() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        startBackend(request -> {
            requests.incrementAndGet();
            request.connection().close();
        });

        assertEquals(502, given().baseUri("http://127.0.0.1").port(listenerPort).get("/close").statusCode());
        assertEquals(1, requests.get());
    }

    @Test
    void neverReplaysPostAfterTheTargetConsumesItsBodyAndCloses() throws Exception {
        List<String> consumed = new CopyOnWriteArrayList<>();
        startBackend(request -> request.bodyHandler(body -> {
            consumed.add(body.toString());
            request.connection().close();
        }));

        assertEquals(502, given().baseUri("http://127.0.0.1").port(listenerPort)
                .body("charge-once").post("/charge").statusCode());
        assertEquals(List.of("charge-once"), consumed);
    }

    /** Nobody reads that answer any more: it is not passed on, the target sees its call end, and that is no error. */
    @Test
    void endsTheCallToTheTargetWhenTheClientHasLeftBeforeTheAnswer() throws Exception {
        CompletableFuture<HttpServerRequest> arrived = new CompletableFuture<>();
        CompletableFuture<Void> ended = new CompletableFuture<>();
        startBackend(request -> {
            request.connection().closeHandler(ignored -> ended.complete(null));
            arrived.complete(request);
        });
        List<Throwable> uncaught = new CopyOnWriteArrayList<>();
        Handler<Throwable> usual = vertx.exceptionHandler();
        vertx.exceptionHandler(uncaught::add);
        List<LogRecord> logged;
        try {
            logged = LogCapture.capture(HttpClientResponseImpl.class, () -> assertDoesNotThrow(() -> {
                try (Socket client = new Socket("127.0.0.1", listenerPort)) {
                    client.getOutputStream().write(
                            "GET /slow HTTP/1.1\r\nHost: slow\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    arrived.get(5, TimeUnit.SECONDS);
                }
                // Long enough for the load balancer to see the client's end of the connection close.
                vertx.setTimer(300, ignored -> arrived.join().response().end("late"));
                ended.get(5, TimeUnit.SECONDS);
                // The answer's own end is reported a moment after the connection's.
                await().during(Duration.ofMillis(200)).until(() -> true);
            }));
        } finally {
            vertx.exceptionHandler(usual);
        }
        assertEquals(List.of(), uncaught);
        assertEquals(List.of(), logged.stream().map(LogCapture::formatted).toList());
    }

    @AfterEach
    void stopBackend() {
        assertAll("Clean up every backend connection fixture resource after any failure",
                () -> deleteListener(listenerArn),
                () -> deleteLoadBalancer(loadBalancerArn),
                () -> deleteTargetGroup(targetGroupArn),
                () -> {
                    if (backend != null) {
                        backend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    }
                });
    }
}
