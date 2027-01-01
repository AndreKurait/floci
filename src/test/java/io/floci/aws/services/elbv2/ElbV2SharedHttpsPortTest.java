package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.ToIntFunction;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.waits;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.REGION;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.answers;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.balancer;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.certificate;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.certify;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.configuration;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.listener;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.request;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.trust;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class ElbV2SharedHttpsPortTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void latePrivateBindClosesWithoutReplacingTheCurrentRoute(boolean shutdown) {
        Listener listener = listener("HTTPS", "lb", 443);
        ElbV2DataPlane plane = mockSharedPlane(null, listener);
        balancer(plane, listener, "alb.example.test");
        HttpServer pendingServer = mock(HttpServer.class);
        HttpServer replacement = mock(HttpServer.class);
        Promise<HttpServer> pendingBind = Promise.promise();
        for (HttpServer server : List.of(pendingServer, replacement)) {
            when(server.requestHandler(any())).thenReturn(server);
            when(server.close()).thenReturn(Future.succeededFuture());
        }
        when(pendingServer.listen()).thenReturn(pendingBind.future());
        when(replacement.listen()).thenReturn(Future.succeededFuture(replacement));
        when(replacement.actualPort()).thenReturn(44444);
        ElbV2MergeTestFixtures.serverFactory(plane.vertx, pendingServer, replacement);
        try {
            publishRuntime(plane, listener, REGION, 443, List.of());
            if (shutdown) {
                plane.shutdown();
            } else {
                removeRuntime(plane, listener.getListenerArn(), 443);
                publishRuntime(plane, listener, REGION, 443, List.of());
            }
            pendingBind.complete(pendingServer);
            verify(pendingServer, times(2)).close();
            verify(plane.tlsProxyServer, never()).registerTlsRoute(eq(443), eq(pendingServer), any(), any());
            if (!shutdown) {
                ArgumentCaptor<ToIntFunction<String>> route = ArgumentCaptor.captor();
                verify(plane.tlsProxyServer).registerTlsRoute(
                        eq(443), eq(replacement), route.capture(), any());
                assertEquals(44444, route.getValue().applyAsInt("service.example.test"));
                assertEquals(0, route.getValue().applyAsInt("callbacks.example.test"));
                verify(plane.tlsProxyServer, never()).unregisterTlsRoute(443, replacement);
            }
        } finally {
            plane.shutdown();
        }
    }

    @Test
    void theSharedPortIsAwaitedUntilTheProxyRoutesToTheListener() throws Exception {
        Listener listener = listener("HTTPS", "lb", 443);
        ElbV2DataPlane plane = mockSharedPlane(null, listener);
        balancer(plane, listener, "alb.example.test");
        HttpServer server = mock(HttpServer.class);
        Promise<HttpServer> bind = Promise.promise();
        when(server.requestHandler(any())).thenReturn(server);
        when(server.close()).thenReturn(Future.succeededFuture());
        when(server.listen()).thenReturn(bind.future());
        ElbV2MergeTestFixtures.serverFactory(plane.vertx, server);
        Thread creating = Thread.ofPlatform().unstarted(() -> plane.awaitPort(443));
        try {
            publishRuntime(plane, listener, REGION, 443, List.of());
            creating.start();
            assertTrue(waits(creating), "the proxy still gives the listener's name to Floci's own endpoint");
            verify(plane.tlsProxyServer, never()).registerTlsRoute(eq(443), any(), any(), any());
            bind.complete(server);
            assertTrue(creating.join(Duration.ofSeconds(5)));
            verify(plane.tlsProxyServer).registerTlsRoute(eq(443), eq(server), any(), any());
        } finally {
            creating.interrupt();
            plane.shutdown();
        }
    }

    @Test
    void nativePublicAliasAdmissionChecksCurrentOwnershipForSniAndEveryRequest() {
        Route53Service route53 = mock(Route53Service.class);
        when(route53.lookupPublicAlias("service.example.test"))
                .thenReturn(new Route53Service.PublicAlias("alb.example.test", "OWNED"));
        Listener listener = listener("HTTPS", "lb", 443);
        ElbV2DataPlane plane = mockSharedPlane(route53, listener);
        LoadBalancer loadBalancer = balancer(plane, listener, "alb.example.test");
        loadBalancer.setCanonicalHostedZoneId("OWNED");
        loadBalancer.setScheme("internet-facing");
        HttpServer server = mock(HttpServer.class);
        when(server.requestHandler(any())).thenReturn(server);
        when(server.close()).thenReturn(Future.succeededFuture());
        when(server.listen()).thenReturn(Future.succeededFuture(server));
        when(server.actualPort()).thenReturn(44444);
        ElbV2MergeTestFixtures.serverFactory(plane.vertx, server);
        try {
            publishRuntime(plane, listener, REGION, 443, List.of(answers("native-alb")));
            ArgumentCaptor<ToIntFunction<String>> publicAlb = ArgumentCaptor.captor();
            verify(plane.tlsProxyServer).registerTlsRoute(eq(443), eq(server), any(), publicAlb.capture());
            ArgumentCaptor<Handler<HttpServerRequest>> requests = ArgumentCaptor.captor();
            verify(server).requestHandler(requests.capture());

            assertEquals(44444, publicAlb.getValue().applyAsInt("service.example.test"));
            String dnsAddress = nativeAliasAddress(plane.elbV2Service, loadBalancer, listener);
            assertEquals(EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS, dnsAddress);
            HttpServerRequest admitted = nativeRequest("service.example.test", dnsAddress);
            requests.getValue().handle(admitted);
            verify(admitted.response()).setStatusCode(200);
            verify(admitted.response()).end("native-alb");
            for (String host : List.of("alb.example.test", "callbacks.example.test")) {
                assertEquals(0, publicAlb.getValue().applyAsInt(host),
                        "Direct listener and API names are not owned public aliases");
                HttpServerRequest alteredHost = nativeRequest(host);
                requests.getValue().handle(alteredHost);
                verify(alteredHost.response()).end("No listener for host");
            }

            loadBalancer.setScheme("internal");
            assertEquals(0, publicAlb.getValue().applyAsInt("service.example.test"));
            loadBalancer.setScheme("internet-facing");
            when(route53.lookupPublicAlias("service.example.test"))
                    .thenReturn(new Route53Service.PublicAlias("alb.example.test", "FOREIGN"));
            assertEquals(0, publicAlb.getValue().applyAsInt("service.example.test"));
            when(route53.lookupPublicAlias("service.example.test")).thenReturn(null);
            assertEquals(0, publicAlb.getValue().applyAsInt("service.example.test"),
                    "Alias removal withdraws admission despite the remaining certificate");
            HttpServerRequest retiredAlias = nativeRequest("service.example.test");
            requests.getValue().handle(retiredAlias);
            verify(retiredAlias.response()).end("No listener for host");
        } finally {
            plane.shutdown();
        }
    }

    @Test
    @Timeout(30)
    void albCertificateAndTrafficShareTheCallbackPortWithoutReplacingTheApi() throws Exception {
        GeneratedCertificate apiCertificate = certificate("callbacks.example.test");
        GeneratedCertificate albCertificate = certificate("service.example.test");
        SSLContext trust = trust(apiCertificate, albCertificate);
        try (ElbV2SharedHttpsPort shared = new ElbV2SharedHttpsPort(new ElbV2DataPlane(),
                new LoadBalancerProxySources(), apiCertificate)) {
            ElbV2DataPlane plane = shared.plane;
            int sharedPort = shared.port;
            ElbV2TlsReadiness.await(Duration.ofSeconds(5), () -> assertTrue(
                    request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control")));
            Listener listener = listener("HTTPS", "lb", sharedPort);
            balancer(plane, listener, "alb.example.test");
            certify(plane, listener, albCertificate);
            Rule rule = answers("load-balancer");
            publishRuntime(plane, listener, REGION, sharedPort, List.of(rule));

            ElbV2TlsReadiness.await(Duration.ofSeconds(5), () -> assertTrue(
                    request(trust, sharedPort, "service.example.test", albCertificate).contains("load-balancer")));
            assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));

            GeneratedCertificate replacement = certificate("service.example.test");
            certify(plane, listener, replacement);
            publishRuntime(plane, listener, REGION, sharedPort, List.of(rule));
            SSLContext rotatedTrust = trust(apiCertificate, replacement);
            assertTrue(request(rotatedTrust, sharedPort, "service.example.test", replacement)
                    .contains("load-balancer"));
            assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));

            int movedPort = FreePorts.anyInterfacePort();
            listener.setPort(movedPort);
            publishRuntime(plane, listener, REGION, sharedPort, List.of(rule));
            ElbV2TlsReadiness.await(Duration.ofSeconds(5), () -> assertTrue(
                    request(rotatedTrust, movedPort, "service.example.test", replacement).contains("load-balancer")));
            assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));
            assertThrows(SSLHandshakeException.class,
                    () -> request(rotatedTrust, sharedPort, "service.example.test", replacement));
            removeRuntime(plane, listener.getListenerArn(), movedPort);
            assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));
        }
    }

    /**
     * With AWS endpoint spoofing on, Floci answers for every name under an AWS suffix. One that a public hosted zone
     * aliases to a load balancer still reaches that load balancer. An AWS endpoint's name does not, whatever a hosted
     * zone says of it, nor does a name that only the load balancer's certificate and rules give it.
     */
    @Test
    @Timeout(30)
    void aPublicAliasUnderAnAwsSuffixReachesItsLoadBalancerWhileAwsEndpointNamesStayWithFloci() throws Exception {
        String zone = "us-east-1.example.amazonaws.com";
        String endpoint = "sts.us-east-1.amazonaws.com";
        GeneratedCertificate apiCertificate = certificate(endpoint, "gone." + zone, "unaliased." + zone);
        GeneratedCertificate albCertificate = certificate("*." + zone, endpoint);
        SSLContext trust = trust(apiCertificate, albCertificate);
        Route53Service route53 = route53();
        String hosted = route53.createHostedZone(zone, "hosted", null, null).zone().getId();
        String shadow = route53.createHostedZone("us-east-1.amazonaws.com", "shadow", null, null).zone().getId();
        alias(route53, hosted, "app." + zone, "alb-1.us-east-1.elb.amazonaws.com");
        alias(route53, hosted, "gone." + zone, "alb-2.us-east-1.elb.amazonaws.com");
        alias(route53, shadow, endpoint, "alb-1.us-east-1.elb.amazonaws.com");
        try (ElbV2SharedHttpsPort shared = new ElbV2SharedHttpsPort(new ElbV2DataPlane(route53),
                new LoadBalancerProxySources(), apiCertificate)) {
            int port = shared.port;
            when(shared.config.dns().spoofAwsEndpoints()).thenReturn(true);
            Listener listener = listener("HTTPS", "lb", port);
            balancer(shared.plane, listener, "alb-1.us-east-1.elb.amazonaws.com").setCanonicalHostedZoneId("ZALB");
            certify(shared.plane, listener, albCertificate);
            RuleCondition condition = new RuleCondition();
            condition.setField("host-header");
            condition.setValues(List.of("unaliased." + zone));
            Rule named = answers("load-balancer-rule");
            named.setPriority("1");
            named.setConditions(List.of(condition));
            publishRuntime(shared.plane, listener, REGION, port, List.of(named, answers("load-balancer")));

            ElbV2TlsReadiness.await(Duration.ofSeconds(5), () ->
                    assertTrue(request(trust, port, "app." + zone, albCertificate).contains("load-balancer")));
            for (String host : List.of(endpoint, "gone." + zone, "unaliased." + zone)) {
                assertTrue(request(trust, port, host, apiCertificate).contains("api-control"), host);
            }
        }
    }

    private static Route53Service route53() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services()).thenReturn(services);
        when(services.route53()).thenReturn(mock(EmulatorConfig.Route53ServiceConfig.class));
        return new Route53Service(factory, config, new RegionResolver("us-east-1", "000000000000"),
                mock(Ec2Service.class));
    }

    private static void alias(Route53Service route53, String zoneId, String name, String loadBalancer) {
        AliasTarget target = new AliasTarget();
        target.setDnsName(loadBalancer);
        target.setHostedZoneId("ZALB");
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType("A");
        record.setAliasTarget(target);
        route53.changeResourceRecordSets(zoneId, List.of(Map.of("action", "UPSERT", "rrs", record)), null);
    }

    private static ElbV2DataPlane mockSharedPlane(Route53Service route53, Listener listener) {
        ElbV2DataPlane plane = new ElbV2DataPlane(route53);
        plane.config = configuration(443);
        when(plane.config.port()).thenReturn(4566);
        plane.vertx = mock(Vertx.class);
        plane.tlsProxyServer = mock(TlsProxyServer.class);
        when(plane.tlsProxyServer.reservesPort(443)).thenReturn(true);
        when(plane.tlsProxyServer.registerTlsRoute(eq(443), any(), any(), any())).thenReturn(true);
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        certify(plane, listener, certificate("service.example.test"));
        return plane;
    }

    private static HttpServerRequest nativeRequest(String host) {
        return nativeRequest(host, EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS);
    }

    private static HttpServerRequest nativeRequest(String host, String address) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.uri()).thenReturn("/");
        when(request.scheme()).thenReturn("https");
        when(request.getHeader("Host")).thenReturn(host);
        when(request.version()).thenReturn(HttpVersion.HTTP_1_1);
        when(request.localAddress()).thenReturn(SocketAddress.inetSocketAddress(443, address));
        when(request.response()).thenReturn(mock(HttpServerResponse.class, RETURNS_SELF));
        return request;
    }

    private static String nativeAliasAddress(ElbV2Service service, LoadBalancer loadBalancer, Listener listener) {
        when(service.findByDnsName(loadBalancer.getDnsName())).thenReturn(List.of(loadBalancer));
        when(service.findListenersForLoadBalancer(loadBalancer.getLoadBalancerArn())).thenReturn(List.of(listener));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApiUpstreamHost()).thenReturn(Optional.of("172.18.0.20"));
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(443);
        EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
        ClientVpc origin = new ClientVpc("000000000000", "us-west-2", "vpc-caller");
        when(dns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        when(dns.publicAlbHttpsAddress(origin))
                .thenReturn(Optional.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS));
        return new ElbV2DnsRecordSource(service, dns, config)
                .resolveAliasTarget(loadBalancer.getDnsName(), loadBalancer.getCanonicalHostedZoneId(), 1, origin)
                .orElseThrow().addresses().getFirst();
    }
}
