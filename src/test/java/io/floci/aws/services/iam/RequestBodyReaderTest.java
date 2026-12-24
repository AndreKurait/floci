package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsProtocolClaimFilter;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ProtocolClaim;
import io.floci.aws.core.common.WireProtocol;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The document a request's body holds, as the operation serving the request reads it. */
class RequestBodyReaderTest {

    private static final ObjectMapper JSON = JacksonConfig.largePayloadMapperBuilder().build();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final JsonNode DOCUMENT = JSON.readTree("{\"KeyId\":\"alias/\u00e9\",\"Tags\":[{\"Key\":\"a\"}]}");

    static List<byte[]> documents() {
        String json = DOCUMENT.toString();
        return List.of(utf8(json), utf8("\r\n\t " + json), utf8("\ufeff" + json), CBOR.writeValueAsBytes(DOCUMENT),
                // RFC 8949, section 3.4.6: the tag a CBOR document may start with to tell what it is.
                concat(HexFormat.of().parseHex("d9d9f7"), CBOR.writeValueAsBytes(DOCUMENT)));
    }

    @ParameterizedTest
    @MethodSource("documents")
    void aDocumentIsToldByItsBytes(byte[] body) throws IOException {
        assertEquals(DOCUMENT, RequestBodyReader.readTree(body, JSON));
    }

    /** No body is both: a JSON text starts with none of the bytes a CBOR map, list or tagged item starts with. */
    @Test
    void aCborListMapOrTagStartsWithNoByteAJsonTextDoes() {
        for (int first = 0x80; first <= 0xDB; first++) {
            byte[] body = {(byte) first, '{', '}'};
            assertThrows(JacksonException.class, () -> JSON.readTree(new String(body, StandardCharsets.UTF_8)));
        }
        assertEquals(0x80, CBOR.writeValueAsBytes(List.of())[0] & 0xFF);
    }

    @ParameterizedTest
    @CsvSource({"ff", "c1a1", "eda080", "e9"})
    void aJsonBodyThatIsNotUtf8IsNoDocument(String invalid) {
        byte[] body = concat(utf8("{\"KeyId\":\"alias/"), HexFormat.of().parseHex(invalid), utf8("\"}"));
        assertThrows(CharacterCodingException.class, () -> RequestBodyReader.readTree(body, JSON));
        // Past the first block of characters, too.
        assertThrows(CharacterCodingException.class,
                () -> RequestBodyReader.readTree(concat(utf8(" ".repeat(20_000)), body), JSON));
    }

    @Test
    void aStringLongerThanJacksonsDefaultIsRead() throws IOException {
        String zipFile = "A".repeat(20_000_001);
        assertEquals(zipFile, RequestBodyReader.readTree(utf8("{\"ZipFile\":\"" + zipFile + "\"}"), JSON)
                .path("ZipFile").asString());
    }

    @Test
    void aCompressedBodyIsReadDecompressedOnlyWhereItSaysSoAndIs() throws IOException {
        byte[] json = utf8(DOCUMENT.toString());
        ContainerRequestContext request = request(WireProtocol.AWS_JSON_1_1);
        assertUnreadable(request, gzip(json));

        when(request.getHeaderString(HttpHeaders.CONTENT_ENCODING)).thenReturn("GZIP");
        assertEquals(DOCUMENT, RequestBodyReader.document(request, gzip(json), JSON));
        assertEquals(DOCUMENT, RequestBodyReader.document(request, gzip(CBOR.writeValueAsBytes(DOCUMENT)), JSON));
        // A handler that decompresses nothing reads it as it is.
        assertEquals(DOCUMENT, RequestBodyReader.document(request, json, JSON));
        AwsException broken = assertThrows(AwsException.class,
                () -> RequestBodyReader.document(request, new byte[] {0x1F, (byte) 0x8B, 0}, JSON));
        assertEquals(400, broken.getHttpStatus());
        AwsException large = assertThrows(AwsException.class,
                () -> RequestBodyReader.document(request, gzip(new byte[10 * 1024 * 1024 + 1]), JSON));
        assertEquals(413, large.getHttpStatus());
    }

    @ParameterizedTest
    @EnumSource(value = WireProtocol.class, mode = EnumSource.Mode.EXCLUDE, names = {"AWS_QUERY", "REST"})
    void anOperationOfAJsonOrCborProtocolRefusesABodyThatIsNoDocument(WireProtocol protocol) {
        assertUnreadable(request(protocol), utf8("no document"));
        assertUnreadable(request(protocol), new byte[] {(byte) 0xA1, 0x61});
        assertNull(RequestBodyReader.document(request(protocol), new byte[0], JSON));
        assertNull(RequestBodyReader.document(request(protocol), null, JSON));
    }

    @Test
    void aRestOperationRefusesABodyThatIsNoDocumentUnlessItsModelGivesItAPayload() {
        assertUnreadable(rest("batch:UpdateComputeEnvironment", "/v1/updatecomputeenvironment"), utf8("no document"));
        assertUnreadable(rest("apigateway:CreateRestApi", "/restapis"), utf8("no document"));
        for (ContainerRequestContext payload : List.of(
                rest("lambda:Invoke", "/2015-03-31/functions/f/invocations"),
                rest("iot:Publish", "/topics/t"),
                rest("bedrock:InvokeModel", "/model/m/invoke"),
                request(WireProtocol.AWS_QUERY))) {
            assertNull(RequestBodyReader.document(payload, utf8("no document"), JSON));
            assertRefused(() -> RequestBodyReader.requiredDocument(payload, utf8("no document"), JSON));
        }
        // An import takes its definition as the body itself, too.
        assertNull(RequestBodyReader.document(rest("apigateway:ImportApi", "/v2/apis"), utf8("openapi: 3.0.1"), JSON));
        // A request no botocore route serves names nothing a document would.
        assertNull(RequestBodyReader.document(rest("batch:UpdateComputeEnvironment", "/other"), utf8("no document"),
                JSON));
    }

    /** No model tells whether a route it doesn't describe takes a document, so one a handler may still read is refused. */
    @Test
    void aRouteNoModelDescribesRefusesABodyThatMayStillBeReadAsADocument() {
        ContainerRequestContext request = rest("cloudwatch:PutMetricData", "/v1/metrics");
        String json = "{\"note\":\"\u00e9\",\"tags\":{\"a\":\"b\"}}";
        byte[] overlong = concat(utf8("{\"note\":\""), HexFormat.of().parseHex("c1a1"), utf8("\"}"));

        assertEquals(JSON.readTree(json), RequestBodyReader.document(request, utf8(json), JSON));
        for (byte[] body : List.of(json.getBytes(StandardCharsets.ISO_8859_1),
                json.getBytes(StandardCharsets.UTF_16BE), json.getBytes(StandardCharsets.UTF_16LE), overlong,
                utf8("{\"a\":".repeat(5_000)))) {
            assertUnreadable(request, body);
        }
        when(request.getHeaderString(HttpHeaders.CONTENT_ENCODING)).thenReturn("gzip");
        assertUnreadable(request, gzip(json.getBytes(StandardCharsets.ISO_8859_1)));
        assertEquals(413, assertThrows(AwsException.class,
                () -> RequestBodyReader.document(request, gzip(new byte[10 * 1024 * 1024 + 1]), JSON))
                .getHttpStatus());
    }

    @Test
    void aRouteNoModelDescribesTakesABodyThatIsNoJson() {
        ContainerRequestContext request = rest("cloudwatch:PutMetricData", "/v1/metrics");
        when(request.getHeaderString(HttpHeaders.CONTENT_ENCODING)).thenReturn("gzip");
        // A Protobuf message whose first field is 123 bytes long starts with a line feed and an opening brace.
        byte[] protobuf = concat(HexFormat.of().parseHex("0a7b0a220a"), new byte[120]);

        // Jackson reads no text starting with a byte order mark, so no handler reads the last one either.
        for (byte[] body : List.of(protobuf, gzip(protobuf), utf8("query=up%7Ba%3D%22b%22%7D"), utf8("no document"),
                utf8("{\"note\":"), concat(utf8("[\""), new byte[] {(byte) 0xFF}, utf8("\"]")),
                concat(utf8("\ufeff{\"note\":\""), new byte[] {(byte) 0xFF}, utf8("\"}")))) {
            assertNull(RequestBodyReader.document(request, body, JSON));
        }
    }

    /** The decision reads the body as none, and the request it lets through is refused once it is over. */
    @Test
    void aBodyThatIsNoDocumentIsRefusedOnceItsRequestIsDecided() {
        ContainerRequestContext request = request(WireProtocol.AWS_JSON_1_1);
        Map<String, Object> properties = new HashMap<>();
        Object claim = request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY);
        when(request.getProperty(anyString())).thenAnswer(inv -> AwsProtocolClaimFilter.CLAIM_PROPERTY
                .equals(inv.getArgument(0)) ? claim : properties.get(inv.<String>getArgument(0)));
        doAnswer(inv -> properties.put(inv.getArgument(0), inv.getArgument(1)))
                .when(request).setProperty(anyString(), any());
        doAnswer(inv -> properties.remove(inv.<String>getArgument(0))).when(request).removeProperty(anyString());
        List<String> decided = new ArrayList<>();

        assertRefused(() -> RequestBodyReader.decide(request, () -> {
            assertNull(RequestBodyReader.document(request, utf8("no document"), JSON));
            decided.add("document");
        }));
        assertRefused(() -> RequestBodyReader.decide(request, () -> {
            assertNull(RequestBodyReader.requiredDocument(request, utf8("no document"), JSON));
            decided.add("required");
        }));
        RequestBodyReader.decide(request, () -> {
            assertEquals(DOCUMENT, RequestBodyReader.document(request, utf8(DOCUMENT.toString()), JSON));
            decided.add("readable");
        });
        assertThrows(IllegalStateException.class, () -> RequestBodyReader.decide(request, () -> {
            RequestBodyReader.document(request, utf8("no document"), JSON);
            throw new IllegalStateException("the decision's own failure");
        }));

        assertEquals(List.of("document", "required", "readable"), decided);
        // After the decision, a body that is no document is refused where it is read.
        assertEquals(Map.of(), properties);
        assertUnreadable(request, utf8("no document"));
    }

    @Test
    void anObjectDocumentIsRefusedWhereItIsNone() {
        ContainerRequestContext request = request(WireProtocol.AWS_JSON_1_1);
        for (String blank : List.of("", " \n")) {
            assertTrue(objectDocument(request, blank).isEmpty());
        }
        assertEquals("1", objectDocument(request, "{\"registryId\":\"1\"}").path("registryId").asString());
        for (String other : List.of("[]", "\"text\"", "1", "null", "no document")) {
            AwsException refused = assertThrows(AwsException.class, () -> objectDocument(request, other));
            assertEquals("SerializationException", refused.getErrorCode());
        }
    }

    private static JsonNode objectDocument(ContainerRequestContext request, String body) {
        when(request.getEntityStream()).thenReturn(new ByteArrayInputStream(utf8(body)));
        return RequestBodyReader.objectDocument(request, JSON);
    }

    private static void assertUnreadable(ContainerRequestContext request, byte[] body) {
        assertRefused(() -> RequestBodyReader.document(request, body, JSON));
        assertRefused(() -> RequestBodyReader.requiredDocument(request, body, JSON));
    }

    private static void assertRefused(Executable read) {
        AwsException refused = assertThrows(AwsException.class, read);
        assertEquals("SerializationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private static ContainerRequestContext rest(String operation, String path) {
        ContainerRequestContext request = request(WireProtocol.REST);
        UriInfo uri = mock(UriInfo.class);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost" + path));
        when(uri.getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(uri.getPath()).thenReturn(path);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getPathParameters()).thenReturn(new MultivaluedHashMap<>());
        when(request.getUriInfo()).thenReturn(uri);
        when(request.getMethod()).thenReturn("POST");
        when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(request.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY)).thenReturn(operation);
        return request;
    }

    private static ContainerRequestContext request(WireProtocol protocol) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMediaType()).thenReturn(MediaType.APPLICATION_JSON_TYPE);
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(protocol, null, null, null));
        return request;
    }

    private static byte[] gzip(byte[] body) {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return compressed.toByteArray();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.writeBytes(part);
        }
        return all.toByteArray();
    }
}
