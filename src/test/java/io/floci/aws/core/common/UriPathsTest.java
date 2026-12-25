package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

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
}
