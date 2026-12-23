package io.floci.aws.services.iam;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.assumeRole;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createRole;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An HTTP/2 request names its own scheme, whatever its connection is. A policy's {@code aws:SecureTransport} goes by
 * the connection.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class SecureTransportOverPlainHttp2IntegrationTest {

    private static final String ACCOUNT = "264190000021";

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({"PRIOR_KNOWLEDGE,http", "PRIOR_KNOWLEDGE,https", "AFTER_UPGRADE,http", "AFTER_UPGRADE,https",
            "UPGRADE_REQUEST,http"})
    void aBucketPolicyRefusesAPlainConnectionWhateverSchemeTheRequestNames(PlainHttp2.Start start, String scheme)
            throws Exception {
        int port = baseUri.getPort();
        String role = createRole(cleanup, port, ACCOUNT, "/", uniqueName("plain-http2"),
                policyOf(statement("Allow", "*", "*")));
        Session session = assumeRole(port, ACCOUNT, role);
        Map<String, String> signed = Map.of("authorization", auth(session.accessKeyId(), "s3"),
                "x-amz-security-token", session.sessionToken());
        String bucket = "plain-http2-" + UUID.randomUUID();
        String object = "/" + bucket + "/object";
        s3().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> {
            s3().queryParam("policy", "").delete("/" + bucket).then().statusCode(204);
            s3().delete(object).then().statusCode(204);
            s3().delete("/" + bucket).then().statusCode(204);
        });
        s3().body("held").put(object).then().statusCode(200);
        assertEquals(200, PlainHttp2.get(port, start, scheme, object, signed).status());

        s3().queryParam("policy", "").contentType("application/json").body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                "Resource":"arn:aws:s3:::%s/*","Condition":{"Bool":{"aws:SecureTransport":"false"}}}]}"""
                .formatted(bucket)).put("/" + bucket).then().statusCode(lessThan(300));

        assertEquals(403, PlainHttp2.get(port, start, scheme, object, signed).status());
    }

    @ParameterizedTest
    @CsvSource({"PRIOR_KNOWLEDGE,http", "PRIOR_KNOWLEDGE,https", "AFTER_UPGRADE,https"})
    void aRestApisResourcePolicyRefusesAPlainConnectionWhateverSchemeTheRequestNames(PlainHttp2.Start start,
                                                                                     String scheme) throws Exception {
        ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, "test", Region.US_EAST_1,
                ApacheHttpClient.builder(), baseUri);
        cleanup.register(api::close);
        String id = api.createRestApi(request -> request.name(uniqueName("plain-http2"))
                .policy(restPolicy("true"))).id();
        cleanup.register(() -> api.deleteRestApi(request -> request.restApiId(id)));
        String root = api.getResources(request -> request.restApiId(id)).items().getFirst().id();
        api.putMethod(request -> request.restApiId(id).resourceId(root).httpMethod("GET").authorizationType("NONE"));
        api.putIntegration(request -> request.restApiId(id).resourceId(root).httpMethod("GET").type("MOCK")
                .requestTemplates(Map.of("application/json", "{\"statusCode\":200}")));
        api.putMethodResponse(request -> request.restApiId(id).resourceId(root).httpMethod("GET").statusCode("200"));
        api.putIntegrationResponse(request -> request.restApiId(id).resourceId(root).httpMethod("GET")
                .statusCode("200"));
        api.createDeployment(request -> request.restApiId(id).stageName("prod"));
        String path = "/execute-api/" + id + "/prod/";

        assertEquals(403, PlainHttp2.get(baseUri.getPort(), start, scheme, path, Map.of()).status());

        api.updateRestApi(request -> request.restApiId(id).patchOperations(patch -> patch.op("replace").path("/policy")
                .value(restPolicy("false"))));
        api.createDeployment(request -> request.restApiId(id).stageName("prod"));

        assertEquals(200, PlainHttp2.get(baseUri.getPort(), start, scheme, path, Map.of()).status());
    }

    /** Lets everyone call the API over TLS alone, or without it alone, as {@code secure} says. */
    private static String restPolicy(String secure) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"execute-api:Invoke",
                "Resource":"execute-api:/*","Condition":{"Bool":{"aws:SecureTransport":"%s"}}}]}"""
                .formatted(secure);
    }

    @ParameterizedTest
    @CsvSource({"PRIOR_KNOWLEDGE,http", "PRIOR_KNOWLEDGE,https", "AFTER_UPGRADE,https"})
    void anHttpApiTellsItsBackendTheConnectionsScheme(PlainHttp2.Start start, String scheme) throws Exception {
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cleanup.register(() -> backend.stop(0));
        backend.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("X-Seen", String.valueOf(
                    exchange.getRequestHeaders().getFirst("Forwarded")));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        ApiGatewayV2Client api = AwsTestClients.create(ApiGatewayV2Client.builder(), ACCOUNT, Region.US_EAST_1,
                baseUri);
        cleanup.register(api::close);
        String id = api.createApi(request -> request.name(uniqueName("plain-http2")).protocolType("HTTP")
                .target("http://127.0.0.1:" + backend.getAddress().getPort() + "/")).apiId();
        cleanup.register(() -> api.deleteApi(request -> request.apiId(id)));

        PlainHttp2.Answer answer = PlainHttp2.get(baseUri.getPort(), start, scheme,
                "/execute-api/" + id + "/$default/", Map.of());

        assertEquals(200, answer.status());
        assertTrue(answer.headers().get("x-seen").endsWith(";proto=http"), answer.headers().get("x-seen"));
    }

    private RequestSpecification s3() {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"));
    }
}
