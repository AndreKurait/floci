package io.floci.aws.services.elbv2;

import com.sun.net.httpserver.HttpExchange;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.AwsTestClients;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.FixedResponseActionConfig;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.loadBalancerDnsName;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What the sign-in tests of the authenticate actions share: an ALB with an HTTPS listener on the
 * AWS-HTTPS port whose default action answers 404, rules in front of a local target, and a client
 * that speaks to it over TLS by the load balancer's DNS name, the way a browser does.
 */
final class ElbV2AuthenticateTestSupport {
    private ElbV2AuthenticateTestSupport() {
    }

    record Gateway(String loadBalancerArn, String dns, String targetGroupArn, String listenerArn) {
    }

    static ElasticLoadBalancingV2Client elbClient() {
        return AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.US_EAST_1);
    }

    static Gateway gateway(String name, AcmService acmService, int httpsPort, int targetPort) {
        String loadBalancer = createLoadBalancer(name);
        String dns = loadBalancerDnsName(loadBalancer);
        String targetGroup = createTargetGroup(name + "-tg", "ip", targetPort);
        registerTarget(targetGroup, "127.0.0.1", targetPort);
        CertificateGenerator.GeneratedCertificate certificate = new CertificateGenerator()
                .generateSelfSignedCertificate(dns, List.of(), KeyAlgorithm.RSA_2048);
        String certificateArn = acmService.importCertificate(certificate.certificatePem(),
                certificate.privateKeyPem(), null, null, Map.of(), "us-east-1").getArn();
        try (ElasticLoadBalancingV2Client elb = elbClient()) {
            String listener = elb.createListener(request -> request.loadBalancerArn(loadBalancer).protocol("HTTPS")
                    .port(httpsPort).certificates(item -> item.certificateArn(certificateArn))
                    .sslPolicy("ELBSecurityPolicy-TLS13-1-2-2021-06")
                    .defaultActions(Action.builder().type(ActionTypeEnum.FIXED_RESPONSE)
                            .fixedResponseConfig(FixedResponseActionConfig.builder().statusCode("404")
                                    .contentType("text/plain").messageBody("default").build()).build()))
                    .listeners().get(0).listenerArn();
            return new Gateway(loadBalancer, dns, targetGroup, listener);
        }
    }

    /** A rule for {@code path} that runs {@code authenticate} first and then forwards to the target. */
    static void addRule(Gateway gateway, int priority, String path, Action authenticate) {
        try (ElasticLoadBalancingV2Client elb = elbClient()) {
            elb.createRule(request -> request.listenerArn(gateway.listenerArn()).priority(priority)
                    .conditions(condition -> condition.field("path-pattern").values(path))
                    .actions(authenticate.toBuilder().order(1).build(),
                            Action.builder().type(ActionTypeEnum.FORWARD).order(2)
                                    .targetGroupArn(gateway.targetGroupArn()).build()));
        }
    }

    /** Gives the listener's only added rule another {@code authenticate} action; it keeps its ARN. */
    static void changeRule(Gateway gateway, Action authenticate) {
        try (ElasticLoadBalancingV2Client elb = elbClient()) {
            String rule = elb.describeRules(request -> request.listenerArn(gateway.listenerArn())).rules().stream()
                    .filter(item -> !item.isDefault()).findFirst().orElseThrow().ruleArn();
            elb.modifyRule(request -> request.ruleArn(rule).actions(authenticate.toBuilder().order(1).build(),
                    Action.builder().type(ActionTypeEnum.FORWARD).order(2)
                            .targetGroupArn(gateway.targetGroupArn()).build()));
        }
    }

    static void delete(List<Gateway> gateways) {
        try (ElasticLoadBalancingV2Client elb = elbClient()) {
            for (Gateway gateway : gateways) {
                elb.deleteLoadBalancer(request -> request.loadBalancerArn(gateway.loadBalancerArn()));
                elb.deleteTargetGroup(request -> request.targetGroupArn(gateway.targetGroupArn()));
            }
        }
    }

    /** Answers a request of one of the local servers the sign-in tests start with {@code body}. */
    static void writeResponse(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** The headers of each request, one per line in lower case, then its body, so a test sees what a target got. */
    static void echoHeaders(HttpExchange exchange) throws IOException {
        StringBuilder echo = new StringBuilder();
        exchange.getRequestHeaders().forEach((name, values) ->
                echo.append(name.toLowerCase(Locale.ROOT)).append(": ").append(values.get(0)).append('\n'));
        echo.append(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        writeResponse(exchange, 200, echo.toString());
    }

    /** Ends the access token of the session {@code key} names, as time would. */
    static void endAccessToken(ElbV2Authentication authentication, String key) {
        ElbV2AuthSessions sessions = authentication.sessions();
        ElbV2AuthSessions.Session session = sessions.findSession(key);
        ElbV2AuthSessions.Identity identity = session.identity();
        assertNotNull(sessions.renewSession(key, session, new ElbV2AuthSessions.Identity(identity.subject(),
                identity.claimsJson(), identity.issuer(), identity.accessToken(), Instant.EPOCH,
                identity.refreshToken())));
    }

    static Map<String, String> query(String location) {
        Map<String, String> parameters = new HashMap<>();
        for (String pair : URI.create(location).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            parameters.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return parameters;
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static Reply send(int httpsPort, String dns, String path, String... headers) throws Exception {
        return exchange(httpsPort, dns, "GET", path, "", headers);
    }

    static Reply post(int httpsPort, String dns, String path, String body, String... headers) throws Exception {
        return exchange(httpsPort, dns, "POST", path, body, headers);
    }

    /** One HTTP/1.1 request to the AWS-HTTPS port with the load balancer's DNS name as SNI and Host. */
    private static Reply exchange(int httpsPort, String dns, String method, String path, String body,
                                  String... headers) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new TrustEverything()}, null);
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(dns)));
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(10000);
            socket.connect(new InetSocketAddress("127.0.0.1", httpsPort), 2000);
            socket.startHandshake();
            StringBuilder request = new StringBuilder(method + " " + path + " HTTP/1.1\r\nHost: " + dns
                    + "\r\nConnection: close\r\n");
            if (!body.isEmpty()) {
                request.append("Content-Length: ").append(body.length()).append("\r\n");
            }
            for (String header : headers) {
                request.append(header).append("\r\n");
            }
            socket.getOutputStream().write(request.append("\r\n").append(body).toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return Reply.parse(new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    record Reply(int status, Map<String, List<String>> headers, String body) {
        static Reply parse(String raw) {
            String[] parts = raw.split("\r\n\r\n", 2);
            String[] lines = parts[0].split("\r\n");
            Map<String, List<String>> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                String[] pair = lines[i].split(":", 2);
                headers.computeIfAbsent(pair[0].toLowerCase(Locale.ROOT), key -> new ArrayList<>())
                        .add(pair[1].trim());
            }
            return new Reply(Integer.parseInt(lines[0].split(" ", 3)[1]), headers, parts.length > 1 ? parts[1] : "");
        }

        String header(String name) {
            List<String> values = headers.get(name);
            return values == null ? null : values.get(0);
        }

        String setCookie(String name) {
            return headers.getOrDefault("set-cookie", List.of()).stream()
                    .filter(value -> value.startsWith(name + "=")).findFirst().orElse(null);
        }

        String cookie(String name) {
            String value = setCookie(name);
            return value == null ? null : value.substring(name.length() + 1).split(";", 2)[0];
        }
    }

    private static final class TrustEverything implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // The load balancer's certificate is self-signed.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // The load balancer's certificate is self-signed.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
