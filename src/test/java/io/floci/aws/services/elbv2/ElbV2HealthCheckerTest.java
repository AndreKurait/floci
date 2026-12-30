package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.concurrent.KeyedWorkQueue;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testing.TimelineDeadlineWaits;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.PemKeyCertOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class ElbV2HealthCheckerTest {
    private static final Duration REGISTRATION_PROBE_DELAY = Duration.ofMillis(1);
    private static final Duration TICK = Duration.ofMillis(1);
    /** The health-check timeout every target group of this class is created with. */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration LONGEST_PROBE_TIMEOUT = Duration.ofSeconds(120);

    private final Vertx vertx = Vertx.vertx();
    private final List<ElbV2HealthChecker> checkers = new ArrayList<>();
    private final TestTime time = TestTime.create();
    private final List<Long> periods = new CopyOnWriteArrayList<>();

    @Test
    void unavailableAlbNamespaceCannotProduceAHealthyDirectProbe() throws Exception {
        HttpServer server = startServer(200);
        try {
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            when(networks.proxy(group)).thenThrow(new IllegalStateException("ALB backend network is not ready"));
            ElbV2HealthChecker checker = new ElbV2HealthChecker(vertx, config, mock(Ec2Service.class), networks);
            checkers.add(checker);
            TargetDescription target = target("127.0.0.1", server.actualPort());
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            await().atMost(Duration.ofSeconds(3))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> assertEquals("unhealthy",
                            checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort())));
            assertEquals("Target.FailedHealthChecks",
                    checker.getHealth(group.getTargetGroupArn(), target.getId(), target.getPort()).reason());
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void replacingMonitoringCancelsPreviousTimerAndIgnoresItsCallback() throws Exception {
        HttpServer server = startServer(200);
        try {
            Vertx timers = mock(Vertx.class);
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            List<Handler<Long>> callbacks = new ArrayList<>();
            when(timers.setPeriodic(anyLong(), any())).thenAnswer(call -> {
                callbacks.add(call.getArgument(1));
                return (long) callbacks.size();
            });
            ElbV2HealthChecker checker = new ElbV2HealthChecker(timers, config, mock(Ec2Service.class));
            checkers.add(checker);
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            group.setHealthCheckIntervalSeconds(30);
            checker.startMonitoring(group);
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", server.actualPort())), group);
            group.setHealthCheckIntervalSeconds(7);
            checker.startMonitoring(group);
            verify(timers).setPeriodic(eq(30_000L), any());
            verify(timers).setPeriodic(eq(7_000L), any());
            verify(timers).cancelTimer(1L);
            callbacks.getFirst().handle(1L);
            assertEquals(0, checker.probeSnapshot().keys());
            assertEquals(0, checker.probeSnapshot().completed());
            callbacks.get(1).handle(2L);
            awaitCompletedProbes(checker, 1);
            assertEquals("healthy", checker.getState(group.getTargetGroupArn(), "127.0.0.1", server.actualPort()));
            checker.stopMonitoring(group.getTargetGroupArn());
            verify(timers).cancelTimer(2L);
        } finally {
            close(server);
        }
    }

    @Test
    void changedHealthPathUsesNewSettingsWithoutReplacingItsTimer() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> {
            paths.add(request.path());
            request.response().setStatusCode("/changed".equals(request.path()) ? 204 : 200).end();
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            group.setHealthCheckIntervalSeconds(5);
            checker.startMonitoring(group);
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", server.actualPort())), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            group.setHealthCheckPath("/changed");
            group.setMatcher("204");
            checker.startMonitoring(group);
            assertEquals(List.of(5_000L), periods);
            assertEquals(1, time.pendingTasks());
            time.advance(Duration.ofSeconds(10));
            awaitCompletedProbes(checker, 2);
            assertEquals(List.of("/", "/changed"), paths);
            assertEquals("healthy", checker.getState(group.getTargetGroupArn(), "127.0.0.1", server.actualPort()));
        } finally {
            close(server);
        }
    }

    @ParameterizedTest
    @CsvSource({"HTTP", "TCP"})
    void unavailableAlbNamespaceCannotProduceAHealthyDirectProbe(String protocol) throws Exception {
        HttpServer server = startServer(200);
        ElbV2HealthChecker checker = null;
        try {
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            group.setHealthCheckProtocol(protocol);
            when(networks.proxy(group)).thenThrow(new IllegalStateException("ALB backend network is not ready"));
            checker = new ElbV2HealthChecker(vertx, config, mock(Ec2Service.class),
                    new Ec2InstancePorts(), networks);
            ElbV2HealthChecker observed = checker;
            TargetDescription target = target("127.0.0.1", server.actualPort());
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertEquals("unhealthy",
                    observed.getState(group.getTargetGroupArn(), target.getId(), target.getPort())));
            assertEquals("Target.FailedHealthChecks",
                    checker.getHealth(group.getTargetGroupArn(), target.getId(), target.getPort()).reason());
        } finally {
            if (checker != null) {
                checker.shutdown();
            }
            server.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void closeVertx() {
        checkers.forEach(ElbV2HealthChecker::shutdown);
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    void slowProbeDoesNotOccupyTheSharedVertxWorker() throws Exception {
        Vertx isolated = Vertx.vertx(new VertxOptions().setWorkerPoolSize(1));
        HttpServer server = null;
        ElbV2HealthChecker checker = null;
        CompletableFuture<HttpServerResponse> response = new CompletableFuture<>();
        try {
            server = isolated.createHttpServer().requestHandler(request -> response.complete(request.response()))
                    .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().elbv2().mock()).thenReturn(false);
            checker = new ElbV2HealthChecker(isolated, config, mock(Ec2Service.class));
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            group.setHealthCheckTimeoutSeconds(10);
            TargetDescription target = target("127.0.0.1", server.actualPort());
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            HttpServerResponse pendingResponse = response.get(2, TimeUnit.SECONDS);

            assertEquals("unrelated", assertDoesNotThrow(() -> isolated.executeBlocking(() -> "unrelated", false)
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS)),
                    "A probe awaiting its response must not occupy the shared worker");
            pendingResponse.end().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            ElbV2HealthChecker observed = checker;
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> assertEquals("healthy",
                            observed.getState(group.getTargetGroupArn(), target.getId(), target.getPort())));
        } finally {
            try {
                if (checker != null) {
                    checker.shutdown();
                }
                if (response.isDone() && !response.join().ended()) {
                    response.join().end();
                }
                if (server != null) {
                    server.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
                }
            } finally {
                isolated.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void tcpProbeConnectsWithoutSendingHttpOrApplyingTheHttpMatcher() throws Exception {
        CompletableFuture<Integer> received = new CompletableFuture<>();
        AtomicInteger bytes = new AtomicInteger();
        NetServer server = vertx.createNetServer().connectHandler(socket -> socket
                .handler(buffer -> bytes.addAndGet(buffer.length()))
                .closeHandler(ignored -> received.complete(bytes.get())))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        ElbV2HealthChecker checker = healthChecker();
        try {
            TargetGroup group = targetGroup(server.actualPort(), "404", 1, 1);
            group.setProtocol("TCP");
            group.setHealthCheckProtocol("TCP");
            TargetDescription target = target("127.0.0.1", server.actualPort());
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            assertEquals(0, received.get(2, TimeUnit.SECONDS), "A TCP health check must send no HTTP payload");
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> assertEquals("healthy",
                            checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort())));
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void tcpProbeOfATargetThatReadsTheProxyProtocolSendsItsHeaderAlone() throws Exception {
        CompletableFuture<Buffer> received = new CompletableFuture<>();
        Buffer bytes = Buffer.buffer();
        NetServer server = vertx.createNetServer().connectHandler(socket -> socket.handler(bytes::appendBuffer)
                        .closeHandler(ignored -> received.complete(bytes)))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            TargetGroup group = tcpTargetGroup(server.actualPort());
            group.setAttributes(Map.of("proxy_protocol_v2.enabled", "true"));
            healthChecker().addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", server.actualPort())), group);
            assertEquals(Buffer.buffer(ElbV2ProxyProtocol.healthCheck()), received.get(2, TimeUnit.SECONDS));
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /** Such a target takes no connection without the header, a health check's included. */
    @ParameterizedTest
    @CsvSource({"HTTP, true, 200, healthy", "HTTPS, true, 200, healthy", "HTTP, true, 404, unhealthy", "HTTP, false, 200, unhealthy"})
    void httpProbeOfATargetThatReadsTheProxyProtocolBeginsWithItsHeader(String protocol, boolean enabled, int status,
                                                                        String state) throws Exception {
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "target.example.test", List.of(), KeyAlgorithm.RSA_2048);
        HttpServer server = vertx.createHttpServer(new HttpServerOptions().setUseProxyProtocol(true)
                        .setSsl("HTTPS".equals(protocol)).setKeyCertOptions(new PemKeyCertOptions()
                                .addCertValue(Buffer.buffer(certificate.certificatePem()))
                                .addKeyValue(Buffer.buffer(certificate.privateKeyPem()))))
                .requestHandler(request -> request.response().setStatusCode(
                        "/ping".equals(request.path()) ? status : 500).end())
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            group.setProtocol("TCP");
            group.setHealthCheckProtocol(protocol);
            group.setHealthCheckPath("/ping");
            group.setAttributes(Map.of("proxy_protocol_v2.enabled", String.valueOf(enabled)));
            TargetDescription target = target("127.0.0.1", server.actualPort());
            ElbV2HealthChecker checker = healthChecker();
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(state,
                    checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort())));
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void tcpProbeRejectsAClosedPort() throws Exception {
        int port = FreePorts.anyInterfacePort();
        ElbV2HealthChecker checker = healthChecker();
        TargetGroup group = targetGroup(port, "200", 1, 1);
        group.setProtocol("TCP");
        group.setHealthCheckProtocol("TCP");
        TargetDescription target = target("127.0.0.1", port);
        checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
        await().atMost(Duration.ofSeconds(2))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> assertEquals("unhealthy",
                        checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort())));
    }

    @Test
    void purgingAnAccountEndsTheHealthChecksOfItsTargetGroupsAlone() {
        Vertx timers = mock(Vertx.class);
        when(timers.setPeriodic(anyLong(), any())).thenReturn(1L, 2L);
        ElbV2HealthChecker checker = new ElbV2HealthChecker(timers, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(Ec2Service.class));
        checkers.add(checker);
        TargetGroup closed = targetGroup(8080, "200", 1, 1);
        TargetGroup kept = targetGroup(8080, "200", 1, 1);
        kept.setTargetGroupArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:targetgroup/app/1234");
        checker.startMonitoring(closed);
        checker.startMonitoring(kept);

        checker.purgeAccount("000000000000");

        verify(timers).cancelTimer(1L);
        verify(timers, never()).cancelTimer(2L);
    }

    @Test
    void successfulProbeTransitionsTargetToHealthy() throws Exception {
        HttpServer server = startServer(200);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup targetGroup = targetGroup(server.actualPort(), "200", 1, 1);
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);

            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> {
                        ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                                targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
                        assertEquals("healthy", health.state());
                        assertNull(health.reason());
                        assertNull(health.description());
                    });
        } finally {
            close(server);
        }
    }


    @Test
    void tcpCheckPassesOnAnOpenConnectionWithoutSpeakingHttp() throws Exception {
        NetServer server = vertx.createNetServer().connectHandler(NetSocket::close)
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup targetGroup = tcpTargetGroup(server.actualPort());
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);

            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertEquals("healthy",
                    checker.getHealth(targetGroup.getTargetGroupArn(), target.getId(), target.getPort()).state()));
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void tcpCheckFailsWhenTheConnectionIsRefused() throws Exception {
        int closedPort = FreePorts.anyInterfacePort();
        ElbV2HealthChecker checker = healthChecker();
        TargetGroup targetGroup = tcpTargetGroup(closedPort);
        TargetDescription target = target("127.0.0.1", closedPort);

        checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                    targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
            assertEquals("unhealthy", health.state());
            assertEquals("Target.FailedHealthChecks", health.reason());
        });
    }

    @Test
    void responseCodeMismatchTransitionsTargetToUnhealthyWithAwsReason() throws Exception {
        HttpServer server = startServer(503);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup targetGroup = targetGroup(server.actualPort(), "200", 1, 1);
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);

            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> {
                        ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                                targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
                        assertEquals("unhealthy", health.state());
                        assertEquals("Target.ResponseCodeMismatch", health.reason());
                        assertEquals("Health checks failed with these codes: [503]", health.description());
                    });
        } finally {
            close(server);
        }
    }

    @Test
    void timedOutProbeTransitionsTargetToUnhealthyWithAwsReason() throws Exception {
        HttpServer server = startHangingServer();
        TestTime time = TestTime.create();
        TimelineDeadlineWaits waits = new TimelineDeadlineWaits(time);
        try {
            ElbV2HealthChecker checker = timelineDeadlineChecker(mock(Ec2Service.class), waits);
            TargetGroup targetGroup = targetGroup(server.actualPort(), "200", 1, 1);
            // The longest timeout a target group takes, so the socket's own real-time timeout
            // cannot fire while the timeline is still short of the deadline.
            targetGroup.setHealthCheckTimeoutSeconds((int) LONGEST_PROBE_TIMEOUT.toSeconds());
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);
            waits.awaitWaiting(1);
            time.advance(LONGEST_PROBE_TIMEOUT.minusNanos(1));
            assertEquals("Elb.RegistrationInProgress", checker.getHealth(
                    targetGroup.getTargetGroupArn(), target.getId(), target.getPort()).reason(),
                    "The probe has its whole health-check timeout");
            time.advance(Duration.ofNanos(1));

            ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                    targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
            assertEquals("unhealthy", health.state());
            assertEquals("Target.Timeout", health.reason());
            assertEquals("Request timed out", health.description());
        } finally {
            close(server);
        }
    }

    @Test
    void timedOutLookupKeepsOneProbeUntilTheLookupActuallyCompletes() throws Exception {
        HttpServer server = startServer(200);
        CompletableFuture<Void> entered = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger lookups = new AtomicInteger();
        Ec2Service ec2 = mock(Ec2Service.class);
        Instance instance = new Instance();
        instance.setContainerBridgeIp("127.0.0.1");
        when(ec2.findInstanceById("000000000000", "i-blocked")).thenAnswer(ignored -> {
            lookups.incrementAndGet();
            entered.complete(null);
            // Like a native hostname lookup, join does not stop when its thread is interrupted.
            release.join();
            return instance;
        });
        TimelineDeadlineWaits waits = new TimelineDeadlineWaits(time);
        ElbV2HealthChecker checker = timelineDeadlineChecker(ec2, waits);
        TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
        group.setTargetType("instance");
        TargetDescription blocked = target("i-blocked", server.actualPort());
        try {
            checker.addTargets(group.getTargetGroupArn(), List.of(blocked), group);
            entered.get(2, TimeUnit.SECONDS);
            waits.awaitWaiting(1);
            time.advance(PROBE_TIMEOUT.minusNanos(1));
            assertEquals("Elb.RegistrationInProgress",
                    checker.getHealth(group.getTargetGroupArn(), blocked.getId(), blocked.getPort()).reason(),
                    "The lookup has its whole health-check timeout");
            time.advance(Duration.ofNanos(1));
            assertEquals("Target.Timeout",
                    checker.getHealth(group.getTargetGroupArn(), blocked.getId(), blocked.getPort()).reason());
            awaitCompletedProbes(checker, 1);
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", server.actualPort())), group);
            awaitCompletedProbes(checker, 2);
            assertEquals("healthy", checker.getState(group.getTargetGroupArn(), "127.0.0.1", server.actualPort()));
            // Only the reachable target is probed again: three probes ran and the lookup was entered once.
            checker.probeAll(group.getTargetGroupArn(), group);
            awaitCompletedProbes(checker, 3);
            assertEquals(1, lookups.get(), "A timed-out lookup still owns its target's probe");
            release.complete(null);
            await().atMost(Duration.ofSeconds(3))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> {
                        checker.probeAll(group.getTargetGroupArn(), group);
                        assertEquals("healthy",
                                checker.getState(group.getTargetGroupArn(), blocked.getId(), blocked.getPort()));
                    });
        } finally {
            release.complete(null);
            close(server);
        }
    }

    @Test
    void timedOutLookupsRetainTheirSharedProbeSlotsUntilTheyFinish() throws Exception {
        HttpServer server = startServer(200);
        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger lookups = new AtomicInteger();
        Ec2Service ec2 = mock(Ec2Service.class);
        Instance instance = new Instance();
        instance.setContainerBridgeIp("127.0.0.1");
        when(ec2.findInstanceById(eq("000000000000"), any())).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(1).startsWith("i-held-")) {
                lookups.incrementAndGet();
                release.join();
            }
            return instance;
        });
        TimelineDeadlineWaits waits = new TimelineDeadlineWaits(time);
        ElbV2HealthChecker checker = timelineDeadlineChecker(ec2, waits);
        TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
        group.setTargetType("instance");
        List<TargetDescription> held = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            held.add(target("i-held-" + i, server.actualPort()));
        }
        try {
            checker.addTargets(group.getTargetGroupArn(), held, group);
            await().atMost(Duration.ofSeconds(3))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> lookups.get() == 32);
            waits.awaitWaiting(32);
            time.advance(PROBE_TIMEOUT.minusNanos(1));
            for (TargetDescription target : held) {
                assertEquals("Elb.RegistrationInProgress", checker.getHealth(
                        group.getTargetGroupArn(), target.getId(), target.getPort()).reason());
            }
            time.advance(Duration.ofNanos(1));
            awaitCompletedProbes(checker, 32);
            for (TargetDescription target : held) {
                assertEquals("Target.Timeout", checker.getHealth(
                        group.getTargetGroupArn(), target.getId(), target.getPort()).reason());
            }
            // The registration probe of the reachable target, then one more pass, both find no free slot.
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", server.actualPort())), group);
            awaitCompletedProbes(checker, 33);
            checker.probeAll(group.getTargetGroupArn(), group);
            awaitCompletedProbes(checker, 34);
            assertEquals(32, lookups.get());
            assertEquals("initial", checker.getState(
                    group.getTargetGroupArn(), "127.0.0.1", server.actualPort()),
                    "An expired caller deadline must not release a still-running worker's slot");
            release.complete(null);
            await().atMost(Duration.ofSeconds(3))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> {
                        checker.probeAll(group.getTargetGroupArn(), group);
                        assertEquals("healthy",
                                checker.getState(group.getTargetGroupArn(), "127.0.0.1", server.actualPort()));
                    });
        } finally {
            release.complete(null);
            close(server);
        }
    }

    @Test
    void firstSuccessfulProbeMakesNewTargetHealthyRegardlessOfRecoveryThreshold() throws Exception {
        HttpServer server = startServer(200);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup targetGroup = targetGroup(server.actualPort(), "200", 10, 2);
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);

            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> {
                        ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                                targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
                        assertEquals("healthy", health.state());
                        assertNull(health.reason());
                        assertNull(health.description());
                    });
        } finally {
            close(server);
        }
    }

    @Test
    void successfulProbeBelowThresholdReturnsInitialHealthCheckingReason() throws Exception {
        HttpServer server = startServer(200);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup targetGroup = targetGroup(server.actualPort(), "200", 2, 1);
            targetGroup.setProtocol("TCP");
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);

            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> {
                        ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                                targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
                        assertEquals("initial", health.state());
                        assertEquals("Elb.InitialHealthChecking", health.reason());
                        assertEquals("Initial health checks in progress", health.description());
                    });
        } finally {
            close(server);
        }
    }

    @Test
    void recoveringTargetRemainsUnhealthyUntilHealthyThresholdIsMet() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(503);
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = vertx.createHttpServer()
                .requestHandler(request -> {
                    requestCount.incrementAndGet();
                    request.response().setStatusCode(statusCode.get()).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage()
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup targetGroup = targetGroup(server.actualPort(), "200", 2, 1);
            TargetDescription target = target("127.0.0.1", server.actualPort());
            Duration interval = Duration.ofSeconds(1);

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            assertEquals("unhealthy",
                    checker.getHealth(targetGroup.getTargetGroupArn(), target.getId(), target.getPort()).state());

            statusCode.set(200);
            targetGroup.setHealthCheckIntervalSeconds(1);
            checker.startMonitoring(targetGroup);
            time.advance(interval.minus(TICK));
            assertEquals(1, requestCount.get(), "No probe is due before the interval has passed");
            time.advance(TICK);
            awaitCompletedProbes(checker, 2);

            // One success is short of the threshold of two
            ElbV2HealthChecker.TargetHealthStatus recovering = checker.getHealth(
                    targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
            assertEquals("unhealthy", recovering.state());
            assertEquals("Target.ResponseCodeMismatch", recovering.reason());
            assertEquals(2, requestCount.get());

            time.advance(interval);
            awaitCompletedProbes(checker, 3);
            ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                    targetGroup.getTargetGroupArn(), target.getId(), target.getPort());
            assertEquals("healthy", health.state());
            assertNull(health.reason());
            assertNull(health.description());
            assertEquals(3, requestCount.get());
        } finally {
            close(server);
        }
    }

    @ParameterizedTest
    @CsvSource({"0,30,30000", "100,30,100", "5000,1,1000", "1,30,1"})
    void optionalIntervalCeilingPreservesShorterRequestedIntervals(
            long ceilingMillis, int requestedSeconds, long scheduledMillis) {
        Vertx scheduler = mock(Vertx.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elbv2().maxHealthCheckIntervalMillis()).thenReturn(ceilingMillis);
        ElbV2HealthChecker checker = new ElbV2HealthChecker(scheduler, config, mock(Ec2Service.class));
        checkers.add(checker);
        TargetGroup group = targetGroup(8080, "200", 2, 2);
        group.setHealthCheckIntervalSeconds(requestedSeconds);

        checker.startMonitoring(group);

        verify(scheduler).setPeriodic(eq(scheduledMillis), any());
        assertEquals(requestedSeconds, group.getHealthCheckIntervalSeconds());
    }

    @Test
    void negativeIntervalCeilingIsRejectedAtStartup() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elbv2().maxHealthCheckIntervalMillis()).thenReturn(-1L);

        assertThrows(IllegalArgumentException.class,
                () -> new ElbV2HealthChecker(vertx, config, mock(Ec2Service.class)));
    }

    @Test
    void acceleratedRecoveryStillRequiresEverySuccessfulProbe() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CompletableFuture<HttpServerResponse> firstSuccess = new CompletableFuture<>();
        CompletableFuture<HttpServerResponse> secondSuccess = new CompletableFuture<>();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> {
            int number = requests.incrementAndGet();
            if (number < 3) {
                request.response().setStatusCode(number == 1 ? 200 : 503).end();
            } else if (number == 3) {
                firstSuccess.complete(request.response());
            } else {
                secondSuccess.complete(request.response());
            }
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            Duration ceiling = Duration.ofMillis(20);
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().elbv2().maxHealthCheckIntervalMillis()).thenReturn(ceiling.toMillis());
            ElbV2HealthChecker checker = timedHealthChecker(config);
            TargetGroup group = targetGroup(server.actualPort(), "200", 2, 1);
            group.setHealthCheckIntervalSeconds(30);
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.startMonitoring(group);
            assertEquals(List.of(ceiling.toMillis()), periods);
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            assertEquals("healthy", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));

            // The first tick comes 1 ms short of a full interval after the registration probe
            time.advance(ceiling.minus(REGISTRATION_PROBE_DELAY));
            assertEquals(1, requests.get());
            assertEquals(0, checker.probeSnapshot().keys());
            time.advance(ceiling);
            awaitCompletedProbes(checker, 2);
            assertEquals("unhealthy", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));
            time.advance(ceiling);
            HttpServerResponse first = firstSuccess.get(2, TimeUnit.SECONDS);
            // Every further tick finds the unanswered probe still in flight and starts nothing
            for (int tick = 0; tick < 5; tick++) {
                time.advance(ceiling);
            }
            assertEquals(3, requests.get());
            assertEquals(1, checker.probeSnapshot().keys());
            first.end().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            awaitCompletedProbes(checker, 3);
            assertEquals("unhealthy", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));

            time.advance(ceiling);
            HttpServerResponse second = secondSuccess.get(2, TimeUnit.SECONDS);
            assertEquals("unhealthy", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));
            second.end().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            awaitCompletedProbes(checker, 4);
            assertEquals("healthy", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));
            assertEquals(30, group.getHealthCheckIntervalSeconds());
            assertEquals(2, group.getHealthyThresholdCount());
        } finally {
            close(server);
        }
    }

    @Test
    void acceleratedFailuresCountForTheGroupOnlyAfterTheTimeItsOwnIntervalTakes() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(503);
        HttpServer server = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(statusCode.get()).end())
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            Duration ceiling = Duration.ofSeconds(5);
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().elbv2().maxHealthCheckIntervalMillis()).thenReturn(ceiling.toMillis());
            ElbV2HealthChecker checker = timedHealthChecker(config);
            TargetGroup group = targetGroup(server.actualPort(), "200", 2, 3);
            group.setHealthCheckIntervalSeconds(30);
            String arn = group.getTargetGroupArn();
            TargetDescription target = target("127.0.0.1", server.actualPort());
            assertFalse(checker.failedForGroupInterval(arn, group, target.getId(), target.getPort()),
                    "a target that was never registered has not failed");

            checker.addTargets(arn, List.of(target), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            checker.startMonitoring(group);
            // The group asks for three failures 30 seconds apart, so three of them 5 seconds apart are not enough
            for (int probes = 2; probes <= 18; probes++) {
                time.advance(ceiling);
                awaitCompletedProbes(checker, probes);
                assertEquals("initial", checker.getState(arn, target.getId(), target.getPort()));
                assertFalse(checker.failedForGroupInterval(arn, group, target.getId(), target.getPort()),
                        "after " + ceiling.multipliedBy(probes - 1));
            }
            time.advance(ceiling);
            awaitCompletedProbes(checker, 19);
            assertTrue(checker.failedForGroupInterval(arn, group, target.getId(), target.getPort()),
                    "after three times the group's 30 seconds");
            assertEquals("unhealthy", checker.getState(arn, target.getId(), target.getPort()));

            // One passing probe ends the run of failures, though the target stays unhealthy until it has passed two
            statusCode.set(200);
            time.advance(ceiling);
            awaitCompletedProbes(checker, 20);
            assertEquals("unhealthy", checker.getState(arn, target.getId(), target.getPort()));
            assertFalse(checker.failedForGroupInterval(arn, group, target.getId(), target.getPort()));
        } finally {
            close(server);
        }
    }

    @Test
    void aStartingTargetIsHealthyAtItsFirstPassAfterAnyNumberOfAcceleratedFailures() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(503);
        HttpServer server = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(statusCode.get()).end())
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            Duration ceiling = Duration.ofSeconds(1);
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().elbv2().maxHealthCheckIntervalMillis()).thenReturn(ceiling.toMillis());
            ElbV2HealthChecker checker = timedHealthChecker(config);
            TargetGroup group = targetGroup(server.actualPort(), "200", 3, 5);
            group.setHealthCheckIntervalSeconds(30);
            String arn = group.getTargetGroupArn();
            TargetDescription target = target("127.0.0.1", server.actualPort());

            checker.addTargets(arn, List.of(target), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            checker.startMonitoring(group);
            for (int probes = 2; probes <= 20; probes++) {
                time.advance(ceiling);
                awaitCompletedProbes(checker, probes);
            }
            assertEquals("initial", checker.getState(arn, target.getId(), target.getPort()));

            statusCode.set(200);
            time.advance(ceiling);
            awaitCompletedProbes(checker, 21);
            assertEquals("healthy", checker.getState(arn, target.getId(), target.getPort()));

            // From then on the probes count at their own pace
            statusCode.set(503);
            for (int probes = 22; probes <= 26; probes++) {
                assertEquals("healthy", checker.getState(arn, target.getId(), target.getPort()));
                time.advance(ceiling);
                awaitCompletedProbes(checker, probes);
            }
            assertEquals("unhealthy", checker.getState(arn, target.getId(), target.getPort()));
        } finally {
            close(server);
        }
    }

    @Test
    void numericHealthCheckPortIsProbedInsteadOfTrafficPort() throws Exception {
        HttpServer traffic = startServer(404);
        HttpServer health = startServer(200);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup targetGroup = targetGroup(traffic.actualPort(), "200", 1, 1);
            targetGroup.setHealthCheckPort(String.valueOf(health.actualPort()));
            TargetDescription target = target("127.0.0.1", traffic.actualPort());

            checker.addTargets(targetGroup.getTargetGroupArn(), List.of(target), targetGroup);

            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> assertEquals(
                            "healthy",
                            checker.getHealth(targetGroup.getTargetGroupArn(), target.getId(), traffic.actualPort()).state()));
        } finally {
            close(traffic);
            close(health);
        }
    }

    @Test
    void trafficPortKeywordOrInvalidPortProbesTargetPort() {
        TargetGroup targetGroup = new TargetGroup();
        targetGroup.setHealthCheckPort("traffic-port");
        assertEquals(50051, ElbV2HealthChecker.healthCheckPort(targetGroup, 50051));
        targetGroup.setHealthCheckPort(null);
        assertEquals(50051, ElbV2HealthChecker.healthCheckPort(targetGroup, 50051));
        targetGroup.setHealthCheckPort("8080");
        assertEquals(8080, ElbV2HealthChecker.healthCheckPort(targetGroup, 50051));
        targetGroup.setHealthCheckPort("70000");
        assertEquals(50051, ElbV2HealthChecker.healthCheckPort(targetGroup, 50051));
        targetGroup.setHealthCheckPort("not-a-port");
        assertEquals(50051, ElbV2HealthChecker.healthCheckPort(targetGroup, 50051));
    }

    @Test
    void registrationStateCarriesAwsReasonUntilFirstProbeCompletes() {
        ElbV2HealthChecker checker = healthChecker();

        ElbV2HealthChecker.TargetHealthStatus health = checker.getHealth(
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/app/1234",
                "i-1234567890abcdef0",
                8080);

        assertEquals("initial", health.state());
        assertEquals("Elb.RegistrationInProgress", health.reason());
        assertEquals("Target registration is in progress", health.description());
    }

    @Test
    void slowTargetDoesNotDelayAnUnrelatedHealthyTarget() throws Exception {
        CompletableFuture<HttpServerResponse> slowRequest = new CompletableFuture<>();
        HttpServer slow = vertx.createHttpServer().requestHandler(request -> slowRequest.complete(request.response()))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        HttpServer fast = startServer(200);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup group = targetGroup(slow.actualPort(), "200", 1, 1);
            group.setHealthCheckTimeoutSeconds(5);
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", slow.actualPort())), group);
            HttpServerResponse response = slowRequest.get(2, TimeUnit.SECONDS);
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", fast.actualPort())), group);
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> assertEquals("healthy",
                            checker.getState(group.getTargetGroupArn(), "127.0.0.1", fast.actualPort())));
            assertTrue(!response.ended());
            response.end();
        } finally {
            close(slow);
            close(fast);
        }
    }

    @Test
    void blockedProbesRespectTheSharedConcurrencyLimit() throws Exception {
        List<HttpServerResponse> requests = new CopyOnWriteArrayList<>();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> requests.add(request.response()))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = healthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            group.setHealthCheckPort(Integer.toString(server.actualPort()));
            group.setHealthCheckTimeoutSeconds(10);
            List<TargetDescription> targets = new ArrayList<>();
            for (int i = 0; i < 33; i++) {
                targets.add(target("127.0.0.1", 10000 + i));
            }
            checker.addTargets(group.getTargetGroupArn(), targets, group);
            await().atMost(Duration.ofSeconds(3))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> requests.size() == 32);
            // All 33 probes are queued, and the 33rd cannot start while the 32 slots are held
            KeyedWorkQueue.Snapshot blocked = checker.probeSnapshot();
            assertEquals(33, blocked.keys());
            assertEquals(32, blocked.active());
            assertEquals(0, blocked.completed());
            assertEquals(32, requests.size());
            for (HttpServerResponse response : List.copyOf(requests)) {
                response.end();
            }
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> requests.size() == 33);
            requests.get(32).end();
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> targets.stream().allMatch(target ->
                            "healthy".equals(checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()))));
        } finally {
            close(server);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"deregister", "stop", "reset"})
    void lateProbeCannotPublishIntoANewRegistration(String removal) throws Exception {
        List<HttpServerResponse> requests = new CopyOnWriteArrayList<>();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> requests.add(request.response()))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            group.setHealthCheckTimeoutSeconds(10);
            TargetDescription target = target("127.0.0.1", server.actualPort());
            checker.startMonitoring(group);
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> requests.size() == 1);
            for (int registration = 0; registration < 40; registration++) {
                switch (removal) {
                    case "deregister" -> checker.removeTargets(group.getTargetGroupArn(), List.of(target), group);
                    case "stop" -> checker.stopMonitoring(group.getTargetGroupArn());
                    case "reset" -> checker.clear();
                    default -> throw new AssertionError(removal);
                }
                checker.startMonitoring(group);
                checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
                time.advance(REGISTRATION_PROBE_DELAY);
            }
            // Every registration's own probe came due, and none could start beside the unanswered one
            KeyedWorkQueue.Snapshot beforeAnswer = checker.probeSnapshot();
            assertEquals(1, beforeAnswer.keys());
            assertEquals(1, beforeAnswer.active());
            assertEquals(0, beforeAnswer.completed());
            assertEquals(1, requests.size());
            requests.getFirst().end().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> requests.size() == 2);
            // The late probe has finished, so its result had its chance to reach the new registration
            await().atMost(Duration.ofSeconds(5))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> checker.probeSnapshot().completed() == 1);
            assertEquals("Elb.RegistrationInProgress",
                    checker.getHealth(group.getTargetGroupArn(), target.getId(), target.getPort()).reason());
            requests.get(1).setStatusCode(503).end();
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> assertEquals("unhealthy",
                            checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort())));
        } finally {
            close(server);
        }
    }

    @Test
    void repeatedRegistrationsDoNotBypassConfiguredHealthThreshold() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> {
            requests.incrementAndGet();
            request.response().end();
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 3, 1);
            group.setProtocol("TCP");
            TargetDescription target = target("127.0.0.1", server.actualPort());
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            for (int i = 0; i < 100; i++) {
                checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            }
            // A repeated registration schedules no probe at all
            assertEquals(0, time.pendingTasks());
            KeyedWorkQueue.Snapshot settled = checker.probeSnapshot();
            assertEquals(0, settled.keys());
            assertEquals(1, settled.completed());
            assertEquals(1, requests.get());
            assertEquals("initial", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));
        } finally {
            close(server);
        }
    }

    @Test
    void changingIntervalPreservesCountersAndReplacesTheOldTimer() throws Exception {
        HttpServer server = startServer(200);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 2, 1);
            group.setProtocol("TCP");
            group.setHealthCheckIntervalSeconds(30);
            checker.startMonitoring(group);
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", server.actualPort())), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            assertEquals("Elb.InitialHealthChecking",
                    checker.getHealth(group.getTargetGroupArn(), "127.0.0.1", server.actualPort()).reason());
            group.setHealthCheckIntervalSeconds(1);
            checker.startMonitoring(group);
            assertEquals(List.of(30_000L, 1_000L), periods);
            assertEquals(1, time.pendingTasks(), "The 30-second timer is replaced, not kept beside the new one");

            time.advance(Duration.ofSeconds(1).minus(TICK));
            assertEquals(1, checker.probeSnapshot().completed());
            assertEquals(0, checker.probeSnapshot().keys());
            time.advance(TICK);
            awaitCompletedProbes(checker, 2);
            // The success counted before the change still counts toward the threshold of two
            assertEquals("healthy", checker.getState(group.getTargetGroupArn(), "127.0.0.1", server.actualPort()));
        } finally {
            close(server);
        }
    }

    @Test
    void resultFromPreviousHealthSettingsCannotChangeHealth() throws Exception {
        CompletableFuture<HttpServerResponse> requestArrived = new CompletableFuture<>();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> requestArrived.complete(request.response()))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
            checker.startMonitoring(group);
            checker.addTargets(group.getTargetGroupArn(), List.of(target("127.0.0.1", server.actualPort())), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            HttpServerResponse response = requestArrived.get(2, TimeUnit.SECONDS);
            group.setMatcher("503");
            checker.startMonitoring(group);
            response.end().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            awaitCompletedProbes(checker, 1);
            assertEquals("Elb.RegistrationInProgress",
                    checker.getHealth(group.getTargetGroupArn(), "127.0.0.1", server.actualPort()).reason());
        } finally {
            close(server);
        }
    }

    @ParameterizedTest
    @CsvSource({"HTTP,1", "HTTPS,1", "LAMBDA,1", "TCP,2", "TLS,2", "UDP,2", "TCP_UDP,2", "GENEVE,2"})
    void initialAdmissionRespectsTargetGroupKind(String protocol, int requiredSuccesses) throws Exception {
        HttpServer server = startServer(200);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 2, 1);
            group.setProtocol("LAMBDA".equals(protocol) ? null : protocol);
            group.setTargetType("LAMBDA".equals(protocol) ? "lambda" : "ip");
            group.setHealthCheckProtocol("HTTP");
            TargetDescription target = target("127.0.0.1", server.actualPort());
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);

            ElbV2HealthChecker.TargetHealthStatus first = checker.getHealth(
                    group.getTargetGroupArn(), target.getId(), target.getPort());
            assertEquals(requiredSuccesses == 1 ? "healthy" : "initial", first.state());
            assertEquals(requiredSuccesses == 1 ? null : "Elb.InitialHealthChecking", first.reason());
            assertEquals(requiredSuccesses == 1 ? null : "Initial health checks in progress", first.description());

            group.setHealthCheckIntervalSeconds(1);
            checker.startMonitoring(group);
            time.advance(Duration.ofSeconds(1));
            // Lambda target groups are not monitored periodically, so only the registration probe ran
            awaitCompletedProbes(checker, "LAMBDA".equals(protocol) ? 1 : 2);
            ElbV2HealthChecker.TargetHealthStatus healthy = checker.getHealth(
                    group.getTargetGroupArn(), target.getId(), target.getPort());
            assertEquals("healthy", healthy.state());
            assertNull(healthy.reason());
            assertNull(healthy.description());
        } finally {
            close(server);
        }
    }

    @Test
    void periodicProbeRetainsIntervalAndNetworkAdmissionThreshold() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> {
            requests.incrementAndGet();
            request.response().end();
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            ElbV2HealthChecker checker = timedHealthChecker();
            TargetGroup group = targetGroup(server.actualPort(), "200", 3, 1);
            group.setProtocol("TCP");
            group.setHealthCheckIntervalSeconds(5);
            TargetDescription target = target("127.0.0.1", server.actualPort());
            Duration interval = Duration.ofSeconds(5);

            checker.startMonitoring(group);
            assertEquals(List.of(interval.toMillis()), periods);
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            time.advance(REGISTRATION_PROBE_DELAY);
            awaitCompletedProbes(checker, 1);
            assertEquals("initial", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));
            assertEquals("Elb.InitialHealthChecking",
                    checker.getHealth(group.getTargetGroupArn(), target.getId(), target.getPort()).reason());

            // The first tick comes 1 ms short of a full interval after the registration probe
            time.advance(interval.minus(REGISTRATION_PROBE_DELAY));
            assertEquals(0, checker.probeSnapshot().keys());
            assertEquals(1, requests.get());
            assertEquals("initial", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));

            time.advance(interval);
            awaitCompletedProbes(checker, 2);
            assertEquals(2, requests.get());
            assertEquals("initial", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));

            time.advance(interval);
            awaitCompletedProbes(checker, 3);
            assertEquals(3, requests.get());
            assertEquals("healthy", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));
            checker.stopMonitoring(group.getTargetGroupArn());
            assertEquals(0, time.pendingTasks());
            assertEquals("initial", checker.getState(group.getTargetGroupArn(), target.getId(), target.getPort()));
        } finally {
            close(server);
        }
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void inFlightProbeRetainsItsProtocolAndIgnoresChangedSettings(boolean changeProtocol) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = vertx.createHttpServer().requestHandler(request -> {
            requests.incrementAndGet();
            request.response().end();
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CompletableFuture<Void> lookupStarted = new CompletableFuture<>();
        CompletableFuture<Void> releaseLookup = new CompletableFuture<>();
        Ec2Service ec2 = mock(Ec2Service.class);
        Instance instance = new Instance();
        instance.setContainerBridgeIp("127.0.0.1");
        when(ec2.findInstanceById(eq("000000000000"), any())).thenAnswer(invocation -> {
            lookupStarted.complete(null);
            releaseLookup.join();
            return instance;
        });
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ElbV2HealthChecker checker = new ElbV2HealthChecker(vertx, config, ec2);
        checkers.add(checker);
        TargetGroup group = targetGroup(server.actualPort(), "200", 1, 1);
        group.setTargetType("instance");
        group.setHealthCheckProtocol("HTTP");
        TargetDescription target = target("i-protocol", server.actualPort());
        try {
            checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
            lookupStarted.get(2, TimeUnit.SECONDS);
            if (changeProtocol) {
                group.setHealthCheckProtocol("HTTPS");
            }
            releaseLookup.complete(null);
            await().atMost(Duration.ofSeconds(2))
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> requests.get() == 1);
            if (changeProtocol) {
                awaitCompletedProbes(checker, 1);
                assertEquals("initial", checker.getState(
                        group.getTargetGroupArn(), target.getId(), target.getPort()),
                        "A result for the previous settings must not change current health");
            } else {
                await().atMost(Duration.ofSeconds(2))
                        .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                        .untilAsserted(() ->
                                assertEquals("healthy", checker.getState(
                                        group.getTargetGroupArn(), target.getId(), target.getPort())));
            }
        } finally {
            releaseLookup.complete(null);
            close(server);
        }
    }

    @Test
    void http2GroupIsProbedOverHttp2FromTheFirstByte() throws Exception {
        CompletableFuture<String> probe = new CompletableFuture<>();
        HttpServer server = startServer(request -> {
            probe.complete(request.version() + " " + request.method() + " " + request.path());
            request.response().end();
        });
        try {
            assertEquals("healthy", probedHealth(server, "HTTP2", "200", null).state());
            assertEquals("HTTP_2 GET /", probe.get(2, TimeUnit.SECONDS));
        } finally {
            close(server);
        }
    }

    @Test
    void http2GroupFailsATargetThatSpeaksOnlyHttp1() throws Exception {
        HttpServer server = vertx.createHttpServer(new HttpServerOptions().setHttp2ClearTextEnabled(false))
                .requestHandler(request -> request.response().end())
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        try {
            assertEquals("unhealthy", probedHealth(server, "HTTP2", "200", null).state());
        } finally {
            close(server);
        }
    }

    @ParameterizedTest
    @CsvSource({"12,true", "12,false", "0-5;12,true", "0-5;12,false"})
    void grpcGroupIsProbedWithACallWhoseStatusItsMatcherHolds(String matcher, boolean trailersOnly) throws Exception {
        CompletableFuture<String> probe = new CompletableFuture<>();
        HttpServer server = startServer(request -> request.body().onSuccess(body -> {
            probe.complete(request.method() + " " + request.path() + " " + request.getHeader("Content-Type") + " "
                    + request.getHeader("TE") + " " + body.length());
            answerCall(request.response(), "12", trailersOnly);
        }));
        try {
            assertEquals("healthy", probedHealth(server, "GRPC", null, matcher.replace(';', ',')).state());
            assertEquals("POST / application/grpc trailers 5", probe.get(2, TimeUnit.SECONDS));
        } finally {
            close(server);
        }
    }

    @Test
    void grpcStatusOutsideTheMatcherIsACodeMismatch() throws Exception {
        HttpServer server = startServer(request -> answerCall(request.response(), "14", false));
        try {
            ElbV2HealthChecker.TargetHealthStatus health = probedHealth(server, "GRPC", null, "0");
            assertEquals("unhealthy", health.state());
            assertEquals("Target.ResponseCodeMismatch", health.reason());
            assertEquals("Health checks failed with these codes: [14]", health.description());
        } finally {
            close(server);
        }
    }

    @Test
    void anAnswerWithNoGrpcStatusFailsTheCheck() throws Exception {
        HttpServer server = startServer(request -> request.response().end("not gRPC"));
        try {
            ElbV2HealthChecker.TargetHealthStatus health = probedHealth(server, "GRPC", null, "0-99");
            assertEquals("unhealthy", health.state());
            assertEquals("Target.FailedHealthChecks", health.reason());
        } finally {
            close(server);
        }
    }

    @Test
    void aGrpcTargetThatNeverAnswersTimesOut() throws Exception {
        HttpServer server = startHangingServer();
        try {
            assertEquals("Target.Timeout", probedHealth(server, "GRPC", null, "0").reason());
        } finally {
            close(server);
        }
    }

    @ParameterizedTest
    @CsvSource({"200,200,true", "200;302,302,true", "200-299,204,true", "200-299,300,false", "0-5;12,12,true",
            "0-5;12,3,true", "0-5;12,6,false", "abc,200,false"})
    void matcherHoldsCodesAndRanges(String matcher, int code, boolean matches) {
        assertEquals(matches, ElbV2HealthChecker.matchesStatusCode(code, matcher.replace(';', ',')));
    }

    /** The health of {@code server} after its first check as a target of a group with {@code protocolVersion}. */
    private ElbV2HealthChecker.TargetHealthStatus probedHealth(HttpServer server, String protocolVersion,
                                                               String matcher, String grpcMatcher) {
        ElbV2HealthChecker checker = healthChecker();
        TargetGroup group = targetGroup(server.actualPort(), matcher, 1, 1);
        group.setProtocolVersion(protocolVersion);
        group.setGrpcMatcher(grpcMatcher);
        TargetDescription target = target("127.0.0.1", server.actualPort());
        checker.addTargets(group.getTargetGroupArn(), List.of(target), group);
        return await().atMost(Duration.ofSeconds(5)).until(
                () -> checker.getHealth(group.getTargetGroupArn(), target.getId(), target.getPort()),
                health -> !"initial".equals(health.state()));
    }

    private static void answerCall(HttpServerResponse response, String status, boolean trailersOnly) {
        response.putHeader("Content-Type", "application/grpc");
        if (trailersOnly) {
            response.putHeader("grpc-status", status).end();
        } else {
            response.writeHead();
            response.putTrailer("grpc-status", status).end();
        }
    }

    private HttpServer startServer(Handler<HttpServerRequest> handler) throws Exception {
        return vertx.createHttpServer().requestHandler(handler).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    private ElbV2HealthChecker healthChecker() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elbv2().mock()).thenReturn(false);
        ElbV2HealthChecker checker = new ElbV2HealthChecker(vertx, config, mock(Ec2Service.class));
        checkers.add(checker);
        return checker;
    }

    /** A checker on the real event loop whose probe timeout is reached by advancing the timeline. */
    private ElbV2HealthChecker timelineDeadlineChecker(Ec2Service ec2, TimelineDeadlineWaits waits) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ElbV2HealthChecker checker = new ElbV2HealthChecker(vertx, config, ec2, waits);
        checkers.add(checker);
        return checker;
    }

    private ElbV2HealthChecker timedHealthChecker() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elbv2().mock()).thenReturn(false);
        return timedHealthChecker(config);
    }

    /** A checker whose Vert.x timers and interval clock are the controlled timeline; probes do real I/O. */
    private ElbV2HealthChecker timedHealthChecker(EmulatorConfig config) {
        Vertx timers = mock(Vertx.class);
        AtomicLong ids = new AtomicLong();
        Map<Long, ScheduledFuture<?>> scheduled = new ConcurrentHashMap<>();
        when(timers.setPeriodic(anyLong(), any())).thenAnswer(invocation -> {
            long period = invocation.getArgument(0);
            Handler<Long> handler = invocation.getArgument(1);
            long id = ids.incrementAndGet();
            periods.add(period);
            scheduled.put(id, time.scheduler().scheduleAtFixedRate(() -> handler.handle(id),
                    period, period, TimeUnit.MILLISECONDS));
            return id;
        });
        when(timers.setTimer(anyLong(), any())).thenAnswer(invocation -> {
            long delay = invocation.getArgument(0);
            Handler<Long> handler = invocation.getArgument(1);
            long id = ids.incrementAndGet();
            scheduled.put(id, time.scheduler().schedule(() -> handler.handle(id), delay, TimeUnit.MILLISECONDS));
            return id;
        });
        when(timers.cancelTimer(anyLong())).thenAnswer(invocation -> {
            ScheduledFuture<?> timer = scheduled.remove(invocation.<Long>getArgument(0));
            return timer != null && timer.cancel(false);
        });
        ElbV2HealthChecker checker = new ElbV2HealthChecker(timers, config, mock(Ec2Service.class), time::nanoTime);
        checkers.add(checker);
        return checker;
    }

    /** Waits for real probe I/O; a probe counts as completed once its result was published or dropped. */
    private static void awaitCompletedProbes(ElbV2HealthChecker checker, long completed) {
        await().atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(2))
                .until(() -> checker.probeSnapshot().completed() >= completed);
        KeyedWorkQueue.Snapshot snapshot = checker.probeSnapshot();
        assertEquals(completed, snapshot.completed());
        assertEquals(0, snapshot.keys(), "No further probe may be queued or running");
    }

    private HttpServer startServer(int statusCode) throws Exception {
        HttpServer server = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(statusCode).end());
        return server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
    }

    private HttpServer startHangingServer() throws Exception {
        HttpServer server = vertx.createHttpServer()
                .requestHandler(request -> {});
        return server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
    }

    private static void close(HttpServer server) throws Exception {
        CompletableFuture<Void> closed = server.close().toCompletionStage().toCompletableFuture();
        closed.get(2, TimeUnit.SECONDS);
    }

    private static TargetGroup targetGroup(int port, String matcher, int healthyThreshold, int unhealthyThreshold) {
        TargetGroup targetGroup = new TargetGroup();
        targetGroup.setTargetGroupArn(
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/app/1234");
        targetGroup.setTargetType("ip");
        targetGroup.setProtocol("HTTP");
        targetGroup.setPort(port);
        targetGroup.setHealthCheckEnabled(true);
        targetGroup.setHealthCheckPath("/");
        targetGroup.setMatcher(matcher);
        targetGroup.setHealthCheckTimeoutSeconds((int) PROBE_TIMEOUT.toSeconds());
        targetGroup.setHealthyThresholdCount(healthyThreshold);
        targetGroup.setUnhealthyThresholdCount(unhealthyThreshold);
        return targetGroup;
    }

    private static TargetGroup tcpTargetGroup(int port) {
        TargetGroup targetGroup = targetGroup(port, "200", 1, 1);
        targetGroup.setProtocol("TCP");
        targetGroup.setHealthCheckProtocol("TCP");
        return targetGroup;
    }

    private static TargetDescription target(String id, int port) {
        TargetDescription target = new TargetDescription();
        target.setId(id);
        target.setPort(port);
        return target;
    }
}
