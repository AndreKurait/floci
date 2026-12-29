package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.Digests;
import jakarta.ws.rs.core.MultivaluedMap;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * What tells a stack set request sent again from another one: the ID its caller gave it, an {@code OperationId} or a
 * {@code ClientRequestToken}, and a digest of everything it asks for.
 *
 * @param id     the ID, or null where the request gives none, which is then never one sent again
 * @param digest the digest, or null where the call isn't an API request
 */
public record IdentifiedRequest(String id, String digest) {

    static final IdentifiedRequest NONE = new IdentifiedRequest(null, null);

    /** The request for {@code action} with these parameters, its ID in {@code idMember}. */
    static IdentifiedRequest of(String action, MultivaluedMap<String, String> params, String idMember) {
        StringJoiner canonical = new StringJoiner("&");
        canonical.add(action);
        new TreeMap<>(params).forEach((name, values) -> {
            // A presigned request carries its signature among its parameters, which differs each time it is sent.
            if (!name.startsWith("X-Amz-")) {
                values.forEach(value -> canonical.add(encoded(name) + "=" + encoded(value)));
            }
        });
        return new IdentifiedRequest(params.getFirst(idMember), Digests.sha256Hex(canonical.toString()));
    }

    private static String encoded(String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** Whether this is the request with that ID and digest, sent again. */
    boolean repeats(String earlierId, String earlierDigest) {
        return id != null && digest != null && id.equals(earlierId) && digest.equals(earlierDigest);
    }
}
