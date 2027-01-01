package io.floci.aws.core.common;

import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.vertx.http.HttpServer;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Forwarding headers the relay carries over a connection whose peer Quarkus is set to trust: they say nothing of the
 * request, and the routes behind the relay find them under their own names.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ForwardedHeaderRelayTest {

    private static final String SEEN = "x-seen";
    private static final List<String> FORWARDED = List.of(
            "X-Forwarded-For", "192.0.2.7, 192.0.2.8", "X-Forwarded-For", "192.0.2.9", "X-Forwarded-Proto", "https",
            "X-Forwarded-Ssl", "on", "X-Forwarded-Port", "8443", "X-Front-Host", "front.example.com");

    private final HttpServer listener = mock(HttpServer.class);
    private final TlsProxyServer tlsProxy = mock(TlsProxyServer.class);
    private final BridgeGatewayRelay bridgeRelay = mock(BridgeGatewayRelay.class);
    private Vertx vertx;
    private ForwardedHeaderRelay relay;
    private int port;

    @BeforeEach
    void serve() throws Exception {
        vertx = Vertx.vertx();
        ProxyConfig proxy = RequestTransportTest.proxyConfig(Map.of("proxy-address-forwarding", "true",
                "allow-x-forwarded", "true", "enable-forwarded-host", "true", "forwarded-host-header", "X-Front-Host",
                "trusted-proxies", "127.0.0.1"));
        serve(proxy);
    }

    private void serve(ProxyConfig proxy) throws Exception {
        relay = new ForwardedHeaderRelay(proxy, listener, tlsProxy, bridgeRelay);
        Router router = Router.router(vertx);
        router.route().handler(context -> context.response().putHeader(SEEN, seen(context.request())).end());
        relay.register(router);
        port = vertx.createHttpServer()
                .requestHandler(new RequestTransportTest.OffTheApplication(proxy, vertx).forwarding(router))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                .get(10, TimeUnit.SECONDS).actualPort();
    }

    @AfterEach
    void stop() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void whatTheRelayCarriesSaysNothingOfTheRequest() throws Exception {
        String headers = "192.0.2.7, 192.0.2.8|192.0.2.9 https on 8443 front.example.com";

        assertEquals("192.0.2.7 https front.example.com:8443 " + headers, get(FORWARDED));
        assertEquals("127.0.0.1 http 127.0.0.1:" + port + " " + headers, get(carried(relay)));
    }

    @Test
    void aRequestsHeadersKeepTheirValuesAndTheirOrder() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap().add("x-forwarded-for", "192.0.2.7")
                .add("X-Own", "kept").add("X-Forwarded-For", "192.0.2.8").add("Forwarded", "for=192.0.2.9");

        relay.carry(headers);

        assertEquals(Set.of("X-Own", ForwardedHeaderRelay.HEADER), headers.names());
        assertEquals("kept", headers.get("X-Own"));
        assertEquals(List.of("192.0.2.7", "192.0.2.8", "for=192.0.2.9"), headers.getAll(ForwardedHeaderRelay.HEADER)
                .stream().map(value -> value.substring(value.indexOf(':') + 1)).toList());
    }

    /** One without the secret of this start says nothing and doesn't reach a route either. */
    @Test
    void aValueWithoutTheSecretIsDropped() throws Exception {
        String nothing = "127.0.0.1 http 127.0.0.1:" + port + " -";

        assertEquals(nothing, get(carried(new ForwardedHeaderRelay(RequestTransportTest.proxyConfig(Map.of()),
                listener, tlsProxy, bridgeRelay))));
        for (String value : List.of("", " ", ":", "X-Forwarded-For:192.0.2.7", " X-Forwarded-For:192.0.2.7",
                relay.carried("X-Forwarded-For", "192.0.2.7").substring(1), relay.carried("", "192.0.2.7"))) {
            assertEquals(nothing, get(List.of(ForwardedHeaderRelay.HEADER, value)), value);
        }
    }

    /** The scheme of an HTTP/2 request is read from the headers again. */
    @Test
    void overHttp2NoHeaderComesBack() throws Exception {
        for (PlainHttp2.Start start : PlainHttp2.Start.values()) {
            String seen = PlainHttp2.get(port, start, "http", "/", Map.of(ForwardedHeaderRelay.HEADER
                    .toLowerCase(Locale.ROOT), relay.carried("X-Forwarded-Proto", "https"))).headers().get(SEEN);

            assertEquals("127.0.0.1 http localhost:" + port + " -", seen, start.name());
        }
    }

    @Test
    void overHttp2AHeaderComesBackWhereNoneIsReadForTheScheme() throws Exception {
        serve(RequestTransportTest.proxyConfig(Map.of()));

        for (PlainHttp2.Start start : PlainHttp2.Start.values()) {
            String seen = PlainHttp2.get(port, start, "http", "/", Map.of(ForwardedHeaderRelay.HEADER
                    .toLowerCase(Locale.ROOT), relay.carried("X-Forwarded-Proto", "https"))).headers().get(SEEN);

            assertEquals("127.0.0.1 http localhost:" + port + " https", seen, start.name());
        }
    }

    /** A proxy in front of Floci that sends its own headers stays the one the address is taken from. */
    @Test
    void aTrustedProxysOwnHeadersStillCount() throws Exception {
        assertEquals("192.0.2.7 http 127.0.0.1:" + port + " 192.0.2.7|192.0.2.9", get(List.of(
                "X-Forwarded-For", "192.0.2.7", ForwardedHeaderRelay.HEADER,
                relay.carried("X-Forwarded-For", "192.0.2.9"))));
    }

    @Test
    void onlyForwardingHeadersTravelThatWay() {
        for (String name : List.of("Forwarded", "x-forwarded-for", "X-Forwarded-Ssl", "X-Forwarded-Trusted-Proxy",
                "x-front-host", "X-Forwarded-Prefix")) {
            assertTrue(relay.carries(name), name);
        }
        for (String name : List.of("Host", "Via", "X-Real-Ip", "X-Forwarded", "Authorization")) {
            assertFalse(relay.carries(name), name);
        }
    }

    /** Floci's listener is a port and an address of this host: another process can have either one. */
    @Test
    void onlyAConnectionToFlocisListenerReachesIt() throws Exception {
        InetAddress own = InetAddress.getByName("127.0.0.1");
        when(listener.getPort()).thenReturn(4510);
        when(tlsProxy.reservesPort(4566)).thenReturn(true);
        when(tlsProxy.listensOnOwn(own)).thenReturn(true);

        assertFalse(relay.reaches(own, 4510, null));
        when(tlsProxy.apiListensOnOwn(own)).thenReturn(true);
        assertTrue(relay.reaches(own, 4510, null));
        assertTrue(relay.reaches(own, 4566, null));
        assertFalse(relay.reaches(own, 4567, null));
        assertFalse(relay.reaches(InetAddress.getByName("127.0.0.2"), 4566, null));
    }

    /** Over TLS the proxy says whether the name leads to Floci: a load balancer can have it on the same port. */
    @Test
    void overTlsTheNameHasToLeadToFlociToo() throws Exception {
        InetAddress own = InetAddress.getByName("127.0.0.1");
        when(tlsProxy.reservesPort(443)).thenReturn(true);
        when(tlsProxy.servesApiOverTls(443, "localhost")).thenReturn(true);
        when(tlsProxy.listensOnOwn(own)).thenReturn(true);

        assertTrue(relay.reaches(own, URI.create("https://localhost/")));
        assertFalse(relay.reaches(own, URI.create("https://balancer.example.test/")));
        assertFalse(relay.reaches(InetAddress.getByName("127.0.0.2"), URI.create("https://localhost/")));
        assertTrue(relay.reaches(own, URI.create("http://balancer.example.test:443/")));
        assertFalse(relay.reaches(own, URI.create("http://localhost/")));
    }

    /** Quarkus can serve HTTPS itself, without the proxy: that port is Floci's under any name, and no plain one. */
    @Test
    void quarkussOwnHttpsPortIsFlocisToo() throws Exception {
        InetAddress own = InetAddress.getByName("127.0.0.1");
        when(listener.getPort()).thenReturn(4566);
        when(listener.getSecurePort()).thenReturn(8443);
        when(tlsProxy.apiListensOnOwn(own)).thenReturn(true);

        assertTrue(relay.reaches(own, URI.create("https://floci.example.test:8443/")));
        assertFalse(relay.reaches(InetAddress.getByName("127.0.0.2"), URI.create("https://localhost:8443/")));
        assertFalse(relay.reaches(own, URI.create("https://localhost:4566/")));
        assertFalse(relay.reaches(own, URI.create("http://localhost:8443/")));
    }

    /** On a loopback Floci the bridge relay has the same ports on the gateway address, with the proxy and without. */
    @Test
    void whereTheBridgeRelayListensIsFlocisToo() throws Exception {
        InetAddress gateway = InetAddress.getByName("172.17.0.1");
        when(listener.getPort()).thenReturn(4510);
        when(tlsProxy.reservesPort(443)).thenReturn(true);
        when(tlsProxy.servesApiOverTls(443, "localhost")).thenReturn(true);
        assertFalse(relay.reaches(gateway, 4510, null));
        assertFalse(relay.reaches(gateway, 443, "localhost"));

        when(bridgeRelay.listensOn(gateway, 4510)).thenReturn(true);
        when(bridgeRelay.listensOn(gateway, 443)).thenReturn(true);
        assertTrue(relay.reaches(gateway, 4510, null));
        assertTrue(relay.reaches(gateway, 443, "localhost"));
        assertFalse(relay.reaches(gateway, 443, "balancer.example.test"));
        assertFalse(relay.reaches(InetAddress.getByName("172.17.0.2"), 4510, null));
    }

    private static List<String> carried(ForwardedHeaderRelay by) {
        return Stream.iterate(0, at -> at < FORWARDED.size(), at -> at + 2).flatMap(at -> Stream.of(
                ForwardedHeaderRelay.HEADER, by.carried(FORWARDED.get(at), FORWARDED.get(at + 1)))).toList();
    }

    /** The address, scheme and host of {@code request} and the forwarding headers it has, "-" for none. */
    private static String seen(HttpServerRequest request) {
        List<String> names = List.of("X-Forwarded-For", "X-Forwarded-Proto", "X-Forwarded-Ssl", "X-Forwarded-Port",
                "X-Front-Host", ForwardedHeaderRelay.HEADER);
        String headers = String.join(" ", names.stream().map(name -> request.headers().getAll(name))
                .filter(values -> !values.isEmpty()).map(values -> String.join("|", values)).toList());
        return String.join(" ", request.remoteAddress().host(), request.scheme(), request.authority().toString(),
                headers.isEmpty() ? "-" : headers);
    }

    private String get(List<String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"));
        for (int at = 0; at < headers.size(); at += 2) {
            request.header(headers.get(at), headers.get(at + 1));
        }
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).headers().firstValue(SEEN)
                    .orElseThrow();
        }
    }
}
