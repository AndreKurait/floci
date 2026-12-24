package io.floci.aws.config;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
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
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
            overrides.put("quarkus.http.proxy.trusted-proxies", FRONT_DOOR);
            return overrides;
        }
    }

    private enum Caller { ROOT, ROLE_SESSION }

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
            checks.add(() -> check(route, "SendMessage", 400,
                    () -> sqs.sendMessage(request -> request.queueUrl(queue).messageBody("hello"))));
        }
        assertAll(checks);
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
