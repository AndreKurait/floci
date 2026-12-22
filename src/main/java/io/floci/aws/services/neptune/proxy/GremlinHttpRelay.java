package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.JacksonConfig;
import io.netty.handler.codec.http.QueryStringDecoder;
import org.jboss.logging.Logger;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * One Gremlin request over HTTP, as Neptune and Gremlin Server serve it: {@code GET} with the script in the
 * {@code gremlin} query parameter, or {@code POST} with a JSON body, on {@code /gremlin} or {@code /}.
 *
 * <p>The request is read whole and checked as an eval request is, by {@link GremlinRequestGuard}, and what reaches
 * the server is a request the proxy writes itself: always a {@code POST} of a JSON body naming {@code gremlin-lang},
 * with the client's script, bindings and aliases and nothing else of what it sent, so the server reads only what was
 * checked. A request framed in any way that could be read two ways is refused: a body length given twice, or both as
 * a length and chunked, a transfer coding other than chunked, a folded header. One request is served per connection,
 * and the server's answer goes back as it came, marked as closing the connection.
 */
final class GremlinHttpRelay {

    /** Gremlin Server's default {@code maxContentLength}: the most a body may take. */
    static final int MAX_BODY_BYTES = GremlinWebSocketRelay.MAX_MESSAGE_BYTES;

    private static final Logger LOG = Logger.getLogger(GremlinHttpRelay.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ObjectReader STRICT = MAPPER.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> PATHS = Set.of("/gremlin", "/");
    private static final Set<String> BODY_FIELDS = Set.of("gremlin", "bindings", "language", "aliases", "requestId");
    private static final String BINDINGS_PREFIX = "bindings.";
    private static final String ALIASES_PREFIX = "aliases.";
    private static final byte[] CONTINUE = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private GremlinHttpRelay() {
    }

    /** Why a request is refused, with the status it is answered with. */
    static final class Refused extends Exception {
        final int status;

        Refused(int status, String reason) {
            super(reason, null, false, false);
            this.status = status;
        }
    }

    /** A request as read: its method, target, headers by lower-case name, and body. */
    record Request(String method, String target, Map<String, List<String>> headers, byte[] body) {
    }

    /**
     * Serves the request whose head the client has sent: reads its body from {@code clientIn}, then either answers
     * the client with a refusal or sends the server the request the proxy writes for it and relays the answer.
     */
    static void serve(String clusterId, NeptuneConnectionGate gate, byte[] head, InputStream clientIn,
                      OutputStream clientOut, InputStream backendIn, OutputStream backendOut) throws IOException {
        byte[] canonical;
        try {
            Request request = read(head, clientIn, clientOut);
            Optional<String> unsigned = admit(gate, request);
            if (unsigned.isPresent()) {
                clientOut.write(forbidden(unsigned.get()));
                clientOut.flush();
                return;
            }
            Canonical checked = canonical(request);
            Optional<String> denied = gate.authorizeQuery(GremlinRequestGuard.scriptActions(checked.script()),
                    "Gremlin");
            if (denied.isPresent()) {
                clientOut.write(forbidden(denied.get()));
                clientOut.flush();
                return;
            }
            canonical = checked.message();
        } catch (Refused refused) {
            LOG.warnv("Neptune cluster {0} refused a Gremlin request over HTTP: {1}", clusterId, refused.getMessage());
            clientOut.write(refusal(refused.status, refused.getMessage()));
            clientOut.flush();
            return;
        }
        backendOut.write(canonical);
        backendOut.flush();
        byte[] responseHead = GremlinWebSocketRelay.readHead(backendIn);
        if (responseHead == null) {
            return;
        }
        clientOut.write(closing(responseHead));
        backendIn.transferTo(clientOut);
        clientOut.flush();
    }

    /** The request, its body read by the framing its head gives, which must be unambiguous. */
    static Request read(byte[] head, InputStream in, OutputStream out) throws IOException, Refused {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        String[] lines = text.substring(0, text.length() - 4).split("\r\n", -1);
        for (String line : lines) {
            if (line.indexOf('\r') >= 0 || line.indexOf('\n') >= 0 || line.indexOf('\0') >= 0) {
                throw new Refused(400, "a header line not ended by CRLF");
            }
        }
        String[] requestLine = lines[0].split(" ", -1);
        if (requestLine.length != 3 || !(requestLine[2].equals("HTTP/1.1") || requestLine[2].equals("HTTP/1.0"))) {
            throw new Refused(400, "a request line that is not HTTP/1.1");
        }
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (line.isEmpty() || line.charAt(0) == ' ' || line.charAt(0) == '\t' || colon <= 0
                    || line.substring(0, colon).chars().anyMatch(c -> c <= ' ' || c >= 0x7F)) {
                throw new Refused(400, "a header line that is folded or has no name");
            }
            headers.computeIfAbsent(line.substring(0, colon).toLowerCase(Locale.ROOT), name -> new ArrayList<>())
                    .add(line.substring(colon + 1).trim());
        }
        String method = requestLine[0];
        String target = requestLine[1];
        if (!"GET".equals(method) && !"POST".equals(method)) {
            throw new Refused(405, "a " + printable(method) + " request, where Gremlin takes GET or POST");
        }
        if (!PATHS.contains(new QueryStringDecoder(target).path())) {
            throw new Refused(404, "a request for a path Gremlin is not served on");
        }
        List<String> lengths = headers.getOrDefault("content-length", List.of());
        List<String> codings = headers.getOrDefault("transfer-encoding", List.of());
        if (lengths.size() > 1) {
            throw new Refused(400, "a body length given twice");
        }
        if (!lengths.isEmpty() && !codings.isEmpty()) {
            throw new Refused(400, "a body given both a length and a transfer coding");
        }
        if (codings.size() > 1 || (codings.size() == 1 && !"chunked".equalsIgnoreCase(codings.get(0)))) {
            throw new Refused(400, "a transfer coding other than chunked");
        }
        List<String> expectations = headers.getOrDefault("expect", List.of());
        if (expectations.size() > 1 || (expectations.size() == 1
                && !"100-continue".equalsIgnoreCase(expectations.get(0)))) {
            throw new Refused(417, "an expectation other than 100-continue");
        }
        long length = 0;
        if (!lengths.isEmpty()) {
            if (!lengths.get(0).matches("[0-9]{1,10}")) {
                throw new Refused(400, "a body length that is not a number");
            }
            length = Long.parseLong(lengths.get(0));
            if (length > MAX_BODY_BYTES) {
                throw new Refused(413, "a body of more than " + MAX_BODY_BYTES + " bytes");
            }
        }
        boolean chunked = !codings.isEmpty();
        if ("GET".equals(method) && (chunked || length > 0)) {
            throw new Refused(400, "a GET with a body");
        }
        if (expectations.size() == 1 && (chunked || length > 0)) {
            out.write(CONTINUE);
            out.flush();
        }
        byte[] body = chunked ? readChunked(in) : in.readNBytes((int) length);
        if (body.length != length && !chunked) {
            throw new IOException("The client ended its connection inside a body");
        }
        return new Request(method, target, headers, body);
    }

    /**
     * Why a request to a cluster with IAM database authentication on lets no one in, or empty where it does: its
     * signature, over the body as it came, whose hash a client-sent {@code X-Amz-Content-SHA256} must give too.
     */
    private static Optional<String> admit(NeptuneConnectionGate gate, Request request) {
        if (gate.open()) {
            return Optional.empty();
        }
        String hash = NeptuneDataAccess.payloadHash(request.body());
        List<String> sent = request.headers().getOrDefault("x-amz-content-sha256", List.of());
        if (sent.size() > 1 || (sent.size() == 1 && !hash.equalsIgnoreCase(sent.get(0)))) {
            return Optional.of("The request's X-Amz-Content-SHA256 is not the hash of its body");
        }
        List<String> lines = new ArrayList<>();
        request.headers().forEach((name, values) -> values.forEach(value -> lines.add(name + ": " + value)));
        String target = request.target();
        int query = target.indexOf('?');
        return gate.admit(request.method(), query < 0 ? target : target.substring(0, query),
                query < 0 ? null : target.substring(query + 1), lines, hash);
    }

    /** The request the server is sent, and the script it carries, which was checked. */
    record Canonical(byte[] message, String script) {
    }

    /** The request the server is sent for {@code request}, once its script is checked. */
    static Canonical canonical(Request request) throws Refused {
        String script;
        Map<String, Object> bindings = new LinkedHashMap<>();
        Map<String, String> aliases = new LinkedHashMap<>();
        String requestId = null;
        if ("GET".equals(request.method())) {
            Map<String, List<String>> parameters = new QueryStringDecoder(request.target()).parameters();
            for (Map.Entry<String, List<String>> parameter : parameters.entrySet()) {
                String name = parameter.getKey();
                if (parameter.getValue().size() != 1) {
                    throw new Refused(400, "a query parameter given more than once");
                }
                String value = parameter.getValue().get(0);
                if (name.startsWith(BINDINGS_PREFIX)) {
                    bindings.put(name.substring(BINDINGS_PREFIX.length()), value);
                } else if (name.startsWith(ALIASES_PREFIX)) {
                    aliases.put(name.substring(ALIASES_PREFIX.length()), value);
                } else if (!Set.of("gremlin", "language", "requestId").contains(name)) {
                    throw new Refused(400, "a query parameter Gremlin does not take");
                }
            }
            script = parameters.containsKey("gremlin") ? parameters.get("gremlin").get(0) : null;
            requestId = parameters.containsKey("requestId") ? parameters.get("requestId").get(0) : null;
        } else {
            List<String> types = request.headers().getOrDefault("content-type", List.of());
            if (types.size() != 1 || !"application/json".equalsIgnoreCase(types.get(0).split(";", 2)[0].trim())) {
                throw new Refused(415, "a body that is not application/json");
            }
            JsonNode body;
            try {
                body = STRICT.readValue(request.body());
            } catch (RuntimeException e) {
                throw new Refused(400, "a body that is not one JSON object, each of its keys once");
            }
            if (body == null || !body.isObject()) {
                throw new Refused(400, "a body that is not one JSON object");
            }
            for (String field : body.propertyNames()) {
                if (!BODY_FIELDS.contains(field)) {
                    throw new Refused(400, "a body field Gremlin over HTTP does not take here");
                }
            }
            JsonNode gremlin = body.get("gremlin");
            script = gremlin != null && gremlin.isString() ? gremlin.asString() : null;
            JsonNode bound = body.get("bindings");
            if (bound != null && !bound.isNull()) {
                if (!bound.isObject()) {
                    throw new Refused(400, "bindings that are not an object");
                }
                for (Map.Entry<String, JsonNode> binding : bound.properties()) {
                    bindings.put(binding.getKey(), MAPPER.treeToValue(binding.getValue(), Object.class));
                }
            }
            JsonNode aliased = body.get("aliases");
            if (aliased != null && !aliased.isNull()) {
                if (!aliased.isObject()) {
                    throw new Refused(400, "aliases that are not an object");
                }
                for (Map.Entry<String, JsonNode> alias : aliased.properties()) {
                    if (!alias.getValue().isString()) {
                        throw new Refused(400, "an alias that is not a name");
                    }
                    aliases.put(alias.getKey(), alias.getValue().asString());
                }
            }
            JsonNode id = body.get("requestId");
            requestId = id == null || id.isNull() ? null : id.isString() ? id.asString() : "";
        }
        if (script == null || script.isEmpty()) {
            throw new Refused(400, "no gremlin script");
        }
        if (requestId != null) {
            try {
                UUID.fromString(requestId);
            } catch (IllegalArgumentException e) {
                throw new Refused(400, "a requestId that is not a UUID");
            }
        }
        String refusal = GremlinRequestGuard.scriptRefusal(script, bindings);
        if (refusal != null) {
            throw new Refused(400, refusal);
        }
        ObjectNode sent = MAPPER.createObjectNode();
        sent.put("gremlin", script);
        sent.put("language", GremlinRequestGuard.SCRIPT_LANGUAGE);
        sent.set("bindings", MAPPER.valueToTree(bindings));
        sent.set("aliases", MAPPER.valueToTree(aliases));
        if (requestId != null) {
            sent.put("requestId", requestId);
        }
        byte[] json = MAPPER.writeValueAsBytes(sent);
        StringBuilder head = new StringBuilder("POST /gremlin HTTP/1.1\r\nHost: localhost\r\n")
                .append("Content-Type: application/json\r\nContent-Length: ").append(json.length).append("\r\n");
        for (String name : List.of("accept", "accept-encoding")) {
            List<String> values = request.headers().getOrDefault(name, List.of());
            if (values.size() == 1 && values.get(0).chars().allMatch(c -> c >= ' ' && c < 0x7F)) {
                head.append(name.equals("accept") ? "Accept" : "Accept-Encoding").append(": ")
                        .append(values.get(0)).append("\r\n");
            }
        }
        head.append("Connection: close\r\n\r\n");
        byte[] headBytes = head.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] message = new byte[headBytes.length + json.length];
        System.arraycopy(headBytes, 0, message, 0, headBytes.length);
        System.arraycopy(json, 0, message, headBytes.length, json.length);
        return new Canonical(message, script);
    }

    /** A {@code 403}, as Neptune refuses a request IAM database authentication does not let in, saying why. */
    static byte[] forbidden(String reason) {
        byte[] body = NeptuneDataAccess.accessDeniedBody(reason);
        byte[] head = ("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] response = new byte[head.length + body.length];
        System.arraycopy(head, 0, response, 0, head.length);
        System.arraycopy(body, 0, response, head.length, body.length);
        return response;
    }

    /** A chunked body, decoded, within {@link #MAX_BODY_BYTES}; trailers are read and dropped. */
    static byte[] readChunked(InputStream in) throws IOException, Refused {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = line(in);
            String size = sizeLine.split(";", 2)[0].trim();
            if (!size.matches("[0-9A-Fa-f]{1,8}")) {
                throw new Refused(400, "a chunk size that is not hexadecimal");
            }
            long chunk = Long.parseLong(size, 16);
            if (body.size() + chunk > MAX_BODY_BYTES) {
                throw new Refused(413, "a body of more than " + MAX_BODY_BYTES + " bytes");
            }
            if (chunk == 0) {
                while (!line(in).isEmpty()) {
                    // A trailer: dropped, as every header but those the proxy writes is.
                }
                return body.toByteArray();
            }
            byte[] data = in.readNBytes((int) chunk);
            if (data.length != chunk || !line(in).isEmpty()) {
                throw new Refused(400, "a chunk that is not as long as its size");
            }
            body.writeBytes(data);
        }
    }

    /** One CRLF-ended line of at most 4 KiB, without its CRLF. */
    private static String line(InputStream in) throws IOException, Refused {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int next = in.read();
            if (next < 0) {
                throw new IOException("The client ended its connection inside a chunked body");
            }
            if (next == '\r') {
                if (in.read() != '\n') {
                    throw new Refused(400, "a chunk line not ended by CRLF");
                }
                return line.toString(StandardCharsets.ISO_8859_1);
            }
            if (next == '\n' || line.size() >= 4096) {
                throw new Refused(400, "a chunk line not ended by CRLF");
            }
            line.write(next);
        }
    }

    /** The server's response head, marked as closing the connection, which the proxy does once it is relayed. */
    static byte[] closing(byte[] head) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        StringBuilder kept = new StringBuilder();
        for (String line : text.substring(0, text.length() - 4).split("\r\n", -1)) {
            if (!line.toLowerCase(Locale.ROOT).startsWith("connection:")) {
                kept.append(line).append("\r\n");
            }
        }
        return kept.append("Connection: close\r\n\r\n").toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** A refusal, as Gremlin Server words an error over HTTP: a JSON object whose {@code message} says why. */
    static byte[] refusal(int status, String reason) {
        String phrase = switch (status) {
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 413 -> "Content Too Large";
            case 415 -> "Unsupported Media Type";
            case 417 -> "Expectation Failed";
            default -> "Bad Request";
        };
        byte[] body = MAPPER.writeValueAsBytes(Map.of("message", GremlinRequestGuard.refusalMessage(reason)));
        String head = "HTTP/1.1 " + status + " " + phrase + "\r\nContent-Type: application/json\r\nContent-Length: "
                + body.length + "\r\n" + (status == 405 ? "Allow: GET, POST\r\n" : "") + "Connection: close\r\n\r\n";
        byte[] headBytes = head.getBytes(StandardCharsets.US_ASCII);
        byte[] response = new byte[headBytes.length + body.length];
        System.arraycopy(headBytes, 0, response, 0, headBytes.length);
        System.arraycopy(body, 0, response, headBytes.length, body.length);
        return response;
    }

    private static String printable(String name) {
        String shown = name.replaceAll("[^A-Za-z0-9_-]", "?");
        return shown.length() > 16 ? shown.substring(0, 16) + "..." : shown;
    }
}
