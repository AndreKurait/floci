package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ProtocolErrorResponses;
import io.floci.aws.core.common.QueryFormDecoder;
import io.floci.aws.core.common.ResteasyRequests;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

public final class RequestBodyReader {

    private static final Logger LOG = Logger.getLogger(RequestBodyReader.class);
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    private static final String BUFFERED_BODY_PROPERTY = RequestBodyReader.class.getName() + ".bufferedBody";

    private RequestBodyReader() {
    }

    static byte[] buffer(ContainerRequestContext ctx) {
        Object cached = ctx.getProperty(BUFFERED_BODY_PROPERTY);
        if (cached instanceof byte[] bytes) {
            return bytes;
        }
        InputStream in = ctx.getEntityStream();
        byte[] body;
        if (in == null) {
            body = new byte[0];
        } else {
            try {
                body = in.readAllBytes();
            } catch (IOException e) {
                LOG.debugv(e, "Failed to buffer request body for IAM enforcement");
                body = new byte[0];
            }
        }
        ctx.setEntityStream(new ByteArrayInputStream(body));
        ctx.setProperty(BUFFERED_BODY_PROPERTY, body);
        return body;
    }

    static boolean isForm(ContainerRequestContext ctx) {
        return ProtocolErrorResponses.isFormEncoded(ResteasyRequests.mediaType(ctx));
    }

    public static String formField(ContainerRequestContext ctx, String key) {
        if ("GET".equalsIgnoreCase(ctx.getMethod()) && IamActionRegistry.isQueryRequest(ctx)) {
            return ctx.getUriInfo().getQueryParameters().getFirst(key);
        }
        MediaType mt = ResteasyRequests.mediaType(ctx);
        if (!ProtocolErrorResponses.isFormEncoded(mt)) {
            return null;
        }
        byte[] body = buffer(ctx);
        if (body.length == 0) {
            return null;
        }
        Charset charset = resolveCharset(mt);
        String form = new String(body, charset);
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            String pairKey = eq < 0 ? pair : pair.substring(0, eq);
            if (!key.equals(QueryFormDecoder.decode(pairKey, charset, ctx))) {
                continue;
            }
            return eq < 0 ? "" : QueryFormDecoder.decode(pair.substring(eq + 1), charset, ctx);
        }
        return null;
    }

    /** The buffered JSON or CBOR input object, refusing unreadable input instead of choosing a default owner. */
    public static JsonNode objectDocument(ContainerRequestContext ctx, ObjectMapper objectMapper) {
        byte[] body = buffer(ctx);
        if (body.length == 0) {
            return objectMapper.createObjectNode();
        }
        try {
            MediaType mediaType = ResteasyRequests.mediaType(ctx);
            JsonNode document;
            if (isCbor(mediaType)) {
                document = readTree(body, mediaType, objectMapper);
            } else {
                Charset charset = mediaType == null ? StandardCharsets.UTF_8 : resolveCharset(mediaType);
                String json = new String(body, charset);
                if (json.isBlank()) {
                    return objectMapper.createObjectNode();
                }
                document = objectMapper.readTree(json);
            }
            if (document == null || !document.isObject()) {
                throw new AwsException("SerializationException", "Request body must be an object", 400);
            }
            return document;
        } catch (IOException | JacksonException error) {
            LOG.debugv(error, "Failed to parse request document for authorization");
            throw new AwsException("SerializationException", "Unable to parse request body", 400);
        }
    }

    static String documentField(ContainerRequestContext ctx, ObjectMapper objectMapper, String key) {
        MediaType mt = ResteasyRequests.mediaType(ctx);
        if (mt == null || !"application".equalsIgnoreCase(mt.getType())
                || mt.getSubtype() == null || (!isCbor(mt) && !mt.getSubtype().startsWith("x-amz-json"))) {
            return null;
        }
        byte[] body = buffer(ctx);
        if (body.length == 0) {
            return null;
        }
        try {
            JsonNode value = readTree(body, mt, objectMapper).path(key);
            return value.isString() ? JsonNodes.asText(value) : null;
        } catch (IOException | JacksonException e) {
            LOG.debugv(e, "Failed to parse request document for IAM enforcement");
            return null;
        }
    }

    /** Both CBOR wire protocols carry the same document members as JSON requests. */
    static boolean isCbor(MediaType mediaType) {
        return mediaType != null
                && "application".equalsIgnoreCase(mediaType.getType())
                && ("cbor".equalsIgnoreCase(mediaType.getSubtype())
                        || "x-amz-cbor-1.1".equalsIgnoreCase(mediaType.getSubtype()));
    }

    /**
     * The JSON or CBOR document a body holds. An operation whose route takes any content type reads its body as JSON
     * whatever the type says, so a body said to be CBOR that is no CBOR map or list, which no JSON text reads as, is
     * read as JSON too: the members a request is decided on are then those its operation acts on.
     */
    public static JsonNode readTree(byte[] body, MediaType mediaType, ObjectMapper json) throws IOException {
        if (isCbor(mediaType)) {
            try {
                JsonNode document = CBOR_MAPPER.readTree(body);
                if (document.isContainer()) {
                    return document;
                }
            } catch (JacksonException e) {
                LOG.debugv(e, "Request body is no CBOR document, so it is read as JSON");
            }
        }
        return json.readTree(body);
    }

    private static Charset resolveCharset(MediaType mt) {
        String name = mt.getParameters().get("charset");
        if (name == null || name.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(name);
        } catch (RuntimeException e) {
            return StandardCharsets.UTF_8;
        }
    }
}
