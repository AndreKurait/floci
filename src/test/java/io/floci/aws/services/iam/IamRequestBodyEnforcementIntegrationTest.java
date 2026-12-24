package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request is decided on what its body names as the operation serving it reads the body, whatever content type or
 * encoding the request gives it: a deny on one resource, an allow on one resource and {@code iam:PassRole} hold for
 * every body the operation acts on, and a body that is no document is refused.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamRequestBodyEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ACCOUNT = "000000000000";
    private static final String NONE = "none";
    private static final String BATCH_UPDATE = "/v1/updatecomputeenvironment";
    private static final String DESCRIBE_STREAM = "Kinesis_20131202.DescribeStreamSummary";
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Batch's routes take any content type, and read the body as JSON whatever it is. */
    static List<String> batchContentTypes() {
        return List.of(NONE, "application/json", "application/json; charset=utf-16", "text/plain",
                "application/octet-stream", "application/x-www-form-urlencoded", "application/cbor",
                "application/cbor; charset=utf-8", "Application/CBOR", "application/x-amz-cbor-1.1",
                "APPLICATION/X-AMZ-CBOR-1.1");
    }

    @ParameterizedTest
    @MethodSource("batchContentTypes")
    void aDenyOnOneResourceHoldsWhateverContentTypeItsBodyIsSentAs(String contentType) throws Exception {
        String guarded = computeEnvironment();
        String other = computeEnvironment();
        String user = user(statement("Allow", "batch:*", "*") + ","
                + statement("Deny", "batch:UpdateComputeEnvironment", computeEnvironmentArn(guarded)));

        assertDenied(batch(user, BATCH_UPDATE, contentType, null, update(guarded)));
        assertServed(batch(user, BATCH_UPDATE, contentType, null, update(other)));
    }

    @ParameterizedTest
    @MethodSource("batchContentTypes")
    void anAllowOnOneResourceHoldsWhateverContentTypeItsBodyIsSentAs(String contentType) throws Exception {
        String allowed = computeEnvironment();
        String other = computeEnvironment();
        String user = user(statement("Allow", "batch:UpdateComputeEnvironment", computeEnvironmentArn(allowed)));

        assertServed(batch(user, BATCH_UPDATE, contentType, null, update(allowed)));
        assertDenied(batch(user, BATCH_UPDATE, contentType, null, update(other)));
    }

    @ParameterizedTest
    @MethodSource("batchContentTypes")
    void aPassedRoleNeedsPassRoleWhateverContentTypeItsBodyIsSentAs(String contentType) throws Exception {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                uniqueName("body-role"), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String name = uniqueName("body-role");
        byte[] create = utf8("{\"computeEnvironmentName\":\"" + name + "\",\"type\":\"UNMANAGED\",\"serviceRole\":\""
                + role + "\"}");
        String allow = statement("Allow", "batch:CreateComputeEnvironment", "*");

        assertDenied(batch(user(allow), "/v1/createcomputeenvironment", contentType, null, create));
        assertServed(batch(user(allow + "," + statement("Allow", "iam:PassRole", role)),
                "/v1/createcomputeenvironment", contentType, null, create));
        deleteLater(name);
    }

    /** Batch decompresses no body, so one said to be compressed that isn't is read as it is. */
    @Test
    void aDenyOnOneResourceHoldsForABodyWronglySaidToBeCompressed() throws Exception {
        assertDeniedThoughServedToOthers("gzip", UnaryOperator.identity());
    }

    /** Jackson reads no string over 20,000,000 characters by default, and the handlers read longer ones. */
    @Test
    void aDenyOnOneResourceHoldsForABodyHoldingALongString() throws Exception {
        assertDeniedThoughServedToOthers(null,
                body -> "{\"padding\":\"" + "x".repeat(20_000_001) + "\"," + body.substring(1));
    }

    private void assertDeniedThoughServedToOthers(String encoding, UnaryOperator<String> sentAs) throws Exception {
        String guarded = computeEnvironment();
        String user = user(statement("Allow", "batch:*", "*") + ","
                + statement("Deny", "batch:UpdateComputeEnvironment", computeEnvironmentArn(guarded)));
        byte[] body = utf8(sentAs.apply(text(update(guarded))));

        assertServed(batch(ADMIN, BATCH_UPDATE, "application/json", encoding, body));
        assertDenied(batch(user, BATCH_UPDATE, "application/json", encoding, body));
    }

    /** A target operation reads CBOR under a CBOR type, whatever its case and parameters, and JSON under a JSON one. */
    @ParameterizedTest
    @CsvSource({
            "application/cbor, cbor", "application/cbor; charset=utf-8, cbor", "Application/CBOR, cbor",
            "application/x-amz-cbor-1.1, cbor", "application/x-amz-cbor-1.1; charset=utf-8, cbor",
            "APPLICATION/X-AMZ-CBOR-1.1, cbor", "application/cbor, gzip", "application/x-amz-cbor-1.1, gzip",
            "application/x-amz-json-1.1, json", "application/x-amz-json-1.1; charset=utf-16, json",
            "Application/X-Amz-Json-1.1, json"})
    void aTargetOperationIsDecidedOnTheStreamItsBodyNames(String contentType, String format) throws Exception {
        String allowed = stream();
        String other = stream();
        String arn = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/";
        String onlyOne = user(statement("Allow", "kinesis:DescribeStreamSummary", arn + allowed));
        String allButOne = user(statement("Allow", "kinesis:*", "*") + ","
                + statement("Deny", "kinesis:DescribeStreamSummary", arn + other));
        String encoding = "gzip".equals(format) ? "gzip" : null;

        for (String user : List.of(onlyOne, allButOne)) {
            assertServed(send(user, "kinesis", "/", DESCRIBE_STREAM, contentType, encoding, named(allowed, format)));
            assertDenied(send(user, "kinesis", "/", DESCRIBE_STREAM, contentType, encoding, named(other, format)));
        }
    }

    /** No target operation reads a CBOR body under another type, nor any body under none. */
    @ParameterizedTest
    @CsvSource({"none, cbor", "none, json", "application/x-amz-json-1.1, cbor", "application/json, cbor",
            "text/plain, cbor"})
    void aBodyNoTargetOperationReadsIsNotServed(String contentType, String format) throws Exception {
        String stream = stream();
        String user = user(statement("Allow", "kinesis:*", "*") + "," + statement("Deny",
                "kinesis:DescribeStreamSummary", "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/" + stream));

        Sent sent = send(user, "kinesis", "/", DESCRIBE_STREAM, contentType, null, named(stream, format));
        assertTrue(sent.status() >= 400 && sent.status() < 500, sent::toString);
    }

    /** What no reader can parse is refused, not read as naming nothing. */
    @Test
    void aBodyThatIsNoDocumentIsRefused() throws Exception {
        String guarded = computeEnvironment();
        String user = user(statement("Allow", "*", "*") + ","
                + statement("Deny", "batch:UpdateComputeEnvironment", computeEnvironmentArn(guarded)));
        // Batch reads a string's invalid UTF-8 as replacement characters.
        byte[] invalid = text(update(guarded)).replace("ENABLED\"", "ENABLED\",\"note\":\"\u00ff\"")
                .getBytes(StandardCharsets.ISO_8859_1);

        assertServed(batch(ADMIN, BATCH_UPDATE, "application/json", null, invalid));
        for (String contentType : List.of(NONE, "application/json", "application/cbor")) {
            for (byte[] body : List.of(invalid, utf8("no document"), new byte[] {(byte) 0xA1, 0x61},
                    gzip(update(guarded)))) {
                assertUnreadable(batch(user, BATCH_UPDATE, contentType, null, body));
            }
        }
        assertUnreadable(send(user, "kinesis", "/", DESCRIBE_STREAM, "application/x-amz-json-1.1", null,
                utf8("no document")));
        assertUnreadable(send(user, "kinesis", "/", DESCRIBE_STREAM, "application/x-amz-cbor-1.1", "gzip",
                new byte[] {0x1F, (byte) 0x8B, 0}));
    }

    /**
     * An HTTP API's import takes its definition in a document or as the body itself, JSON or YAML, and the role it names
     * needs {@code iam:PassRole} in each, with a long definition and one holding invalid UTF-8 included.
     */
    @Test
    void anImportedDefinitionNeedsPassRoleHoweverItsBodyCarriesIt() throws Exception {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                uniqueName("body-role"), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String allow = statement("Allow", "apigateway:*", "*");
        String without = user(allow);
        String with = user(allow + "," + statement("Allow", "iam:PassRole", role));
        String yaml = """
                openapi: 3.0.1
                info: {title: "body \u00ff", version: "1"}
                paths:
                  /things:
                    get:
                      x-amazon-apigateway-integration:
                        type: aws_proxy
                        httpMethod: POST
                        payloadFormatVersion: "1.0"
                        credentials: %s
                        uri: arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/x/invocations
                """.formatted(role);
        String json = JacksonConfig.yamlMapper().readTree(yaml).toString();

        for (byte[] body : List.of(utf8(yaml), utf8(json), yaml.getBytes(StandardCharsets.ISO_8859_1),
                utf8(envelope(yaml)), utf8(envelope(json)), envelope(json).getBytes(StandardCharsets.ISO_8859_1),
                utf8(envelope(json + " ".repeat(20_000_001))))) {
            assertDenied(importApi(without, body));
            Sent imported = importApi(with, body);
            assertEquals(201, imported.status(), imported::toString);
            String id = JacksonConfig.jsonMapper().readTree(imported.body()).path("apiId").asString();
            cleanup.register(() -> send("DELETE", ADMIN, "apigateway", "/v2/apis/" + id, null, NONE, null,
                    new byte[0]));
        }
        // The import refuses what is no definition itself.
        assertEquals(400, importApi(with, new byte[] {(byte) 0xA1, 0x61}).status());
    }

    private static String envelope(String definition) {
        return JsonNodeFactory.instance.objectNode().put("body", definition).toString();
    }

    private static Sent importApi(String accessKeyId, byte[] body) {
        return send("PUT", accessKeyId, "apigateway", "/v2/apis", null, "application/json", null, body);
    }

    /** A caller who may not make the request is told so, whatever is wrong with its body. */
    @Test
    void aBodyThatIsNoDocumentIsDecidedBeforeItIsRefused() throws Exception {
        String environment = computeEnvironment();
        for (String user : List.of(user(statement("Allow", "batch:DescribeComputeEnvironments", "*")),
                user(statement("Allow", "*", "*") + "," + statement("Deny", "batch:*", "*") + ","
                        + statement("Deny", "kinesis:*", "*")),
                user(statement("Allow", "batch:UpdateComputeEnvironment", computeEnvironmentArn(environment))))) {
            for (byte[] body : List.of(utf8("no document"), new byte[] {(byte) 0xA1, 0x61})) {
                assertDenied(batch(user, BATCH_UPDATE, "application/json", null, body));
                assertDenied(send(user, "kinesis", "/", DESCRIBE_STREAM, "application/x-amz-json-1.1", null, body));
            }
        }
    }

    /** A payload of the caller's own is no document, and is served as it is. */
    @Test
    void aPayloadThatIsNoDocumentIsServed() throws Exception {
        String topic = uniqueName("body");
        String user = user(statement("Allow", "iot:Publish",
                "arn:aws:iot:us-east-1:" + ACCOUNT + ":topic/" + topic));

        for (byte[] payload : List.of(utf8("no document"), new byte[] {(byte) 0xFF, 0, (byte) 0xA1})) {
            assertServed(send(user, "iotdata", "/topics/" + topic, null, "application/octet-stream", null, payload));
            assertDenied(send(user, "iotdata", "/topics/" + topic + "-other", null, "application/octet-stream", null,
                    payload));
        }
    }

    /** CloudWatch's OTLP endpoint takes JSON or Protobuf, and no model says so. */
    @Test
    void aRouteNoModelDescribesRefusesOnlyABodyThatMayBeReadAsJson() throws Exception {
        String user = user(statement("Allow", "cloudwatch:PutMetricData", "*"));
        String other = user(statement("Allow", "cloudwatch:ListMetrics", "*"));
        // The endpoint reads JSON in UTF-16 too.
        byte[] json = "{\"resourceMetrics\":[],\"note\":\"\u00e9\"}".getBytes(StandardCharsets.UTF_16BE);
        // One ResourceMetrics of 123 bytes, a schema_url: a line feed and an opening brace come first.
        byte[] protobuf = utf8("\n{\u001ay" + "a".repeat(121));

        assertServed(otlp(ADMIN, "application/json", json));
        Sent refused = otlp(user, "application/json", json);
        assertEquals(400, refused.status(), refused::toString);
        assertEquals(3, JacksonConfig.jsonMapper().readTree(refused.body()).path("code").asInt());
        assertServed(otlp(user, "application/json", utf8("{}")));
        assertServed(otlp(user, "application/x-protobuf", protobuf));
        for (Sent denied : List.of(otlp(other, "application/json", json),
                otlp(other, "application/x-protobuf", protobuf))) {
            assertEquals(403, denied.status(), denied::toString);
        }
    }

    private static Sent otlp(String accessKeyId, String contentType, byte[] body) {
        return send(accessKeyId, "monitoring", "/v1/metrics", null, contentType, null, body);
    }

    private static void assertServed(Sent sent) {
        assertEquals(200, sent.status(), sent::toString);
    }

    private static void assertDenied(Sent sent) {
        assertTrue((sent.status() == 403 || sent.status() == 400) && sent.toString().contains("AccessDenied"),
                sent::toString);
    }

    private static void assertUnreadable(Sent sent) {
        assertEquals(400, sent.status(), sent::toString);
        assertTrue(sent.toString().contains("SerializationException")
                || sent.toString().contains("Failed to decode request body"), sent::toString);
    }

    private String user(String statements) {
        String name = uniqueName("body-user");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), name)
                .accessKeyId();
        putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), name, "body", policyOf(statements));
        return accessKeyId;
    }

    private String computeEnvironment() throws Exception {
        String name = uniqueName("body");
        assertServed(batch(ADMIN, "/v1/createcomputeenvironment", "application/json", null,
                utf8("{\"computeEnvironmentName\":\"" + name + "\",\"type\":\"UNMANAGED\"}")));
        deleteLater(name);
        return name;
    }

    private void deleteLater(String computeEnvironment) {
        cleanup.register(() -> batch(ADMIN, "/v1/deletecomputeenvironment", "application/json", null,
                utf8("{\"computeEnvironment\":\"" + computeEnvironment + "\"}")));
    }

    private static String computeEnvironmentArn(String name) {
        return "arn:aws:batch:us-east-1:" + ACCOUNT + ":compute-environment/" + name;
    }

    private static byte[] update(String computeEnvironment) {
        return utf8("{\"computeEnvironment\":\"" + computeEnvironment + "\",\"state\":\"ENABLED\"}");
    }

    private String stream() throws Exception {
        String name = uniqueName("body");
        assertServed(kinesis("CreateStream", "{\"StreamName\":\"" + name + "\",\"ShardCount\":1}"));
        cleanup.register(() -> kinesis("DeleteStream", "{\"StreamName\":\"" + name + "\"}"));
        return name;
    }

    private static Sent kinesis(String operation, String body) {
        return send(ADMIN, "kinesis", "/", "Kinesis_20131202." + operation, "application/x-amz-json-1.1", null,
                utf8(body));
    }

    private static byte[] named(String stream, String format) throws IOException {
        JsonNode request = JsonNodeFactory.instance.objectNode().put("StreamName", stream);
        return switch (format) {
            case "json" -> utf8(request.toString());
            case "gzip" -> gzip(CBOR_MAPPER.writeValueAsBytes(request));
            default -> CBOR_MAPPER.writeValueAsBytes(request);
        };
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] body) {
        return new String(body, StandardCharsets.UTF_8);
    }

    private static byte[] gzip(byte[] body) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(body);
        }
        return compressed.toByteArray();
    }

    private record Sent(int status, byte[] body) {
        @Override
        public String toString() {
            return status + " " + new String(body, StandardCharsets.ISO_8859_1);
        }
    }

    private static Sent batch(String accessKeyId, String path, String contentType, String encoding, byte[] body) {
        return send(accessKeyId, "batch", path, null, contentType, encoding, body);
    }

    /** Sends exactly these headers, which a client adding a content type of its own would not. */
    private static Sent send(String accessKeyId, String service, String path, String target, String contentType,
                             String encoding, byte[] body) {
        return send("POST", accessKeyId, service, path, target, contentType, encoding, body);
    }

    private static Sent send(String method, String accessKeyId, String service, String path, String target,
                             String contentType, String encoding, byte[] body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(path))
                .header("Authorization", auth(accessKeyId, service))
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        if (target != null) {
            request.header("X-Amz-Target", target);
        }
        if (!NONE.equals(contentType)) {
            request.header("Content-Type", contentType);
        }
        if (encoding != null) {
            request.header("Content-Encoding", encoding);
        }
        try {
            HttpResponse<byte[]> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Sent(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
