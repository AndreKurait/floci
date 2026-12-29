package io.floci.aws.config;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sts.StsClient;

import javax.net.ssl.TrustManagerFactory;
import java.net.URI;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.allowIf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamSecureTransportIntegrationTest.Profile.class)
class IamSecureTransportIntegrationTest {
    public static class Profile extends SelfSignedTlsProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> configuration = new HashMap<>(super.getConfigOverrides());
            configuration.put("floci.port", "0");
            configuration.put("quarkus.http.test-port", "0");
            configuration.put("quarkus.http.test-ssl-port", "0");
            configuration.put("floci.services.iam.enforcement-enabled", "true");
            configuration.put("floci.auth.validate-signatures", "true");
            configuration.put("floci.services.s3.enforce-auth", "true");
            return configuration;
        }
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int httpPort;

    @ConfigProperty(name = "quarkus.http.test-ssl-port")
    int httpsPort;

    private final AwsCredentials root = AwsBasicCredentials.create("test", "test");
    private final String user = "secure-transport-" + UUID.randomUUID().toString().substring(0, 8);
    private IamClient iam;
    private SdkHttpClient transport;
    private AwsCredentials caller;

    @BeforeEach
    void createCaller() throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("floci",
                FlociCertificateAuthority.loadOrCreate(Path.of(SelfSignedTlsProfile.TLS_DIR)).certificate());
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trust);
        transport = UrlConnectionHttpClient.builder().tlsTrustManagersProvider(managers::getTrustManagers).build();
        iam = client(IamClient.builder(), root, false);
        iam.createUser(request -> request.userName(user));
        AccessKey key = iam.createAccessKey(request -> request.userName(user)).accessKey();
        caller = AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey());
    }

    @AfterEach
    void closeTransport() {
        transport.close();
    }

    @Test
    void bucketPolicyRequiresSigningAndTlsInsteadOfForwardedHeaders() {
        policy(allow("\"s3:*\"", "*"));
        String bucket = bucket("bucket");
        S3Client https = s3(caller, true);
        s3(root, true).putBucketPolicy(request -> request.bucket(bucket).policy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                "Action":"s3:*","Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"],
                "Condition":{"Bool":{"aws:SecureTransport":false}}},
                {"Effect":"Deny","Principal":"*","Action":"s3:*",
                "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"],
                "Condition":{"StringNotEquals":{"s3:signatureversion":"AWS4-HMAC-SHA256"}}}]}
                """.formatted(bucket, bucket, bucket, bucket)));
        https.putObject(request -> request.bucket(bucket).key("tls").overrideConfiguration(forwardedAs("http")),
                RequestBody.fromString("tls-data"));
        assertEquals("tls-data", read(https, bucket, "tls"));
        assertEquals(403, assertThrows(S3Exception.class, () -> s3(caller, false).putObject(
                request -> request.bucket(bucket).key("plain").overrideConfiguration(forwardedAs("https")),
                RequestBody.fromString("must-be-refused"))).statusCode());
    }

    @Test
    void ecrIdentityAllowReceivesSecureTransport() {
        policy(allowIf("{\"Bool\":{\"aws:SecureTransport\":true}}", "\"ecr:DescribeRepositories\""));
        assertTrue(client(EcrClient.builder(), caller, true).describeRepositories().repositories().isEmpty());
        assertAwsError("AccessDeniedException", 400, () -> client(EcrClient.builder(), caller, false)
                .describeRepositories(request -> request.overrideConfiguration(forwardedAs("https"))));
    }

    @Test
    void perObjectAuthorizationReceivesSigningAndTheActualTransport() {
        policy(allowIf("{\"Bool\":{\"aws:SecureTransport\":true},"
                + "\"StringEquals\":{\"s3:signatureversion\":\"AWS4-HMAC-SHA256\"}}", "\"s3:*\""));
        String bucket = bucket("bulk");
        S3Client owner = s3(root, true);
        owner.putObject(request -> request.bucket(bucket).key("tls"), RequestBody.fromString("first"));
        owner.putObject(request -> request.bucket(bucket).key("plain"), RequestBody.fromString("second"));
        DeleteObjectsResponse removed = s3(caller, true).deleteObjects(request -> request.bucket(bucket)
                .delete(objects -> objects.objects(object -> object.key("tls"))));
        assertTrue(removed.errors().isEmpty());
        assertEquals("tls", removed.deleted().getFirst().key());
        DeleteObjectsResponse denied = s3(caller, false).deleteObjects(request -> request.bucket(bucket)
                .delete(objects -> objects.objects(object -> object.key("plain"))));
        assertEquals("AccessDenied", denied.errors().getFirst().code());
        assertEquals("second", read(owner, bucket, "plain"));
    }

    @Test
    void copySourceBucketPolicyUsesTheActualTransport() {
        policy(allow("\"s3:*\"", "*"));
        String source = bucket("source");
        String destination = bucket("destination");
        S3Client owner = s3(root, true);
        owner.putObject(request -> request.bucket(source).key("value"), RequestBody.fromString("source-data"));
        owner.putBucketPolicy(request -> request.bucket(source).policy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                "Condition":{"Bool":{"aws:SecureTransport":false}}}]}
                """.formatted(source)));
        s3(caller, true).copyObject(request -> request.copySource(source + "/value").bucket(destination).key("tls"));
        assertEquals("source-data", read(owner, destination, "tls"));
        assertEquals(403, assertThrows(S3Exception.class, () -> s3(caller, false).copyObject(
                request -> request.copySource(source + "/value").bucket(destination).key("plain")
                        .overrideConfiguration(forwardedAs("https")))).statusCode());
    }

    // Catches: a trust policy that requires TLS refusing a request sent over it, or allowing one that was not.
    @Test
    void aTrustPolicyReadsTheActualTransport() {
        policy(allow("\"sts:AssumeRole\"", "*"));
        String arn = iam.createRole(request -> request.roleName(user + "-role").assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"AWS":"arn:aws:iam::000000000000:root"},
                "Condition":{"Bool":{"aws:SecureTransport":true}}},
                {"Effect":"Deny","Principal":{"AWS":"*"},"Action":"sts:AssumeRole",
                "Condition":{"Bool":{"aws:SecureTransport":false}}}]}
                """)).role().arn();
        for (AwsCredentials credentials : List.of(root, caller)) {
            assertNotNull(client(StsClient.builder(), credentials, true).assumeRole(request -> request.roleArn(arn)
                    .roleSessionName("tls").overrideConfiguration(forwardedAs("http"))).credentials());
            assertAwsError("AccessDenied", 403, () -> client(StsClient.builder(), credentials, false).assumeRole(
                    request -> request.roleArn(arn).roleSessionName("plain")
                            .overrideConfiguration(forwardedAs("https"))));
        }
    }

    private void policy(String document) {
        iam.putUserPolicy(request -> request.userName(user).policyName("transport").policyDocument(document));
    }

    private String bucket(String purpose) {
        String name = user + "-" + purpose;
        s3(root, true).createBucket(request -> request.bucket(name));
        return name;
    }

    private static String read(S3Client by, String bucket, String key) {
        return by.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String();
    }

    /** The scheme a caller claims in a header, which says nothing about the transport. */
    private static AwsRequestOverrideConfiguration forwardedAs(String scheme) {
        return AwsRequestOverrideConfiguration.builder().putHeader("X-Forwarded-Proto", scheme).build();
    }

    private S3Client s3(AwsCredentials credentials, boolean secure) {
        return client(S3Client.builder().forcePathStyle(true), credentials, secure);
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            B builder, AwsCredentials credentials, boolean secure) {
        return builder.region(Region.US_EAST_1).credentialsProvider(StaticCredentialsProvider.create(credentials))
                .endpointOverride(URI.create(secure ? "https://localhost:" + httpsPort : "http://localhost:"
                + httpPort))
                .httpClient(transport).build();
    }
}
