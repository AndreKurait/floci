package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * The rules of a web ACL or rule group as the WAF API has them. A template names the ARN of a set or group a statement
 * refers to {@code Arn}, the API {@code ARN}; and a template gives the text to search for as it is in
 * {@code SearchString} or base64-encoded in {@code SearchStringBase64}, the API base64-encoded in {@code SearchString}.
 */
final class WafV2Rules {

    private WafV2Rules() {
    }

    static JsonNode ofTemplate(JsonNode rules) {
        if (rules.isArray()) {
            ArrayNode list = JsonNodeFactory.instance.arrayNode();
            rules.forEach(rule -> list.add(ofTemplate(rule)));
            return list;
        }
        if (!rules.isObject()) {
            return rules;
        }
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        rules.properties().forEach(member -> {
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "Arn" -> result.set("ARN", value);
                case "SearchString" -> result.put("SearchString", Base64.getEncoder()
                        .encodeToString(JsonNodes.asText(value).getBytes(StandardCharsets.UTF_8)));
                case "SearchStringBase64" -> result.set("SearchString", value);
                default -> result.set(member.getKey(), ofTemplate(value));
            }
        });
        return result;
    }
}
