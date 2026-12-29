package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.StoredPolicyForm;
import tools.jackson.core.JacksonException;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The form Secrets Manager gives a secret's resource policy back in and decides requests by: Jackson's default pretty
 * printer, the elements in a fixed order, {@code Effect} spelled {@code Allow} or {@code Deny} in whatever case it was
 * put, and a condition's operators in the order a {@link HashMap} holds them. The values stay as they were put.
 */
final class ResourcePolicyForm {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** Jackson's default pretty printer, with the line feed AWS writes on any platform. */
    private static final DefaultPrettyPrinter PRETTY =
            new DefaultPrettyPrinter().withObjectIndenter(new DefaultIndenter("  ", "\n"));

    private ResourcePolicyForm() {
    }

    /** The policy in that form; one that is no JSON object, which only an older version took, stays as it is. */
    static String of(String policy) {
        if (policy == null) {
            return null;
        }
        try {
            if (!(StoredPolicyForm.readerKeepingDecimalScale(MAPPER).readTree(policy) instanceof ObjectNode document)) {
                return policy;
            }
            ObjectNode kept = ordered(document, StoredPolicyForm.DOCUMENT_ELEMENTS);
            JsonNode statements = kept.path("Statement");
            if (statements.isArray()) {
                List<JsonNode> each = statements.valueStream().map(ResourcePolicyForm::statement).toList();
                kept.putArray("Statement").addAll(each);
            } else if (statements.isObject()) {
                kept.set("Statement", statement(statements));
            }
            return MAPPER.writer().with(PRETTY).writeValueAsString(kept);
        } catch (JacksonException ignored) {
            // It allows and denies nothing, and whoever put it reads it back.
            return policy;
        }
    }

    private static JsonNode statement(JsonNode statement) {
        if (!(statement instanceof ObjectNode given)) {
            return statement;
        }
        ObjectNode kept = ordered(given, StoredPolicyForm.STATEMENT_ELEMENTS);
        String effect = JsonNodes.asText(given.path("Effect"));
        for (String known : List.of("Allow", "Deny")) {
            if (known.equalsIgnoreCase(effect)) {
                kept.set("Effect", StringNode.valueOf(known));
            }
        }
        if (given.get("Condition") instanceof ObjectNode condition) {
            Map<String, JsonNode> operators = new HashMap<>();
            condition.properties().forEach(operator -> operators.put(operator.getKey(), operator.getValue()));
            kept.set("Condition", StoredPolicyForm.inHashMapOrder(MAPPER, operators));
        }
        return kept;
    }

    /** The known elements in their order, then any others as they were put. */
    private static ObjectNode ordered(ObjectNode given, List<String> elements) {
        ObjectNode kept = MAPPER.createObjectNode();
        for (String element : elements) {
            if (given.has(element)) {
                kept.set(element, given.get(element));
            }
        }
        given.properties().forEach(element -> kept.putIfAbsent(element.getKey(), element.getValue()));
        return kept;
    }
}
