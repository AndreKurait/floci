package io.floci.aws.core.common;

import io.floci.aws.testing.RawHttpResponse;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The target of a request, as a raw socket sends it: an HTTP client sends none but those of RFC 9112. */
@QuarkusTest
class RequestTargetsIntegrationTest {

    private static final String PAGE = "/_floci/health";

    @ParameterizedTest
    @ValueSource(strings = {PAGE, PAGE + "?u=https://localhost/a", "http://localhost" + PAGE})
    void aRequestForOnePathIsServed(String target) throws IOException {
        assertEquals(200, exchange("GET " + target).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {PAGE + "#", PAGE + "#a", PAGE + "?x=1#a", "http://localhost" + PAGE + "#a",
            "http://localhost#" + PAGE, "http://localhost?x=" + PAGE, "http://localhost\\" + PAGE,
            "http://user@localhost" + PAGE, "a://localhost" + PAGE, "https://localhost" + PAGE,
            "HTTP://localhost" + PAGE, "Http://localhost" + PAGE})
    void aTargetOfAnotherFormIsRefused(String target) throws IOException {
        RawHttpResponse response = exchange("GET " + target);

        assertEquals("400 ", response.status() + " " + response.body());
    }

    /** The router answers these, as no route of Floci's stands for them. */
    @ParameterizedTest
    @ValueSource(strings = {"GET a", "GET http:" + PAGE, "OPTIONS *", "CONNECT localhost:4566"})
    void aTargetWithoutAPathIsNotFound(String methodAndTarget) throws IOException {
        assertEquals(404, exchange(methodAndTarget).status());
    }

    @Test
    void aWebSocketHandshakeForAnotherFormIsRefused() throws IOException {
        assertEquals(400, exchange("GET " + PAGE + "#a", "Connection: Upgrade, close", "Upgrade: websocket",
                "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==").status());
    }

    /** An HTTP/2 request names its scheme itself. */
    @ParameterizedTest
    @EnumSource(PlainHttp2.Start.class)
    void overHttp2Too(PlainHttp2.Start start) throws Exception {
        assertEquals(200, overHttp2(start, "http", PAGE));
        assertEquals(400, overHttp2(start, "http", PAGE + "#a"));
        assertEquals(400, overHttp2(start, "http", "a://localhost" + PAGE));
        if (start != PlainHttp2.Start.UPGRADE_REQUEST) {
            assertEquals(200, overHttp2(start, "https", PAGE));
            assertEquals(400, overHttp2(start, "http://localhost/a?", PAGE));
        }
    }

    private static int overHttp2(PlainHttp2.Start start, String scheme, String target) throws Exception {
        return PlainHttp2.get(RestAssured.port, start, scheme, target, Map.of()).status();
    }

    private static RawHttpResponse exchange(String methodAndTarget, String... headers) throws IOException {
        List<String> lines = headers.length == 0 ? List.of("Connection: close") : List.of(headers);
        return RawHttpResponse.exchange(RestAssured.port, methodAndTarget + " HTTP/1.1\r\nHost: localhost\r\n"
                + String.join("\r\n", lines) + "\r\n\r\n");
    }
}
