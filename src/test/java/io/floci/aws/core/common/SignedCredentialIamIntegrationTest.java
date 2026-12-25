package io.floci.aws.core.common;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The caller IAM decides a request for is the one whose signature is verified: a header naming a second credential
 * is refused, outside S3 as in S3, with the policies of neither read.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SignedCredentialIamIntegrationTest {

    private static final byte[] LIST_QUEUES = "{}".getBytes(StandardCharsets.UTF_8);
    private static final String TARGET = "AmazonSQS.ListQueues";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["sqs:ListQueues","s3:ListAllMyBuckets"],"Resource":"*"}]}
            """;

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aSecondCredentialIsNotTheCallerOfAnSqsRequest() throws Exception {
        try (SignedIamUsers.User allowed = SignedIamUsers.createUser(endpoint, "one-credential-", "list", POLICY);
             SignedIamUsers.User other = SignedIamUsers.createUser(endpoint, "one-credential-")) {
            assertEquals(200, listQueues(sqsHeaders(allowed)).statusCode());
            HttpResponse<String> own = listQueues(sqsHeaders(other));
            assertEquals(403, own.statusCode(), own.body());
            assertTrue(own.body().contains("AccessDenied"), own.body());

            HttpResponse<String> two = listQueues(alsoNaming(allowed, "sqs", sqsHeaders(other)));
            assertEquals(400, two.statusCode(), two.body());
            assertTrue(two.body().contains("IncompleteSignatureException"), two.body());
        }
    }

    @Test
    void aSecondCredentialIsNotTheCallerOfAnS3Request() throws Exception {
        try (SignedIamUsers.User allowed = SignedIamUsers.createUser(endpoint, "one-credential-", "list", POLICY);
             SignedIamUsers.User other = SignedIamUsers.createUser(endpoint, "one-credential-")) {
            assertEquals(200, listBuckets(s3Headers(allowed)).statusCode());
            HttpResponse<String> own = listBuckets(s3Headers(other));
            assertEquals(403, own.statusCode(), own.body());
            assertTrue(own.body().contains("<Code>AccessDenied</Code>"), own.body());

            HttpResponse<String> two = listBuckets(alsoNaming(allowed, "s3", s3Headers(other)));
            assertEquals(400, two.statusCode(), two.body());
            assertTrue(two.body().contains("<Code>AuthorizationHeaderMalformed</Code>"), two.body());
        }
    }

    private Map<String, String> sqsHeaders(SignedIamUsers.User user) throws Exception {
        return user.signer("sqs").headersFor("POST", endpoint, Map.of("x-amz-target", TARGET), LIST_QUEUES);
    }

    private Map<String, String> s3Headers(SignedIamUsers.User user) throws Exception {
        return S3RequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey())
                .headersFor("GET", endpoint, new byte[0]);
    }

    /** {@code headers} with a parameter before the signed ones that names {@code user}'s credential. */
    private static Map<String, String> alsoNaming(SignedIamUsers.User user, String service,
                                                  Map<String, String> headers) {
        String scheme = AccountResolver.SIGV4_SCHEME + " ";
        String authorization = headers.get("Authorization");
        assertTrue(authorization.startsWith(scheme), authorization);
        Map<String, String> changed = new LinkedHashMap<>(headers);
        changed.put("Authorization", scheme + "OtherCredential=" + user.accessKeyId() + "/"
                + headers.get("X-Amz-Date").substring(0, 8) + "/us-east-1/" + service + "/aws4_request, "
                + authorization.substring(scheme.length()));
        return changed;
    }

    private HttpResponse<String> listQueues(Map<String, String> headers) throws Exception {
        return send(HttpRequest.newBuilder(endpoint).header("Content-Type", "application/x-amz-json-1.0")
                .header("X-Amz-Target", TARGET).POST(HttpRequest.BodyPublishers.ofByteArray(LIST_QUEUES)), headers);
    }

    private HttpResponse<String> listBuckets(Map<String, String> headers) throws Exception {
        return send(HttpRequest.newBuilder(endpoint).GET(), headers);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request, Map<String, String> headers)
            throws Exception {
        headers.forEach(request::setHeader);
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            return client.send(request.timeout(Duration.ofSeconds(15)).version(HttpClient.Version.HTTP_1_1).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
