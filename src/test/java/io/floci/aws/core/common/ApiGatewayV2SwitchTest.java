package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigateway.ApiGatewayController;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** One controller serves the operations of API Gateway and of API Gateway V2, each off with its own service. */
class ApiGatewayV2SwitchTest {

    @ParameterizedTest
    @CsvSource({"apigateway, /restapis, 0", "apigateway, /v2/apis, 1",
            "apigatewayv2, /restapis, 1", "apigatewayv2, /v2/apis, 0"})
    void anOperationIsOffWithItsOwnServiceAlone(String enabled, String path, int refusals) {
        ServiceConfigAccess services = mock(ServiceConfigAccess.class);
        when(services.isEnabled(enabled)).thenReturn(true);
        ServiceEnabledFilter filter = new ServiceEnabledFilter(services,
                new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(ApiGatewayController.class).when(filter.resourceInfo).getResourceClass();
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(uri.getPath()).thenReturn(path);
        when(ctx.getUriInfo()).thenReturn(uri);

        filter.filter(ctx);

        verify(ctx, times(refusals)).abortWith(any());
    }
}
