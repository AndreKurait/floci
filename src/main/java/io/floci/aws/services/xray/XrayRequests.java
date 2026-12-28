package io.floci.aws.services.xray;

import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import jakarta.ws.rs.WebApplicationException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Reads the bodies of X-Ray's requests. */
final class XrayRequests {

    private XrayRequests() {
    }

    /** The JSON of a request's body without its null members, an empty object when it has none. */
    static JsonNode read(ObjectMapper objectMapper, String body) {
        try {
            return JsonNodes.dropNulls(objectMapper.readTree(body == null || body.isBlank() ? "{}" : body));
        } catch (JacksonException e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}
