package io.floci.aws.services.apigateway;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.RawHttpResponse;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An API's route and its HTTP integration read one path. Each API here has an open route and one that wants a
 * signature in front of the same backend, and is called in all three forms: Floci's own, the API's host name and a
 * custom domain.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiGatewayPathReadingIntegrationTest {

    private static final String STAGE = "prod";
    private static final List<String> FORMS = List.of("own", "host", "domain");

    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final Map<String, String> apis = new TreeMap<>();
    private HttpServer backend;

    /** Once, but not before all: Quarkus names RestAssured its port before each test. */
    @BeforeEach
    void createApis() throws IOException {
        asked.clear();
        if (!apis.isEmpty()) {
            return;
        }
        RestAssuredJsonUtils.configureAwsContentTypes();
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().getRawPath());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        String origin = "http://127.0.0.1:" + backend.getAddress().getPort();
        apis.put("REST", restApi(origin));
        apis.put("HTTP", httpApi(origin, null));
        apis.put("private", httpApi(cloudMapService(), vpcLink()));
        apis.forEach((kind, api) -> mapDomain(api, kind));
    }

    @AfterAll
    void stopBackend() {
        if (backend != null) {
            backend.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/public/%2e%2e/admin/page", "/public/.%2E/admin/page", "/public/%2e/page",
            "/public%2F..%2Fadmin/page", "/public%2F../admin/page", "/public/a%2F..%2F..%2Fadmin/page",
            "/public/..;/admin/page", "/public/..;v=1/admin/page", "/public/..%3B/admin/page",
            "/public//../admin/page", "/public/;/../admin/page"
    })
    void aPathThatServersReadDifferentlyIsRefusedBeforeARouteIsChosen(String path) throws IOException {
        Map<String, String> answers = new TreeMap<>();
        Map<String, String> expected = new TreeMap<>();
        for (Map.Entry<String, String> api : apis.entrySet()) {
            for (String form : FORMS) {
                answers.put(api.getKey() + " " + form, call(form, api.getValue(), path) + " " + asked);
                expected.put(api.getKey() + " " + form, "400 {\"message\":\"Bad Request\"} []");
                asked.clear();
            }
        }

        assertEquals(expected, answers);
    }

    /** What a backend is asked for below its address: the private one is asked for the stage too, as AWS does. */
    @ParameterizedTest
    @CsvSource({
            "/public/page,           /public/page,       /public/page",
            "/public/a%2Fb,          /public/a%2Fb,      /public/a%2Fb",
            "/public/a%2F%2Fb,       /public/a%2F%2Fb,   /public/a%2F%2Fb",
            "/public%2Fpage,         /public/page,       /public%2Fpage",
            "/public/a%252e%252e/b,  /public/a%252e%252e/b, /public/a%252e%252e/b",
            "/public/a;v=1/b,        /public/a/b,        /public/a/b",
            "/public/a;v=b%2Fc,      /public/a,          /public/a",
            "/public/a%3Bv=1/b,      /public/a%3Bv=1/b,  /public/a%3Bv=1/b",
            "/public%2Fa%3Bv=1,      /public/a%3Bv=1,    /public%2Fa%3Bv=1",
            "/public/a/../b,         /public/b,          /public/b",
            "/public/./a,            /public/a,          /public/a",
            "/admin/../public/a,     /public/a,          /public/a",
            "/public/a..b/..c/d..,   /public/a..b/..c/d.., /public/a..b/..c/d..",
            "/public/a%0Ab,          /public/a%0Ab,      /public/a%0Ab",
            "/public/a%C2%85/b,      /public/a%C2%85/b,  /public/a%C2%85/b"
    })
    void aPathWithOneReadingIsServedInEveryForm(String path, String target, String privateTarget) throws IOException {
        for (Map.Entry<String, String> api : apis.entrySet()) {
            for (String form : FORMS) {
                String answer = call(form, api.getValue(), path);

                assertEquals("200 [" + ("private".equals(api.getKey()) ? "/" + STAGE + privateTarget : target) + "]",
                        answer + " " + asked, api.getKey() + " " + form);
                asked.clear();
            }
        }
    }

    /** An empty segment may hold parameters alone. */
    @ParameterizedTest
    @ValueSource(strings = {"/public//a//b", "/public/;v=1/a/b"})
    void aRepeatedSlashIsServedInEveryForm(String path) throws IOException {
        for (Map.Entry<String, String> api : apis.entrySet()) {
            for (String form : FORMS) {
                assertEquals("200", call(form, api.getValue(), path), api.getKey() + " " + form);
                assertEquals(1, asked.size());
                assertTrue(asked.getFirst().replaceAll("/+", "/").endsWith("/public/a/b"), asked.toString());
                asked.clear();
            }
        }
    }

    @Test
    void theProtectedRouteWantsASignatureInEveryForm() throws IOException {
        for (Map.Entry<String, String> api : apis.entrySet()) {
            for (String form : FORMS) {
                for (String path : List.of("/admin/page", "/public/../admin/page", "/admin;v=1/page", "/%61dmin/page")) {
                    String answer = call(form, api.getValue(), path);

                    assertTrue(answer.startsWith("403 "), api.getKey() + " " + form + " " + path + ": " + answer);
                }
            }
        }
        assertEquals(List.of(), asked);
    }

    /** A greedy route takes every path below it, also one whose value holds a line break, before the default route. */
    @Test
    void aPathWithALineBreakBelongsToItsGreedyRoute() throws IOException {
        String api = httpApi("http://127.0.0.1:" + backend.getAddress().getPort(), null);
        String open = post("/v2/apis/" + api + "/integrations", Map.of("integrationType", "HTTP_PROXY",
                "integrationMethod", "ANY", "payloadFormatVersion", "1.0",
                "integrationUri", "http://127.0.0.1:" + backend.getAddress().getPort()), "integrationId");
        post("/v2/apis/" + api + "/routes", Map.of("routeKey", "$default", "target", "integrations/" + open),
                "routeId");
        mapDomain(api, "HTTP");

        for (String form : FORMS) {
            assertEquals("200", call(form, api, "/elsewhere/page"), form);
            asked.clear();
            for (String lineBreak : List.of("%0A", "%0D", "%0D%0A", "%C2%85", "%E2%80%A8", "%E2%80%A9")) {
                String answer = call(form, api, "/admin/a" + lineBreak + "b");

                assertTrue(answer.startsWith("403 "), form + " " + lineBreak + ": " + answer);
            }
        }
        assertEquals(List.of(), asked);
    }

    /** A {@code ;} the client encoded is part of the page's name, also on the way to another API in Floci. */
    @Test
    void anIntegrationInFlociIsAskedForThePageWithItsSemicolon() throws IOException {
        String outer = httpApi("http://127.0.0.1:" + RestAssured.port + "/execute-api/" + apis.get("HTTP") + "/" + STAGE,
                null);

        assertEquals("200", call("own", outer, "/public/a%3Bb"));
        assertEquals("200", call("own", outer, "/public%2Fa%3Bb"));

        assertEquals(List.of("/public/a%3Bb", "/public/a%3Bb"), asked);
    }

    private static String domain(String api) {
        return api + ".example.test";
    }

    /** The answer's status, and its body unless it is a 200. */
    private static String call(String form, String api, String path) throws IOException {
        String host = switch (form) {
            case "host" -> api + ".execute-api.us-east-1.amazonaws.com";
            case "domain" -> domain(api);
            default -> "127.0.0.1";
        };
        String prefix = switch (form) {
            case "host" -> "/" + STAGE;
            case "domain" -> "/base";
            default -> "/execute-api/" + api + "/" + STAGE;
        };
        RawHttpResponse answer = RawHttpResponse.exchange(RestAssured.port, "GET " + prefix + path
                + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
        return answer.status() == 200 ? "200" : answer.status() + " " + answer.body();
    }

    private static String restApi(String origin) {
        String api = post("/restapis", Map.of("name", "path-reading"), "id");
        String root = given().when().get("/restapis/" + api + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        for (String name : List.of("public", "admin")) {
            String parent = post("/restapis/" + api + "/resources/" + root, Map.of("pathPart", name), "id");
            String greedy = post("/restapis/" + api + "/resources/" + parent, Map.of("pathPart", "{proxy+}"), "id");
            String method = "/restapis/" + api + "/resources/" + greedy + "/methods/GET";
            put(method, Map.of("authorizationType", authorization(name),
                    "requestParameters", Map.of("method.request.path.proxy", true)));
            put(method + "/integration", Map.of("type", "HTTP_PROXY", "httpMethod", "GET",
                    "uri", origin + "/" + name + "/{proxy}",
                    "requestParameters", Map.of("integration.request.path.proxy", "method.request.path.proxy")));
        }
        post("/restapis/" + api + "/deployments", Map.of("stageName", STAGE), "id");
        return api;
    }

    private static String httpApi(String target, String vpcLink) {
        String api = post("/v2/apis", Map.of("name", "path-reading", "protocolType", "HTTP"), "apiId");
        post("/v2/apis/" + api + "/stages", Map.of("stageName", STAGE, "autoDeploy", true), "stageName");
        for (String name : List.of("public", "admin")) {
            Map<String, Object> integration = new TreeMap<>(Map.of("integrationType", "HTTP_PROXY",
                    "integrationMethod", "ANY", "payloadFormatVersion", "1.0",
                    "integrationUri", vpcLink == null ? target + "/" + name + "/{proxy}" : target));
            if (vpcLink != null) {
                integration.put("connectionType", "VPC_LINK");
                integration.put("connectionId", vpcLink);
            }
            String integrationId = post("/v2/apis/" + api + "/integrations", integration, "integrationId");
            post("/v2/apis/" + api + "/routes", Map.of("routeKey", "GET /" + name + "/{proxy+}",
                    "authorizationType", authorization(name), "target", "integrations/" + integrationId), "routeId");
        }
        return api;
    }

    private static String authorization(String route) {
        return "admin".equals(route) ? "AWS_IAM" : "NONE";
    }

    private static void mapDomain(String api, String kind) {
        post("/domainnames", Map.of("domainName", domain(api),
                "endpointConfiguration", Map.of("types", List.of("REGIONAL"))), "domainName");
        if ("REST".equals(kind)) {
            post("/domainnames/" + domain(api) + "/basepathmappings",
                    Map.of("restApiId", api, "stage", STAGE, "basePath", "base"), "basePath");
        } else {
            post("/v2/domainnames/" + domain(api) + "/apimappings",
                    Map.of("apiId", api, "stage", STAGE, "apiMappingKey", "base"), "apiMappingKey");
        }
    }

    private static String vpcLink() {
        return post("/v2/vpclinks", Map.of("name", "path-reading", "subnetIds", List.of("subnet-1"),
                "securityGroupIds", List.of("sg-1")), "vpcLinkId");
    }

    /** The ARN of a Cloud Map service whose one instance is the backend. */
    private String cloudMapService() {
        cloudMap("CreateHttpNamespace", Map.of("Name", "path-reading"));
        String namespace = cloudMap("ListNamespaces", Map.of())
                .path("Namespaces.find { it.Name == 'path-reading' }.Id");
        Response service = cloudMap("CreateService",
                Map.of("Name", "path-reading", "NamespaceId", namespace));
        cloudMap("RegisterInstance", Map.of("ServiceId", service.path("Service.Id"), "InstanceId", "i-1",
                "Attributes", Map.of("AWS_INSTANCE_IPV4", "127.0.0.1",
                        "AWS_INSTANCE_PORT", Integer.toString(backend.getAddress().getPort()))));
        return service.path("Service.Arn");
    }

    private static Response cloudMap(String action, Map<String, Object> body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Route53AutoNaming_v20170314." + action)
                .body(body).when().post("/");
    }

    private static String post(String path, Map<String, ?> body, String field) {
        return given().contentType(ContentType.JSON).body(body).when().post(path)
                .then().statusCode(201).extract().path(field);
    }

    private static void put(String path, Map<String, ?> body) {
        given().contentType(ContentType.JSON).body(body).when().put(path).then().statusCode(201);
    }
}
