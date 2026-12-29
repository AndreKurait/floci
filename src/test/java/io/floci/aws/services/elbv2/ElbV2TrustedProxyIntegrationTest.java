package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateListenerRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetDescription;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(ElbV2TrustedProxyIntegrationTest.TrustedProxyProfile.class)
class ElbV2TrustedProxyIntegrationTest {

    private static final String ACCOUNT = "321321321324";
    private static final String TRUSTED_PROXY = "127.0.0.2";
    private static final String UNTRUSTED_PEER = "127.0.0.3";
    private static final String GUEST = "192.0.2.10";
    private static final String SPOOFED = "198.51.100.7";
    private static final String REQUEST_URI = "/packages/prepare?version=3%2E0";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 native-client-signature";
    private static final String BODY = "{\"native\":\"request\"}";

    private final List<Executable> cleanup = new ArrayList<>();
    private final AtomicReference<ReceivedRequest> received = new AtomicReference<>();
    private final AtomicReference<String> receivedHost = new AtomicReference<>();
    private ElasticLoadBalancingV2Client elb;
    private List<String> subnets;
    private String targetGroupArn;
    private String certificateArn;
    private String dns;
    private String primaryListenerArn;
    private String lastResponse;
    private int listenerPort;
    private SSLContext tlsContext;

    @Inject
    Vertx vertx;

    @Inject
    EmulatorConfig config;

    @TestHTTPResource("/")
    URI endpoint;

    @AfterEach
    void removeOnlyThisTestsResources() {
        assertAll(cleanup.reversed());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trustedProxyAppendsTheVerifiedGuestIdentity(boolean tls) throws Exception {
        startListener(tls);

        assertEquals(200, request(tls, TRUSTED_PROXY, dns,
                "Forwarded: for=" + GUEST + ";proto=https\r\nX-Forwarded-For: " + GUEST + "\r\n"));

        assertEquals(new ReceivedRequest(GUEST + ", " + GUEST, "POST", REQUEST_URI, AUTHORIZATION, BODY),
                received.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conflictingForwardedForDoesNotReplaceTrustedForwardedIdentity(boolean tls) throws Exception {
        startListener(tls);

        assertEquals(200, request(tls, TRUSTED_PROXY, dns,
                "Forwarded: for=" + GUEST + ";proto=https\r\n"
                        + "X-Forwarded-For: " + SPOOFED + "\r\n"));

        assertEquals(SPOOFED + ", " + GUEST, received.get().forwardedFor());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void untrustedPeerCannotReplaceItsIdentityWithForwardingHeaders(boolean tls) throws Exception {
        startListener(tls);

        assertEquals(200, request(tls, UNTRUSTED_PEER, dns,
                "Forwarded: for=" + GUEST + ";proto=https;host=unknown.invalid\r\n"
                        + "X-Forwarded-For: " + SPOOFED + "\r\n"));

        assertEquals(SPOOFED + ", " + UNTRUSTED_PEER, received.get().forwardedFor());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trustedPeerWithoutForwardedKeepsItsSocketIdentity(boolean tls) throws Exception {
        startListener(tls);

        assertEquals(200, request(tls, TRUSTED_PROXY, dns, ""));

        assertEquals(TRUSTED_PROXY, received.get().forwardedFor());
        assertEquals(200, request(tls, TRUSTED_PROXY, dns, "X-Forwarded-For: " + SPOOFED + "\r\n"));
        assertEquals(SPOOFED + ", " + TRUSTED_PROXY, received.get().forwardedFor());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trustedForwardedPreservesListenerRoutingForAnUnknownHost(boolean tls) throws Exception {
        startListener(tls);
        addSecondLoadBalancer(tls);

        int status = request(tls, TRUSTED_PROXY, "unknown.invalid",
                "Forwarded: for=" + GUEST + ";proto=https\r\n");
        if (tls) {
            // The verified SNI route pins this connection even when Host is unknown.
            assertEquals(200, status);
            assertEquals(new ReceivedRequest(GUEST, "POST", REQUEST_URI, AUTHORIZATION, BODY), received.get());
            assertEquals("unknown.invalid:" + listenerPort, receivedHost.get());
        } else {
            assertEquals(502, status);
            assertNull(received.get(), "An unknown Host cannot select a listener on the shared plain port");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trustedForwardedHostCannotSelectAnotherListener(boolean tls) throws Exception {
        startListener(tls);
        String otherDns = addSecondLoadBalancer(tls);
        assertEquals(200, request(tls, TRUSTED_PROXY, dns,
                "Forwarded: for=" + GUEST + ";proto=https;host=" + otherDns + "\r\n"));
        assertEquals(new ReceivedRequest(GUEST, "POST", REQUEST_URI, AUTHORIZATION, BODY), received.get());
        assertEquals(dns + ":" + listenerPort, receivedHost.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trustedForwardedHostCannotChangeHostRuleMatching(boolean tls) throws Exception {
        startListener(tls);
        elb.modifyListener(r -> r.listenerArn(primaryListenerArn).defaultActions(Action.builder()
                .type("fixed-response").fixedResponseConfig(c -> c.statusCode("403")).build()));
        String ruleArn = elb.createRule(r -> r.listenerArn(primaryListenerArn).priority(1)
                .conditions(c -> c.field("host-header").values(dns))
                .actions(Action.builder().type("forward").targetGroupArn(targetGroupArn).build()))
                .rules().getFirst().ruleArn();
        cleanup.add(() -> elb.deleteRule(r -> r.ruleArn(ruleArn)));

        assertEquals(200, request(tls, TRUSTED_PROXY, dns,
                "Forwarded: for=" + GUEST + ";proto=https;host=other.example.test\r\n"));
        assertEquals(dns + ":" + listenerPort, receivedHost.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void trustedForwardedHostCannotChangeRedirectAuthority(boolean tls) throws Exception {
        startListener(tls);
        elb.modifyListener(r -> r.listenerArn(primaryListenerArn).defaultActions(Action.builder()
                .type("redirect").redirectConfig(c -> c.protocol("HTTPS").host("#{host}").port("443")
                        .path("/redirect/#{path}").query("#{query}").statusCode("HTTP_302")).build()));

        assertEquals(302, request(tls, TRUSTED_PROXY, dns,
                "Forwarded: for=" + GUEST + ";proto=https;host=other.example.test\r\n"));
        assertEquals("https://" + dns + ":443/redirect/packages/prepare?version=3%2E0", location());
        assertNull(received.get());
    }

    /** Catches: an HTTPS listener that sends its client to http, and a port lost because the Host header names none. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRedirectKeepsTheProtocolAndThePortItDoesNotName(boolean tls) throws Exception {
        startListener(tls);
        elb.modifyListener(r -> r.listenerArn(primaryListenerArn).defaultActions(Action.builder()
                .type("redirect").redirectConfig(c -> c.path("/moved").statusCode("HTTP_302")).build()));
        String protocol = tls ? "https://" : "http://";

        assertEquals(302, request(tls, UNTRUSTED_PEER, dns, ""));
        assertEquals(protocol + dns + ":" + listenerPort + "/moved?version=3%2E0", location());
        assertEquals(302, request(tls, UNTRUSTED_PEER, dns + ":18443", ""));
        assertEquals(protocol + dns + ":18443/moved?version=3%2E0", location());
        assertEquals(302, request(tls, UNTRUSTED_PEER, "[::1]", ""));
        assertEquals(protocol + "[::1]:" + listenerPort + "/moved?version=3%2E0", location());
    }

    private String location() {
        return lastResponse.lines().filter(line -> line.regionMatches(true, 0, "Location:", 0, 9))
                .map(line -> line.substring(9).trim()).findFirst().orElse(null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedTrustedForwardedIsRejectedBeforeTheTarget(boolean tls) throws Exception {
        startListener(tls);

        assertEquals(400, request(tls, TRUSTED_PROXY, dns,
                "Forwarded: for=" + GUEST + ";proto=1https\r\n"));

        assertNull(received.get(), "A rejected Forwarded header must not reach the target");
    }

    private void startListener(boolean tls) throws Exception {
        HttpServer backend = vertx.createHttpServer().requestHandler(request -> {
            if ("/health".equals(request.path())) {
                request.response().end("healthy");
                return;
            }
            request.body().onSuccess(body -> {
                receivedHost.set(request.getHeader("Host"));
                received.set(new ReceivedRequest(request.getHeader("X-Forwarded-For"),
                        request.method().name(), request.uri(), request.getHeader("Authorization"), body.toString()));
                request.response().end("target");
            });
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        cleanup.add(() -> backend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.EU_WEST_1, endpoint);
        cleanup.add(ec2::close);
        elb = AwsTestClients.create(
                ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.EU_WEST_1, endpoint);
        cleanup.add(elb::close);
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.84.0.0/16")).vpc().vpcId();
        cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        subnets = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            String cidr = "10.84." + index + ".0/24";
            String zone = "eu-west-1" + (char) ('a' + index);
            String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock(cidr)
                    .availabilityZone(zone)).subnet().subnetId();
            subnets.add(subnet);
            cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnet)));
        }
        String name = "alb-proxy-" + UUID.randomUUID().toString().substring(0, 8);
        LoadBalancer loadBalancer = elb.createLoadBalancer(r -> r.name(name).type("application")
                .subnets(subnets)).loadBalancers().getFirst();
        String arn = loadBalancer.loadBalancerArn();
        dns = loadBalancer.dnsName();
        cleanup.add(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(arn)));
        targetGroupArn = elb.createTargetGroup(r -> r.name(name).protocol("HTTP").port(backend.actualPort())
                        .vpcId(vpc).targetType("ip").healthCheckPath("/health").healthCheckIntervalSeconds(5))
                .targetGroups().getFirst().targetGroupArn();
        cleanup.add(() -> elb.deleteTargetGroup(r -> r.targetGroupArn(targetGroupArn)));
        listenerPort = tls ? config.tls().httpsPort() : FreePorts.anyInterfacePort();
        CreateListenerRequest.Builder listener = CreateListenerRequest.builder()
                .loadBalancerArn(arn).protocol(tls ? "HTTPS" : "HTTP").port(listenerPort)
                .defaultActions(Action.builder().type("forward").targetGroupArn(targetGroupArn).build());
        if (tls) {
            certificateArn = importTrustedCertificate();
            listener.certificates(r -> r.certificateArn(certificateArn));
        }
        String listenerArn = elb.createListener(listener.build()).listeners().getFirst().listenerArn();
        primaryListenerArn = listenerArn;
        cleanup.add(() -> elb.deleteListener(r -> r.listenerArn(listenerArn)));
        elb.registerTargets(r -> r.targetGroupArn(targetGroupArn)
                .targets(TargetDescription.builder().id("127.0.0.1").port(backend.actualPort()).build()));
        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .ignoreExceptionsMatching(IOException.class::isInstance)
                .untilAsserted(() -> {
                    try (Socket socket = openConnection(tls, "127.0.0.1")) {
                        assertTrue(socket.isConnected());
                    }
                });
        await().atMost(Duration.ofSeconds(20)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(20))
                .untilAsserted(() -> assertEquals("healthy", elb.describeTargetHealth(r -> r.targetGroupArn(targetGroupArn))
                        .targetHealthDescriptions().getFirst().targetHealth().stateAsString()));
    }

    private String addSecondLoadBalancer(boolean tls) {
        String name = "alb-other-" + UUID.randomUUID().toString().substring(0, 8);
        LoadBalancer other = elb.createLoadBalancer(r -> r.name(name).type("application")
                .subnets(subnets)).loadBalancers().getFirst();
        String arn = other.loadBalancerArn();
        cleanup.add(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(arn)));
        CreateListenerRequest.Builder listener = CreateListenerRequest.builder()
                .loadBalancerArn(arn).protocol(tls ? "HTTPS" : "HTTP").port(listenerPort)
                .defaultActions(Action.builder().type("fixed-response")
                        .fixedResponseConfig(r -> r.statusCode("403").contentType("text/plain").messageBody("other"))
                        .build());
        if (tls) {
            listener.certificates(r -> r.certificateArn(certificateArn));
        }
        String listenerArn = elb.createListener(listener.build()).listeners().getFirst().listenerArn();
        cleanup.add(() -> elb.deleteListener(r -> r.listenerArn(listenerArn)));
        return other.dnsName();
    }

    private String importTrustedCertificate() throws Exception {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator()
                .generateSelfSignedCertificate(dns, List.of(), KeyAlgorithm.RSA_2048);
        AcmClient acm = AwsTestClients.create(AcmClient.builder(), ACCOUNT, Region.EU_WEST_1, endpoint);
        cleanup.add(acm::close);
        String arn = acm.importCertificate(r -> r.certificate(SdkBytes.fromUtf8String(pair.certificatePem()))
                .privateKey(SdkBytes.fromUtf8String(pair.privateKeyPem()))).certificateArn();
        cleanup.add(() -> acm.deleteCertificate(r -> r.certificateArn(arn)));
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pair.certificatePem().getBytes(StandardCharsets.US_ASCII)));
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        trustStore.setCertificateEntry("listener", certificate);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trustStore);
        tlsContext = SSLContext.getInstance("TLS");
        tlsContext.init(null, factory.getTrustManagers(), null);
        return arn;
    }

    private int request(boolean tls, String peer, String host, String headers) throws Exception {
        try (Socket socket = openConnection(tls, peer)) {
            return exchange(socket, host, headers);
        }
    }

    private Socket openConnection(boolean tls, String peer) throws Exception {
        Socket transport = new Socket();
        try {
            transport.bind(new InetSocketAddress(peer, 0));
            transport.connect(new InetSocketAddress("127.0.0.1", listenerPort), 2000);
            transport.setSoTimeout(5000);
            if (!tls) {
                return transport;
            }
            SSLSocket socket = (SSLSocket) tlsContext.getSocketFactory()
                    .createSocket(transport, dns, listenerPort, true);
            try {
                socket.setSoTimeout(5000);
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
                socket.startHandshake();
                return socket;
            } catch (Exception failure) {
                try (socket) {
                    throw failure;
                }
            }
        } catch (Exception failure) {
            try (transport) {
                throw failure;
            }
        }
    }

    private int exchange(Socket socket, String host, String headers) throws Exception {
        socket.getOutputStream().write(("POST " + REQUEST_URI + " HTTP/1.1\r\nHost: " + host + "\r\n"
                + headers + "Authorization: " + AUTHORIZATION + "\r\nContent-Type: application/json\r\n"
                + "Content-Length: " + BODY.length() + "\r\nConnection: close\r\n\r\n" + BODY)
                .getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        lastResponse = response;
        assertTrue(response.contains("\r\n\r\n"), "Expected a complete HTTP response: " + response);
        return Integer.parseInt(response.substring(0, response.indexOf("\r\n")).split(" ", 3)[1]);
    }

    private record ReceivedRequest(String forwardedFor, String method, String uri, String authorization, String body) {}

    public static class TrustedProxyProfile extends SelfSignedTlsProfile {

        private static final int AWS_HTTPS_PORT = freePort();

        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.putAll(Map.of(
                    "floci.services.elbv2.mock", "false",
                    "quarkus.http.host", "127.0.0.1",
                    "quarkus.http.proxy.proxy-address-forwarding", "true",
                    "quarkus.http.proxy.allow-forwarded", "true",
                    "quarkus.http.proxy.allow-x-forwarded", "false",
                    "quarkus.http.proxy.enable-forwarded-host", "false",
                    "quarkus.http.proxy.enable-forwarded-prefix", "false",
                    "quarkus.http.proxy.trusted-proxies", TRUSTED_PROXY));
            overrides.put("floci.port", "0");
            overrides.put("floci.tls.https-port", String.valueOf(AWS_HTTPS_PORT));
            overrides.put("quarkus.http.test-ssl-port", "0");
            return overrides;
        }

        private static int freePort() {
            try {
                return FreePorts.anyInterfacePort();
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot allocate the shared TLS proxy test port", failure);
            }
        }
    }
}
