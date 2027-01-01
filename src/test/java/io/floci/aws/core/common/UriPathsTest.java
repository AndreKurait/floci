package io.floci.aws.core.common;

import io.vertx.core.internal.net.RFC3986;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UriPathsTest {

    @Test
    void dotSegmentsGoAndRepeatedSlashesStay() {
        assertEquals("/a/c", UriPaths.withoutDotSegments("/a/./b/../c"));
        assertEquals("/a/", UriPaths.withoutDotSegments("/a/b/.."));
        assertEquals("/a/b/", UriPaths.withoutDotSegments("/a/b/."));
        assertEquals("/a", UriPaths.withoutDotSegments("/./a"));
        assertEquals("/a", UriPaths.withoutDotSegments("/../a"));
        assertEquals("/a/b/", UriPaths.withoutDotSegments("/a/b/"));
        assertEquals("/", UriPaths.withoutDotSegments("/"));
        assertEquals("/a//b", UriPaths.withoutDotSegments("/a//b"));
        assertEquals("//a", UriPaths.withoutDotSegments("//a"));
        assertEquals("/a/%2e%2e/b", UriPaths.withoutDotSegments("/a/%2e%2e/b"));
    }

    @Test
    void aNormalizedPathHasNoEncodedUnreservedCharacters() {
        assertEquals("/admin/~a-b_c.d", UriPaths.normalized("/%61dmin/%7Ea%2Db%5fc%2ed"));
        assertEquals("/b", UriPaths.normalized("/a/%2e%2E/b"));
        assertEquals("/b", UriPaths.normalized("/a/.%2e/b"));
        assertEquals("/a%2F..%2Fb", UriPaths.normalized("/a%2f..%2fb"));
        assertEquals("/%C3%BC", UriPaths.normalized("/%c3%bC"));
        assertEquals("/%252e%252e/b", UriPaths.normalized("/%252e%252e/b"), "decoded once");
        assertEquals("/a%", UriPaths.normalized("/a%"));
        assertEquals("/a%2", UriPaths.normalized("/a%2"));
        assertEquals("/a%zz", UriPaths.normalized("/a%zz"));
        assertEquals("", UriPaths.normalized(""));
        assertNull(UriPaths.normalized(null));
    }

    @ParameterizedTest
    @CsvSource({"/, /", "//, /", "/a/b, /a/b", "/a//b/, /a/b/", "/a/b%2F, /a/b/", "/a%2Fb, /a/b",
            "/a%2f%2Fb//c, /a/b/c", "/a;x/b, /a;x/b", "/a%3Bx, /a;x", "/a+b%20c, /a+b c",
            "/%61/.b/..c/d., /a/.b/..c/d.",
            "/a/../b, /b", "/a/./b, /a/b", "/a/b/.., /a/", "/../a, /a", "/a//./b, /a/b", "/a%2Fb/./c, /a/b/c",
            "/a/../b%2Fc, /b/c", "/a%5C..%5Cb, /a\\..\\b", "/a/%252e%252e/b, /a/%2e%2e/b", "/a%252Fb/../c, /c",
            "/%C3%BC/../a, /a"})
    void aPathThatEveryServerReadsAlikeHasOneReading(String path, String reading) {
        assertEquals(Optional.of(reading), UriPaths.singleReading(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/a%2Fb/../c", "/a%2fb/../c", "/a%2F../b", "/a%2F..%2Fb", "/a/..%2Fb", "/a//../b",
            "/a/%2e%2e/b", "/a/%2E%2E/b", "/a/.%2e/b", "/a/%2e./b", "/a/%2e/b", "/a/b/%2e%2e", "/a/%2e%2e/../b",
            "/a/b%2F/../..", "/a/b%2fc/../%2e/../d", "/a/%2E/b%2Fc/../../", "/a%zz", "/a%2"})
    void aPathThatServersReadDifferentlyHasNone(String path) {
        assertEquals(Optional.empty(), UriPaths.singleReading(path));
    }

    /** Floci's own listener decodes the dots of a path first and its slashes last. */
    @Test
    void aSingleReadingIsAlsoTheOneOfFlocisListener() {
        List<String> pieces = List.of("/a", "/b%2Fc", "/", "%2F", "/..", "/.", "/%2e", "/%2e%2e");
        List<String> differing = new ArrayList<>();
        List<String> paths = pieces.stream().filter(piece -> piece.startsWith("/")).toList();
        for (int length = 2; length <= 6; length++) {
            paths = paths.stream().flatMap(path -> pieces.stream().map(path::concat)).toList();
            for (String path : paths) {
                String listeners = URLDecoder.decode(RFC3986.normalizePath(path), StandardCharsets.UTF_8)
                        .replaceAll("/{2,}", "/");
                if (!UriPaths.singleReading(path).orElse(listeners).equals(listeners)) {
                    differing.add(path);
                }
            }
        }
        assertEquals(List.of(), differing);
    }

    @Test
    void aSemicolonIsSentToFlociEncoded() {
        assertEquals("/a%3Bx/b%3B", UriPaths.semicolonsEncoded("/a;x/b;"));
        assertEquals("/a/b", UriPaths.semicolonsEncoded("/a/b"));
    }
}
