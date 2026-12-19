package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceDescriptor;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.testing.ParallelLocks;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentMatcher;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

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
import static org.mockito.Mockito.times;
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
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private ApsDataPlaneController controller;
    private String query;

    @BeforeEach
    void setUp() {
        controller = new ApsDataPlaneController(service, new RegionResolver(REGION, ACCOUNT), cortex,
                ApsPrometheusApis.table(), () -> query);
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(AUTHORIZATION);
        when(headers.getRequestHeader(anyString())).thenReturn(null);
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(ID);
        workspace.setArn("arn:aws:aps:" + REGION + ":" + ACCOUNT + ":workspace/" + ID);
        when(service.describeWorkspace(REGION, ID)).thenReturn(workspace);
        when(service.describeWorkspace(REGION, "ws-missing")).thenThrow(
                new AwsException("ResourceNotFoundException", "Workspace not found: ws-missing", 404));
    }

    @Test
    void aRouteIsForwardedAsTheWorkspacesTenantAndCortexsAnswerReturned() {
        InputStream answer = new ByteArrayInputStream("{\"status\":\"success\"}".getBytes(StandardCharsets.UTF_8));
        when(cortex.forward(eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/label/job/values"), eq("start=1"), any(),
                isNull())).thenReturn(new CortexSidecarClient.Reply(200,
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
        when(cortex.forward(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(204, Map.of(), InputStream.nullInputStream()));

        controller.post(ID, headers, uri("/api/v1/remote_write", null), body);

        ArgumentMatcher<Function<String, List<String>>> offersTheRequestsHeaders = header ->
                header.apply("Content-Encoding").equals(List.of("snappy")) && header.apply("X-Scope-OrgID").isEmpty();
        verify(cortex).forward(eq(ACCOUNT + "_" + ID), eq("POST"), eq("api/v1/remote_write"), isNull(),
                argThat(offersTheRequestsHeaders), eq(body));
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
     * With IAM enforcement on, every request is refused before the workspace is read or Cortex reached, an unknown
     * workspace's as a known one's: the IAM actions of these APIs are not checked yet, and nothing is served unchecked
     * while enforcement is on. Enforcement is asked about on each request, so the same controller serves again once it
     * is off.
     */
    @Test
    void underIamEnforcementEveryRequestIsRefusedAndNothingIsReadOrForwarded() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ApsService workspaces = mock(ApsService.class);
        CortexSidecarClient backend = mock(CortexSidecarClient.class);
        ApsDataPlaneController wired = new ApsDataPlaneController(workspaces, new RegionResolver(REGION, ACCOUNT),
                backend, mock(CurrentVertxRequest.class, RETURNS_DEEP_STUBS), config);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        List<Executable> requests = List.of(
                () -> wired.get(ID, headers, uri("/api/v1/query", null)),
                () -> wired.head(ID, headers, uri("/api/v1/query", null)),
                () -> wired.post(ID, headers, uri("/api/v1/remote_write", null), InputStream.nullInputStream()),
                () -> wired.put(ID, headers, uri("/api/v1/query", null), InputStream.nullInputStream()),
                () -> wired.patch(ID, headers, uri("/api/v1/query", null), InputStream.nullInputStream()),
                () -> wired.delete(ID, headers, uri("/alertmanager/api/v2/silence/s-1", null)),
                () -> wired.get("ws-missing", headers, uri("ws-missing", "/api/v1/query", null)));
        for (Executable request : requests) {
            AwsException refused = assertThrows(AwsException.class, request);
            assertEquals("AccessDeniedException", refused.getErrorCode());
            assertEquals(403, refused.getHttpStatus());
        }
        verifyNoInteractions(workspaces, backend);

        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(ID);
        workspace.setArn("arn:aws:aps:" + REGION + ":" + ACCOUNT + ":workspace/" + ID);
        when(workspaces.describeWorkspace(REGION, ID)).thenReturn(workspace);
        when(backend.forward(anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(200, Map.of(), InputStream.nullInputStream()));
        assertEquals(200, wired.get(ID, headers, uri("/api/v1/query", null)).getStatus());
        verify(backend, times(1)).forward(eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/query"), any(), any(),
                isNull());
    }

    /**
     * Under IAM enforcement the Cortex container is never started: a forwarded request alone starts it
     * ({@link CortexSidecarManager#ensureReady}), and the refusal comes before any is forwarded. With enforcement off
     * the same request starts it.
     */
    @Test
    void underIamEnforcementTheCortexContainerIsNeverStarted() {
        CortexSidecarManager starter = mock(CortexSidecarManager.class);
        when(starter.ensureReady()).thenThrow(new IllegalStateException("no container runtime in this test"));
        AtomicBoolean enforced = new AtomicBoolean(true);
        ApsDataPlaneController starting = new ApsDataPlaneController(service, new RegionResolver(REGION, ACCOUNT),
                new CortexSidecarClient(starter), ApsPrometheusApis.table(), () -> null, enforced::get);

        AwsException refused = assertThrows(AwsException.class,
                () -> starting.get(ID, headers, uri("/api/v1/query", null)));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        verifyNoInteractions(starter);

        enforced.set(false);
        AwsException unreachable = assertThrows(AwsException.class,
                () -> starting.get(ID, headers, uri("/api/v1/query", null)));
        assertEquals("InternalServerException", unreachable.getErrorCode());
        verify(starter).ensureReady();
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
        assertEquals(Set.of(ApsController.class, ApsDataPlaneController.class), aps.credentialRequiredRestClasses());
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
