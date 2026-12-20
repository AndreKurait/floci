package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Transforms only the role and user identities in a trust policy's Principal.AWS entries. */
public final class TrustPolicyPrincipalIds {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern ID = Pattern.compile("(?:AROA|AIDA)[A-Z0-9]+");

    private TrustPolicyPrincipalIds() {
    }

    /** Whether {@code value} is the unique ID of a role or a user, as a policy names one it is bound to. */
    public static boolean isIdentityId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    static String rewrite(String document, UnaryOperator<String> mapping) {
        if (document == null || document.isBlank()) {
            return document;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(document);
        } catch (JacksonException ignored) {
            // Reading or restoring a historical row must preserve an older accepted document.
            return document;
        }
        if (root == null) {
            return document;
        }
        JsonNode statements = root.path("Statement");
        Iterable<JsonNode> entries = statements.isArray() ? statements : List.of(statements);
        boolean changed = false;
        for (JsonNode statement : entries) {
            if (!(statement.path("Principal") instanceof ObjectNode principal)) {
                continue;
            }
            JsonNode aws = principal.path("AWS");
            if (aws.isString()) {
                String replacement = mapping.apply(aws.textValue());
                if (!replacement.equals(aws.textValue())) {
                    principal.put("AWS", replacement);
                    changed = true;
                }
            } else if (aws instanceof ArrayNode array) {
                for (int index = 0; index < array.size(); index++) {
                    JsonNode entry = array.get(index);
                    if (entry.isString()) {
                        String replacement = mapping.apply(entry.textValue());
                        if (!replacement.equals(entry.textValue())) {
                            array.set(index, MAPPER.getNodeFactory().textNode(replacement));
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed ? root.toString() : document;
    }
}
