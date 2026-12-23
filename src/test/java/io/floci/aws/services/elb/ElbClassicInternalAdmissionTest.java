package io.floci.aws.services.elb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elb.model.ClassicListener;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.testing.NamedVpcs;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RecordingVpcAdmission;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Who a Classic Load Balancer on Floci's API address serves: any VPC when it is internet-facing, else its own. */
@Timeout(30)
@ResourceLock(ParallelLocks.PORTS)
class ElbClassicInternalAdmissionTest {

    private final Vertx vertx = Vertx.vertx();
    private final ClassicLoadBalancer balancer = new ClassicLoadBalancer();
    private final RecordingVpcAdmission admission = new RecordingVpcAdmission();
    private ElbClassicDataPlane plane;
    private HttpServer server;

    @BeforeEach
    void serve() {
        ClassicListener listener = new ClassicListener();
        listener.setProtocol("HTTP");
        listener.setLoadBalancerPort(80);
        listener.setInstancePort(8080);
        balancer.setListeners(List.of(listener));
        balancer.setAccountId("000000000000");
        balancer.setRegion("us-east-1");
        balancer.setVpcId("vpc-1");
        balancer.setSubnets(List.of("subnet-1", "subnet-2"));
        balancer.setInstanceIds(List.of());

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elb().enabled()).thenReturn(true);
        ElbClassicService service = mock(ElbClassicService.class);
        when(service.findByDnsName("inside.elb.example.test.")).thenReturn(List.of(balancer));
        plane = new ElbClassicDataPlane(service, mock(ElbClassicHealthChecker.class), mock(Route53Service.class),
                mock(Ec2Service.class), config, vertx);
        SocketAddress accepted = SocketAddress.inetSocketAddress(4000, "172.17.0.1");
        plane.peerAddresses = mock(ProxyPeerAddresses.class);
        when(plane.peerAddresses.resolve(any(), any())).thenReturn(accepted);
        plane.bridgeGatewayRelay = mock(BridgeGatewayRelay.class);
        when(plane.bridgeGatewayRelay.clientOf(accepted))
                .thenReturn(SocketAddress.inetSocketAddress(5000, "172.17.0.9"));
        plane.listenerAddresses = admission;
        plane.vpcResources = new NamedVpcs();
        Router router = Router.router(vertx);
        plane.register(router);
        server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1").toCompletionStage()
                .toCompletableFuture().join();
    }

    @AfterEach
    void close() {
        plane.close();
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    // Catches: a workload in another VPC served by an internal load balancer, or taken for Floci's own host behind the
    // TLS proxy or the relay, or for the client its headers name.
    @Test
    void anInternalLoadBalancerServesOnlyTheVpcsThatReachIts() throws IOException {
        balancer.setScheme("internal");

        assertEquals("", get());
        assertEquals(List.of("172.17.0.9"), admission.peers);
        assertEquals(List.of(Optional.of(NamedVpcs.named("000000000000", "us-east-1", "vpc-1", "subnet-1",
                "subnet-2"))), admission.resources);
    }

    // Catches: a container whose connection to the relay already closed taken for a client on Floci's own host.
    @Test
    void aClientTheRelayCannotTellIsRefused() throws IOException {
        balancer.setScheme("internal");
        when(plane.bridgeGatewayRelay.clientOf(any())).thenReturn(null);

        assertEquals("", get());
        assertEquals(List.of(), admission.peers);
    }

    @Test
    void anInternetFacingLoadBalancerServesEveryVpc() throws IOException {
        balancer.setScheme("internet-facing");

        assertTrue(get().startsWith("HTTP/1.1 503 "), "it has no instance to serve the request");
        assertEquals(List.of(), admission.resources);
    }

    /** The answer to a request that names another client in its headers; empty when it is closed unanswered. */
    private String get() throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.actualPort())) {
            socket.setSoTimeout(10_000);
            try {
                socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: inside.elb.example.test\r\n"
                        + "X-Forwarded-For: 10.0.0.5\r\nForwarded: for=10.0.0.5\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (SocketException closed) {
                return "";
            }
        }
    }
}
