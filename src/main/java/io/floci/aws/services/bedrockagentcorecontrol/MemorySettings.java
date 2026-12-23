package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The settings of an AgentCore memory that Floci stores and returns without acting on them: the
 * metadata keys to index, the namespace variable keys and the stream delivery resources. Each is
 * the API's own camelCase shape, kept as the request carried it. A {@code null} member is one the
 * request left out.
 */
public record MemorySettings(JsonNode indexedKeys, JsonNode namespaceKeys, JsonNode streamDeliveryResources) {

    public static final MemorySettings NONE = new MemorySettings(null, null, null);

    private static final int MAX_INDEXED_KEYS = 10;
    private static final int MAX_NAMESPACE_KEYS = 5;
    private static final int MAX_ALLOWED_VALUES = 10;
    private static final int MAX_METADATA_KEY = 128;
    private static final int MAX_NAMESPACE_KEY = 32;
    private static final int MAX_ALLOWED_VALUE = 64;
    private static final int MAX_REGEX_PATTERN = 64;
    private static final String METADATA_KEY_REGEX = "^[a-zA-Z0-9\\s._:/=+@-]*$";
    private static final Pattern METADATA_KEY = Pattern.compile(METADATA_KEY_REGEX);
    private static final String NAMESPACE_KEY_REGEX = "^(?!memoryStrategyId$|actorId$|sessionId$)[a-z][a-z0-9]*$";
    private static final Pattern NAMESPACE_KEY = Pattern.compile(NAMESPACE_KEY_REGEX);
    private static final String ALLOWED_VALUE_REGEX = "^[a-z0-9][a-z0-9-_]*$";
    private static final Pattern ALLOWED_VALUE = Pattern.compile(ALLOWED_VALUE_REGEX);
    private static final String ARN_REGEX =
            "^arn:[a-z0-9-\\.]{1,63}:[a-z0-9-\\.]{0,63}:[a-z0-9-\\.]{0,63}:[a-z0-9-\\.]{0,63}:[^/].{0,1023}$"; // partition-literal[arn-regex]: model member Arn, quoted verbatim
    private static final Pattern ARN = Pattern.compile(ARN_REGEX);
    private static final List<String> VALUE_TYPES = List.of("STRING", "STRINGLIST", "NUMBER");
    private static final List<String> CONTENT_TYPES = List.of("MEMORY_RECORDS");
    private static final List<String> CONTENT_LEVELS = List.of("METADATA_ONLY", "FULL_CONTENT");

    /**
     * Rejects a value outside the API's limits with the ValidationException wording of the service.
     * {@code indexedKeysPath} names the indexed keys member the request used, which differs between
     * {@code CreateMemory} and {@code UpdateMemory}.
     */
    public void validate(String indexedKeysPath) {
        List<String> violations = new ArrayList<>();
        checkIndexedKeys(violations, indexedKeysPath);
        checkNamespaceKeys(violations);
        checkStreamDelivery(violations);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /**
     * The keys of {@code existing} followed by the keys of {@code added} it does not already hold.
     * A declared key is never removed or retyped by the API, so a key named again is left as it is.
     */
    public static JsonNode mergeIndexedKeys(JsonNode existing, JsonNode added) {
        if (!present(added)) {
            return existing;
        }
        ArrayNode merged = JsonNodeFactory.instance.arrayNode();
        Set<String> names = new HashSet<>();
        for (JsonNode source : new JsonNode[] {existing, added}) {
            if (!present(source)) {
                continue;
            }
            for (JsonNode entry : source) {
                if (names.add(JsonNodes.asText(entry.path("key")))) {
                    merged.add(entry);
                }
            }
        }
        return merged;
    }

    private void checkIndexedKeys(List<String> violations, String rootPath) {
        if (!present(indexedKeys)) {
            return;
        }
        if (!indexedKeys.isArray()) {
            violations.add(notAList(rootPath));
            return;
        }
        addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(rootPath, indexedKeys.size(), 1,
                MAX_INDEXED_KEYS));
        for (int i = 0; i < indexedKeys.size(); i++) {
            JsonNode entry = indexedKeys.get(i);
            String path = rootPath + "[" + i + "]";
            if (!entry.isObject()) {
                violations.add(notAStructure(path));
                continue;
            }
            checkString(violations, path + ".key", entry.path("key"), 1, MAX_METADATA_KEY, METADATA_KEY,
                    METADATA_KEY_REGEX);
            checkEnum(violations, path + ".type", entry.path("type"), VALUE_TYPES, true);
        }
    }

    private void checkNamespaceKeys(List<String> violations) {
        if (!present(namespaceKeys)) {
            return;
        }
        if (!namespaceKeys.isArray()) {
            violations.add(notAList("namespaceKeys"));
            return;
        }
        addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange("namespaceKeys", namespaceKeys.size(), 0,
                MAX_NAMESPACE_KEYS));
        for (int i = 0; i < namespaceKeys.size(); i++) {
            JsonNode entry = namespaceKeys.get(i);
            String path = "namespaceKeys[" + i + "]";
            if (!entry.isObject()) {
                violations.add(notAStructure(path));
                continue;
            }
            checkString(violations, path + ".key", entry.path("key"), 1, MAX_NAMESPACE_KEY, NAMESPACE_KEY,
                    NAMESPACE_KEY_REGEX);
            checkNamespaceValidation(violations, path + ".validation", entry.path("validation"));
        }
    }

    private static void checkNamespaceValidation(List<String> violations, String path, JsonNode validation) {
        if (!present(validation)) {
            return;
        }
        if (!validation.isObject()) {
            violations.add(notAStructure(path));
            return;
        }
        JsonNode allowed = validation.path("allowedValues");
        if (present(allowed)) {
            String allowedPath = path + ".allowedValues";
            if (!allowed.isArray()) {
                violations.add(notAList(allowedPath));
            } else {
                addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(allowedPath, allowed.size(), 1,
                        MAX_ALLOWED_VALUES));
                for (int i = 0; i < allowed.size(); i++) {
                    checkString(violations, allowedPath + "[" + i + "]", allowed.get(i), 1, MAX_ALLOWED_VALUE,
                            ALLOWED_VALUE, ALLOWED_VALUE_REGEX);
                }
            }
        }
        JsonNode regex = validation.path("regexPattern");
        if (present(regex)) {
            checkString(violations, path + ".regexPattern", regex, 1, MAX_REGEX_PATTERN, null, null);
        }
    }

    private void checkStreamDelivery(List<String> violations) {
        if (!present(streamDeliveryResources)) {
            return;
        }
        if (!streamDeliveryResources.isObject()) {
            violations.add(notAStructure("streamDeliveryResources"));
            return;
        }
        JsonNode resources = streamDeliveryResources.path("resources");
        String resourcesPath = "streamDeliveryResources.resources";
        if (!present(resources)) {
            violations.add(SmithyValidationErrors.notNull(resourcesPath));
            return;
        }
        if (!resources.isArray()) {
            violations.add(notAList(resourcesPath));
            return;
        }
        addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(resourcesPath, resources.size(), 0, 1));
        for (int i = 0; i < resources.size(); i++) {
            checkStreamResource(violations, resourcesPath + "[" + i + "]", resources.get(i));
        }
    }

    private static void checkStreamResource(List<String> violations, String path, JsonNode resource) {
        if (!resource.isObject()) {
            violations.add(notAStructure(path));
            return;
        }
        JsonNode kinesis = resource.path("kinesis");
        String kinesisPath = path + ".kinesis";
        if (!present(kinesis)) {
            violations.add(SmithyValidationErrors.notNull(kinesisPath));
            return;
        }
        if (!kinesis.isObject()) {
            violations.add(notAStructure(kinesisPath));
            return;
        }
        checkString(violations, kinesisPath + ".dataStreamArn", kinesis.path("dataStreamArn"), 0,
                Integer.MAX_VALUE, ARN, ARN_REGEX);
        JsonNode contents = kinesis.path("contentConfigurations");
        String contentsPath = kinesisPath + ".contentConfigurations";
        if (!present(contents)) {
            violations.add(SmithyValidationErrors.notNull(contentsPath));
            return;
        }
        if (!contents.isArray()) {
            violations.add(notAList(contentsPath));
            return;
        }
        addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(contentsPath, contents.size(), 1, 1));
        for (int i = 0; i < contents.size(); i++) {
            String contentPath = contentsPath + "[" + i + "]";
            JsonNode content = contents.get(i);
            if (!content.isObject()) {
                violations.add(notAStructure(contentPath));
                continue;
            }
            checkEnum(violations, contentPath + ".type", content.path("type"), CONTENT_TYPES, true);
            checkEnum(violations, contentPath + ".level", content.path("level"), CONTENT_LEVELS, false);
        }
    }

    private static void checkString(List<String> violations, String path, JsonNode value, int min, int max,
                                    Pattern pattern, String regex) {
        if (!present(value)) {
            violations.add(SmithyValidationErrors.notNull(path));
            return;
        }
        if (!value.isString()) {
            violations.add("Value at '" + path + "' failed to satisfy constraint: Member must be a string");
            return;
        }
        String text = JsonNodes.asText(value);
        if (max != Integer.MAX_VALUE) {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(path, text, min, max));
        }
        if (pattern != null && !pattern.matcher(text).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, text, regex));
        }
    }

    private static void checkEnum(List<String> violations, String path, JsonNode value, List<String> allowed,
                                  boolean required) {
        if (!present(value)) {
            if (required) {
                violations.add(SmithyValidationErrors.notNull(path));
            }
            return;
        }
        String text = value.isString() ? JsonNodes.asText(value) : null;
        if (text == null || !allowed.contains(text)) {
            violations.add(SmithyValidationErrors.notInEnum(text == null ? JsonNodes.asText(value) : text, path,
                    allowed));
        }
    }

    private static String notAList(String path) {
        return "Value at '" + path + "' failed to satisfy constraint: Member must be a list";
    }

    private static String notAStructure(String path) {
        return "Value at '" + path + "' failed to satisfy constraint: Member must be a structure";
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    private static boolean present(JsonNode node) {
        return node != null && !node.isMissingNode() && !node.isNull();
    }
}
