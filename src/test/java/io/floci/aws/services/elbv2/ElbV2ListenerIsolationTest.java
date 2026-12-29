package io.floci.aws.services.elbv2;

import io.floci.aws.config.LoadBalancerProxySources;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import java.net.Socket;
import java.time.Duration;
import java.util.List;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.REGION;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.answers;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.await;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.balancer;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.certificate;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.certify;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.connect;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.get;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.listener;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.request;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.rule;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.trust;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Listeners are isolated per load balancer. On AWS every load balancer has its own addresses, so an internal
 * NLB's TCP 443 listener and another load balancer's HTTPS 443 listener serve side by side. Floci gives them one
 * address, so the HTTPS listener must still be selected by its own load balancer's name: by SNI on the TLS
 * proxy's port. Before, a TCP listener created first parked every later listener on its port, so the HTTPS load
 * balancer's SNI route was never registered and its clients reached the emulator's own certificate.
 */
@ResourceLock(ParallelLocks.PORTS)
class ElbV2ListenerIsolationTest {

    @ParameterizedTest(name = "tcp listener created first: {0}")
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    void anNlbTcpListenerOnTheTlsPortDoesNotParkAnotherLoadBalancersHttpsListener(boolean tcpFirst)
            throws Exception {
        GeneratedCertificate apiCertificate = certificate("callbacks.example.test");
        GeneratedCertificate albCertificate = certificate("service.example.test");
        SSLContext trust = trust(apiCertificate, albCertificate);
        try (ElbV2SharedHttpsPort shared = new ElbV2SharedHttpsPort(new ElbV2DataPlane(),
                new LoadBalancerProxySources(), apiCertificate)) {
            ElbV2DataPlane plane = shared.plane;
            int port = shared.port;
            // The emulator's endpoint: the data plane's shared edge first, then the emulator's own API.
            Router router = Router.router(shared.vertx);
            plane.register(router);
            router.route().handler(context -> context.response().end("emulator-api"));
            int edgePort = await(shared.vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"))
                    .actualPort();
            ElbV2TlsReadiness.await(Duration.ofSeconds(5), () ->
                    assertTrue(request(trust, port, "callbacks.example.test", apiCertificate).contains("api-control")));

            Listener https = listener("HTTPS", "alb", port);
            balancer(plane, https, "alb.example.test");
            certify(plane, https, albCertificate);
            Listener tcp = listener("TCP", "nlb", port);
            balancer(plane, tcp, "nlb.example.test");
            Action forward = new Action();
            forward.setType("forward");
            forward.setTargetGroupArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:targetgroup/nlb-tg/5");
            if (tcpFirst) {
                publishRuntime(plane, tcp, REGION, port, List.of(rule(forward)));
            }
            publishRuntime(plane, https, REGION, port, List.of(answers("load-balancer")));
            if (!tcpFirst) {
                publishRuntime(plane, tcp, REGION, port, List.of(rule(forward)));
            }

            ElbV2TlsReadiness.await(Duration.ofSeconds(5), () ->
                    assertTrue(request(trust, port, "service.example.test", albCertificate).contains("load-balancer")));
            assertTrue(request(trust, port, "callbacks.example.test", apiCertificate).contains("api-control"));
            try (Socket edge = connect("127.0.0.1", edgePort)) {
                String response = get(edge, "nlb.example.test:" + port, "");
                assertEquals("emulator-api", response.substring(response.indexOf("\r\n\r\n") + 4),
                        "a TCP listener is never selected by Host");
            }

            removeRuntime(plane, tcp.getListenerArn(), port);
            assertTrue(request(trust, port, "service.example.test", albCertificate).contains("load-balancer"));
            removeRuntime(plane, https.getListenerArn(), port);
        }
    }
}
