package io.floci.aws.services.elbv2;

import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.ClientCertificates.Identity;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.MutualAuthenticationAttributes;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStore;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStoreInUseException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStoreNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStoreRevocation;
import software.amazon.awssdk.services.s3.S3Client;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Load balancers sharing one TLS port, through real connections: which listener answers a connection pinned by its
 * server name, when a request on it names another load balancer (421 or the connection's own listener), and which
 * clients reach a verifying listener's target and what that target learns of their certificates.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
class ElbV2SharedTlsPinIntegrationTest {
    @ConfigProperty(name = "floci.tls.https-port")
    int tlsPort;


    private static final String ACCOUNT = "555566668135";
    private static final String BUCKET = "mutual-tls-files-555566668135";
    private static final String HEADER = "x-amzn-mtls-clientcert";
    /** What {@link #get} gives for a connection that the listener ended without an answer. */
    private static final String REFUSED = "refused";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Vertx vertx;

    private ElasticLoadBalancingV2Client elb;
    private S3Client s3;
    private AcmClient acm;
    private HttpServer target;
    private String targetGroup;
    private int port;
    private Identity root;

    @BeforeEach
    void start() throws Exception {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        acm = AwsTestClients.create(AcmClient.builder(), ACCOUNT, Region.US_EAST_1);
        target = vertx.createHttpServer().requestHandler(request -> request.response().end(
                        "served" + request.headers().entries().stream()
                                .filter(header -> header.getKey().toLowerCase().startsWith(HEADER))
                                .map(header -> "\n" + header.getKey().toLowerCase() + ": " + header.getValue())
                                .sorted().collect(Collectors.joining())))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        targetGroup = elb.createTargetGroup(r -> r.name("mutual-tls").protocol(ProtocolEnum.HTTP)
                .port(target.actualPort()).targetType(TargetTypeEnum.IP).vpcId("vpc-0a1b2c3d4e5f60718"))
                .targetGroups().getFirst().targetGroupArn();
        cleanup.register(() -> elb.deleteTargetGroup(r -> r.targetGroupArn(targetGroup)));
        elb.registerTargets(r -> r.targetGroupArn(targetGroup)
                .targets(t -> t.id("127.0.0.1").port(target.actualPort())));
        s3.createBucket(r -> r.bucket(BUCKET));
        port = tlsPort;
        root = ClientCertificates.root("Clients");
    }

    @AfterEach
    void stop() throws Exception {
        target.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }


    /** Case 1: a connection for one balancer's own name, then another balancer's own name: 421. */
    @Test
    void aReusedHttp2ConnectionAnswersAnotherLoadBalancersOwnNameWith421() throws Exception {
        String tag = "pin" + Long.toString(System.nanoTime() % 100000, 36);
        AtomicInteger hitsA = new AtomicInteger();
        AtomicInteger hitsB = new AtomicInteger();
        HttpServer serveA = serve("A", hitsA);
        HttpServer serveB = serve("B", hitsB);
        try {
            Balancer first = balancer(tag + "a");
            Balancer second = balancer(tag + "b");
            listenerTo(first, null, targetGroupFor(tag + "ga", serveA));
            listenerTo(second, null, targetGroupFor(tag + "gb", serveB));
            awaitServed(first, first.context());
            awaitServed(second, second.context());
            assertEquals(200, PlainHttp2.getOverTls(port, first.host(), first.host(), "/").status());
            int before = hitsB.get();
            assertEquals(421, PlainHttp2.getOverTls(port, first.host(), second.host(), "/").status(),
                    "a reused connection must not answer for another load balancer's own name");
            assertEquals(before, hitsB.get(), "the other balancer's target was not reached");
            assertEquals(200, PlainHttp2.getOverTls(port, second.host(), second.host(), "/").status(),
                    "one host on its own connection stays served");
        } finally {
            serveA.close();
            serveB.close();
        }
    }

    /**
     * Case 2: a connection for a balancer's own name, then an alias of another balancer outside the endpoint suffixes:
     * the connection's listener answers, since the client addressed its own balancer and sent another Host.
     */
    @Test
    void aConnectionOpenedByALoadBalancersOwnNameKeepsItsListenerForAnAliasOfAnother() throws Exception {
        String tag = "own" + Long.toString(System.nanoTime() % 100000, 36);
        AtomicInteger hitsA = new AtomicInteger();
        AtomicInteger hitsB = new AtomicInteger();
        HttpServer serveA = serve("A", hitsA);
        HttpServer serveB = serve("B", hitsB);
        try {
            Balancer green = balancer(tag + "g");
            Balancer blue = balancer(tag + "b", tag + "b.example.test");
            listenerTo(green, null, targetGroupFor(tag + "gg", serveA));
            listenerTo(blue, null, targetGroupFor(tag + "gb", serveB));
            awaitServed(green, green.context());
            awaitServed(blue, blue.context());
            PlainHttp2.Answer answer = PlainHttp2.getOverTls(port, green.host(), www(tag + "b.example.test"), "/");
            assertEquals(200, answer.status(), "the connection's listener answers an alias of another balancer");
            assertEquals("A", answer.headers().get("x-served-by"));
        } finally {
            serveA.close();
            serveB.close();
        }
    }

    /** Case 3: a connection for an alias of a balancer outside the endpoint suffixes, then another balancer's own name: 421. */
    @Test
    void aConnectionOpenedForAnAliasIsMisdirectedToAnotherBalancersOwnName() throws Exception {
        String tag = "via" + Long.toString(System.nanoTime() % 100000, 36);
        AtomicInteger hitsA = new AtomicInteger();
        AtomicInteger hitsB = new AtomicInteger();
        HttpServer serveA = serve("A", hitsA);
        HttpServer serveB = serve("B", hitsB);
        try {
            Balancer first = balancer(tag + "a", tag + "a.example.test");
            Balancer second = balancer(tag + "b");
            listenerTo(first, null, targetGroupFor(tag + "ga", serveA));
            listenerTo(second, null, targetGroupFor(tag + "gb", serveB));
            awaitServed(first, first.context());
            awaitServed(second, second.context());
            String alias = www(tag + "a.example.test");
            PlainHttp2.Answer own = PlainHttp2.getOverTls(port, alias, alias, "/");
            assertEquals(200, own.status(), "an alias outside the endpoint suffixes routes by its certificate");
            assertEquals("A", own.headers().get("x-served-by"));
            int before = hitsB.get();
            assertEquals(421, PlainHttp2.getOverTls(port, alias, second.host(), "/").status(),
                    "a connection for an alias must not answer for another balancer's own name");
            assertEquals(before, hitsB.get(), "the other balancer's target was not reached");
        } finally {
            serveA.close();
            serveB.close();
        }
    }

    /** Case 4: a connection for an alias of one balancer, then an alias of another: 421. */
    @Test
    void aConnectionOpenedForAnAliasIsMisdirectedToAnotherBalancersAlias() throws Exception {
        String tag = "alb" + Long.toString(System.nanoTime() % 100000, 36);
        AtomicInteger hitsA = new AtomicInteger();
        AtomicInteger hitsB = new AtomicInteger();
        HttpServer serveA = serve("A", hitsA);
        HttpServer serveB = serve("B", hitsB);
        try {
            Balancer first = balancer(tag + "a", tag + "a.example.test");
            Balancer second = balancer(tag + "b", tag + "b.example.test");
            listenerTo(first, null, targetGroupFor(tag + "ga", serveA));
            listenerTo(second, null, targetGroupFor(tag + "gb", serveB));
            awaitServed(first, first.context());
            awaitServed(second, second.context());
            String aliasA = www(tag + "a.example.test");
            String aliasB = www(tag + "b.example.test");
            assertEquals("A", PlainHttp2.getOverTls(port, aliasA, aliasA, "/").headers().get("x-served-by"));
            int before = hitsB.get();
            assertEquals(421, PlainHttp2.getOverTls(port, aliasA, aliasB, "/").status(),
                    "an alias of another balancer, on a connection for an alias, is misdirected");
            assertEquals(before, hitsB.get(), "the other balancer's target was not reached");
        } finally {
            serveA.close();
            serveB.close();
        }
    }

    @Test
    void aVerifyingListenerNamedOnAnOpenConnectionIsRefusedOverHttp11AndHttp2() throws Exception {
        String tag = "mtls" + Long.toString(System.nanoTime() % 100000, 36);
        TrustStore store = trustStore(tag + "t", root.pem());
        AtomicInteger hitsB = new AtomicInteger();
        HttpServer serveB = serve("B", hitsB);
        HttpServer serveA = serve("A", new AtomicInteger());
        try {
            Balancer verifying = balancer(tag + "v");
            Balancer open = balancer(tag + "o");
            listenerTo(verifying, verify(store), targetGroupFor(tag + "gv", serveB));
            listenerTo(open, null, targetGroupFor(tag + "go", serveA));
            awaitServed(open, open.context());
            awaitServed(verifying, verifying.context(ClientCertificates.client("CN=probe", root).sign()));
            int before = hitsB.get();
            try (SSLSocket socket = open.connect(open.context())) {
                String own = raw(socket, open.host());
                assertTrue(own.startsWith("HTTP/1.1 200") && own.endsWith("served-by=A"), own);
                String named = raw(socket, verifying.host());
                assertFalse(named.contains("served-by=B"), "keep-alive, another host: " + named);
            }
            try (SSLSocket fresh = open.connect(open.context())) {
                String named = raw(fresh, verifying.host());
                assertFalse(named.contains("served-by=B"), "fresh connection, another host: " + named);
            }
            assertNotEquals("B", PlainHttp2.getOverTls(port, open.host(), verifying.host(), "/").headers()
                    .get("x-served-by"), "the verifying listener's rules must not answer over HTTP/2");
            assertEquals(before, hitsB.get(), "nothing reached the verifying listener's target");
        } finally {
            serveA.close();
            serveB.close();
        }
    }

    private static boolean refused(Callable<String> request) {
        try {
            String answer = request.call();
            return answer.startsWith("EOF");
        } catch (Exception closed) {
            return true;
        }
    }

    private boolean refusedHttp2(String sni, String authority) {
        try {
            PlainHttp2.Answer answer = PlainHttp2.getOverTls(port, sni, authority, "/");
            return answer.status() != 200 && !answer.headers().containsKey("x-served-by");
        } catch (Exception closed) {
            return true;
        }
    }

    private HttpServer serve(String name, AtomicInteger hits) throws Exception {
        return vertx.createHttpServer().requestHandler(request -> {
                    hits.incrementAndGet();
                    request.response().putHeader("X-Served-By", name).end("served-by-" + name);
                })
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private String targetGroupFor(String name, HttpServer server) {
        String arn = elb.createTargetGroup(r -> r.name(name).protocol(ProtocolEnum.HTTP)
                .port(server.actualPort()).targetType(TargetTypeEnum.IP).vpcId("vpc-0a1b2c3d4e5f60718"))
                .targetGroups().getFirst().targetGroupArn();
        elb.registerTargets(r -> r.targetGroupArn(arn).targets(t -> t.id("127.0.0.1").port(server.actualPort())));
        return arn;
    }

    private void listenerTo(Balancer balancer, MutualAuthenticationAttributes mutual, String group) {
        elb.createListener(r -> r.loadBalancerArn(balancer.arn()).protocol(ProtocolEnum.HTTPS).port(port)
                .certificates(c -> c.certificateArn(balancer.certificate().arn())).mutualAuthentication(mutual)
                .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(group)));
    }

    /** One HTTP/1.1 request on the connection: the status line, or EOF when the server closed it. */
    private static String raw(SSLSocket socket, String host) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = socket.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int next = in.read();
            if (next < 0) {
                return "EOF";
            }
            head.append((char) next);
        }
        int length = 0;
        String served = "none";
        for (String line : head.toString().split("\r\n")) {
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("content-length:")) {
                length = Integer.parseInt(line.substring(15).trim());
            }
            if (lower.startsWith("x-served-by:")) {
                served = line.substring(12).trim();
            }
        }
        in.readNBytes(length);
        return head.toString().split("\r\n")[0] + " served-by=" + served;
    }

    private TrustStore trustStore(String name, String bundle) {
        s3.putObject(r -> r.bucket(BUCKET).key(name + ".pem"), RequestBody.fromString(bundle));
        TrustStore store = elb.createTrustStore(r -> r.name(name).caCertificatesBundleS3Bucket(BUCKET)
                .caCertificatesBundleS3Key(name + ".pem")).trustStores().getFirst();
        cleanup.register(() -> elb.describeTrustStores(all -> { }).trustStores().stream()
                .filter(held -> held.trustStoreArn().equals(store.trustStoreArn()))
                .forEach(held -> elb.deleteTrustStore(r -> r.trustStoreArn(held.trustStoreArn()))));
        return store;
    }

    private static MutualAuthenticationAttributes verify(TrustStore store) {
        return MutualAuthenticationAttributes.builder().mode("verify").trustStoreArn(store.trustStoreArn()).build();
    }

    private MutualAuthenticationAttributes mutual(String listener) {
        return elb.describeListeners(r -> r.listenerArns(listener)).listeners().getFirst().mutualAuthentication();
    }

    private record ServerCertificate(String arn, String pem) {}

    private ServerCertificate certificate(String host, List<String> names) {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator().generateSelfSignedCertificate(
                host, names, KeyAlgorithm.RSA_2048);
        String arn = acm.importCertificate(r -> r.certificate(SdkBytes.fromUtf8String(pair.certificatePem()))
                .privateKey(SdkBytes.fromUtf8String(pair.privateKeyPem()))).certificateArn();
        return new ServerCertificate(arn, pair.certificatePem());
    }

    private Balancer balancer(String name) {
        return balancer(name, null);
    }

    /**
     * A load balancer. Without a domain its certificate names an alias of its own DNS name, a name that is not the
     * balancer's own, as a browser's reused connection is opened for. With a domain it names the wildcard below it, a
     * name outside the endpoint suffixes that the proxy routes by certificate.
     */
    private Balancer balancer(String name, String domain) {
        LoadBalancer created = elb.createLoadBalancer(r -> r.name(name)
                .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT),
                        Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT))).loadBalancers().getFirst();
        cleanup.register(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(created.loadBalancerArn())));
        List<String> names = domain == null ? List.of(alias(created.dnsName())) : List.of("*." + domain);
        return new Balancer(created.loadBalancerArn(), created.dnsName(), certificate(created.dnsName(), names), port);
    }

    private static String alias(String host) {
        return "alias." + host;
    }

    /** A name below a wildcard certificate's domain. */
    private static String www(String domain) {
        return "www." + domain;
    }

    private record Balancer(String arn, String host, ServerCertificate certificate, int port) {

        SSLContext context(Identity... presented) throws Exception {
            return ClientCertificates.context(certificate.pem(), presented);
        }

        SSLSocket connect(SSLContext context) throws IOException {
            return ElbV2TlsReadiness.openTlsConnection(context, host, port, 5000, "HTTPS");
        }
    }

    private String listener(Balancer balancer, MutualAuthenticationAttributes mutual) {
        return elb.createListener(r -> r.loadBalancerArn(balancer.arn()).protocol(ProtocolEnum.HTTPS).port(port)
                .certificates(c -> c.certificateArn(balancer.certificate().arn())).mutualAuthentication(mutual)
                .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroup)))
                .listeners().getFirst().listenerArn();
    }

    private static String awaitServed(Balancer balancer, SSLContext context) {
        String[] answer = new String[1];
        ElbV2TlsReadiness.await(() -> {
            answer[0] = get(balancer, context);
            assertTrue(answer[0].startsWith("served"), answer[0]);
        });
        return answer[0];
    }

    private static String get(Balancer balancer, SSLContext context, String... headers) throws Exception {
        try (SSLSocket socket = balancer.connect(context)) {
            return exchange(socket, balancer.host(), headers);
        }
    }

    /** The body of the answer to a GET, or {@link #REFUSED}. */
    private static String exchange(SSLSocket socket, String host, String... headers) throws IOException {
        StringBuilder request = new StringBuilder("GET / HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n");
        for (String header : headers) {
            request.append(header).append("\r\n");
        }
        String answer;
        try {
            socket.getOutputStream().write(request.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
            answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (SocketTimeoutException silent) {
            throw silent;
        } catch (IOException closed) {
            return REFUSED;
        }
        return answer.isEmpty() ? REFUSED : answer.substring(answer.indexOf("\r\n\r\n") + 4);
    }

    private static String value(String answer, String header) {
        return answer.lines().filter(line -> line.startsWith(HEADER + header + ": ")).findFirst().orElseThrow()
                .substring((HEADER + header + ": ").length());
    }
}
