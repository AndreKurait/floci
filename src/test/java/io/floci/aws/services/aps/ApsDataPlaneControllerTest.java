package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceDescriptor;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentMatcher;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsDataPlaneControllerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-1";
    private static final String ID = "ws-1a2b3c4d-0000-4000-8000-000000000000";
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=AKID/20261219/" + REGION + "/aps/aws4_request, SignedHeaders=host, Signature=x";

    private final ApsService service = mock(ApsService.class);
    private final CortexSidecarClient cortex = mock(CortexSidecarClient.class);
    private final ApsWorkspaceKeys keys = mock(ApsWorkspaceKeys.class);
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private ApsDataPlaneController controller;
    private String query;

    @BeforeEach
    void setUp() {
        controller = new ApsDataPlaneController(service, new RegionResolver(REGION, ACCOUNT), cortex, keys,
                ApsPrometheusApis.table(), () -> query, () -> false);
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(AUTHORIZATION);
        when(headers.getRequestHeader(anyString())).thenReturn(null);
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(ID);
        workspace.setArn("arn:aws:aps:" + REGION + ":" + ACCOUNT + ":workspace/" + ID);
        when(service.servedWorkspace(REGION, ID, false)).thenReturn(workspace);
        when(service.servedWorkspace(REGION, "ws-missing", false)).thenThrow(
                new AwsException("ResourceNotFoundException", "Workspace not found: ws-missing", 404));
        when(keys.access(any())).thenReturn(ApsWorkspaceKeys.Access.USABLE);
        when(keys.readTenant(any(), anyString())).thenAnswer(read -> read.getArgument(1));
    }

    @Test
    void aRouteIsForwardedAsTheWorkspacesTenantAndCortexsAnswerReturned() {
        InputStream answer = new ByteArrayInputStream("{\"status\":\"success\"}".getBytes(StandardCharsets.UTF_8));
        // Sent to the Cortex the service has handed every workspace's contents, never to one it has not.
        when(service.syncedCortex()).thenReturn("http://cortex.test:9009");
        ArgumentMatcher<Supplier<String>> theSyncedCortex = url -> "http://cortex.test:9009".equals(url.get());
        when(cortex.forward(argThat(theSyncedCortex), eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/label/job/values"),
                eq("start=1"), any(), isNull())).thenReturn(new CortexSidecarClient.Reply(200,
                        Map.of("Content-Type", List.of("application/json")), answer));

        Response response = controller.get(ID, headers, uri("/api/v1/label/job/values", "start=1"));

        assertEquals(200, response.getStatus());
        assertEquals("application/json", response.getHeaderString("Content-Type"));
        assertSame(answer, response.getEntity());
    }

    @Test
    void theRequestsHeadersAreOfferedToTheClientByName() {
        when(headers.getRequestHeader("Content-Encoding")).thenReturn(List.of("snappy"));
        InputStream body = new ByteArrayInputStream(new byte[] {1});
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(204, Map.of(), InputStream.nullInputStream()));

        controller.post(ID, headers, uri("/api/v1/remote_write", null), body);

        ArgumentMatcher<Function<String, List<String>>> offersTheRequestsHeaders = header ->
                header.apply("Content-Encoding").equals(List.of("snappy")) && header.apply("X-Scope-OrgID").isEmpty();
        verify(cortex).forward(any(), eq(ACCOUNT + "_" + ID), eq("POST"), eq("api/v1/remote_write"), isNull(),
                argThat(offersTheRequestsHeaders), eq(body));
    }

    // Catches: a workspace whose key AMP cannot use storing writes and giving its samples, where the AMP user guide
    // says its data is no longer accessible and new data sent to it is not either.
    @Test
    void aWorkspaceWhoseKeyAmpCannotUseIsAnsweredAsStoringNothingAndHoldingNoSamples() {
        when(keys.access(any())).thenReturn(ApsWorkspaceKeys.Access.UNUSABLE);
        when(keys.readTenant(any(), anyString())).thenReturn(ApsWorkspaceKeys.UNREADABLE_TENANT);
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(200, Map.of(), InputStream.nullInputStream()));

        Response written = controller.post(ID, headers, uri("/api/v1/remote_write", null),
                new ByteArrayInputStream(new byte[] {1}));
        controller.get(ID, headers, uri("/api/v1/query", "query=up"));
        controller.get(ID, headers, uri("/api/v1/rules", null));

        assertEquals(200, written.getStatus());
        verify(cortex, never()).forward(any(), anyString(), eq("POST"), eq("api/v1/remote_write"), any(), any(),
                any());
        verify(cortex).forward(any(), eq(ApsWorkspaceKeys.UNREADABLE_TENANT), eq("GET"), eq("api/v1/query"),
                eq("query=up"), any(), isNull());
        // Its rules are not its samples: they are still read as the workspace's tenant.
        verify(cortex).forward(any(), eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/rules"), isNull(), any(),
                isNull());
    }

    @Test
    void anUnknownWorkspaceIsNotFoundAndNothingReachesCortex() {
        AwsException e = assertThrows(AwsException.class,
                () -> controller.get("ws-missing", headers, uri("ws-missing", "/api/v1/query", null)));

        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
        verifyNoInteractions(cortex);
    }

    @Test
    void aMethodTheApiDoesNotListIsNotAllowedAndNamesTheOnesItDoes() {
        Response response = controller.post(ID, headers, uri("/api/v1/label/job/values", null),
                InputStream.nullInputStream());

        assertEquals(405, response.getStatus());
        assertEquals("GET", response.getHeaderString("Allow"));
        verifyNoInteractions(cortex);
    }

    @Test
    void aHeadIsNotAllowedSinceNoApiListsIt() {
        Response response = controller.head(ID, headers, uri("/api/v1/label/job/values", null));

        assertEquals(405, response.getStatus());
        assertEquals("GET", response.getHeaderString("Allow"));
        verifyNoInteractions(cortex);
    }

    @Test
    void aPathNoApiIsServedOnIsNotFound() {
        Response response = controller.get(ID, headers, uri("/api/v1/status/config", null));

        assertEquals(404, response.getStatus());
        verifyNoInteractions(cortex);
    }

    /**
     * A request naming another tenant is forwarded as the workspace's all the same: the tenant is the workspace's the
     * path names, the one IAM authorized the request on, and {@link CortexSidecarClient} sends none of the client's.
     */
    @Test
    void aTenantTheRequestNamesIsNotTheOneItIsForwardedAs() {
        when(headers.getRequestHeader("X-Scope-OrgID")).thenReturn(List.of("210987654321_ws-other"));
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(200, Map.of(), InputStream.nullInputStream()));

        controller.get(ID, headers, uri("/api/v1/query", "query=up"));

        verify(cortex).forward(any(), eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/query"), eq("query=up"), any(),
                isNull());
    }

    /**
     * Under IAM enforcement the workspace served is the one the service names for a request IAM may have decided on
     * another account's workspace ({@link ApsService#servedWorkspace}), and the request goes to that workspace's own
     * tenant, whatever tenant it names.
     */
    @Test
    void underEnforcementASharedWorkspaceIsServedAsItsOwnAccountsTenant() {
        String owner = "111111111111";
        PrometheusWorkspace shared = new PrometheusWorkspace();
        shared.setWorkspaceId("ws-shared");
        shared.setArn("arn:aws:aps:" + REGION + ":" + owner + ":workspace/ws-shared");
        when(service.servedWorkspace(REGION, "ws-shared", true)).thenReturn(shared);
        when(headers.getRequestHeader("X-Scope-OrgID")).thenReturn(List.of(ACCOUNT + "_ws-shared"));
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(200, Map.of(), InputStream.nullInputStream()));
        ApsDataPlaneController enforced = new ApsDataPlaneController(service, new RegionResolver(REGION, ACCOUNT),
                cortex, keys, ApsPrometheusApis.table(), () -> query, () -> true);

        enforced.get("ws-shared", headers, uri("/api/v1/query", "query=up"));

        verify(cortex).forward(any(), eq(owner + "_ws-shared"), eq("GET"), eq("api/v1/query"), eq("query=up"), any(),
                isNull());
        verify(cortex, never()).forward(any(), eq(ACCOUNT + "_ws-shared"), anyString(), anyString(), any(), any(),
                any());
    }

    /**
     * Under IAM enforcement a request this controller serves is authorized as its API's action on the routes of the
     * route table's {@code aps-prometheus} model alone, which holds each API of the table the controller serves, each
     * one operation of all the API's routes, under the credential scope the table's requests are signed for.
     */
    @Test
    void theRouteTableAuthorizesEachApiTheControllerServesOnItsRoutes() throws IOException {
        assertEquals(Optional.of("aps-prometheus"), IamActionRegistry.routeModel(ApsDataPlaneController.class));
        JsonNode model;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("aws/rest-routes.json")) {
            model = JacksonConfig.jsonMapper().readTree(in).path("models").path("aps-prometheus");
        }
        assertEquals("aps", model.path("credentialScope").asText());
        Map<String, Set<String>> served = new TreeMap<>();
        for (ApsPrometheusApis.Route route : ApsPrometheusApis.table().routes()) {
            served.computeIfAbsent(route.api(), api -> new TreeSet<>())
                    .add(route.method() + " " + route.path());
        }
        Map<String, Set<String>> authorized = new TreeMap<>();
        for (Map.Entry<String, JsonNode> operation : model.path("operations").properties()) {
            JsonNode first = operation.getValue();
            Set<String> routes = authorized.computeIfAbsent(operation.getKey(), api -> new TreeSet<>());
            routes.add(first.path("method").asText() + " " + first.path("requestUri").asText());
            for (JsonNode alternative : first.path("alternatives")) {
                routes.add(alternative.path("method").asText(first.path("method").asText()) + " "
                        + alternative.path("requestUri").asText());
            }
        }
        assertEquals(served, authorized);
        assertEquals(17, served.size());
    }

    /**
     * The data plane's controller requires AWS credentials as the control plane's does, so IAM enforcement refuses an
     * unsigned request to either.
     */
    @Test
    void theDataPlaneRequiresCredentialsAsTheControlPlaneDoes() {
        ResolvedServiceCatalog catalog = new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        ServiceDescriptor aps = catalog.byResourceClass(ApsDataPlaneController.class).orElseThrow();

        assertEquals("aps", aps.externalKey());
        assertEquals(aps, catalog.byResourceClass(ApsController.class).orElseThrow());
        assertEquals(Set.of(ApsController.class, ApsDataPlaneController.class, ApsScraperController.class,
                ApsAnomalyDetectorController.class, ApsAnomalyDetectorPreviewController.class),
                aps.credentialRequiredRestClasses());
        for (String method : List.of("get", "head", "post", "put", "patch", "delete")) {
            assertTrue(aps.requiresRestCredentials(ApsDataPlaneController.class, method), method);
        }
    }

    private UriInfo uri(String route, String rawQuery) {
        return uri(ID, route, rawQuery);
    }

    /** The request's path as the route filter leaves it; its query is the one the client sent. */
    private UriInfo uri(String workspaceId, String route, String rawQuery) {
        query = rawQuery;
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn(ApsDataPlaneRouteFilter.INTERNAL_PREFIX + "/workspaces/" + workspaceId
                + route);
        return uriInfo;
    }
}
