package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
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
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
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
    void anIpAddressInAnySpellingIsFlociOwn() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.baseUrl()).thenReturn("http://base.test:4566");
        for (String own : List.of("127.0.0.1", "127.0.0.1:4566", "10.1.2.3", "127.1", "0x7f.0.0.1", "2130706433",
                "[::1]", "[::1]:4566", "::1")) {
            assertTrue(RequestHost.isOwnName(own, config), own);
        }
        assertFalse(RequestHost.isOwnName("shop.example.test", config));
    }

    @Test
    void aConfiguredDnsSuffixIsNoOwnNameSoACustomDomainMayTakeIt() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.baseUrl()).thenReturn("http://base.test:4566");
        when(config.dns().extraSuffixes()).thenReturn(Optional.of(List.of("extra.test")));

        assertFalse(RequestHost.isOwnName("extra.test:4566", config));
        assertFalse(RequestHost.isOwnName("shop.extra.test", config));
        assertTrue(RequestHost.isEmulatorHost("extra.test", config));
        assertTrue(RequestHost.isEmulatorHost("shop.extra.test", config));
    }

    @Test
    void theDockerHostNameIsOwnButNotItsSubdomains() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.baseUrl()).thenReturn("http://base.test:4566");

        assertTrue(RequestHost.isOwnName("host.docker.internal:4566", config));
        assertFalse(RequestHost.isOwnName("shop.host.docker.internal", config));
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

    // host [ ":" port ], RFC 3986, section 3.2. The RFC allows a port without digits and an empty host, which are
    // left as they are here.
    @ParameterizedTest
    @CsvSource({
            "a.test, a.test",
            "a.test:4566, a.test",
            "127.0.0.1:80, 127.0.0.1",
            "[::1], [::1]",
            "[::1]:4566, [::1]",
            "a.test:, a.test:",
            ":80, :80",
            "a.test:x, a.test:x",
            "a.test:45x6, a.test:45x6"
    })
    void cutsThePortOffAHost(String host, String expected) {
        assertEquals(expected, RequestHost.withoutPort(host));
    }
}
