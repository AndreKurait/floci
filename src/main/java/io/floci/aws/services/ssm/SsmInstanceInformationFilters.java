package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.ssm.model.InstanceInformation;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Validated selection shared by managed-node discovery and the public SSM wire contract. */
record SsmInstanceInformationFilters(Map<String, List<String>> values, boolean matchesNothing) {

    /**
     * Reads the current {@code Filters} or the legacy {@code InstanceInformationFilterList}, keyed by
     * the same attributes under different spellings, and refuses what AWS refuses: both together, a
     * tag filter beside another key, a key it does not know, a platform outside the enum and a
     * malformed instance id. A key AWS accepts and Floci keeps no value for (an IAM role, an
     * activation, tags) selects no instance rather than every one.
     */
    static SsmInstanceInformationFilters parse(JsonNode request) {
        JsonNode current = request.path("Filters");
        JsonNode legacy = request.path("InstanceInformationFilterList");
        for (JsonNode input : List.of(current, legacy)) {
            if (!input.isMissingNode() && !input.isNull() && !input.isArray()) {
                throw SsmJsonDeserialization.serializationException(input, "a list");
            }
        }
        if (current.size() > 0 && legacy.size() > 0) {
            throw SmithyValidationErrors.validationException("Cannot use both legacy and new filter simultaneously.");
        }
        Map<String, List<String>> filters = new HashMap<>();
        boolean tagged = false;
        boolean matchesNothing = false;
        boolean other = false;
        List<JsonNode> declared = new ArrayList<>();
        current.forEach(declared::add);
        legacy.forEach(declared::add);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < declared.size(); i++) {
            JsonNode filter = declared.get(i);
            if (!filter.isObject()) {
                throw SsmJsonDeserialization.serializationException(filter, "a structure");
            }
            boolean isLegacy = i >= current.size();
            String path = (isLegacy ? "instanceInformationFilterList." + (i - current.size() + 1)
                    : "filters." + (i + 1)) + ".member.";
            String given = JsonNodes.asText(filter.path(isLegacy ? "key" : "Key"), null);
            if (given == null) {
                throw SmithyValidationErrors.validationException(
                        SmithyValidationErrors.notNullWithoutValue(path + "key"));
            }
            JsonNode values = filter.path(isLegacy ? "valueSet" : "Values");
            if (!values.isArray()) {
                if (!values.isMissingNode() && !values.isNull()) {
                    throw SsmJsonDeserialization.serializationException(values, "a list");
                }
                throw SmithyValidationErrors.validationException(
                        SmithyValidationErrors.notNullWithoutValue(path + (isLegacy ? "valueSet" : "values")));
            }
            String key = isLegacy && !given.isEmpty()
                    ? Character.toUpperCase(given.charAt(0)) + given.substring(1) : given;
            boolean tag = key.equals("tag-key") || key.startsWith("tag:");
            if (!tag && !INSTANCE_FILTER_KEYS.contains(key) && !VALUELESS_INSTANCE_FILTER_KEYS.contains(key)) {
                throw SmithyValidationErrors.validationException(given + " filter Key is invalid.");
            }
            if (!seen.add(key)) {
                throw SmithyValidationErrors.validationException("Cannot specify duplicate filter " + key);
            }
            List<String> texts = textValues(values);
            String sizeViolation = SmithyValidationErrors.sizeOutOfRange(
                    path + (isLegacy ? "valueSet" : "values"), texts.size(), 1, INSTANCE_FILTER_MAX_VALUES);
            if (sizeViolation != null) {
                throw SmithyValidationErrors.validationException(sizeViolation);
            }
            tagged |= tag;
            other |= !tag;
            requireValidInstanceFilterValues(key, texts);
            if (tag || VALUELESS_INSTANCE_FILTER_KEYS.contains(key)) {
                matchesNothing = true;
                continue;
            }
            filters.put(key, texts);
        }
        if (tagged && other) {
            throw SmithyValidationErrors.validationException(
                    "Cannot mix tag or inventory filter with any other filter.");
        }
        return new SsmInstanceInformationFilters(filters, matchesNothing);
    }

    private static void requireValidInstanceFilterValues(String key, List<String> values) {
        List<String> allowed = INSTANCE_FILTER_VALUES.get(key);
        for (String value : values) {
            if (allowed != null && !allowed.contains(value)) {
                throw new AwsException("InvalidInstanceInformationFilterValue",
                        key + " filter is invalid, valid values are " + String.join(", ", allowed), 400);
            }
            if ("ActivationIds".equals(key) && !ACTIVATION_ID_PATTERN.matcher(value).matches()) {
                throw new AwsException("InvalidActivationId", "Invalid Activation Ids " + value, 400);
            }
            if ("InstanceIds".equals(key) && !INSTANCE_ID_PATTERN.matcher(value).matches()) {
                throw new AwsException("InvalidInstanceId", "Value at 'instanceId' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: " + INSTANCE_ID_PATTERN.pattern(), 400);
            }
        }
        if ("AgentVersion".equals(key) && values.size() > 1) {
            throw new AwsException("InvalidInstanceInformationFilterValue",
                    "AgentVersion filter may contain only one value.", 400);
        }
    }

    private static final Set<String> INSTANCE_FILTER_KEYS =
            Set.of("InstanceIds", "AgentVersion", "PingStatus", "PlatformTypes", "ResourceType", "AssociationStatus");
    private static final Set<String> VALUELESS_INSTANCE_FILTER_KEYS =
            Set.of("IamRole", "ActivationIds", "SourceIds", "SourceTypes");
    private static final int INSTANCE_FILTER_MAX_VALUES = 100;
    /** The keys whose values are a closed set, each in the order AWS lists them in its refusal. */
    private static final Map<String, List<String>> INSTANCE_FILTER_VALUES = Map.of(
            "PlatformTypes", List.of("Windows", "Linux", "MacOS"),
            "PingStatus", List.of("Online", "ConnectionLost", "Inactive"),
            "ResourceType", List.of("EC2Instance", "ManagedInstance"),
            "AssociationStatus", List.of("Pending", "Success", "Failed"));
    private static final Pattern ACTIVATION_ID_PATTERN =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final Pattern INSTANCE_ID_PATTERN = Pattern.compile("(^i-(\\w{8}|\\w{17})$)|(^mi-\\w{17}$)");

    boolean matches(InstanceInformation info, String pingStatus) {
        Map<String, List<String>> filters = values;
        return !matchesNothing && matches(filters.get("InstanceIds"), info.getInstanceId())
                && matches(filters.get("AgentVersion"), info.getAgentVersion())
                && matches(filters.get("PingStatus"), pingStatus)
                && matches(filters.get("PlatformTypes"), info.getPlatformType())
                && matches(filters.get("ResourceType"), info.getResourceType())
                && matches(filters.get("AssociationStatus"), info.getAssociationStatus());
    }

    private static boolean matches(List<String> wanted, String actual) {
        return wanted == null || (actual != null && wanted.contains(actual));
    }

    private static List<String> textValues(JsonNode input) {
        List<String> values = new ArrayList<>();
        for (JsonNode entry : input) {
            if (!entry.isString()) {
                throw SsmJsonDeserialization.serializationException(entry, "a String");
            }
            String value = entry.asString();
            if (value.isEmpty()) {
                throw new AwsException("InvalidInstanceInformationFilterValue",
                        "Filter keys and values cannot be empty.", 400);
            }
            values.add(value);
        }
        return values;
    }
}
