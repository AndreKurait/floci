package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.DocumentationPart;
import software.amazon.awssdk.services.apigateway.model.EndpointType;
import software.amazon.awssdk.services.apigateway.model.PutMode;
import software.amazon.awssdk.services.apigateway.model.Resource;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code parameters} of ImportRestApi and PutRestApi, which say how the definition is read. */
@QuarkusTest
class ApiGatewayImportParametersIntegrationTest {

    /** The definition of AWS's page on the base path, with a method on the root and one on {@code /f}. */
    private static final String PATHS = """
            "info":{"title":"base-path","version":"1"},
            "paths":{"/":{"get":{"responses":{"200":{"description":"ok"}}}},"/e":{},
                     "/f":{"get":{"responses":{"200":{"description":"ok"}}}}}%s}""";
    private static final String SWAGGER = "{\"swagger\":\"2.0\",%s," + PATHS;
    private static final String OPENAPI = "{\"openapi\":\"3.0.1\",\"servers\":%s," + PATHS;
    private static final String DOCUMENTATION = """
            ,"x-amazon-apigateway-documentation":{"version":"1","documentationParts":[
              {"location":{"type":"API"},"properties":{"description":"%s"}}]}""";

    private static ApiGatewayClient gateway;

    @BeforeAll
    static void client() {
        gateway = AwsTestClients.create(ApiGatewayClient.builder(), "555566668180", Region.US_EAST_1);
    }

    @AfterAll
    static void close() {
        gateway.close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "basePath":"/a/b/c" | '' | / /e /f | / /f
            "basePath":"/a/b/c" | ignore | / /e /f | / /f
            "basePath":"/a/b/c" | prepend | / /a /a/b /a/b/c /a/b/c/e /a/b/c/f | /a/b/c /a/b/c/f
            "host":"example.com","basePath":"/a/b/c/" | prepend | / /a /a/b /a/b/c /a/b/c/e /a/b/c/f | /a/b/c /a/b/c/f
            "basePath":"/a/b/c" | split | / /b /b/c /b/c/e /b/c/f | /b/c /b/c/f
            "basePath":"/a" | split | / /e /f | / /f
            "basePath":"/" | prepend | / /e /f | / /f
            """)
    void theBasePathOfASwaggerDefinition(String basePath, String handling, String paths, String methods) {
        assertPaths(SWAGGER.formatted(basePath, ""), handling, paths, methods);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            [{"url":"https://example.com/"},{"url":"https://example.com/a/b"}] | /a /a/b
            [{"url":"/{stage}/b","variables":{"stage":{"default":"a"}}}] | /a /a/b
            [{"url":"https://example.com/{basePath}","variables":{"basePath":{"default":"/a/b"}}}] | /a /a/b
            [{"url":"https://example.com/z","variables":{"basePath":{"default":"a"}}}] | /a
            [{"url":"/z"},{"url":"/{basePath}","variables":{"basePath":{"default":"a"}}},\
            {"url":"/{basePath}","variables":{"basePath":{"default":"y"}}}] | /a
            [{"url":"https://example.com"}] | ''
            """)
    void theBasePathOfAnOpenApiDefinition(String servers, String base) {
        List<String> parts = List.of(base.split(" "));
        String last = parts.getLast();
        assertPaths(OPENAPI.formatted(servers, ""), "prepend", "/ " + base + " " + last + "/e " + last + "/f",
                (last.isEmpty() ? "/" : last) + " " + last + "/f");
    }

    @Test
    void anUpdateReadsTheBasePathAsItsParametersSay() {
        String id = imported(SWAGGER.formatted("\"basePath\":\"/a\"", ""), Map.of());
        put(id, PutMode.MERGE, SWAGGER.formatted("\"basePath\":\"/a\"", ""), Map.of("basepath", "prepend"));
        assertEquals(List.of("/", "/a", "/a/e", "/a/f", "/e", "/f"), resources(id).keySet().stream().sorted().toList());
        put(id, PutMode.OVERWRITE, SWAGGER.formatted("\"basePath\":\"/a\"", ""), Map.of("basepath", "prepend"));
        assertEquals(List.of("/", "/a", "/a/e", "/a/f"), resources(id).keySet().stream().sorted().toList());

        assertAwsError("BadRequestException", 400, () -> put(id, PutMode.OVERWRITE,
                SWAGGER.formatted("\"basePath\":\"/a\"", ""), Map.of("basepath", "append")));
        assertEquals(4, resources(id).size());
    }

    @Test
    void theDocumentationOfADefinitionIsImportedUnlessItIsLeftOut() {
        String id = imported(documented("first"), Map.of("ignore", "documentation"));
        assertEquals(List.of(), documentation(id));
        put(id, PutMode.MERGE, documented("second"), Map.of("ignore", "documentation"));
        assertEquals(List.of(), documentation(id));
        gateway.createDocumentationPart(request -> request.restApiId(id)
                .location(location -> location.type("METHOD").method("GET").path("/f"))
                .properties("{\"summary\":\"f\"}"));

        put(id, PutMode.MERGE, documented("second"), Map.of());
        assertEquals(List.of("{\"description\":\"second\"}", "{\"summary\":\"f\"}"), documentation(id));
        // One without documentation says nothing of it.
        put(id, PutMode.OVERWRITE, SWAGGER.formatted("\"basePath\":\"/a\"", ""), Map.of());
        assertEquals(2, documentation(id).size());
        put(id, PutMode.OVERWRITE, documented("third"), Map.of());
        assertEquals(List.of("{\"description\":\"third\"}"), documentation(id));

        assertEquals(List.of("{\"description\":\"fourth\"}"), documentation(imported(documented("fourth"), Map.of())));
    }

    /** A refused import leaves neither an API nor another definition. */
    @Test
    void aDocumentationPartThatIsRefusedStopsTheImport() {
        String refused = documented("x").replace("\"API\"", "\"PAGE\"");
        int before = gateway.getRestApis(r -> r.limit(500)).items().size();
        assertAwsError("BadRequestException", 400, () -> imported(refused, Map.of()));
        assertEquals(before, gateway.getRestApis(r -> r.limit(500)).items().size());

        String id = imported(documented("first"), Map.of());
        assertAwsError("BadRequestException", 400, () -> put(id, PutMode.OVERWRITE,
                refused.replace("\"/f\"", "\"/g\""), Map.of()));
        assertEquals(List.of("/", "/e", "/f"), resources(id).keySet().stream().sorted().toList());
        assertEquals(List.of("{\"description\":\"first\"}"), documentation(id));
    }

    /** "without changing its endpoint configuration": a PutRestApi takes no endpoint type. */
    @Test
    void theEndpointTypeIsThatOfTheImport() {
        String id = imported(documented("x"), Map.of("endpointConfigurationTypes", "EDGE"));
        assertEquals(List.of(EndpointType.EDGE), types(id));
        put(id, PutMode.OVERWRITE, documented("x"), Map.of("endpointConfigurationTypes", "PRIVATE"));
        assertEquals(List.of(EndpointType.EDGE), types(id));
    }

    private static List<EndpointType> types(String id) {
        return gateway.getRestApi(request -> request.restApiId(id)).endpointConfiguration().types();
    }

    private static String documented(String description) {
        return SWAGGER.formatted("\"basePath\":\"/a\"", DOCUMENTATION.formatted(description));
    }

    private static void assertPaths(String definition, String handling, String paths, String methods) {
        Map<String, Boolean> made = resources(imported(definition,
                handling.isEmpty() ? Map.of() : Map.of("basepath", handling)));
        assertEquals(words(paths), made.keySet().stream().sorted().toList());
        assertEquals(words(methods), made.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey)
                .sorted().toList());
    }

    private static List<String> words(String text) {
        return List.of(text.trim().split(" +"));
    }

    /** The paths of the API, with whether each has a method. */
    private static Map<String, Boolean> resources(String id) {
        return gateway.getResources(request -> request.restApiId(id).limit(500)).items().stream()
                .collect(Collectors.toMap(Resource::path, resource -> !resource.resourceMethods().isEmpty()));
    }

    private static List<String> documentation(String id) {
        return gateway.getDocumentationParts(request -> request.restApiId(id)).items().stream()
                .map(DocumentationPart::properties).sorted().toList();
    }

    private static String imported(String definition, Map<String, String> parameters) {
        return gateway.importRestApi(request -> request.body(SdkBytes.fromUtf8String(definition))
                .parameters(parameters)).id();
    }

    private static void put(String id, PutMode mode, String definition, Map<String, String> parameters) {
        gateway.putRestApi(request -> request.restApiId(id).mode(mode).parameters(parameters)
                .body(SdkBytes.fromUtf8String(definition)));
    }
}
