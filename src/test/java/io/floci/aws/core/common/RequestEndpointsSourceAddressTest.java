package io.floci.aws.core.common;

import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.iam.PrincipalOrganization;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A request is routed through a gateway endpoint by the address its connection was made from, and by nothing it says
 * of itself: a header that names a guest's address ({@code X-Forwarded-For}, {@code Forwarded}, {@code X-Real-IP},
 * {@code Host}) gives a request from elsewhere neither the guest's endpoint nor a key of one.
 */
class RequestEndpointsSourceAddressTest {

    private static final String ACCOUNT = "111111111111";
    private static final String GUEST = "10.0.1.25";
    private static final ClientVpc VPC = new ClientVpc(ACCOUNT, "us-east-1", "vpc-1");
    private static final RequestEndpoint ENDPOINT = new RequestEndpoint("vpce-1", "vpc-1", null, GUEST, ACCOUNT, null,
            null, null);

    @Test
    void aHeaderNamingAGuestsAddressRoutesNothing() {
        GatewayEndpointSource source = mock(GatewayEndpointSource.class);
        when(source.gatewayEndpoints(any(), anyString(), anyString())).thenReturn(List.of(ENDPOINT));
        RequestEndpoints endpoints = endpointsWhereTheGuestIsInItsVpc(source);

        RequestConnection forged = RequestConnection.of(requestFrom("127.0.0.1", true));

        assertEquals("127.0.0.1", forged.sourceIp());
        assertEquals(List.of(), forged.headerKeys().keySet().stream()
                .filter(key -> key.toLowerCase().contains("vpc")).toList());
        assertNull(endpoints.route(forged, "s3:GetObject", "us-east-1").endpoint());
        verify(source, never()).gatewayEndpoints(any(), anyString(), anyString());

        RequestConnection fromTheGuest = RequestConnection.of(requestFrom(GUEST, false));
        assertEquals(ENDPOINT, endpoints.route(fromTheGuest, "s3:GetObject", "us-east-1").endpoint());
    }

    /** A request from {@code address}, every header that could name another naming the guest's when {@code forging}. */
    private static HttpServerRequest requestFrom(String address, boolean forging) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(54321, address));
        if (forging) {
            when(request.getHeader("X-Forwarded-For")).thenReturn(GUEST);
            when(request.getHeader("Forwarded")).thenReturn("for=" + GUEST);
            when(request.getHeader("X-Real-IP")).thenReturn(GUEST);
            when(request.getHeader("Host")).thenReturn(GUEST);
            when(request.authority()).thenReturn(null);
        }
        return request;
    }

    @SuppressWarnings("unchecked")
    private static RequestEndpoints endpointsWhereTheGuestIsInItsVpc(GatewayEndpointSource source) {
        ClientVpcs clientVpcs = mock(ClientVpcs.class);
        when(clientVpcs.of(anyString())).thenReturn(Optional.empty());
        when(clientVpcs.of(GUEST)).thenReturn(Optional.of(VPC));
        Instance<GatewayEndpointSource> sources = mock(Instance.class);
        when(sources.iterator()).thenAnswer(call -> List.of(source).iterator());
        Instance<PrincipalOrganization> organizations = mock(Instance.class);
        when(organizations.isResolvable()).thenReturn(false);
        return new RequestEndpoints(clientVpcs, sources, organizations);
    }
}
