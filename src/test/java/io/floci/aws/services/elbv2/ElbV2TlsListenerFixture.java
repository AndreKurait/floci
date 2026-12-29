package io.floci.aws.services.elbv2;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.ClientCertificates.Identity;
import io.floci.aws.testing.PartitionCleanup;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.MutualAuthenticationAttributes;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStore;
import software.amazon.awssdk.services.s3.S3Client;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** HTTPS listeners of Application Load Balancers in front of loopback targets, and clients that connect to them. */
abstract class ElbV2TlsListenerFixture {

    private static final String ACCOUNT = "555566668135";
    static final String BUCKET = "mutual-tls-files-555566668135";
    /** What {@link #get} gives for a connection that the listener ended without an answer. */
    static final String REFUSED = "refused";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Vertx vertx;

    ElasticLoadBalancingV2Client elb;
    S3Client s3;
    private AcmClient acm;
    Identity root;

    /** The port of every listener. */
    abstract int port();

    @BeforeEach
    void createClients() throws Exception {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        acm = AwsTestClients.create(AcmClient.builder(), ACCOUNT, Region.US_EAST_1);
        root = ClientCertificates.root("Clients");
        s3.createBucket(r -> r.bucket(BUCKET));
    }

    /** A target group with one target, which {@code handler} answers for until the test ends. */
    String targetGroup(String name, Handler<HttpServerRequest> handler) throws Exception {
        HttpServer server = vertx.createHttpServer().requestHandler(handler).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        cleanup.register(server::close);
        String arn = elb.createTargetGroup(r -> r.name(name).protocol(ProtocolEnum.HTTP)
                .port(server.actualPort()).targetType(TargetTypeEnum.IP).vpcId("vpc-0a1b2c3d4e5f60718"))
                .targetGroups().getFirst().targetGroupArn();
        cleanup.register(() -> elb.deleteTargetGroup(r -> r.targetGroupArn(arn)));
        elb.registerTargets(r -> r.targetGroupArn(arn).targets(t -> t.id("127.0.0.1").port(server.actualPort())));
        return arn;
    }

    TrustStore trustStore(String name, String bundle) {
        s3.putObject(r -> r.bucket(BUCKET).key(name + ".pem"), RequestBody.fromString(bundle));
        TrustStore store = elb.createTrustStore(r -> r.name(name).caCertificatesBundleS3Bucket(BUCKET)
                .caCertificatesBundleS3Key(name + ".pem")).trustStores().getFirst();
        cleanup.register(() -> elb.describeTrustStores(all -> { }).trustStores().stream()
                .filter(held -> held.trustStoreArn().equals(store.trustStoreArn()))
                .forEach(held -> elb.deleteTrustStore(r -> r.trustStoreArn(held.trustStoreArn()))));
        return store;
    }

    static MutualAuthenticationAttributes verify(TrustStore store) {
        return MutualAuthenticationAttributes.builder().mode("verify").trustStoreArn(store.trustStoreArn()).build();
    }

    record ServerCertificate(String arn, String pem) {}

    ServerCertificate certificate(String host, List<String> names) {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator().generateSelfSignedCertificate(
                host, names, KeyAlgorithm.RSA_2048);
        String arn = acm.importCertificate(r -> r.certificate(SdkBytes.fromUtf8String(pair.certificatePem()))
                .privateKey(SdkBytes.fromUtf8String(pair.privateKeyPem()))).certificateArn();
        return new ServerCertificate(arn, pair.certificatePem());
    }

    LoadBalancer loadBalancer(String name) {
        LoadBalancer created = elb.createLoadBalancer(r -> r.name(name)
                .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT),
                        Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT))).loadBalancers().getFirst();
        cleanup.register(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(created.loadBalancerArn())));
        return created;
    }

    /** {@code created} with a certificate for its own DNS name and for {@code names}. */
    Balancer balancer(LoadBalancer created, List<String> names) {
        return new Balancer(created.loadBalancerArn(), created.dnsName(),
                certificate(created.dnsName(), names), port());
    }

    record Balancer(String arn, String host, ServerCertificate certificate, int port) {

        SSLContext context(Identity... presented) throws Exception {
            return ClientCertificates.context(certificate.pem(), presented);
        }

        SSLSocket connect(SSLContext context) throws IOException {
            return ElbV2TlsReadiness.openTlsConnection(context, host, port, 5000, "HTTPS");
        }
    }

    String listener(Balancer balancer, MutualAuthenticationAttributes mutual, String targetGroup) {
        return elb.createListener(r -> r.loadBalancerArn(balancer.arn()).protocol(ProtocolEnum.HTTPS).port(port())
                .certificates(c -> c.certificateArn(balancer.certificate().arn())).mutualAuthentication(mutual)
                .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targetGroup)))
                .listeners().getFirst().listenerArn();
    }

    /** The first answer of the target, whose body begins with "served". */
    static String awaitServed(Balancer balancer, SSLContext context) {
        String[] answer = new String[1];
        ElbV2TlsReadiness.await(() -> {
            answer[0] = get(balancer, context);
            assertTrue(answer[0].startsWith("served"), answer[0]);
        });
        return answer[0];
    }

    static String get(Balancer balancer, SSLContext context, String... headers) throws Exception {
        try (SSLSocket socket = balancer.connect(context)) {
            return exchange(socket, balancer.host(), headers);
        }
    }

    /** The body of the answer to a GET, or {@link #REFUSED}. */
    static String exchange(SSLSocket socket, String host, String... headers) throws IOException {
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
}
