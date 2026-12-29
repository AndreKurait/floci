package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.ClientCertificates.Identity;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.MutualAuthenticationAttributes;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStore;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStoreInUseException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStoreNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStoreRevocation;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
class ElbV2MutualTlsIntegrationTest extends ElbV2TlsListenerFixture {

    private static final String HEADER = "x-amzn-mtls-clientcert";

    private int port;
    private String targetGroup;

    @Override
    int port() {
        return port;
    }

    /** The target answers "served" and the headers about the client's certificate that it got. */
    @BeforeEach
    void startTarget() throws Exception {
        port = FreePorts.anyInterfacePort();
        targetGroup = targetGroup("mutual-tls", request -> request.response().end(
                "served" + request.headers().entries().stream()
                        .filter(header -> header.getKey().toLowerCase().startsWith(HEADER))
                        .map(header -> "\n" + header.getKey().toLowerCase() + ": " + header.getValue())
                        .sorted().collect(Collectors.joining())));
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

        elb.removeTrustStoreRevocations(r -> r.trustStoreArn(store.trustStoreArn())
                .revocationIds(added.revocationId()));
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
                certificate("another.example.test", List.of()).arn())));
        assertEquals("verify", mutual(listener).mode());
        assertEquals(REFUSED, get(balancer, without));
        assertTrue(get(balancer, with).startsWith("served"));

        assertThrows(TrustStoreInUseException.class,
                () -> elb.deleteTrustStore(r -> r.trustStoreArn(store.trustStoreArn())));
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
        assertThrows(TrustStoreNotFoundException.class, () -> listener(balancer,
                MutualAuthenticationAttributes.builder().mode("verify")
                        .trustStoreArn(store.trustStoreArn() + "0").build()));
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

    private MutualAuthenticationAttributes mutual(String listener) {
        return elb.describeListeners(r -> r.listenerArns(listener)).listeners().getFirst().mutualAuthentication();
    }

    private Balancer balancer(String name) {
        return balancer(loadBalancer(name), List.of());
    }

    private String listener(Balancer balancer, MutualAuthenticationAttributes mutual) {
        return listener(balancer, mutual, targetGroup);
    }

    private static String value(String answer, String header) {
        return answer.lines().filter(line -> line.startsWith(HEADER + header + ": ")).findFirst().orElseThrow()
                .substring((HEADER + header + ": ").length());
    }
}
