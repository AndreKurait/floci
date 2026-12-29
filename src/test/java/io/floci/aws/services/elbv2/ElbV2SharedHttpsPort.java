package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources;
import io.floci.aws.config.TlsProxyFixture;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.net.PemKeyCertOptions;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A data plane whose HTTPS listeners share the TLS proxy's port with Floci's own API, which has a certificate of its
 * own and answers "api-control".
 */
final class ElbV2SharedHttpsPort implements AutoCloseable {
    static final String REGION = "us-west-2";

    final Vertx vertx = Vertx.vertx();
    final ElbV2DataPlane plane;
    final EmulatorConfig config;
    final int port;
    private final HttpServer api;
    private final TlsProxyFixture proxy;

    ElbV2SharedHttpsPort(ElbV2DataPlane plane, LoadBalancerProxySources sources, GeneratedCertificate certificate)
            throws Exception {
        this.plane = plane;
        api = await(vertx.createHttpServer(new HttpServerOptions().setHost("127.0.0.1").setPort(0)
                        .setUseProxyProtocol(true).setSsl(true).setKeyCertOptions(new PemKeyCertOptions()
                                .setCertValue(Buffer.buffer(certificate.certificatePem()))
                                .setKeyValue(Buffer.buffer(certificate.privateKeyPem()))))
                .requestHandler(request -> request.response().end("api-control")).listen());
        // Probed last: a port is only free until something else binds it, so nothing of a test's (the API listener
        // above takes an ephemeral port too) may bind between the probe and the proxy.
        port = FreePorts.anyInterfacePort();
        config = configuration(port);
        proxy = new TlsProxyFixture(vertx, config, api.actualPort(), api.actualPort(), sources);
        plane.vertx = vertx;
        plane.config = config;
        plane.tlsProxyServer = proxy.server();
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
    }

    @Override
    public void close() throws Exception {
        proxy.close();
        plane.shutdown();
        await(api.close());
        await(vertx.close());
    }

    static EmulatorConfig configuration(int sharedPort) {
        EmulatorConfig config = StateDirectories.config();
        ElbV2MergeTestFixtures.endpointConfiguration(config, config.services());
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(sharedPort);
        return config;
    }

    static Listener listener(String protocol, String name, int port) {
        String kind = protocol.equals("TCP") ? "net/" : "app/";
        Listener listener = new Listener();
        listener.setListenerArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:listener/" + kind + name + "/1/2");
        listener.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:loadbalancer/" + kind + name
                + "/1");
        listener.setPort(port);
        listener.setProtocol(protocol);
        if (protocol.equals("HTTPS")) {
            listener.setDefaultCertificate("arn:aws:acm:us-west-2:000000000000:certificate/" + name);
        }
        return listener;
    }

    /** The load balancer of {@code listener}, which {@code plane} finds from now on. */
    static LoadBalancer balancer(ElbV2DataPlane plane, Listener listener, String dnsName) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerArn(listener.getLoadBalancerArn());
        balancer.setType(listener.getProtocol().equals("TCP") ? "network" : "application");
        balancer.setDnsName(dnsName);
        when(plane.elbV2Service.getLoadBalancerForListener(REGION, listener.getListenerArn(),
                listener.getLoadBalancerArn())).thenReturn(balancer);
        return balancer;
    }

    /** Has {@code plane} find {@code certificate} as the one {@code listener} names. */
    static void certify(ElbV2DataPlane plane, Listener listener, GeneratedCertificate certificate) {
        when(plane.certificateResolver.publishedMaterial(listener.getListenerArn(), REGION,
                listener.getDefaultCertificate())).thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                        certificate.certificatePem(), certificate.privateKeyPem(), null));
    }

    static Rule answers(String body) {
        Action response = new Action();
        response.setType("fixed-response");
        response.setFixedResponseStatusCode("200");
        response.setFixedResponseContentType("text/plain");
        response.setFixedResponseMessageBody(body);
        return rule(response);
    }

    static Rule rule(Action action) {
        Rule rule = new Rule();
        rule.setPriority("default");
        rule.setActions(List.of(action));
        return rule;
    }

    static GeneratedCertificate certificate(String name, String... others) {
        return new CertificateGenerator().generateSelfSignedCertificate(name, List.of(others), KeyAlgorithm.RSA_2048);
    }

    static SSLContext trust(GeneratedCertificate... certificates) throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        for (int index = 0; index < certificates.length; index++) {
            store.setCertificateEntry("certificate-" + index,
                    Pem.parseCertificate(certificates[index].certificatePem()));
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    /** What {@code port} answers a request for {@code host}, whose handshake has to show {@code expected}. */
    static String request(SSLContext trust, int port, String host, GeneratedCertificate expected) throws Exception {
        try (SSLSocket socket = open(trust, port, "127.0.0.1", "", host, true)) {
            return request(socket, host, "", expected);
        }
    }

    static String request(SSLSocket socket, String host, String headers, GeneratedCertificate expected)
            throws Exception {
        assertEquals(Pem.parseCertificate(expected.certificatePem()), socket.getSession().getPeerCertificates()[0]);
        return get(socket, host, headers);
    }

    static String get(Socket socket, String host, String headers) throws Exception {
        socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + host + "\r\n" + headers
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** A TLS connection for {@code name} that sent {@code preface} from the address {@code peer} first. */
    static SSLSocket open(SSLContext context, int port, String peer, String preface, String name, boolean sni)
            throws Exception {
        Socket tcp = connect(peer, port);
        try {
            tcp.getOutputStream().write(preface.getBytes(StandardCharsets.US_ASCII));
            SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(tcp, name, port, true);
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            parameters.setServerNames(sni ? List.of(new SNIHostName(name)) : List.of());
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            return tls;
        } catch (Exception failure) {
            try (tcp) {
                throw failure;
            }
        }
    }

    static Socket connect(String peer, int port) throws Exception {
        Socket socket = new Socket();
        try {
            socket.bind(new InetSocketAddress(peer, 0));
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            socket.setSoTimeout(2000);
            return socket;
        } catch (Exception failure) {
            try (socket) {
                throw failure;
            }
        }
    }

    static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
