package io.floci.aws.core.common;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    private Vertx vertx;
    private ForwardedHeaderRelay relay;
    private int port;

    @BeforeEach
    void serve() throws Exception {
        vertx = Vertx.vertx();
        ProxyConfig proxy = RequestTransportTest.proxyConfig(Map.of("proxy-address-forwarding", "true",
                "allow-x-forwarded", "true", "enable-forwarded-host", "true", "forwarded-host-header", "X-Front-Host",
                "trusted-proxies", "127.0.0.1"));
        relay = new ForwardedHeaderRelay(proxy);
        Router router = Router.router(vertx);
        router.route().handler(context -> context.response().putHeader(SEEN, seen(context.request())).end());
        relay.register(router);
        HttpServer server = vertx.createHttpServer()
                .requestHandler(new RequestTransportTest.OffTheApplication(proxy, vertx).forwarding(router));
        port = server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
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

    /** One without the secret of this start says nothing and doesn't reach a route either. */
    @Test
    void aValueWithoutTheSecretIsDropped() throws Exception {
        String nothing = "127.0.0.1 http 127.0.0.1:" + port + " -";

        assertEquals(nothing, get(carried(new ForwardedHeaderRelay(RequestTransportTest.proxyConfig(Map.of())))));
        for (String value : List.of("", " ", ":", "X-Forwarded-For:192.0.2.7", " X-Forwarded-For:192.0.2.7",
                relay.carried("X-Forwarded-For", "192.0.2.7").substring(1), relay.carried("", "192.0.2.7"))) {
            assertEquals(nothing, get(List.of(ForwardedHeaderRelay.HEADER, value)), value);
        }
    }

    /** Floci sends none over HTTP/2, where the scheme is read from the headers again. */
    @Test
    void overHttp2NoHeaderComesBack() throws Exception {
        for (PlainHttp2.Start start : PlainHttp2.Start.values()) {
            String seen = PlainHttp2.get(port, start, "http", "/", Map.of(ForwardedHeaderRelay.HEADER
                    .toLowerCase(Locale.ROOT), relay.carried("X-Forwarded-Proto", "https"))).headers().get(SEEN);

            assertEquals("127.0.0.1 http localhost:" + port + " -", seen, start.name());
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
