package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsProxyFixture;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.model.Action;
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
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.ToIntFunction;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.waits;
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
        Listener listener = listener(443);
        LoadBalancer loadBalancer = new LoadBalancer();
        loadBalancer.setDnsName("alb.example.test");
        ElbV2DataPlane plane = mockSharedPlane(null, listener, loadBalancer);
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
            publishRuntime(plane, listener, "us-west-2", 443, List.of());
            if (shutdown) {
                plane.shutdown();
            } else {
                removeRuntime(plane, listener.getListenerArn(), 443);
                publishRuntime(plane, listener, "us-west-2", 443, List.of());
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
        Listener listener = listener(443);
        LoadBalancer loadBalancer = new LoadBalancer();
        loadBalancer.setDnsName("alb.example.test");
        ElbV2DataPlane plane = mockSharedPlane(null, listener, loadBalancer);
        HttpServer server = mock(HttpServer.class);
        Promise<HttpServer> bind = Promise.promise();
        when(server.requestHandler(any())).thenReturn(server);
        when(server.close()).thenReturn(Future.succeededFuture());
        when(server.listen()).thenReturn(bind.future());
        ElbV2MergeTestFixtures.serverFactory(plane.vertx, server);
        Thread creating = Thread.ofPlatform().unstarted(() -> plane.awaitPort(443));
        try {
            publishRuntime(plane, listener, "us-west-2", 443, List.of());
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
        Listener listener = listener(443);
        LoadBalancer loadBalancer = new LoadBalancer();
        loadBalancer.setLoadBalancerArn(listener.getLoadBalancerArn());
        loadBalancer.setDnsName("alb.example.test");
        loadBalancer.setCanonicalHostedZoneId("OWNED");
        loadBalancer.setType("application");
        loadBalancer.setScheme("internet-facing");
        ElbV2DataPlane plane = mockSharedPlane(route53, listener, loadBalancer);
        HttpServer server = mock(HttpServer.class);
        when(server.requestHandler(any())).thenReturn(server);
        when(server.close()).thenReturn(Future.succeededFuture());
        when(server.listen()).thenReturn(Future.succeededFuture(server));
        when(server.actualPort()).thenReturn(44444);
        ElbV2MergeTestFixtures.serverFactory(plane.vertx, server);
        try {
            publishRuntime(plane, listener, "us-west-2", 443, List.of(fixedResponse("native-alb")));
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
        CertificateGenerator generator = new CertificateGenerator();
        GeneratedCertificate apiCertificate = generator.generateSelfSignedCertificate(
                "callbacks.example.test", List.of(), KeyAlgorithm.RSA_2048);
        GeneratedCertificate albCertificate = generator.generateSelfSignedCertificate(
                "service.example.test", List.of(), KeyAlgorithm.RSA_2048);
        SSLContext trust = trust(apiCertificate, albCertificate);
        Vertx vertx = Vertx.vertx();
        ElbV2DataPlane plane = new ElbV2DataPlane();
        HttpServer api = null;
        try {
            api = vertx.createHttpServer(new HttpServerOptions()
                            .setHost("127.0.0.1").setPort(0).setUseProxyProtocol(true)
                            .setSsl(true).setKeyCertOptions(new PemKeyCertOptions()
                                    .setCertValue(Buffer.buffer(apiCertificate.certificatePem()))
                                    .setKeyValue(Buffer.buffer(apiCertificate.privateKeyPem()))))
                    .requestHandler(request -> request.response().end("api-control"))
                    .listen().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            // Probed last: a port is only free until something else binds it, so nothing of this
            // test's (the API listener above takes an ephemeral port too) may bind between the
            // probe and the proxy. The public port needs no probe: the proxy binds port zero.
            int sharedPort = FreePorts.anyInterfacePort();
            EmulatorConfig config = configuration(0, sharedPort);
            try (TlsProxyFixture proxy = new TlsProxyFixture(vertx, config, api.actualPort(), api.actualPort())) {
                ElbV2TlsReadiness.await(Duration.ofSeconds(5), () ->
                        assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate)
                                .contains("api-control")));
                plane.vertx = vertx;
                plane.config = config;
                plane.tlsProxyServer = proxy.server();
                plane.elbV2Service = mock(ElbV2Service.class);
                plane.certificateResolver = mock(CertificateReferenceResolver.class);
                Listener listener = listener(sharedPort);
                LoadBalancer loadBalancer = new LoadBalancer();
                loadBalancer.setDnsName("alb.example.test");
                when(plane.elbV2Service.getLoadBalancerForListener(
                        "us-west-2", listener.getListenerArn(), listener.getLoadBalancerArn()))
                        .thenReturn(loadBalancer);
                when(plane.certificateResolver.publishedMaterial(
                        listener.getListenerArn(), "us-west-2", listener.getDefaultCertificate()))
                        .thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                                albCertificate.certificatePem(), albCertificate.privateKeyPem(), null));
                Rule rule = fixedResponse("load-balancer");
                publishRuntime(plane, listener, "us-west-2", sharedPort, List.of(rule));

                ElbV2TlsReadiness.await(Duration.ofSeconds(5), () ->
                        assertTrue(request(trust, sharedPort, "service.example.test", albCertificate)
                                .contains("load-balancer")));
                assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));

                GeneratedCertificate replacement = generator.generateSelfSignedCertificate(
                        "service.example.test", List.of(), KeyAlgorithm.RSA_2048);
                when(plane.certificateResolver.publishedMaterial(
                        listener.getListenerArn(), "us-west-2", listener.getDefaultCertificate()))
                        .thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                                replacement.certificatePem(), replacement.privateKeyPem(), null));
                publishRuntime(plane, listener, "us-west-2", sharedPort, List.of(rule));
                SSLContext rotatedTrust = trust(apiCertificate, replacement);
                assertTrue(request(rotatedTrust, sharedPort, "service.example.test", replacement).contains("load-balancer"));
                assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));

                int movedPort = FreePorts.anyInterfacePort();
                listener.setPort(movedPort);
                publishRuntime(plane, listener, "us-west-2", sharedPort, List.of(rule));
                ElbV2TlsReadiness.await(Duration.ofSeconds(5), () ->
                        assertTrue(request(rotatedTrust, movedPort, "service.example.test", replacement)
                                .contains("load-balancer")));
                assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));
                assertThrows(SSLHandshakeException.class,
                        () -> request(rotatedTrust, sharedPort, "service.example.test", replacement));
                removeRuntime(plane, listener.getListenerArn(), movedPort);
                assertTrue(request(trust, sharedPort, "callbacks.example.test", apiCertificate).contains("api-control"));
            }
        } finally {
            plane.shutdown();
            if (api != null) {
                api.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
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
        CertificateGenerator generator = new CertificateGenerator();
        GeneratedCertificate apiCertificate = generator.generateSelfSignedCertificate(
                endpoint, List.of("gone." + zone, "unaliased." + zone), KeyAlgorithm.RSA_2048);
        GeneratedCertificate albCertificate = generator.generateSelfSignedCertificate(
                "*." + zone, List.of(endpoint), KeyAlgorithm.RSA_2048);
        SSLContext trust = trust(apiCertificate, albCertificate);
        Route53Service route53 = route53();
        String hosted = route53.createHostedZone(zone, "hosted", null, null).zone().getId();
        String shadow = route53.createHostedZone("us-east-1.amazonaws.com", "shadow", null, null).zone().getId();
        alias(route53, hosted, "app." + zone, "alb-1.us-east-1.elb.amazonaws.com");
        alias(route53, hosted, "gone." + zone, "alb-2.us-east-1.elb.amazonaws.com");
        alias(route53, shadow, endpoint, "alb-1.us-east-1.elb.amazonaws.com");
        Vertx vertx = Vertx.vertx();
        ElbV2DataPlane plane = new ElbV2DataPlane(route53);
        try {
            HttpServer api = vertx.createHttpServer(new HttpServerOptions()
                            .setHost("127.0.0.1").setPort(0).setUseProxyProtocol(true)
                            .setSsl(true).setKeyCertOptions(new PemKeyCertOptions()
                                    .setCertValue(Buffer.buffer(apiCertificate.certificatePem()))
                                    .setKeyValue(Buffer.buffer(apiCertificate.privateKeyPem()))))
                    .requestHandler(request -> request.response().end("api-control"))
                    .listen().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            int sharedPort = FreePorts.anyInterfacePort();
            EmulatorConfig config = configuration(0, sharedPort);
            when(config.dns().spoofAwsEndpoints()).thenReturn(true);
            try (TlsProxyFixture proxy = new TlsProxyFixture(vertx, config, api.actualPort(), api.actualPort())) {
                plane.vertx = vertx;
                plane.config = config;
                plane.tlsProxyServer = proxy.server();
                plane.elbV2Service = mock(ElbV2Service.class);
                plane.certificateResolver = mock(CertificateReferenceResolver.class);
                Listener listener = listener(sharedPort);
                LoadBalancer loadBalancer = new LoadBalancer();
                loadBalancer.setDnsName("alb-1.us-east-1.elb.amazonaws.com");
                loadBalancer.setCanonicalHostedZoneId("ZALB");
                when(plane.elbV2Service.getLoadBalancerForListener(
                        "us-west-2", listener.getListenerArn(), listener.getLoadBalancerArn()))
                        .thenReturn(loadBalancer);
                when(plane.certificateResolver.publishedMaterial(
                        listener.getListenerArn(), "us-west-2", listener.getDefaultCertificate()))
                        .thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                                albCertificate.certificatePem(), albCertificate.privateKeyPem(), null));
                RuleCondition condition = new RuleCondition();
                condition.setField("host-header");
                condition.setValues(List.of("unaliased." + zone));
                Rule named = fixedResponse("load-balancer-rule");
                named.setPriority("1");
                named.setConditions(List.of(condition));
                publishRuntime(plane, listener, "us-west-2", sharedPort, List.of(named, fixedResponse("load-balancer")));

                ElbV2TlsReadiness.await(Duration.ofSeconds(5), () ->
                        assertTrue(request(trust, sharedPort, "app." + zone, albCertificate).contains("load-balancer")));
                for (String host : List.of(endpoint, "gone." + zone, "unaliased." + zone)) {
                    assertTrue(request(trust, sharedPort, host, apiCertificate).contains("api-control"), host);
                }
            }
        } finally {
            plane.shutdown();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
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
        return new Route53Service(factory, config, new RegionResolver("us-east-1", "000000000000"), mock(Ec2Service.class));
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

    private static Listener listener(int port) {
        Listener listener = new Listener();
        listener.setListenerArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:listener/app/lb/1/2");
        listener.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:loadbalancer/app/lb/1");
        listener.setPort(port);
        listener.setProtocol("HTTPS");
        listener.setDefaultCertificate("arn:aws:acm:us-west-2:000000000000:certificate/alb");
        return listener;
    }

    private static ElbV2DataPlane mockSharedPlane(Route53Service route53, Listener listener, LoadBalancer loadBalancer) {
        ElbV2DataPlane plane = new ElbV2DataPlane(route53);
        plane.config = configuration(4566, 443);
        plane.vertx = mock(Vertx.class);
        plane.tlsProxyServer = mock(TlsProxyServer.class);
        when(plane.tlsProxyServer.reservesPort(443)).thenReturn(true);
        when(plane.tlsProxyServer.registerTlsRoute(eq(443), any(), any(), any())).thenReturn(true);
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        when(plane.elbV2Service.getLoadBalancerForListener(
                        "us-west-2", listener.getListenerArn(), listener.getLoadBalancerArn())).thenReturn(loadBalancer);
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "service.example.test", List.of(), KeyAlgorithm.RSA_2048);
        when(plane.certificateResolver.publishedMaterial(
                listener.getListenerArn(), "us-west-2", listener.getDefaultCertificate()))
                .thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                        certificate.certificatePem(), certificate.privateKeyPem(), null));
        return plane;
    }

    private static Rule fixedResponse(String body) {
        Action response = new Action();
        response.setType("fixed-response");
        response.setFixedResponseStatusCode("200");
        response.setFixedResponseContentType("text/plain");
        response.setFixedResponseMessageBody(body);
        Rule rule = new Rule();
        rule.setPriority("default");
        rule.setActions(List.of(response));
        return rule;
    }

    private static HttpServerRequest nativeRequest(String host) {
        return nativeRequest(host, EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS);
    }

    private static HttpServerRequest nativeRequest(String host, String address) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.getHeader("Host")).thenReturn(host);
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

    private static EmulatorConfig configuration(int publicPort, int sharedPort) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElbV2ServiceConfig elbv2 = mock(EmulatorConfig.ElbV2ServiceConfig.class);
        when(config.port()).thenReturn(publicPort);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(true);
        when(tls.httpsPort()).thenReturn(sharedPort);
        when(config.services()).thenReturn(services);
        ElbV2MergeTestFixtures.endpointConfiguration(config, services);
        when(services.elbv2()).thenReturn(elbv2);
        when(elbv2.mock()).thenReturn(false);
        when(config.security()).thenReturn(mock(EmulatorConfig.SecurityConfig.class));
        return config;
    }

    private static SSLContext trust(GeneratedCertificate... certificates) throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        for (int index = 0; index < certificates.length; index++) {
            store.setCertificateEntry("certificate-" + index, Pem.parseCertificate(certificates[index].certificatePem()));
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    private static String request(SSLContext trust, int port, String host, GeneratedCertificate expected) throws Exception {
        try (Socket tcp = new Socket()) {
            tcp.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            tcp.setSoTimeout(2000);
            try (SSLSocket socket = (SSLSocket) trust.getSocketFactory().createSocket(tcp, host, port, true)) {
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                parameters.setServerNames(List.of(new SNIHostName(host)));
                socket.setSSLParameters(parameters);
                socket.startHandshake();
                assertEquals(Pem.parseCertificate(expected.certificatePem()), socket.getSession().getPeerCertificates()[0]);
                socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + host
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }
}
