package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonCborController;
import io.floci.aws.core.common.AwsProtocolClaimFilter;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ProtocolClaim;
import io.floci.aws.core.common.ProtocolErrorResponses;
import io.floci.aws.core.common.QueryFormDecoder;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.WireProtocol;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

public final class RequestBodyReader {

    private static final Logger LOG = Logger.getLogger(RequestBodyReader.class);
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    /** The first bytes of a CBOR list, map or tagged item: major types 4 to 6 (RFC 8949, section 3.1). */
    private static final int CBOR_FIRST_LIST = 0x80;
    private static final int CBOR_LAST_TAG = 0xDB;
    /**
     * The REST operations that take an API definition as the body itself, JSON or YAML, beside the document botocore
     * sends it in. The definition names roles alone, which IAM reads from the body's text as the import does.
     */
    private static final Set<String> TAKING_A_DEFINITION = Set.of("apigateway:ImportApi", "apigateway:ReimportApi");
    private static final String BUFFERED_BODY_PROPERTY = RequestBodyReader.class.getName() + ".bufferedBody";
    /** Set while {@link #decide} runs: the refusal of an unreadable body it has met, or {@link #NONE_UNREADABLE}. */
    private static final String UNREADABLE_BODY_PROPERTY = RequestBodyReader.class.getName() + ".unreadableBody";
    private static final Object NONE_UNREADABLE = new Object();

    private RequestBodyReader() {
    }

    /** The request's body, read once and left in place for whatever reads the request next. */
    public static byte[] buffer(ContainerRequestContext ctx) {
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
        JsonNode document = parsed(ctx, buffer(ctx), objectMapper);
        if (document == null || document.isMissingNode()) {
            return objectMapper.createObjectNode();
        }
        if (!document.isObject()) {
            throw new AwsException("SerializationException", "Request body must be an object", 400);
        }
        return document;
    }

    /**
     * The JSON or CBOR document {@code body} holds, as the operation the request is served by reads it; null for an
     * empty body, and for one that is no document where the operation takes none: a payload of its caller's (Lambda's
     * Invoke), a form, or the Protobuf of a route no botocore model describes. A body that is no document is refused
     * where the operation reads its members from one, or may on a route no model describes, since a request is never
     * decided on fewer members than it may be served with; in {@link #decide}, once the request is decided.
     */
    public static JsonNode document(ContainerRequestContext ctx, byte[] body, ObjectMapper json) {
        try {
            return parsed(ctx, body, json);
        } catch (AwsException e) {
            if (takesDocument(ctx, body, json)) {
                return refused(ctx, e);
            }
            LOG.debugv(e, "Request body is no document, and its operation reads none");
            return null;
        }
    }

    /** As {@link #document}, refusing any body that is no document. */
    public static JsonNode requiredDocument(ContainerRequestContext ctx, byte[] body, ObjectMapper json) {
        try {
            return parsed(ctx, body, json);
        } catch (AwsException e) {
            return refused(ctx, e);
        }
    }

    /**
     * Runs {@code decision}, which decides whether the caller may make the request, and then refuses the request if it
     * was let through on a body that {@link #document} or {@link #requiredDocument} couldn't read. The decision reads
     * such a body as naming nothing, so a caller who may not make the request is told so, whatever its body holds.
     */
    public static void decide(ContainerRequestContext ctx, Runnable decision) {
        ctx.setProperty(UNREADABLE_BODY_PROPERTY, NONE_UNREADABLE);
        Object found;
        try {
            decision.run();
        } finally {
            found = ctx.getProperty(UNREADABLE_BODY_PROPERTY);
            ctx.removeProperty(UNREADABLE_BODY_PROPERTY);
        }
        if (found instanceof AwsException refusal && !ResteasyRequests.isAborted(ctx)) {
            throw refusal;
        }
    }

    /** Leaves {@code refusal} to {@link #decide} where that runs, reading the body as none, or throws it. */
    private static JsonNode refused(ContainerRequestContext ctx, AwsException refusal) {
        if (ctx.getProperty(UNREADABLE_BODY_PROPERTY) == null) {
            throw refusal;
        }
        ctx.setProperty(UNREADABLE_BODY_PROPERTY, refusal);
        return null;
    }

    private static JsonNode parsed(ContainerRequestContext ctx, byte[] body, ObjectMapper json) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            return readTree(decompressed(ctx, body), json);
        } catch (IOException | JacksonException e) {
            LOG.debugv(e, "Request body is no JSON or CBOR document");
            throw new AwsException("SerializationException", "Unable to parse request body", 400);
        }
    }

    /**
     * Whether the operation the request is served by reads its members from a document in the body: any of a JSON or
     * CBOR protocol, and one of a botocore REST model that does not model its body as a payload, unless it takes
     * another body too ({@link #TAKING_A_DEFINITION}). No model tells what a route it doesn't describe takes, so
     * {@code body}, which is no document, is refused there when a handler may still read one from it
     * ({@link #holdsAnObject}).
     */
    private static boolean takesDocument(ContainerRequestContext ctx, byte[] body, ObjectMapper json) {
        WireProtocol protocol = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                ? claim.protocol() : null;
        if (protocol != null && protocol != WireProtocol.REST) {
            return protocol != WireProtocol.AWS_QUERY;
        }
        if (!(ctx.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY) instanceof String operation)
                || TAKING_A_DEFINITION.contains(operation)) {
            return false;
        }
        IamActionRegistry.RouteMembers route = IamActionRegistry.routeMembers(operation, ctx);
        return route.model() == null ? holdsAnObject(ctx, body, json) : !route.documented() && !route.rawBody();
    }

    /**
     * Whether a handler may read a JSON object from a body {@link #parsed} refuses: Jackson reads one in UTF-16 from its
     * bytes, and one holding invalid UTF-8 from its text, where that is replaced. So may a handler from a body past the
     * limits it is read in here. A form or a Protobuf message is no JSON either way.
     */
    private static boolean holdsAnObject(ContainerRequestContext ctx, byte[] body, ObjectMapper json) {
        try {
            byte[] sent = decompressed(ctx, body);
            return isObject(() -> json.readTree(sent))
                    || isObject(() -> json.readTree(new String(sent, StandardCharsets.UTF_8)));
        } catch (AwsException e) {
            LOG.debugv(e, "Request body does not decompress, or to more than is read of one");
            return true;
        }
    }

    private static boolean isObject(Supplier<JsonNode> read) {
        try {
            return read.get().isObject();
        } catch (StreamConstraintsException e) {
            LOG.debugv(e, "Request body is past the limits it is read in");
            return true;
        } catch (JacksonException e) {
            LOG.debugv(e, "Request body holds no JSON");
            return false;
        }
    }

    /** The body decompressed where it is compressed and says so; a handler that takes no compressed one refuses it. */
    private static byte[] decompressed(ContainerRequestContext ctx, byte[] body) {
        String encoding = ctx.getHeaderString(HttpHeaders.CONTENT_ENCODING);
        boolean gzip = body.length > 1 && (body[0] & 0xFF) == 0x1F && (body[1] & 0xFF) == 0x8B;
        return gzip && encoding != null && AwsJsonCborController.isGZipped(List.of(encoding))
                ? AwsJsonCborController.decodeBody(body) : body;
    }

    /**
     * The document a body holds, told by its bytes and not by its {@code Content-Type}, which only some operations
     * look at: one whose route takes any content type reads its body as JSON whatever the type says. A CBOR map, list
     * or tagged item starts with a byte no JSON text starts with. Every JSON body is read as UTF-8 whatever charset
     * its type gives, and its invalid bytes are replaced by some operations and refused by others, so a body with any
     * holds no document.
     */
    static JsonNode readTree(byte[] body, ObjectMapper json) throws IOException {
        int first = body.length == 0 ? 0 : body[0] & 0xFF;
        if (first >= CBOR_FIRST_LIST && first <= CBOR_LAST_TAG) {
            return CBOR_MAPPER.readTree(body);
        }
        requireUtf8(body);
        return json.readTree(body);
    }

    private static void requireUtf8(byte[] body) throws CharacterCodingException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        ByteBuffer bytes = ByteBuffer.wrap(body);
        CharBuffer characters = CharBuffer.allocate(8192);
        CoderResult result;
        do {
            characters.clear();
            result = decoder.decode(bytes, characters, true);
        } while (result.isOverflow());
        if (result.isError()) {
            result.throwException();
        }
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
