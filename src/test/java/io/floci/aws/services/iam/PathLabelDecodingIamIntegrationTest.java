package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A path label holding an ARN, or a name with a percent sign, is decoded once, as the service's own route decodes it,
 * and the request is checked on the resource that value names. A label sent encoded twice stays encoded once, so it
 * names a different resource.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class PathLabelDecodingIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String APIS = "arn:aws:appsync:" + REGION + ":" + ACCOUNT + ":apis/";
    private static final String FUNCTIONS = "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anAssociationNamingItsMergedApiByArnIsCheckedOnThatApi() throws Exception {
        String merged = createApi();
        String other = createApi();
        String source = createApi();
        String user = user("appsync");
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user).accessKeyId();
        String path = "/v1/mergedApis/" + encode(APIS + merged) + "/sourceApiAssociations";
        String body = "{\"sourceApiIdentifier\":\"" + source + "\"}";

        policy(user, "appsync", statement("Allow", "appsync:*", APIS + other));
        assertDenied(send("POST", path, "appsync", caller, body), APIS + merged);

        policy(user, "appsync", statement("Allow", "appsync:*", "*")
                + "," + statement("Deny", "appsync:AssociateSourceGraphqlApi", APIS + merged));
        assertDenied(send("POST", path, "appsync", caller, body), APIS + merged);

        policy(user, "appsync", statement("Allow", "appsync:*", APIS + merged));
        assertNotEquals(403, send("POST", path, "appsync", caller, body).statusCode());
    }

    @Test
    void aFunctionNamedByArnInAPathIsCheckedOnTheFunction() throws Exception {
        String function = FUNCTIONS + "path-label-fn";
        String other = FUNCTIONS + "path-label-other";
        String user = user("lambda");
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user).accessKeyId();
        String path = "/2015-03-31/functions/" + encode(function);

        policy(user, "lambda", statement("Allow", "lambda:GetFunction", other));
        assertDenied(send("GET", path, "lambda", caller, null), function);

        policy(user, "lambda", statement("Allow", "lambda:GetFunction", function));
        assertNotEquals(403, send("GET", path, "lambda", caller, null).statusCode());
    }

    @Test
    void aPercentSignInANameIsDecodedOnceAndAnEncodedOneStaysEncoded() throws Exception {
        String named = FUNCTIONS + "a%b";
        String user = user("lambda-percent");
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user).accessKeyId();

        policy(user, "lambda", statement("Allow", "lambda:*", "*")
                + "," + statement("Deny", "lambda:GetFunction", named));
        assertDenied(send("GET", "/2015-03-31/functions/a%25b", "lambda", caller, null), named);
        assertNotEquals(403, send("GET", "/2015-03-31/functions/a%2525b", "lambda", caller, null).statusCode());
    }

    private void assertDenied(HttpResponse<String> response, String resource) {
        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.body().contains("AccessDeniedException"), response.body());
        assertTrue(response.body().contains(resource), response.body());
    }

    /** Sends {@code path} exactly as written: RestAssured would encode the percent signs of an encoded label again. */
    private HttpResponse<String> send(String method, String path, String service, String accessKeyId, String body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(
                        endpoint.getScheme() + "://" + endpoint.getRawAuthority() + path))
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, service));
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private String createApi() {
        String id = given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, "appsync"))
                .body("{\"name\":\"path-label\",\"authenticationType\":\"API_KEY\"}")
                .post("/v1/apis").then().statusCode(200).extract().path("graphqlApi.apiId");
        cleanup.register(() -> given().port(endpoint.getPort())
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, "appsync"))
                .delete("/v1/apis/" + id));
        return id;
    }

    private static String user(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private void policy(String user, String service, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam(), user, service, policyOf(statements));
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
