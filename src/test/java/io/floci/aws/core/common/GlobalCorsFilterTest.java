package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigateway.ApiGatewayCorsExclusion;
import io.floci.aws.services.iam.DerivedSigningKeyCorsExclusion;
import io.floci.aws.services.lambda.LambdaFunctionUrlCorsExclusion;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GlobalCorsFilterTest {

    // Deployed API Gateway stages own their CORS — the global filter must skip them (#1928).
    @ParameterizedTest
    @CsvSource({
            "/execute-api/abc123/prod/graphql",
            "/execute-api/abc123/prod/",
            "/_aws/execute-api/abc123/prod/graphql",
            "/restapis/abc123/prod/_user_request_/graphql",
            "/restapis/abc123/prod/_user_request_",
            // tolerant of the leading-slash-less form UriInfo.getPath() can return
            "execute-api/abc123/prod/graphql",
    })
    void deployedApiPathsAreExcludedFromGlobalCors(String path) {
        assertTrue(new ApiGatewayCorsExclusion().excludes(path));
    }

    // Management API and everything else keep Floci's global CORS handling.
    @ParameterizedTest
    @CsvSource({
            "/restapis/abc123/resources/xyz/methods/GET",
            "/restapis/abc123/deployments",
            "/restapis",
            "/my-bucket/key.txt",
            "/",
            "/_health",
    })
    void managementAndOtherPathsKeepGlobalCors(String path) {
        assertFalse(new ApiGatewayCorsExclusion().excludes(path));
    }

    @Test
    void nullPathIsNotDeployedApi() {
        assertFalse(new ApiGatewayCorsExclusion().excludes(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/execute-api/abc123/prod",
            "/_aws/execute-api/abc123/prod",
            "/restapis/abc123/prod/_user_request_/graphql",
            "/lambda-url/function-id",
            "lambda-url/function-id",
            "/_floci/iam/derived-signing-keys/derive",
            "_floci/iam/derived-signing-keys/derive"
    })
    void serviceOwnedAndKeyMaterialPathsNeverReceiveGlobalCors(String path) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.security().extraCorsAllowedOrigins()).thenReturn(Optional.of(List.of("*")));
        when(config.security().extraCorsAllowedHeaders()).thenReturn(Optional.empty());
        when(config.security().extraCorsExposeHeaders()).thenReturn(Optional.empty());
        GlobalCorsFilter filter = new GlobalCorsFilter(() -> config,
                List.of(new ApiGatewayCorsExclusion(), new DerivedSigningKeyCorsExclusion(),
                        new LambdaFunctionUrlCorsExclusion()));
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        ContainerResponseContext response = mock(ContainerResponseContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getPath()).thenReturn(path);
        when(request.getMethod()).thenReturn("OPTIONS");
        when(request.getHeaderString("Origin")).thenReturn("https://browser.example");
        when(request.getHeaderString("Access-Control-Request-Method")).thenReturn("POST");

        filter.filter(request);
        filter.filter(request, response);

        verify(request, never()).abortWith(any());
        verifyNoInteractions(response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/restapis", "/my-bucket/key.txt", "/"})
    void ownerExclusionsLeaveOrdinaryGlobalPreflightsEnabled(String path) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.security().extraCorsAllowedOrigins()).thenReturn(Optional.of(List.of("*")));
        when(config.security().extraCorsAllowedHeaders()).thenReturn(Optional.empty());
        when(config.security().extraCorsExposeHeaders()).thenReturn(Optional.empty());
        GlobalCorsFilter filter = new GlobalCorsFilter(() -> config,
                List.of(new ApiGatewayCorsExclusion(), new DerivedSigningKeyCorsExclusion(),
                        new LambdaFunctionUrlCorsExclusion()));
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getPath()).thenReturn(path);
        when(request.getMethod()).thenReturn("OPTIONS");
        when(request.getHeaderString("Origin")).thenReturn("https://browser.example");
        when(request.getHeaderString("Access-Control-Request-Method")).thenReturn("POST");

        filter.filter(request);

        ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
        verify(request).abortWith(response.capture());
        assertEquals(204, response.getValue().getStatus());
        assertEquals("*", response.getValue().getHeaderString("Access-Control-Allow-Origin"));
    }
}
