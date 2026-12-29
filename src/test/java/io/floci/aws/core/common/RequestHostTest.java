package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

class RequestHostTest {

    private static final URI HTTP2_URI =
            URI.create("https://e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:4566/hello.txt");

    @Test
    void prefersTheHostHeader() {
        assertEquals("viewer.example.test", RequestHost.of("viewer.example.test", HTTP2_URI));
    }

    @Test
    void fallsBackToTheUriAuthorityWithoutAHostHeader() {
        assertEquals("e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:4566", RequestHost.of(null, HTTP2_URI));
        assertEquals("e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:4566", RequestHost.of("  ", HTTP2_URI));
    }

    @Test
    void answersNullWithNeitherAHostHeaderNorAnAuthority() {
        assertNull(RequestHost.of(null, (URI) null));
        assertNull(RequestHost.of(null, URI.create("/relative/path")));
    }

    @Test
    void theOwnNamesAreNotThoseUnderThem() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(Optional.of("Floci.example.test"));
        when(config.baseUrl()).thenReturn("http://base.test:4566");
        for (String own : List.of("localhost", "localhost.floci.io:4566", "LOCALHOST.localstack.cloud",
                "floci.example.test.", "base.test:4566")) {
            assertTrue(RequestHost.isOwnName(own, config), own);
        }
        for (String other : List.of("shop.localhost.floci.io", "www.floci.example.test", "example.test", "floci.io")) {
            assertFalse(RequestHost.isOwnName(other, config), other);
        }
    }

    @Test
    void readsARequestContext() {
        UriInfo uriInfo = Mockito.mock(UriInfo.class);
        when(uriInfo.getRequestUri()).thenReturn(HTTP2_URI);
        ContainerRequestContext context = Mockito.mock(ContainerRequestContext.class);
        when(context.getUriInfo()).thenReturn(uriInfo);

        assertEquals("e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:4566", RequestHost.of(context));

        when(context.getHeaderString("Host")).thenReturn("viewer.example.test");
        assertEquals("viewer.example.test", RequestHost.of(context));
    }

    @Test
    void readsTheHttp2AuthorityOfAVertxRequest() {
        HttpServerRequest request = Mockito.mock(HttpServerRequest.class);
        when(request.authority()).thenReturn(
                HostAndPort.create("e1z2x3c4v5b6n7.cloudfront.localhost.floci.io", 4566));

        assertEquals("e1z2x3c4v5b6n7.cloudfront.localhost.floci.io:4566", RequestHost.of(request));

        when(request.getHeader("Host")).thenReturn("viewer.example.test");
        assertEquals("viewer.example.test", RequestHost.of(request));
    }

    @Test
    void answersNullForAVertxRequestWithoutAnAuthority() {
        assertNull(RequestHost.of(Mockito.mock(HttpServerRequest.class)));
    }
}
