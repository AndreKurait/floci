package io.floci.aws.services.elbv2;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.ClientCertificates.Identity;
import io.floci.aws.testing.PartitionCleanup;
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
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An HTTPS listener with mutual authentication, through real connections: which clients reach the target, and what the
 * target learns of their certificates.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2MutualTlsIntegrationTest {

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
        port = FreePorts.anyInterfacePort();
        root = ClientCertificates.root("Clients");
    }

    @AfterEach
    void stop() throws Exception {
        target.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void aVerifyingListenerServesOnlyClientsWithATrustedCertificateAndTellsTheTargetWhoTheyAre() throws Exception {
        TrustStore store = trustStore("clients", root.pem());
        Balancer balancer = balancer("mutual-verify");
        listener(balancer, verify(store));
        Identity client = ClientCertificates.client("CN=client-1,O=Example", root).sign();

        String answer = awaitServed(balancer, balancer.context(client));
        assertEquals(List.of("served",
                        HEADER + "-issuer: CN=Clients",
                        HEADER + "-leaf: ",
                        HEADER + "-serial-number: ",
                        HEADER + "-subject: O=Example,CN=client-1",
                        HEADER + "-validity: NotBefore="),
                answer.lines().map(line -> line.startsWith(HEADER + "-leaf") || line.startsWith(HEADER + "-serial")
                        ? line.substring(0, line.indexOf(' ') + 1) : line.replaceFirst("NotBefore=.*", "NotBefore="))
                        .toList());
        assertEquals(client.pem(), URLDecoder.decode(value(answer, "-leaf").replace("+", "%2B"),
                StandardCharsets.UTF_8));

        assertEquals(REFUSED, get(balancer, balancer.context()));
        assertEquals(REFUSED, get(balancer, balancer.context(
                ClientCertificates.client("CN=client-1,O=Example", ClientCertificates.root("Clients")).sign())));

        String forged = get(balancer, balancer.context(client), "X-Amzn-Mtls-Clientcert-Subject: CN=admin",
                "X-Amzn-Mtls-Clientcert: forged");
        assertEquals("O=Example,CN=client-1", value(forged, "-subject"));
        assertFalse(forged.contains("forged"), forged);
        assertFalse(forged.contains("admin"), forged);
    }

    @Test
    void aRevokedCertificateIsRefusedUntilTheListIsRemoved() throws Exception {
        TrustStore store = trustStore("revoking", root.pem());
        Balancer balancer = balancer("mutual-revoked");
        listener(balancer, verify(store));
        Identity client = ClientCertificates.client("CN=client-1", root).sign();
        SSLContext context = balancer.context(client);
        awaitServed(balancer, context);

        s3.putObject(r -> r.bucket(BUCKET).key("list.pem"), RequestBody.fromString(
                ClientCertificates.revocationList(root, root, client.certificate())));
        TrustStoreRevocation added = elb.addTrustStoreRevocations(r -> r.trustStoreArn(store.trustStoreArn())
                .revocationContents(c -> c.s3Bucket(BUCKET).s3Key("list.pem").revocationType("CRL")))
                .trustStoreRevocations().getFirst();
        assertEquals(1, added.numberOfRevokedEntries());
        assertEquals(1, elb.describeTrustStores(r -> r.names("revoking")).trustStores().getFirst()
                .totalRevokedEntries());
        assertEquals(REFUSED, get(balancer, context));

        elb.removeTrustStoreRevocations(r -> r.trustStoreArn(store.trustStoreArn()).revocationIds(added.revocationId()));
        assertTrue(get(balancer, context).startsWith("served"));

        s3.putObject(r -> r.bucket(BUCKET).key("other.pem"), RequestBody.fromString(
                ClientCertificates.root("Other").pem()));
        elb.modifyTrustStore(r -> r.trustStoreArn(store.trustStoreArn()).caCertificatesBundleS3Bucket(BUCKET)
                .caCertificatesBundleS3Key("other.pem"));
        assertEquals(REFUSED, get(balancer, context), "Its authority is no longer trusted");
    }

    @Test
    void aListenerTurnedToVerifyAsksClientsItKnowsForTheirCertificate() throws Exception {
        TrustStore store = trustStore("later", root.pem());
        Balancer balancer = balancer("mutual-later");
        String listener = listener(balancer, null);
        SSLContext without = balancer.context();
        SSLContext with = balancer.context(ClientCertificates.client("CN=client-1", root).sign());
        assertEquals("served", awaitServed(balancer, without));
        assertEquals("served", get(balancer, with));
        assertEquals("off", mutual(listener).mode());

        elb.modifyListener(r -> r.listenerArn(listener).mutualAuthentication(verify(store)));
        assertEquals(REFUSED, get(balancer, without));
        assertTrue(get(balancer, with).contains("-subject: CN=client-1"));

        // A change of something else, and another certificate, leave the check as it is.
        elb.modifyListener(r -> r.listenerArn(listener).port(port).protocol(ProtocolEnum.HTTPS)
                .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroup)));
        elb.addListenerCertificates(r -> r.listenerArn(listener).certificates(c -> c.certificateArn(
                certificate("another.example.test").arn())));
        assertEquals("verify", mutual(listener).mode());
        assertEquals(REFUSED, get(balancer, without));
        assertTrue(get(balancer, with).startsWith("served"));

        assertThrows(TrustStoreInUseException.class, () -> elb.deleteTrustStore(r -> r.trustStoreArn(store.trustStoreArn())));
        assertEquals(List.of(listener), elb.describeTrustStoreAssociations(r -> r.trustStoreArn(store.trustStoreArn()))
                .trustStoreAssociations().stream().map(association -> association.resourceArn()).toList());

        elb.modifyListener(r -> r.listenerArn(listener).mutualAuthentication(m -> m.mode("off")));
        assertEquals("served", get(balancer, without));
        elb.deleteTrustStore(r -> r.trustStoreArn(store.trustStoreArn()));
    }

    @Test
    void aListenerThatPassesCertificatesThroughHandsTheWholeChainToTheTarget() throws Exception {
        Balancer balancer = balancer("mutual-through");
        listener(balancer, MutualAuthenticationAttributes.builder().mode("passthrough").build());
        Identity issuing = ClientCertificates.intermediate("Issuing", root);
        Identity client = ClientCertificates.client("CN=client-1", issuing).sign();

        String answer = awaitServed(balancer, balancer.context(client, issuing));
        assertEquals(ClientCertificates.bundle(client, issuing),
                URLDecoder.decode(value(answer, "").replace("+", "%2B"), StandardCharsets.UTF_8));
        assertEquals("served", get(balancer, balancer.context(), "X-Amzn-Mtls-Clientcert: forged"));
    }

    /** Both listeners are on one port of one address, where the name a client asks for picks the listener. */
    @Test
    void aClientOfAnotherLoadBalancerOnThePortCannotReachAVerifyingListener() throws Exception {
        TrustStore store = trustStore("shared", root.pem());
        Balancer verifying = balancer("mutual-shared-a");
        Balancer open = balancer("mutual-shared-b");
        listener(verifying, verify(store));
        listener(open, null);
        assertEquals("served", awaitServed(open, open.context()));
        awaitServed(verifying, verifying.context(ClientCertificates.client("CN=client-1", root).sign()));

        try (SSLSocket socket = open.connect(open.context())) {
            assertEquals(REFUSED, exchange(socket, verifying.host()));
        }
        assertEquals("served", get(open, open.context(ClientCertificates.client("CN=x", ClientCertificates.root("X"))
                .sign())), "The open listener takes no notice of a certificate");
    }

    @Test
    void theFilesOfATrustStoreAreCheckedAndCanBeReadBack() throws Exception {
        TrustStore store = trustStore("files", root.pem());
        assertEquals(1, store.numberOfCaCertificates());
        assertEquals("ACTIVE", store.statusAsString());
        assertEquals("DuplicateTrustStoreName", failure(() -> trustStore("files", root.pem())));
        assertEquals("InvalidCaCertificatesBundle", failure(() -> trustStore("broken", "no certificate")));
        assertEquals("CaCertificatesBundleNotFound", failure(() -> elb.createTrustStore(r -> r.name("missing")
                .caCertificatesBundleS3Bucket(BUCKET).caCertificatesBundleS3Key("nothing.pem"))));
        assertEquals("RevocationContentNotFound", failure(() -> elb.addTrustStoreRevocations(r -> r
                .trustStoreArn(store.trustStoreArn())
                .revocationContents(c -> c.s3Bucket(BUCKET).s3Key("nothing.pem")))));
        URI bundle = URI.create(elb.getTrustStoreCaCertificatesBundle(r -> r.trustStoreArn(store.trustStoreArn()))
                .location());
        assertEquals(root.pem(), given().urlEncodingEnabled(false).header("Host", bundle.getAuthority())
                .get(bundle.getRawPath() + "?" + bundle.getRawQuery()).then().statusCode(200).extract().asString());

        Balancer balancer = balancer("mutual-checks");
        assertEquals("InvalidConfigurationRequest", failure(() -> listener(balancer,
                MutualAuthenticationAttributes.builder().mode("verify").build())));
        assertThrows(TrustStoreNotFoundException.class, () -> listener(balancer, MutualAuthenticationAttributes.builder()
                .mode("verify").trustStoreArn(store.trustStoreArn() + "0").build()));
        assertThrows(TrustStoreNotFoundException.class, () -> AwsTestClients.create(
                ElasticLoadBalancingV2Client.builder(), "555566668136", Region.US_EAST_1)
                .describeTrustStores(r -> r.trustStoreArns(store.trustStoreArn())), "Another account's");
        assertEquals(List.of(), elb.describeListeners(r -> r.loadBalancerArn(balancer.arn())).listeners());
    }

    private static String failure(ThrowingAction action) {
        return assertThrows(ElasticLoadBalancingV2Exception.class, action::run).awsErrorDetails().errorCode();
    }

    private interface ThrowingAction {
        void run() throws Exception;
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

    private ServerCertificate certificate(String host) {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator().generateSelfSignedCertificate(
                host, List.of(), KeyAlgorithm.RSA_2048);
        String arn = acm.importCertificate(r -> r.certificate(SdkBytes.fromUtf8String(pair.certificatePem()))
                .privateKey(SdkBytes.fromUtf8String(pair.privateKeyPem()))).certificateArn();
        return new ServerCertificate(arn, pair.certificatePem());
    }

    private Balancer balancer(String name) {
        LoadBalancer created = elb.createLoadBalancer(r -> r.name(name)
                .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT),
                        Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT))).loadBalancers().getFirst();
        cleanup.register(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(created.loadBalancerArn())));
        return new Balancer(created.loadBalancerArn(), created.dnsName(), certificate(created.dnsName()), port);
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
