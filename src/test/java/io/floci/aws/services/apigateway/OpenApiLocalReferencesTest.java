package io.floci.aws.services.apigateway;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Model;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2OpenApiImporter;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2ServiceFixture;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.testing.ExternalReferenceProbe;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.OpenApiReferences;
import io.floci.aws.testing.OpenApiReferences.Shape;
import io.floci.aws.testing.OpenApiReferences.Target;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * An import of a REST API or an HTTP API accepts a {@code $ref} only when it names a place in the document itself,
 * which API Gateway documents as "{@code $ref} cannot be used to reference other files". A reference to a URL, a file
 * path or a file name is refused before the document is parsed, so nothing it names is read, in every syntax and at
 * every depth a document can carry one, in a Swagger 2.0 document and in an OpenAPI 3 one. A document whose
 * references stay inside it imports as before.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class OpenApiLocalReferencesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String REFUSAL = "$ref cannot be used to reference other files.";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final ApiGatewayService restApis = new ApiGatewayService(storage, ApiGatewayV2ServiceFixture.config(),
            mock(TlsCertificateManager.class), new RegionResolver(REGION, ACCOUNT));
    private final ApiGatewayV2Service httpApis = ApiGatewayV2ServiceFixture.service(storage, REGION, ACCOUNT);
    private final ApiGatewayV2OpenApiImporter importer = new ApiGatewayV2OpenApiImporter(httpApis);

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.OpenApiReferences#externalReferences")
    void aRestApiImportRefusesAReferenceOutsideTheDocument(Shape shape, Target target, @TempDir Path directory)
            throws IOException {
        try (ExternalReferenceProbe probe = new ExternalReferenceProbe()) {
            String document = shape.document(OpenApiReferences.TITLE,
                    OpenApiReferences.reference(target, probe, directory));

            assertRefused(() -> restApis.importRestApi(REGION, document));
            assertEquals(0, probe.requests(), "nothing the reference names is requested");
        }
        assertEquals(List.of(), restApis.getRestApis(REGION));
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.OpenApiReferences#externalReferences")
    void anHttpApiImportRefusesAReferenceOutsideTheDocument(Shape shape, Target target, @TempDir Path directory)
            throws IOException {
        try (ExternalReferenceProbe probe = new ExternalReferenceProbe()) {
            String document = shape.document(OpenApiReferences.TITLE,
                    OpenApiReferences.reference(target, probe, directory));

            assertRefused(() -> importer.importApi(REGION, document, null, false));
            assertEquals(0, probe.requests(), "nothing the reference names is requested");
        }
        assertEquals(List.of(), httpApis.getApis(REGION));
    }

    @Test
    void aReplacementWithAReferenceOutsideTheDocumentKeepsTheApi() {
        String restApiId = restApis.importRestApi(REGION, OpenApiReferences.LOCAL_REFERENCES).getId();
        String httpApiId = importer.importApi(REGION, OpenApiReferences.LOCAL_REFERENCES, null, false).getApiId();
        try (ExternalReferenceProbe probe = new ExternalReferenceProbe()) {
            String document = Shape.SWAGGER2_JSON.document(OpenApiReferences.TITLE, probe.url());

            assertRefused(() -> restApis.putRestApi(REGION, restApiId, "overwrite", document));
            assertRefused(() -> importer.reimportApi(REGION, httpApiId, document, null, false));
            assertEquals(0, probe.requests(), "nothing the reference names is requested");
        }
        assertThat(restApis.getResources(REGION, restApiId).stream().map(ApiGatewayResource::getPath).toList(),
                hasItem("/items"));
        assertEquals(List.of("GET /items"), routeKeys(httpApiId));
    }

    @Test
    void aRestApiImportStillReadsReferencesInsideTheDocument() {
        String apiId = restApis.importRestApi(REGION, OpenApiReferences.LOCAL_REFERENCES).getId();

        assertThat(restApis.getModels(REGION, apiId).stream().map(Model::getName).toList(), hasItem("Item"));
        ApiGatewayResource items = restApis.getResources(REGION, apiId).stream()
                .filter(resource -> "/items".equals(resource.getPath()))
                .findFirst().orElseThrow();
        assertEquals(Map.of("method.request.querystring.limit", false),
                restApis.getMethod(REGION, apiId, items.getId(), "GET").getRequestParameters());
    }

    @Test
    void anHttpApiImportStillReadsReferencesInsideTheDocument() {
        String apiId = importer.importApi(REGION, OpenApiReferences.LOCAL_REFERENCES, null, false).getApiId();

        assertEquals(List.of("GET /items"), routeKeys(apiId));
    }

    private List<String> routeKeys(String apiId) {
        return httpApis.getRoutes(REGION, apiId).stream().map(Route::getRouteKey).sorted().toList();
    }

    private static void assertRefused(Executable importing) {
        AwsException refused = assertThrows(AwsException.class, importing);
        assertEquals("BadRequestException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(REFUSAL, refused.getMessage());
    }
}
