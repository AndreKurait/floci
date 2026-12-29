package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * A role's trust policy as IAM reads it back. {@code CreateRole} answers with the document it was sent. AWS's
 * recordings of {@code GetRole}, {@code ListRoles} and the instance profile operations show it written again:
 * without blanks, the elements of the document and of each statement in one order, and a list of one principal or
 * one action as that value. A condition is given as it was sent, no recording showing a list of one value there.
 */
final class TrustPolicyDocument {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final List<String> DOCUMENT_ORDER = List.of("Version", "Id", "Statement");
    private static final List<String> STATEMENT_ORDER = List.of("Sid", "Effect", "Principal", "NotPrincipal",
            "Action", "NotAction", "Resource", "NotResource", "Condition");

    private TrustPolicyDocument() {
    }

    /** {@code document} as IAM reads it back, or itself where it is no JSON object, as an older stored one may be. */
    static String readBack(String document) {
        if (document == null) {
            return null;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(document);
        } catch (JacksonException ignored) {
            // Reading a historical row must preserve an older accepted document.
            return document;
        }
        if (!(root instanceof ObjectNode policy)) {
            return document;
        }
        ObjectNode written = ordered(policy, DOCUMENT_ORDER);
        JsonNode statements = policy.path("Statement");
        if (statements instanceof ObjectNode statement) {
            written.set("Statement", statement(statement));
        } else if (statements instanceof ArrayNode list) {
            ArrayNode rewritten = MAPPER.createArrayNode();
            list.forEach(item -> rewritten.add(item instanceof ObjectNode statement ? statement(statement) : item));
            written.set("Statement", rewritten);
        }
        return written.toString();
    }

    private static ObjectNode statement(ObjectNode sent) {
        ObjectNode statement = ordered(sent, STATEMENT_ORDER);
        for (String actions : List.of("Action", "NotAction")) {
            if (statement.has(actions)) {
                statement.set(actions, single(statement.get(actions)));
            }
        }
        for (String principals : List.of("Principal", "NotPrincipal")) {
            if (statement.get(principals) instanceof ObjectNode types) {
                ObjectNode rewritten = MAPPER.createObjectNode();
                types.properties().forEach(type -> rewritten.set(type.getKey(), single(type.getValue())));
                statement.set(principals, rewritten);
            }
        }
        return statement;
    }

    /** The members of {@code sent} in {@code order}, and after them any the order doesn't name. */
    private static ObjectNode ordered(ObjectNode sent, List<String> order) {
        ObjectNode written = MAPPER.createObjectNode();
        for (String name : order) {
            if (sent.has(name)) {
                written.set(name, sent.get(name));
            }
        }
        sent.properties().forEach(member -> {
            if (!written.has(member.getKey())) {
                written.set(member.getKey(), member.getValue());
            }
        });
        return written;
    }

    private static JsonNode single(JsonNode value) {
        return value instanceof ArrayNode list && list.size() == 1 ? list.get(0) : value;
    }
}
