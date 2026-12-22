package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which requests reach the data plane's internal prefix. */
class ApsDataPlaneRouteFilterTest {

    private static final String DIRECT = ApsDataPlaneRouteFilter.INTERNAL_PREFIX
            + "/workspaces/ws-1a2b3c4d-0000-4000-8000-000000000000/api/v1/query";

    private final ApsDataPlaneRouteFilter filter = new ApsDataPlaneRouteFilter(
            new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));

    /**
     * A request sent straight to the internal prefix reaches the data plane only when it is signed for {@code aps}:
     * one naming no credential, or signed for another service, is refused there, so there is no unsigned way in.
     */
    @Test
    void aRequestSentStraightToTheInternalPrefixIsRefusedUnlessItIsSignedForAps() {
        for (String authorization : Arrays.asList(null, signedFor("s3"))) {
            ContainerRequestContext refused = request(authorization);
            filter.filter(refused);
            verify(refused).abortWith(argThat(response -> response.getStatus() == 400));
            verify(refused, never()).setProperty(any(), any());
        }

        ContainerRequestContext signed = request(signedFor("aps"));
        filter.filter(signed);
        verify(signed, never()).abortWith(any());
        verify(signed).setProperty(SignedServiceRoute.INTERNAL_PREFIX_PROPERTY,
                ApsDataPlaneRouteFilter.INTERNAL_PREFIX);
    }

    private static String signedFor(String service) {
        return "AWS4-HMAC-SHA256 Credential=AKID/20261219/eu-west-1/" + service
                + "/aws4_request, SignedHeaders=host, Signature=x";
    }

    private static ContainerRequestContext request(String authorization) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn(DIRECT);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getHeaderString("Authorization")).thenReturn(authorization);
        return ctx;
    }
}
