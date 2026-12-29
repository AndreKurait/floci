package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SystemTags;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Strict parsing opt-in for the new policy APIs; existing Batch readers are unchanged. */
@ApplicationScoped
public class BatchSchedulingPolicyReader {
    private final ObjectReader reader;

    @Inject
    public BatchSchedulingPolicyReader(ObjectMapper mapper) {
        reader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    }

    public JsonNode object(String body) {
        if (body == null || body.isBlank()) {
            throw invalid("A JSON object request body is required.");
        }
        try {
            JsonNode value = reader.readValue(body);
            if (value == null || !value.isObject()) {
                throw invalid("The request body must be a JSON object.");
            }
            return value;
        } catch (JacksonException failure) {
            throw invalid("Malformed JSON request body.");
        }
    }

    public static Map<String, String> tags(JsonNode request, boolean required) {
        JsonNode value = request.get("tags");
        if (value == null || value.isNull()) {
            if (required) {
                throw invalid("tags must be a string map.");
            }
            return Map.of();
        }
        if (!value.isObject()) {
            throw invalid("tags must be a string map.");
        }
        Map<String, String> result = new LinkedHashMap<>();
        value.properties().forEach(entry -> {
            if (!entry.getValue().isTextual()) {
                throw invalid("Tag values must be strings.");
            }
            result.put(entry.getKey(), entry.getValue().textValue());
        });
        return tags(result);
    }

    public static Map<String, String> tags(Map<String, String> tags) {
        if (tags == null || SystemTags.counted(tags) > 50) {
            throw invalid("A policy supports at most 50 tags.");
        }
        tags.forEach((key, value) -> {
            tagKey(key);
            if (value == null || value.codePointCount(0, value.length()) > 256
                    || value.toLowerCase(Locale.ROOT).startsWith("aws:")) {
                throw invalid("Tag values must contain 0-256 characters and cannot start with aws:.");
            }
        });
        return Map.copyOf(tags);
    }

    private static void tagKey(String key) {
        if (key == null || key.isEmpty() || key.codePointCount(0, key.length()) > 128
                || key.toLowerCase(Locale.ROOT).startsWith("aws:") && !SystemTags.given(key)) {
            throw invalid("Tag keys must contain 1-128 characters and cannot start with aws:.");
        }
    }

    public static AwsException invalid(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
