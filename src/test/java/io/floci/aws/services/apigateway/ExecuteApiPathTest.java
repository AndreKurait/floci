package io.floci.aws.services.apigateway;

import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExecuteApiPathTest {

    private static final String OWN_FORM = "/execute-api/api1/prod";

    @ParameterizedTest
    @CsvSource({
            "/,               '',              ''",
            "/public/a,       /public/a,       /public/a",
            "/public/a,       /public/a/,      /public/a/",
            "/public/a/b,     /public/a%2Fb,   /public/a%2fb",
            "/public/a b,     /public/a%20b,   /public/a%20b",
            "/public/a+b,     /public/a+b,     /public/a+b",
            "/public/a%2Fb,   /public/a%252Fb, /public/a%252Fb",
            "/public/a/b,     /public/a/b,     /public//a//b",
            "/public/a//b,    /public/a%2F%2Fb, /public/a%2F%2Fb",
            "/public/a,       /public/a,       /public/a;v=1",
            "/public/a,       /public/a,       /public/a;v=b%2Fc",
            "/public/a;v=1,   /public/a%3Bv=1, /public/a%3Bv=1",
            "/public/b,       /public/b,       /public/;v=1/b",
            "/public/b,       /public/b,       /public/a/../b",
            "/public/..a/b.., /public/..a/b.., /public/..a/b.."
    })
    void aPathWithOneReadingIsKeptAsItCame(String decoded, String encoded, String received) {
        ExecuteApiPath path = ExecuteApiPath.of(decoded, OWN_FORM + encoded, OWN_FORM + received).orElseThrow();

        assertEquals(new ExecuteApiPath(decoded, OWN_FORM + encoded, OWN_FORM + received), path);
    }

    @ParameterizedTest
    @CsvSource({
            "/public/../admin/a, /public/%2e%2e/admin/a,   /public/%2e%2e/admin/a",
            "/admin/a,           /admin/a,                 /public/%2e%2e/admin/a",
            "/public/../admin/a, /public%2F..%2Fadmin/a,   /public%2F..%2Fadmin/a",
            "/public/../admin/a, /public/../admin/a,       /public/..;/admin/a",
            "/public/../admin/a, /admin/a,                 /public/..;v=1/admin/a",
            "/public/..;/admin/a, /public/..%3B/admin/a,   /public/..%3B/admin/a",
            "/public/admin/a,    /admin/a,                 /public//../admin/a",
            "/public/admin/a,    /public/admin/a,          /public/;/../admin/a",
            "/public/a,          /public/a,                /public/a;v=b%2F..",
            "/public/b,          /public/b,                /public/a;v=b%2Fc/../b"
    })
    void aPathWithADotSegmentThatServersReadDifferentlyIsNone(String decoded, String encoded, String received) {
        assertTrue(ExecuteApiPath.of(decoded, OWN_FORM + encoded, OWN_FORM + received).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/admin/a", "/public/a/b", "/public/../admin/a", "/public/a;v=1", "", "/public/a%zz"})
    void anEncodedPathOfAnotherPageIsNone(String encoded) {
        assertTrue(ExecuteApiPath.of("/public/a", OWN_FORM + encoded, OWN_FORM + "/public/a").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/execute-api/api1/prod", "/_aws/execute-api/api1/prod", "/restapis/api1/prod/_user_request_",
            "/%65xecute-api/api1/prod"
    })
    void everyFormOfAnApisAddressHasAPath(String form) {
        assertTrue(ExecuteApiPath.of("/a", form + "/a", form + "/a").isPresent());
    }

    @Test
    void offARequestThereIsOnlyTheDecodedPath() {
        assertEquals(new ExecuteApiPath("/a", null, null), ExecuteApiPath.of("/a", null, null).orElseThrow());
    }

    @Test
    void theKeptPathStaysWhatIsReadFromTheRequest() {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost" + OWN_FORM + "/public/a%2Fb"));
        ApiGatewayExecuteRouteContext context = new ApiGatewayExecuteRouteContext();
        assertTrue(context.receivePath("/public/a/b", uriInfo));

        context.recordRewrittenRequestPath(OWN_FORM + "/admin/a");

        assertEquals(OWN_FORM + "/public/a%2Fb", context.encodedPath(uriInfo));
        assertEquals("/public/a/b", context.requestPath().decoded());
    }

    @Test
    void aRefusedPathIsNotKept() {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost" + OWN_FORM + "/admin/a"));
        ApiGatewayExecuteRouteContext context = new ApiGatewayExecuteRouteContext();

        assertFalse(context.receivePath("/public/a", uriInfo));

        assertNull(context.requestPath());
    }
}
