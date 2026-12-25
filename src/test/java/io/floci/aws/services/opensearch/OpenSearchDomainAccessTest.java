package io.floci.aws.services.opensearch;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a request to a domain is authorized for: its method's action, and its path as the domain's node reads it. */
class OpenSearchDomainAccessTest {

    @ParameterizedTest
    @CsvSource({"DELETE, es:ESHttpDelete", "GET, es:ESHttpGet", "HEAD, es:ESHttpHead", "PATCH, es:ESHttpPatch",
            "POST, es:ESHttpPost", "PUT, es:ESHttpPut"})
    void eachMethodTheServiceHasAnActionForIsAuthorizedForIt(String method, String action) {
        assertEquals(Optional.of(action), OpenSearchDomainAccess.action(method));
    }

    @ParameterizedTest
    @ValueSource(strings = {"OPTIONS", "TRACE", "CONNECT", "*", "X"})
    void aMethodWithoutAnActionIsAuthorizedForNone(String method) {
        assertEquals(Optional.empty(), OpenSearchDomainAccess.action(method));
    }

    @ParameterizedTest
    @CsvSource({
            "/, /",
            "/?pretty, /",
            "/logs/_search?q=%2Fx, /logs/_search",
            "/logs/, /logs",
            "/logs//, /logs",
            "//, /",
            "//logs, /logs",
            "/logs//_doc/%2F/, /logs/_doc/%2F",
            "/%6Cogs/_doc/a%3Ab, /logs/_doc/a:b",
            "'/a%2Fb%2fc,secret', '/a%2Fb%2Fc,secret'",
            "/a+b, /a+b",
            "/%3Clogs-%7Bnow%2Fd%7D%3E, /<logs-{now%2Fd}>",
            "/logs#x, /logs#x",
            "/logs/../secret, /logs/../secret"})
    void aPathIsDecodedSegmentBySegment(String uri, String path) {
        assertEquals(Optional.of(path), OpenSearchDomainAccess.path(uri));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "*", "http://search-logs/x", "/%zz", "/%4"})
    void whatIsNoPathNamesNothing(String uri) {
        assertEquals(Optional.empty(), OpenSearchDomainAccess.path(uri));
    }
}
