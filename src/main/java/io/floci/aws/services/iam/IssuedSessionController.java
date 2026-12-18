package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.auth.SigV4aSignature;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Explicitly enabled local management protocol, separate from AWS Query operations. */
@Path("/_floci/iam/issued-sessions")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class IssuedSessionController {
    private static final int MAX_BODY_BYTES = 16384;
    private static final ObjectMapper JSON = JacksonConfig.jsonMapperBuilder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final Set<String> VERIFY_FIELDS = Set.of(
            "correlationId", "accessKeyId", "sessionToken", "stringToSign", "signature");
    private static final Set<String> SELECTORS = Set.of("accessKeyId", "principalId", "principalArn");
    /** SigV4's HMAC-SHA256 signature: 32 bytes, hex. */
    private static final String SIGV4_SIGNATURE = "[a-fA-F0-9]{64}";
    /** SigV4A's DER-encoded ECDSA P-256 signature: a SEQUENCE of r and s, at most 72 bytes, hex (even length). */
    private static final String SIGV4A_SIGNATURE = "(?:[a-fA-F0-9]{2}){8,72}";
    private final IssuedSessionVerifier verifier;
    private final boolean enabled;
    private final RequestContext requestContext;

    @Inject
    public IssuedSessionController(IssuedSessionVerifier verifier, EmulatorConfig config,
                                   RequestContext requestContext) {
        this(verifier, config.services().iam().enabled()
                && config.services().iam().issuedSessionVerificationEnabled(), requestContext);
    }

    IssuedSessionController(IssuedSessionVerifier verifier, boolean enabled) {
        this(verifier, enabled, new RequestContext());
    }

    IssuedSessionController(IssuedSessionVerifier verifier, boolean enabled, RequestContext requestContext) {
        this.verifier = verifier;
        this.enabled = enabled;
        this.requestContext = requestContext;
    }

    @POST
    @Path("/verify")
    public Response verify(InputStream body) {
        return handle(body, true);
    }

    @POST
    @Path("/lookup")
    public Response lookup(InputStream body) {
        return handle(body, false);
    }

    private Response handle(InputStream body, boolean verify) {
        if (!enabled) {
            return error(404, "IssuedSessionVerificationDisabled");
        }
        Map<String, String> request;
        try {
            request = parse(body, verify);
        } catch (IOException | JacksonException | IllegalArgumentException error) {
            return error(400, "InvalidIssuedSessionRequest");
        }
        // A lookup names another principal's session by selector, so it answers only a caller holding a registered
        // management credential, and only for that credential's own account.
        if (!verify && requestContext.getVerifiedAccountId() == null) {
            return error(403, "IssuedSessionVerificationFailed");
        }
        try {
            return Response.ok(verify ? verifier.verify(request)
                    : verifier.lookup(request, requestContext.getVerifiedAccountId()))
                    .header("Cache-Control", "no-store").build();
        } catch (RuntimeException error) {
            return error(403, "IssuedSessionVerificationFailed");
        }
    }

    static Map<String, String> parse(InputStream body, boolean verify) throws IOException {
        if (body == null) {
            throw new IllegalArgumentException();
        }
        byte[] bytes = body.readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException();
        }
        JsonNode tree;
        try (JsonParser parser = JSON.createParser(bytes)) {
            tree = JSON.readTree(parser);
            if (tree == null || !tree.isObject() || parser.nextToken() != null) {
                throw new IllegalArgumentException();
            }
        }
        Map<String, String> result = new HashMap<>();
        for (Map.Entry<String, JsonNode> field : tree.properties()) {
            if (!field.getValue().isString()) {
                throw new IllegalArgumentException();
            }
            result.put(field.getKey(), field.getValue().textValue());
        }
        String correlation = result.get("correlationId");
        if (correlation == null || !correlation.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException();
        }
        if (verify) {
            if (!result.keySet().equals(VERIFY_FIELDS)
                    || !IssuedSessionVerifier.validSelector("accessKeyId", result.get("accessKeyId"))
                    || result.get("sessionToken").isEmpty() || result.get("sessionToken").length() > 4096
                    || result.get("stringToSign").isEmpty() || result.get("stringToSign").length() > 2048
                    || !result.get("signature").matches(signatureShape(result.get("stringToSign")))) {
                throw new IllegalArgumentException();
            }
        } else {
            if (result.size() != 2) {
                throw new IllegalArgumentException();
            }
            String selector = result.keySet().stream().filter(SELECTORS::contains).findFirst().orElseThrow(
                    IllegalArgumentException::new);
            if (!IssuedSessionVerifier.validSelector(selector, result.get(selector))) {
                throw new IllegalArgumentException();
            }
        }
        return Map.copyOf(result);
    }

    /**
     * The signature shape a verify request must carry: a SigV4A string to sign ({@code AWS4-ECDSA-P256-SHA256}) is
     * signed with ECDSA P-256 and carries a DER signature; every other string to sign carries SigV4's HMAC signature.
     */
    static String signatureShape(String stringToSign) {
        return stringToSign.startsWith(SigV4aSignature.ALGORITHM + "\n") ? SIGV4A_SIGNATURE : SIGV4_SIGNATURE;
    }

    private static Response error(int status, String code) {
        return Response.status(status).entity(Map.of("code", code)).header("Cache-Control", "no-store").build();
    }
}
