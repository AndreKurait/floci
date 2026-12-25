package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SystemTags;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The tags in a request, which monitors, subscriptions and cost categories take alike. */
final class CostResourceTags {

    private static final Pattern TEXT = Pattern.compile("[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*");

    private CostResourceTags() {
    }

    /** The request's {@code ResourceTags}, none where it may leave them out and does. */
    static Map<String, String> of(JsonNode request, boolean required) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (!required && (request == null || !request.hasNonNull("ResourceTags"))) {
            return tags;
        }
        JsonNode input = request.path("ResourceTags");
        if (!input.isArray() || input.size() > 200) {
            throw invalid("ResourceTags must be an array of at most 200 tags.");
        }
        for (JsonNode tag : input) {
            String key = text(string(tag.path("Key"), "Key", 128), true);
            if (tags.put(key, text(string(tag.path("Value"), "Value", 256), false)) != null) {
                throw invalid("Each resource tag key must be unique.");
            }
        }
        requireFits(SystemTags.counted(tags));
        return tags;
    }

    /** The request's {@code ResourceTagKeys}. */
    static List<String> keys(JsonNode request) {
        JsonNode input = request.path("ResourceTagKeys");
        if (!input.isArray() || input.size() > 200) {
            throw invalid("ResourceTagKeys must be an array of at most 200 strings.");
        }
        List<String> keys = new ArrayList<>();
        for (JsonNode key : input) {
            keys.add(text(string(key, "ResourceTagKeys", 128), true));
        }
        return keys;
    }

    static void requireFits(int count) {
        if (count > 50) {
            throw new AwsException("TooManyTagsException", "A resource may have at most 50 user tags.", 400);
        }
    }

    private static String string(JsonNode value, String name, int maximum) {
        if (!value.isString() || value.stringValue(null).length() > maximum) {
            throw invalid(name + " must be a string of at most " + maximum + " characters.");
        }
        return value.stringValue(null);
    }

    private static String text(String value, boolean key) {
        String trimmed = value.strip();
        if (!TEXT.matcher(trimmed).matches()
                || (key && (trimmed.isEmpty() || trimmed.regionMatches(true, 0, "aws:", 0, 4) && !SystemTags.given(trimmed)))) {
            throw invalid("Resource tags must use valid characters and must not use reserved AWS keys.");
        }
        return trimmed;
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
