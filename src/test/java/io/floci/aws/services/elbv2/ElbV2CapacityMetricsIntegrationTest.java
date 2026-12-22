package io.floci.aws.services.elbv2;

import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An Application Load Balancer's capacity metrics, read back through CloudWatch after real requests crossed its
 * listener socket: traffic is a nonzero sample, an idle minute is an observed zero, and a deleted or network load
 * balancer reports nothing.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2CapacityMetricsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final AtomicInteger MINUTES = new AtomicInteger(1);

    @Inject
    Vertx vertx;

    @Inject
    ElbV2MetricsPublisher publisher;

    @Inject
    CloudWatchMetricsService cloudWatch;

    @Inject
    ElbV2DataPlane dataPlane;

    private HttpServer backend;
    private int listenerPort;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;

    @BeforeEach
    void startLoadBalancer() throws Exception {
        // The test profile turns the publisher off; counting is what it would turn on.
        dataPlane.countActivity(true);
        backend = vertx.createHttpServer()
                .requestHandler(withHealthCheck(request -> request.response().end("capacity")))
                .listen(0, "127.0.0.1")
                .toCompletionStage()
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("capacity-lb");
        targetGroupArn = createTargetGroup("capacity-tg", "ip", backend.actualPort());
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        listenerArn = createListener(loadBalancerArn, targetGroupArn, listenerPort);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> given()
                .baseUri("http://127.0.0.1").port(listenerPort)
                .get("/").then().statusCode(200));
        // The probe above is traffic too, and its bytes are counted as its response ends, so publish minutes until
        // one is quiet: the minutes under test then hold only their own traffic.
        await().atMost(Duration.ofSeconds(5)).until(() -> {
            Instant tick = nextTick();
            publisher.publish(tick);
            Datapoint point = sample("ConsumedLCUs", tick);
            return point != null && point.sum() == 0;
        });
    }

    @AfterEach
    void stopLoadBalancer() throws Exception {
        dataPlane.countActivity(false);
        deleteListener(listenerArn);
        deleteTargetGroup(targetGroupArn);
        deleteLoadBalancer(loadBalancerArn);
        backend.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void requestsThroughTheListenerPublishANonzeroSampleOfBothMetrics() {
        for (int request = 0; request < 3; request++) {
            given().baseUri("http://127.0.0.1").port(listenerPort).get("/").then().statusCode(200);
        }
        Instant tick = nextTick();

        publisher.publish(tick);

        for (String metric : List.of("ConsumedLCUs", "ConsumedLBCapacityUnits")) {
            Datapoint point = sample(metric, tick);
            assertNotNull(point, metric);
            assertTrue(point.sum() > 0, metric + " " + point.sum());
            assertEquals("Count", point.unit());
        }
    }

    @Test
    void theCountsFollowTheTrafficTheListenerSawAndNotJustItsPresence() throws Exception {
        dataPlane.drainActivity();
        String body = "x".repeat(2_000);
        String first = "POST /one HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
        String second = "GET /two HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n";
        try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write((first + second).getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            assertTrue(socket.getInputStream().readAllBytes().length > 0);
        }

        // The bytes are counted as the response ends, which can land in a later drain than the requests.
        long[] total = new long[5];
        await().atMost(Duration.ofSeconds(5)).until(() -> {
            ElbV2LoadBalancerActivity.Snapshot drained = dataPlane.drainActivity().get(loadBalancerArn);
            if (drained != null) {
                total[0] += drained.requests();
                total[1] += drained.newConnections();
                total[2] += drained.activeConnections();
                total[3] += drained.processedBytes();
                total[4] += drained.ruleEvaluations();
            }
            return total[3] >= body.length();
        });

        assertEquals(2, total[0]);
        assertEquals(1, total[1]);
        assertEquals(1, total[2]);
        // The listener has one rule, its default, tried once per request.
        assertEquals(2, total[4]);
    }

    @Test
    void anIdleMinuteIsAnObservedZeroAndTheNextTrafficIsNotLost() {
        Instant idle = nextTick();
        publisher.publish(idle);
        given().baseUri("http://127.0.0.1").port(listenerPort).get("/").then().statusCode(200);
        Instant busy = nextTick();
        publisher.publish(busy);

        Datapoint zero = sample("ConsumedLBCapacityUnits", idle);
        assertNotNull(zero);
        assertEquals(0, zero.sum());
        assertEquals(1, zero.sampleCount());
        assertTrue(sample("ConsumedLBCapacityUnits", busy).sum() > 0);
    }

    @Test
    void aNetworkLoadBalancerAndADeletedApplicationLoadBalancerPublishNothing() {
        String networkArn = createLoadBalancer("000000000000", "capacity-nlb", "network");
        Instant tick = nextTick();
        try {
            publisher.publish(tick);
            assertNull(sample(networkArn, "ConsumedLCUs", tick));
        } finally {
            deleteLoadBalancer(networkArn);
        }
        assertNotNull(sample("ConsumedLCUs", tick));
        deleteListener(listenerArn);
        deleteTargetGroup(targetGroupArn);
        deleteLoadBalancer(loadBalancerArn);
        Instant after = nextTick();

        publisher.publish(after);

        assertNull(sample("ConsumedLCUs", after));
        // The fixture's teardown deletes again, which AWS ignores.
    }

    private Datapoint sample(String metric, Instant tick) {
        return sample(loadBalancerArn, metric, tick);
    }

    private Datapoint sample(String arn, String metric, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/ApplicationELB", metric,
                List.of(new Dimension("LoadBalancer", ElbV2AccessLogs.loadBalancerId(arn))),
                minute, minute.plusSeconds(60), 60, List.of("Sum"), null, REGION);
        assertTrue(points.size() <= 1, metric + " has " + points.size() + " datapoints");
        return points.isEmpty() ? null : points.getFirst();
    }

    // Each tick is a later minute than any before it, so the publisher's one-attempt-per-minute guard never skips one.
    private static Instant nextTick() {
        return Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(60L * MINUTES.getAndIncrement() + 1);
    }
}
