package io.floci.aws.core.common;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.impl.HttpUtils;
import io.vertx.core.internal.http.HttpServerRequestInternal;
import io.vertx.core.internal.http.HttpServerRequestWrapper;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

class RequestTargetsTest {

    private String scheme = "http";
    private HostAndPort authority = HostAndPort.create("host", 4566);
    private String target;

    @ParameterizedTest
    @ValueSource(strings = {"/", "/a/b?x=1", "//a", "/a%23b", "/a?u=http://host/b", "/a;b=c/\u0085", "*",
            "http://host", "http://host/", "http://host:8443/a?x=1", "http://[::1]:4566/a"})
    void aTargetOfTheHttpSpecification(String target) {
        this.target = target;
        assertTrue(RequestTargets.isWellFormed(request()));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "a/b", "?x=1", "**", "/a#b", "/a?x=1#b", "#", "host:4566", "http:/a", "http:///a",
            "http://host?x=1", "http://host#a", "http://host\\a/b", "http://user@host/a", "http://host/a#b",
            "HTTP://host/a", "https://host/a", "ftp://host/a", "a://host/b"})
    void noTargetOfTheHttpSpecification(String target) {
        this.target = target;
        assertFalse(RequestTargets.isWellFormed(request()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https", "HTTPS", "wss", "h2c+x-1.0"})
    void aWholeUriNamesTheSchemeOfTheRequest(String scheme) {
        this.scheme = scheme;
        for (String served : List.of("/a", scheme + "://host/a")) {
            target = served;
            assertTrue(RequestTargets.isWellFormed(request()), served);
        }

        target = "http://host/a";
        assertFalse(RequestTargets.isWellFormed(request()));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "1a", "a b", "a:b", "http://host/b?"})
    void aSchemeIsOne(String scheme) {
        this.scheme = scheme;
        target = "/a";
        assertFalse(RequestTargets.isWellFormed(request()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "host", "a_b.host", "127.0.0.1", "[::1]", "[fe80::1%25eth0]"})
    void aHostIsOne(String host) {
        authority = HostAndPort.create(host, 4566);
        target = "/a";
        assertTrue(RequestTargets.isWellFormed(request()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"host/b", "host/b?x=", "host?x=", "host#b", "host\\b", "user@host", "a host",
            "http://host"})
    void noHostAlone(String host) {
        authority = HostAndPort.create(host, 4566);
        for (String each : List.of("/a", "*", "http://host/a")) {
            target = each;
            assertFalse(RequestTargets.isWellFormed(request()), each);
        }
    }

    @Test
    void aRequestMayNameNoHost() {
        authority = null;
        for (String each : List.of("/a", "http://host/a")) {
            target = each;
            assertTrue(RequestTargets.isWellFormed(request()), each);
        }
    }

    /** A served target has one path and query, in the request and in its URI. */
    @Test
    void theRouterAndTheRestLayerReadAServedTargetAlike() {
        List<String> differing = new ArrayList<>();
        AtomicInteger served = new AtomicInteger();
        Vertx vertx = Vertx.vertx();
        try {
            Router router = Router.router(vertx);
            new RequestTargets().register(router);
            router.route().handler(context -> {
                HttpServerRequest request = context.request();
                served.incrementAndGet();
                try {
                    URI uri = new URI(request.absoluteURI());
                    String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
                    if (!path.equals(request.path()) || !Objects.equals(uri.getRawQuery(), request.query())) {
                        differing.add(scheme + " " + authority + " " + target);
                    }
                } catch (URISyntaxException e) {
                    // The REST layer serves no request whose URI it can't read.
                }
            });
            HttpServerRequest request = request();
            for (String own : List.of("http", "https", "HTTPS", "wss", "http://host/b?")) {
                compareTargets(own, "host", 4, () -> router.handle(request));
            }
            for (String host : List.of("", "[::1]", "host/b", "host/b?", "host?", "host#", "host\\", "user@host")) {
                compareTargets("http", host, 2, () -> router.handle(request));
            }
        } finally {
            vertx.close();
        }
        assertEquals(List.of(), differing);
        assertTrue(served.get() > 0);
    }

    /** Sends every target of up to {@code longest} pieces. */
    private void compareTargets(String own, String host, int longest, Runnable send) {
        scheme = own;
        authority = HostAndPort.create(host, 4566);
        Set<String> pieces = new LinkedHashSet<>(List.of("/", "a", "..", "*", "?", "#", "@", "\\", "://",
                "http://", "HTTP://", "https://", own + "://"));
        List<String> targets = List.of("");
        for (int length = 1; length <= longest; length++) {
            targets = targets.stream().flatMap(start -> pieces.stream().map(start::concat)).toList();
            for (String each : targets) {
                target = each;
                send.run();
            }
        }
    }

    private HttpServerRequest request() {
        return new Sent(mock(HttpServerRequestInternal.class),
                mock(HttpServerResponse.class, withSettings().stubOnly().defaultAnswer(RETURNS_SELF)));
    }

    /** The request with the target, scheme and host of the case, its path and query as Vert.x reads them. */
    private final class Sent extends HttpServerRequestWrapper {

        private final HttpServerResponse response;

        Sent(HttpServerRequestInternal request, HttpServerResponse response) {
            super(request);
            this.response = response;
        }

        @Override
        public String uri() {
            return target;
        }

        @Override
        public String path() {
            return HttpUtils.parsePath(target);
        }

        @Override
        public String query() {
            return HttpUtils.parseQuery(target);
        }

        @Override
        public String scheme() {
            return scheme;
        }

        @Override
        public boolean isSSL() {
            return "https".equals(scheme);
        }

        @Override
        public HostAndPort authority() {
            return authority;
        }

        @Override
        public SocketAddress remoteAddress() {
            return SocketAddress.inetSocketAddress(4566, "127.0.0.1");
        }

        @Override
        public boolean isValidAuthority() {
            return true;
        }

        @Override
        public HttpServerResponse response() {
            return response;
        }
    }
}
