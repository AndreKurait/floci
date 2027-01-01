package io.floci.aws.config;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RawHttpResponse;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.OriginProtocolPolicy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_DISABLED;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A resource policy that denies what {@code aws:SecureTransport} says came without TLS, behind a front door that ends
 * TLS and tells Floci so in {@code Forwarded}. The header counts when the trusted front door sends it, and it counts
 * the same for the account's root as for a role session.
 */
@QuarkusTest
@TestProfile(SecureTransportThroughAFrontDoorIntegrationTest.Profile.class)
class SecureTransportThroughAFrontDoorIntegrationTest {

    private static final String ACCOUNT = "264190000011";
    private static final String FRONT_DOOR = "127.0.0.2";
    private static final String CLIENT = "127.0.0.3";
    /** Where the requests come from that Floci makes to itself. Trusted too, as where a front door shares its host. */
    private static final String FLOCI = "127.0.0.1";
    private static final String NOT_OVER_TLS = "{\"Bool\":{\"aws:SecureTransport\":\"false\"}}";

    public static class Profile extends SelfSignedTlsProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.port", "0");
            overrides.put("quarkus.http.test-port", "0");
            overrides.put("quarkus.http.test-ssl-port", "0");
            overrides.put("quarkus.http.host", "127.0.0.1");
            overrides.put("floci.services.iam.enforcement-enabled", "true");
            overrides.put("quarkus.http.proxy.proxy-address-forwarding", "true");
            overrides.put("quarkus.http.proxy.allow-forwarded", "true");
            overrides.put("quarkus.http.proxy.allow-x-forwarded", "true");
            overrides.put("quarkus.http.proxy.enable-forwarded-host", "true");
            overrides.put("quarkus.http.proxy.trusted-proxies", FRONT_DOOR + "," + FLOCI);
            return overrides;
        }
    }

    private enum Caller { ROOT, ROLE_SESSION }

    private enum RestCaller { ANONYMOUS, ROOT, ROLE_SESSION }

    /** How a request arrives: over TLS or not, from which address, and the scheme its {@code Forwarded} names. */
    private enum Route {
        HTTP(false, CLIENT, null, false),
        HTTPS(true, CLIENT, null, true),
        HTTP_WITH_THE_CLIENTS_OWN_HEADER(false, CLIENT, "https", false),
        FRONT_DOOR_REACHED_OVER_HTTPS(false, FRONT_DOOR, "https", true),
        FRONT_DOOR_REACHED_OVER_HTTP(false, FRONT_DOOR, "http", false),
        FRONT_DOOR_THAT_DOES_NOT_SAY(false, FRONT_DOOR, null, false);

        private final boolean tls;
        private final String from;
        private final String forwardedProto;
        private final boolean secure;

        Route(boolean tls, String from, String forwardedProto, boolean secure) {
            this.tls = tls;
            this.from = from;
            this.forwardedProto = forwardedProto;
            this.secure = secure;
        }
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int httpPort;

    @ConfigProperty(name = "quarkus.http.test-ssl-port")
    int httpsPort;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** As for a WebSocket handshake. */
    @Test
    void theFrontDoorMayNameAnotherSchemeButOnlyAScheme() throws Exception {
        String page = "/_floci/health";
        String webSocket = "Forwarded: proto=wss";

        assertEquals(200, RawHttpResponse.get(httpPort, page, webSocket).status());
        assertEquals(200, RawHttpResponse.get(httpPort, "wss://localhost" + page, webSocket).status());
        assertEquals(400, RawHttpResponse.get(httpPort, "http://localhost" + page, webSocket).status());
        assertEquals(400, RawHttpResponse.get(httpPort, page, "Forwarded: proto=\"http://x/?\"").status());
    }

    /** With a port or without, and nothing of a path. A client's own header names none. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {"x-forwarded-host|%s", "forwarded|host=\"%s\""})
    void theFrontDoorMayNameAnotherHostButOnlyAHost(String header, String form) throws Exception {
        List<Executable> checks = new ArrayList<>();
        for (String host : List.of("front.example", "front.example:19443", "[::1]", "[::1]:19443")) {
            checks.add(() -> assertEquals(200, healthNaming(FRONT_DOOR, header, form.formatted(host)), host));
        }
        for (String other : List.of("front.example/a", "front.example/a?x=", "front.example/a:19443",
                "front.example?x=", "front.example#a", "front.example\\a", "user@front.example")) {
            checks.add(() -> assertEquals(400, healthNaming(FRONT_DOOR, header, form.formatted(other)), other));
            checks.add(() -> assertEquals(200, healthNaming(CLIENT, header, form.formatted(other)), other));
        }
        assertAll(checks);
    }

    private int healthNaming(String from, String header, String value) throws Exception {
        return PlainHttp2.get(from, httpPort, PlainHttp2.Start.PRIOR_KNOWLEDGE, "http", "localhost:" + httpPort,
                "/_floci/health", Map.of(header, value)).status();
    }

    @ParameterizedTest
    @EnumSource(Caller.class)
    void aBucketPolicyDecidesOnTheTransportTheFrontDoorNames(Caller caller) throws Exception {
        AwsCredentials credentials = credentials(caller);
        String bucket = EnforcementFixtures.uniqueName("front-door");
        S3Client owner = client(S3Client.builder().forcePathStyle(true), credentials(Caller.ROOT), Route.HTTPS);
        owner.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> {
            owner.deleteBucketPolicy(request -> request.bucket(bucket));
            for (String key : List.of("held", "written", "copied")) {
                owner.deleteObject(request -> request.bucket(bucket).key(key));
            }
            owner.deleteBucket(request -> request.bucket(bucket));
        });
        owner.putObject(request -> request.bucket(bucket).key("held"), RequestBody.fromString("held"));
        owner.putBucketPolicy(request -> request.bucket(bucket).policy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:*",
                "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"],
                "Condition":{"Bool":{"aws:SecureTransport":"false"}}}]}""".formatted(bucket, bucket)));

        List<Executable> checks = new ArrayList<>();
        for (Route route : Route.values()) {
            S3Client s3 = client(S3Client.builder().forcePathStyle(true), credentials, route);
            checks.add(() -> check(route, "GetObject", 403,
                    () -> s3.getObjectAsBytes(request -> request.bucket(bucket).key("held"))));
            checks.add(() -> check(route, "ListObjectsV2", 403,
                    () -> s3.listObjectsV2(request -> request.bucket(bucket))));
            checks.add(() -> check(route, "PutObject", 403,
                    () -> s3.putObject(request -> request.bucket(bucket).key("written"),
                            RequestBody.fromString("written"))));
            checks.add(() -> check(route, "CopyObject", 403,
                    () -> s3.copyObject(request -> request.copySource(bucket + "/held")
                            .bucket(bucket).key("copied"))));
        }
        assertAll(checks);
    }

    @ParameterizedTest
    @EnumSource(Caller.class)
    void aQueuePolicyDecidesOnTheTransportTheFrontDoorNames(Caller caller) throws Exception {
        AwsCredentials credentials = credentials(caller);
        SqsClient owner = client(SqsClient.builder(), credentials(Caller.ROOT), Route.HTTPS);
        String queue = owner.createQueue(request -> request.queueName(EnforcementFixtures.uniqueName("front-door")))
                .queueUrl();
        cleanup.register(() -> owner.deleteQueue(request -> request.queueUrl(queue)));
        owner.setQueueAttributes(request -> request.queueUrl(queue).attributes(Map.of(QueueAttributeName.POLICY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"sqs:SendMessage",
                "Resource":"%s","Condition":{"Bool":{"aws:SecureTransport":"false"}}}]}"""
                .formatted(EnforcementFixtures.queueArn("us-east-1", queue)))));

        List<Executable> checks = new ArrayList<>();
        for (Route route : Route.values()) {
            SqsClient sqs = client(SqsClient.builder(), credentials, route);
            checks.add(() -> check(route, "SendMessage", 403,
                    () -> sqs.sendMessage(request -> request.queueUrl(queue).messageBody("hello"))));
        }
        assertAll(checks);
    }

    /** Signed or not, a call to a REST API meets its resource policy with the transport a bucket policy would see. */
    @ParameterizedTest
    @EnumSource(RestCaller.class)
    void aRestApisResourcePolicyDecidesOnTheTransportTheFrontDoorNames(RestCaller caller) throws Exception {
        String path = "/execute-api/" + restApi(caller != RestCaller.ANONYMOUS, NOT_OVER_TLS) + "/prod/";
        AwsCredentials credentials = switch (caller) {
            case ANONYMOUS -> null;
            case ROOT -> AwsBasicCredentials.create("test", "test");
            case ROLE_SESSION -> credentials(Caller.ROLE_SESSION);
        };

        List<Executable> checks = new ArrayList<>();
        for (Route route : Route.values()) {
            // The error type tells the policy's refusal from that of a signature that doesn't match.
            String expected = route.secure ? "200" : "403 AccessDeniedException";
            checks.add(() -> assertEquals(expected, invoke(route, path, credentials), "Invoke by " + route));
            for (String scheme : route.tls ? List.<String>of() : List.of("http", "https")) {
                checks.add(() -> assertEquals(expected, invokeOverHttp2(route, scheme, path, credentials),
                        "Invoke by " + route + " over HTTP/2 naming " + scheme));
            }
        }
        assertAll(checks);
    }

    /** A distribution's request to an API here comes from Floci without TLS, whatever its viewer says of a proxy. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            NOT_OVER_TLS + "|200|403",
            "{\"NotIpAddress\":{\"aws:SourceIp\":\"192.0.2.10/32\"}}|200|403",
            "{\"NotIpAddress\":{\"aws:SourceIp\":\"" + FLOCI + "/32\"}}|403|200"})
    void aRestApisResourcePolicySeesADistributionsRequestComeFromFloci(String refused, int throughTheFrontDoor,
                                                                       int throughTheDistribution) throws Exception {
        String api = restApi(false, refused);
        CloudFrontClient cloudFront = client(CloudFrontClient.builder(), credentials(Caller.ROOT), Route.HTTPS);
        String distribution = cloudFront.createDistribution(request -> request.distributionConfig(config -> config
                .callerReference(api).comment("").enabled(true)
                .origins(origins -> origins.quantity(1).items(origin -> origin.id("api")
                        .domainName(api + ".execute-api.us-east-1.amazonaws.com").originPath("/prod")
                        .customOriginConfig(custom -> custom.httpPort(80).httpsPort(443)
                                .originProtocolPolicy(OriginProtocolPolicy.HTTPS_ONLY))))
                .defaultCacheBehavior(behavior -> behavior.targetOriginId("api").viewerProtocolPolicy("allow-all")
                        .cachePolicyId(CACHING_DISABLED).originRequestPolicyId(ALL_VIEWER_EXCEPT_HOST_HEADER))))
                .distribution().domainName();
        Map<String, String> forwarded = Map.of("forwarded", "for=192.0.2.10;proto=https");

        assertEquals(throughTheFrontDoor, PlainHttp2.get(FRONT_DOOR, httpPort, PlainHttp2.Start.PRIOR_KNOWLEDGE,
                "http", "localhost:" + httpPort, "/execute-api/" + api + "/prod/", forwarded).status());
        assertEquals(throughTheDistribution, PlainHttp2.get(CLIENT, httpPort, PlainHttp2.Start.PRIOR_KNOWLEDGE,
                "http", distribution, "/", forwarded).status());
    }

    /** A deployed API of one method, whose policy lets everyone call it but for what the condition names. */
    private String restApi(boolean signed, String refused) throws Exception {
        ApiGatewayClient api = client(ApiGatewayClient.builder(), credentials(Caller.ROOT), Route.HTTPS);
        String id = api.createRestApi(request -> request.name(EnforcementFixtures.uniqueName("front-door")).policy("""
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Principal":"*","Action":"execute-api:Invoke","Resource":"execute-api:/*"},
                {"Effect":"Deny","Principal":"*","Action":"execute-api:Invoke","Resource":"execute-api:/*",
                "Condition":%s}]}""".formatted(refused))).id();
        cleanup.register(() -> api.deleteRestApi(request -> request.restApiId(id)));
        String root = api.getResources(request -> request.restApiId(id)).items().getFirst().id();
        api.putMethod(request -> request.restApiId(id).resourceId(root).httpMethod("GET")
                .authorizationType(signed ? "AWS_IAM" : "NONE"));
        api.putIntegration(request -> request.restApiId(id).resourceId(root).httpMethod("GET").type("MOCK")
                .requestTemplates(Map.of("application/json", "{\"statusCode\":200}")));
        api.putMethodResponse(request -> request.restApiId(id).resourceId(root).httpMethod("GET").statusCode("200"));
        api.putIntegrationResponse(request -> request.restApiId(id).resourceId(root).httpMethod("GET")
                .statusCode("200"));
        api.createDeployment(request -> request.restApiId(id).stageName("prod"));
        return id;
    }

    private String invoke(Route route, String path, AwsCredentials credentials) throws Exception {
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, trustManagers(), null);
        String host = "localhost:" + (route.tls ? httpsPort : httpPort);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create((route.tls ? "https://" : "http://") + host
                + path));
        invokeHeaders(route, path, host, credentials).forEach(request::header);
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(tls)
                .localAddress(InetAddress.getByName(route.from)).build()) {
            HttpResponse<Void> answer = client.send(request.build(), HttpResponse.BodyHandlers.discarding());
            return outcome(answer.statusCode(), answer.headers().firstValue("x-amzn-ErrorType").orElse(null));
        }
    }

    private String invokeOverHttp2(Route route, String scheme, String path, AwsCredentials credentials)
            throws Exception {
        String host = "localhost:" + httpPort;
        Map<String, String> headers = new HashMap<>();
        invokeHeaders(route, path, host, credentials)
                .forEach((name, value) -> headers.put(name.toLowerCase(Locale.ROOT), value));
        PlainHttp2.Answer answer = PlainHttp2.get(route.from, httpPort, PlainHttp2.Start.PRIOR_KNOWLEDGE, scheme, host,
                path, headers);
        return outcome(answer.status(), answer.headers().get("x-amzn-ErrorType"));
    }

    private static String outcome(int status, String errorType) {
        return errorType == null ? String.valueOf(status) : status + " " + errorType;
    }

    /** The signature, when there are credentials, and what the route's front door adds. */
    private static Map<String, String> invokeHeaders(Route route, String path, String host,
                                                     AwsCredentials credentials) throws Exception {
        Map<String, String> headers = new HashMap<>();
        if (credentials != null) {
            headers.putAll(ExecuteApiRequestSigner.signedHeaders("GET", path, Map.of(), host, new byte[0],
                    credentials.accessKeyId(), credentials.secretAccessKey(), "us-east-1", Instant.now()));
            headers.keySet().removeIf("host"::equalsIgnoreCase);
            if (credentials instanceof AwsSessionCredentials session) {
                headers.put("X-Amz-Security-Token", session.sessionToken());
            }
        }
        if (route.forwardedProto != null) {
            // With the host too: a scheme alone takes the port off the Host header, which the caller signed with it.
            headers.put("Forwarded", "for=192.0.2.10;proto=" + route.forwardedProto + ";host=\"" + host + "\"");
        }
        return headers;
    }

    private static void check(Route route, String operation, int refusal, Executable request) {
        String message = operation + " by " + route;
        if (route.secure) {
            assertDoesNotThrow(request, message);
            return;
        }
        AwsServiceException refused = assertThrows(AwsServiceException.class, request, message);
        assertEquals(refusal, refused.statusCode(), message);
        assertEquals(refusal == 403 ? "AccessDenied" : "AccessDeniedException", refused.awsErrorDetails().errorCode(),
                message);
    }

    /** The account's root, or a session of a role whose policy allows everything the tests call. */
    private AwsCredentials credentials(Caller caller) {
        if (caller == Caller.ROOT) {
            return AwsBasicCredentials.create(ACCOUNT, "test");
        }
        String role = EnforcementFixtures.createRole(cleanup, httpPort, ACCOUNT, "/",
                EnforcementFixtures.uniqueName("front-door"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "*", "*")));
        SignedSession session = EnforcementFixtures.assumeRoleForSigning(httpPort, role, "front-door");
        return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(), session.sessionToken());
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends AutoCloseable> C client(
            B builder, AwsCredentials credentials, Route route) throws Exception {
        TrustManager[] trust = trustManagers();
        C client = builder.region(Region.US_EAST_1)
                .endpointOverride(URI.create(route.tls ? "https://localhost:" + httpsPort
                        : "http://localhost:" + httpPort))
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .httpClientBuilder(ApacheHttpClient.builder().localAddress(InetAddress.getByName(route.from))
                        .tlsTrustManagersProvider(() -> trust))
                .overrideConfiguration(configuration -> {
                    if (route.forwardedProto != null) {
                        configuration.putHeader("Forwarded", "for=192.0.2.10;proto=" + route.forwardedProto);
                    }
                })
                .build();
        cleanup.register(() -> assertDoesNotThrow(client::close));
        return client;
    }

    private static TrustManager[] trustManagers() throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("floci",
                FlociCertificateAuthority.loadOrCreate(Path.of(SelfSignedTlsProfile.TLS_DIR)).certificate());
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trust);
        return managers.getTrustManagers();
    }
}
