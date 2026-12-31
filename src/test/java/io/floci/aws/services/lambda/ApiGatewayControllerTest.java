package io.floci.aws.services.lambda;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.lambda.launcher.HostStartFailure;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The {@code /_api/{functionName}} proxy packages a request as an API Gateway v1 proxy event and
 * invokes the function with it.
 */
class ApiGatewayControllerTest {

    private static final String REGION = "us-east-1";
    private static final String FUNCTION = "my-function";

    @Test
    void deleteRequestBodyIsPassedToTheFunction() {
        JsonNode eventNode = deleteEventFor("{\"ids\":[\"a\",\"b\"]}".getBytes(StandardCharsets.UTF_8));

        assertEquals("DELETE", eventNode.get("httpMethod").asString());
        assertEquals("{\"ids\":[\"a\",\"b\"]}", eventNode.get("body").asString());
    }

    @Test
    void deleteWithoutBodyHasNullBody() {
        JsonNode eventNode = deleteEventFor(new byte[0]);

        assertTrue(eventNode.get("body").isNull());
    }

    @Test
    void aLowerCaseContentTypeHeaderFromTheFunctionSetsTheResponseContentType() {
        LambdaService lambdaService = mock(LambdaService.class);
        Response response = invokeDelete(lambdaService, new byte[0],
                "{\"statusCode\":200,\"headers\":{\"content-type\":\"text/html\"},\"body\":\"<p>hi</p>\"}");

        assertEquals(200, response.getStatus());
        assertEquals("text/html", response.getMediaType().toString());
    }

    @Test
    void aResponseWithoutAContentTypeHeaderDefaultsToJson() {
        LambdaService lambdaService = mock(LambdaService.class);
        Response response = invokeDelete(lambdaService, new byte[0], "{\"statusCode\":200,\"body\":\"{}\"}");

        assertEquals("application/json", response.getMediaType().toString());
    }

    @Test
    void aContentTypeHeaderIsHonouredWhateverItsCase() {
        assertEquals("text/html", responseFor("{\"statusCode\":200,\"headers\":{\"content-type\":\"text/html\"},"
                + "\"body\":\"<p>hi</p>\"}").getMediaType().toString());
        assertEquals("text/plain", responseFor("{\"statusCode\":200,\"headers\":{\"CONTENT-TYPE\":\"text/plain\"},"
                + "\"body\":\"hi\"}").getMediaType().toString());
        assertEquals("text/html", responseFor("{\"statusCode\":200,\"headers\":{\"Content-Type\":\"text/html\"},"
                + "\"body\":\"<p>hi</p>\"}").getMediaType().toString());
    }

    @Test
    void aResponseWithoutAContentTypeIsJson() {
        assertEquals("application/json", responseFor("{\"statusCode\":200,\"headers\":{\"X-Other\":\"1\"},"
                + "\"body\":\"{}\"}").getMediaType().toString());
    }

    @Test
    void aStartTheHostFailedIsABadGatewayWithoutTheReason() {
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.invoke(eq(REGION), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenThrow(new HostStartFailure("Docker is not reachable"));

        Response response = responseOf(lambdaService);

        assertEquals(502, response.getStatus());
        assertFalse(response.hasEntity());
    }

    private Response responseFor(String functionPayload) {
        LambdaService lambdaService = mock(LambdaService.class);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload(functionPayload.getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invoke(eq(REGION), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);
        return responseOf(lambdaService);
    }

    private Response responseOf(LambdaService lambdaService) {
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.resolveRegion(headers)).thenReturn(REGION);
        return new ApiGatewayController(
                lambdaService, regionResolver, JacksonConfig.jsonMapper(), mock(CloudWatchLogsService.class),
                mock(IamEnforcementFilter.class))
                .handleGet(headers, uriInfo, FUNCTION, "items");
    }

    @ParameterizedTest
    @ValueSource(strings = {"content-type", "CONTENT-TYPE", "Content-Type"})
    void binaryResponseRetainsBytesAndContentType(String headerName) {
        LambdaService lambdaService = mock(LambdaService.class);
        String payload = "{\"statusCode\":200,\"headers\":{\"" + headerName
                + "\":\"application/octet-stream\"},\"isBase64Encoded\":true,\"body\":\"/wABAg==\"}";

        Response response = invokeDelete(lambdaService, new byte[0], payload);

        assertEquals(200, response.getStatus());
        assertEquals("application/octet-stream", response.getMediaType().toString());
        assertArrayEquals(new byte[]{(byte) 255, 0, 1, 2}, (byte[]) response.getEntity());
    }

    private JsonNode deleteEventFor(byte[] body) {
        LambdaService lambdaService = mock(LambdaService.class);
        invokeDelete(lambdaService, body, "{\"statusCode\":204}");

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(eq(REGION), eq(FUNCTION), event.capture(), eq(InvocationType.RequestResponse));
        try {
            return JacksonConfig.jsonMapper().readTree(event.getValue());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Response invokeDelete(LambdaService lambdaService, byte[] body, String functionPayload) {
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload(functionPayload.getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invoke(eq(REGION), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        HttpHeaders headers = mock(HttpHeaders.class);
        MultivaluedHashMap<String, String> requestHeaders = new MultivaluedHashMap<>();
        requestHeaders.putSingle("content-type", "application/json");
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);

        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.resolveRegion(headers)).thenReturn(REGION);

        ApiGatewayController controller = new ApiGatewayController(
                lambdaService, regionResolver, JacksonConfig.jsonMapper(), mock(CloudWatchLogsService.class),
                mock(IamEnforcementFilter.class));
        return controller.handleDelete(headers, uriInfo, FUNCTION, "items", body);
    }
}
