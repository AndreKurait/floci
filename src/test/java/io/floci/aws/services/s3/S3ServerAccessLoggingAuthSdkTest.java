package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.services.s3.S3AccessLogFixture.LogRow;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Actual signed/error responses under the existing S3 authentication and policy enforcement profile. */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
@Timeout(90)
class S3ServerAccessLoggingAuthSdkTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    S3AccessLogs accessLogs;

    private S3Client s3;
    private S3AccessLogFixture logs;

    @BeforeEach
    void logTheSource() {
        s3 = client("test");
        logs = S3AccessLogFixture.create(s3, ACCOUNT, accessLogs);
        logs.put("object");
        logs.enable();
    }

    @AfterEach
    void deleteBuckets() {
        logs.deleteBuckets();
        s3.close();
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 404})
    void authenticatedErrorsRetainTheVerifiedRequesterAndSignatureFields(int status) {
        if (status == 403) {
            s3.putBucketPolicy(b -> b.bucket(logs.source()).policy("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                     "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/object"}]}
                    """.formatted(logs.source())));
        }
        String code = status == 404 ? "NoSuchKey" : "AccessDenied";
        LogRow row = refused(s3, status == 404 ? "missing" : "object", status, code);
        assertEquals(AwsCanonicalUserId.forAccount(ACCOUNT), row.field(5));
        assertEquals("SigV4", row.field(20));
        assertEquals("AuthHeader", row.field(22));
    }

    @ParameterizedTest
    @ValueSource(strings = {"forged", "anonymous"})
    void authenticationFailuresAndAnonymousRequestsDoNotClaimARequester(String kind) {
        boolean forged = "forged".equals(kind);
        try (S3Client client = forged ? client("incorrect-secret") : S3Client.builder().endpointOverride(endpoint)
                .region(Region.US_EAST_1).forcePathStyle(true).httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(AnonymousCredentialsProvider.create()).build()) {
            LogRow row = refused(client, "object", 403, forged ? "SignatureDoesNotMatch" : "AccessDenied");
            assertEquals("-", row.field(5));
            assertEquals("-", row.field(20));
            assertEquals("-", row.field(22));
            assertEquals("payload", s3.getObjectAsBytes(b -> b.bucket(logs.source()).key("object")).asUtf8String());
        }
    }

    /** The record of a GetObject that {@code client} is refused. */
    private LogRow refused(S3Client client, String key, int status, String code) {
        AwsServiceException failure = AwsSdkErrors.assertAwsError(code, status,
                () -> client.getObjectAsBytes(b -> b.bucket(logs.source()).key(key)));
        LogRow row = logs.awaitRow(failure.awsErrorDetails().sdkHttpResponse()
                .firstMatchingHeader("x-amz-request-id").orElseThrow());
        assertEquals(Integer.toString(status), row.field(10));
        assertEquals(code, row.field(11));
        return row;
    }

    private S3Client client(String secret) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", secret, Region.US_EAST_1, endpoint);
    }
}
