package io.floci.aws.core.common;

import com.google.rpc.Status;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OtlpMetricsAuthResponseFilterTest {

    /** A body a filter can't read is answered as the endpoint answers one: with the status and code for it. */
    @ParameterizedTest
    @CsvSource({"400, SerializationException, 400, 3", "413, PayloadTooLargeException, 413, 8",
            "400, IncompleteSignatureException, 403, 7", "403, AccessDeniedException, 403, 7"})
    void aFiltersErrorIsAnsweredAsAnOtlpStatus(int sent, String type, int httpStatus, int code) throws Exception {
        assertEquals(code, answered(sent, type, "The error", httpStatus).getCode());
    }

    @Test
    void blankContentTypeKeepsTheDeniedResponseInProtobuf() throws Exception {
        Status status = answered(403, "AccessDeniedException", "Access denied", 403);

        assertEquals(7, status.getCode());
        assertEquals("Access denied", status.getMessage());
    }

    private static Status answered(int sent, String type, String message, int httpStatus) throws Exception {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(request.getMethod()).thenReturn("POST");
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getPath()).thenReturn("v1/metrics");
        when(request.getHeaderString(HttpHeaders.CONTENT_TYPE)).thenReturn(" ");
        ContainerResponseContext response = mock(ContainerResponseContext.class);
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        when(response.getHeaders()).thenReturn(headers);
        when(response.getStatus()).thenReturn(sent);
        when(response.getEntity()).thenReturn(new AwsErrorResponse(type, message));

        new OtlpMetricsAuthResponseFilter().filter(request, response);

        verify(request, never()).getMediaType();
        verify(response).setStatus(httpStatus);
        assertEquals("application/x-protobuf", headers.getFirst(HttpHeaders.CONTENT_TYPE));
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(response).setEntity(body.capture());
        return Status.parseFrom(body.getValue());
    }
}
