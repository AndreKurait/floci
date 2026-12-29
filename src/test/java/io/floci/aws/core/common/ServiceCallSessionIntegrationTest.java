package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request counts as a service's own call, sent over TLS, only with the token of a session Floci marked as opened
 * for one. The role here may list tables over TLS alone, and every request arrives over plain HTTP, its signature
 * unchecked.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ServiceCallSessionIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Inject
    IamService iam;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String role;

    @BeforeEach
    void createRole() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "service-call-" + UUID.randomUUID().toString().substring(0, 8), """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"dynamodb:ListTables","Resource":"*",
                           "Condition":{"Bool":{"aws:SecureTransport":"true"}}},
                          {"Effect":"Allow","Action":"s3:DeleteObject","Resource":"*"}]}""");
    }

    @Test
    void onlyTheTokenOfAMarkedSessionTellsAServicesOwnCall() {
        EnforcementFixtures.Session marked = session();
        EnforcementFixtures.Session other = session();
        iam.registerServiceCallSession(marked.accessKeyId(), ACCOUNT);

        assertEquals(200, listTables(marked.accessKeyId(), marked.sessionToken()));
        assertEquals(400, listTables(marked.accessKeyId(), null));
        assertEquals(400, listTables(marked.accessKeyId(), other.sessionToken()));
        assertEquals(400, listTables(other.accessKeyId(), other.sessionToken()));
        assertEquals(400, listTables(other.accessKeyId(), marked.sessionToken()));
    }

    @Test
    void aSessionThatEndedIsNoServicesCallAnyMore() {
        EnforcementFixtures.Session marked = session();
        iam.registerServiceCallSession(marked.accessKeyId(), ACCOUNT);
        assertEquals(true, iam.isServiceCallSession(marked.accessKeyId(), marked.sessionToken()));

        iam.unregisterSession(ACCOUNT, marked.accessKeyId());

        assertEquals(false, iam.isServiceCallSession(marked.accessKeyId(), marked.sessionToken()));
    }

    /** The mark of a request whose headers are handed on is for that request alone, and for no other service. */
    @Test
    void aServicesOneRequestUsesItsMarkUp() {
        EnforcementFixtures.Session marked = session();
        EnforcementFixtures.Session other = session();
        iam.registerServiceRequestSession(marked.accessKeyId());

        assertEquals(400, listTables(marked.accessKeyId(), marked.sessionToken()));
        assertFalse(iam.takeServiceRequest(marked.accessKeyId(), null));
        assertFalse(iam.takeServiceRequest(marked.accessKeyId(), other.sessionToken()));
        assertFalse(iam.takeServiceRequest(other.accessKeyId(), other.sessionToken()));

        assertTrue(iam.takeServiceRequest(marked.accessKeyId(), marked.sessionToken()));
        assertFalse(iam.takeServiceRequest(marked.accessKeyId(), marked.sessionToken()));
    }

    // Catches: a service's call to S3 for a bucket named like the path of another API answered by that API, which is
    // given the headers with the token of the call.
    @ParameterizedTest
    @ValueSource(strings = {"/execute-api/api/stage/item", "/restapis/api/stage/_user_request_/item", "/restapis/api"})
    void aServicesOwnCallToS3StaysWithS3(String path) {
        EnforcementFixtures.Session marked = session();
        EnforcementFixtures.Session other = session();
        iam.registerServiceCallSession(marked.accessKeyId(), ACCOUNT);

        delete(marked, "s3", path).then().statusCode(400)
                .body("Error.Code", equalTo("InvalidBucketName"));
        assertNotEquals(400, delete(other, "s3", path).statusCode());
        assertNotEquals(400, delete(marked, "apigateway", path).statusCode());
    }

    // Catches: a bucket refused for its name alone, though S3 answers for it.
    @ParameterizedTest
    @ValueSource(strings = {"/service-call-bucket/item", "/webhooks/item", "/artifacts/item"})
    void aServicesOwnCallToS3ReachesABucketOfAnyOtherName(String path) {
        EnforcementFixtures.Session marked = session();
        iam.registerServiceCallSession(marked.accessKeyId(), ACCOUNT);

        delete(marked, "s3", path).then().statusCode(404).body("Error.Code", equalTo("NoSuchBucket"));
    }

    private Response delete(EnforcementFixtures.Session session, String service, String path) {
        return given().port(baseUri.getPort())
                .header("Authorization", EnforcementFixtures.auth(session.accessKeyId(), service))
                .header("X-Amz-Security-Token", session.sessionToken()).delete(path);
    }

    private EnforcementFixtures.Session session() {
        return EnforcementFixtures.assumeRole(baseUri.getPort(), ACCOUNT, role);
    }

    private int listTables(String accessKeyId, String sessionToken) {
        RequestSpecification request = given().port(baseUri.getPort())
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, "dynamodb"))
                .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
                .contentType("application/x-amz-json-1.0").body("{}");
        if (sessionToken != null) {
            request.header("X-Amz-Security-Token", sessionToken);
        }
        return request.post("/").statusCode();
    }
}
