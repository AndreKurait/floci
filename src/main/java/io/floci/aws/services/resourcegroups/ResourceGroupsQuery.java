package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService.TagFilter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a {@code ResourceQuery} selects: the resources whose tags match {@code tagFilters}, or, with {@code stack}, the
 * ARN of a stack, the resources that stack has; of {@code resourceTypes} alone.
 */
record ResourceGroupsQuery(List<String> resourceTypes, List<TagFilter> tagFilters, String stack) {

    static final String TAGS = "TAG_FILTERS_1_0";
    static final String STACK = "CLOUDFORMATION_STACK_1_0";
    private static final String ALL_SUPPORTED = "AWS::AllSupported";
    private static final JsonMapper MAPPER = JacksonConfig.jsonMapper();

    /** The query of a request as a group stores it, once it is known to be one Floci can answer. */
    static Map<String, String> stored(JsonNode query) {
        Map<String, String> stored = new LinkedHashMap<>();
        stored.put("Type", text(query, "Type"));
        stored.put("Query", text(query, "Query"));
        of(stored);
        return stored;
    }

    static ResourceGroupsQuery of(Map<String, String> stored) {
        String type = stored.get("Type");
        JsonNode query;
        try {
            query = MAPPER.readTree(stored.get("Query"));
        } catch (JacksonException error) {
            throw bad("Query must be a JSON object.");
        }
        requireObject(query);
        List<String> types = strings(query.get("ResourceTypeFilters"), "ResourceTypeFilters");
        types = types.isEmpty() ? List.of(ALL_SUPPORTED) : types;
        return switch (type) {
            case TAGS -> new ResourceGroupsQuery(types, tagFilters(query.get("TagFilters")), null);
            case STACK -> {
                String stack = text(query, "StackIdentifier");
                if (!AwsArnUtils.isArnFor(stack, "cloudformation")) {
                    throw bad("StackIdentifier must be the ARN of a CloudFormation stack.");
                }
                yield new ResourceGroupsQuery(types, List.of(), stack);
            }
            default -> throw bad("The resource query type " + type + " is not supported.");
        };
    }

    private static List<TagFilter> tagFilters(JsonNode filters) {
        List<TagFilter> tagFilters = new ArrayList<>();
        if (filters != null && !filters.isNull()) {
            if (!filters.isArray()) {
                throw bad("TagFilters must be a list.");
            }
            for (JsonNode filter : filters) {
                requireObject(filter);
                tagFilters.add(new TagFilter(text(filter, "Key"), strings(filter.get("Values"), "Values")));
            }
        }
        return tagFilters;
    }

    boolean ofEveryType() {
        return resourceTypes.contains(ALL_SUPPORTED);
    }

    /** Whether the query selects a resource that can be of any of {@code types}. */
    boolean selects(Set<String> types) {
        return ofEveryType() || types.stream().anyMatch(resourceTypes::contains);
    }

    static List<String> strings(JsonNode values, String field) {
        if (values == null || values.isNull()) {
            return List.of();
        }
        if (!values.isArray()) {
            throw bad(field + " must be a list of strings.");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isString()) {
                throw bad(field + " must be a list of strings.");
            }
            result.add(JsonNodes.asText(value));
        }
        return result;
    }

    private static String text(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value == null || !value.isString() || JsonNodes.asText(value).isEmpty()) {
            throw bad(field + " must be a string.");
        }
        return JsonNodes.asText(value);
    }

    private static void requireObject(JsonNode value) {
        if (value == null || !value.isObject()) {
            throw bad("A JSON object is required.");
        }
    }

    private static AwsException bad(String message) {
        return new AwsException("BadRequestException", message, 400);
    }
}
