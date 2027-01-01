package io.floci.aws.core.common;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InjectableInstance;
import io.quarkus.vertx.http.XForwardedForSelector;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Requests on a plain connection, through the handlers Quarkus puts before Floci's: only a forwarding header of a
 * trusted proxy makes one count as sent over TLS.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RequestTransportTest {

    private static final String PROXY = "127.0.0.2";
    private static final String CLIENT = "127.0.0.3";
    private static final Map<String, String> NO_HEADER = Map.of();
    private static final Map<String, String> HTTPS_FORWARDED = Map.of("forwarded", "for=192.0.2.10;proto=https");
    private static final Map<String, String> HTTP_FORWARDED = Map.of("forwarded", "for=192.0.2.10;proto=http");
    private static final Map<String, String> NO_SCHEME_FORWARDED = Map.of("forwarded", "for=192.0.2.10");
    private static final Map<String, String> TRUST_CLAIMED = Map.of("forwarded", "for=192.0.2.10;proto=https",
            "x-forwarded-trusted-proxy", "true");

    private Vertx vertx;
    private int port;

    @BeforeEach
    void start() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void stop() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void withoutProxySettingsNothingTheClientSaysCounts() throws Exception {
        serve(Map.of());

        for (PlainHttp2.Start start : PlainHttp2.Start.values()) {
            assertFalse(http2(PROXY, start, "https", NO_HEADER), start.name());
            assertFalse(http2(PROXY, start, "https", TRUST_CLAIMED), start.name());
            assertFalse(http2(PROXY, start, "http", HTTPS_FORWARDED), start.name());
        }
        assertFalse(http1(PROXY, HTTPS_FORWARDED));
    }

    @Test
    void aTrustedProxysHeaderCounts() throws Exception {
        serve(Map.of("proxy-address-forwarding", "true", "allow-forwarded", "true", "trusted-proxies", PROXY));

        for (PlainHttp2.Start start : PlainHttp2.Start.values()) {
            for (String scheme : new String[] {"http", "https"}) {
                String message = start + " naming " + scheme;
                assertTrue(http2(PROXY, start, scheme, HTTPS_FORWARDED), message);
                assertFalse(http2(PROXY, start, scheme, HTTP_FORWARDED), message);
                assertFalse(http2(PROXY, start, scheme, NO_SCHEME_FORWARDED), message);
                assertFalse(http2(PROXY, start, scheme, NO_HEADER), message);
            }
        }
        assertTrue(http1(PROXY, HTTPS_FORWARDED));
        assertFalse(http1(PROXY, HTTP_FORWARDED));
    }

    @Test
    void anotherPeersHeaderDoesNotCount() throws Exception {
        serve(Map.of("proxy-address-forwarding", "true", "allow-forwarded", "true", "trusted-proxies", PROXY));

        for (PlainHttp2.Start start : PlainHttp2.Start.values()) {
            assertFalse(http2(CLIENT, start, "https", HTTPS_FORWARDED), start.name());
            assertFalse(http2(CLIENT, start, "https", TRUST_CLAIMED), start.name());
            assertFalse(http2(CLIENT, start, "https", NO_HEADER), start.name());
        }
        assertFalse(http1(CLIENT, HTTPS_FORWARDED));
    }

    @Test
    void aHeaderTheSettingsDoNotAllowDoesNotCount() throws Exception {
        serve(Map.of("proxy-address-forwarding", "true", "allow-x-forwarded", "true", "trusted-proxies", PROXY));

        assertFalse(http2(PROXY, PlainHttp2.Start.PRIOR_KNOWLEDGE, "https", HTTPS_FORWARDED));
        assertTrue(http2(PROXY, PlainHttp2.Start.PRIOR_KNOWLEDGE, "https", Map.of("x-forwarded-proto", "https")));
    }

    private boolean http2(String from, PlainHttp2.Start start, String scheme, Map<String, String> headers)
            throws Exception {
        return secure(PlainHttp2.get(from, port, start, scheme, "localhost:" + port, "/", headers).status());
    }

    private boolean http1(String from, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"));
        headers.forEach(request::header);
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .localAddress(InetAddress.getByName(from)).build()) {
            return secure(client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    private static boolean secure(int status) {
        assertEquals(status == 200 ? 200 : 403, status);
        return status == 200;
    }

    /** A plain listener behind Quarkus's proxy handler, set as {@code settings}: 200 to a secure request, else 403. */
    private void serve(Map<String, String> settings) throws Exception {
        RequestTransport transport = new OffTheApplication(proxyConfig(settings), vertx);
        Router router = Router.router(vertx);
        router.route().handler(context -> context.response()
                .setStatusCode(RequestTransport.isSecure(context.request(), transport) ? 200 : 403).end());
        HttpServer server = vertx.createHttpServer().requestHandler(transport.forwarding(router));
        port = server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                .get(10, TimeUnit.SECONDS).actualPort();
    }

    /** {@code quarkus.http.proxy} with the given settings and the defaults of the others. */
    static ProxyConfig proxyConfig(Map<String, String> settings) {
        String prefix = "quarkus.http.proxy";
        return new SmallRyeConfigBuilder().addDefaultInterceptors()
                .withMapping(ProxyConfig.class, prefix)
                .withSources(new PropertiesConfigSource(settings.entrySet().stream().collect(
                        Collectors.toMap(setting -> prefix + "." + setting.getKey(), Map.Entry::getValue)),
                        "request-transport-test", 400))
                .build().getConfigMapping(ProxyConfig.class, prefix);
    }

    /** Quarkus asks the running application for a bean that picks the address of X-Forwarded-For; here is none. */
    static final class OffTheApplication extends RequestTransport {

        OffTheApplication(ProxyConfig proxy, Vertx vertx) {
            super(proxy, vertx);
        }

        @Override
        @SuppressWarnings("unchecked")
        Handler<HttpServerRequest> forwarding(Handler<HttpServerRequest> next) {
            ArcContainer container = mock(ArcContainer.class);
            InjectableInstance<XForwardedForSelector> selectors = mock(InjectableInstance.class);
            when(container.select(XForwardedForSelector.class)).thenReturn(selectors);
            when(selectors.isUnsatisfied()).thenReturn(true);
            try (MockedStatic<Arc> arc = mockStatic(Arc.class, withSettings().mockMaker(MockMakers.INLINE))) {
                arc.when(Arc::requireContainer).thenReturn(container);
                return super.forwarding(next);
            }
        }
    }
}
