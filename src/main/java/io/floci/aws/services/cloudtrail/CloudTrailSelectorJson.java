package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudtrail.model.AdvancedEventSelector;
import io.floci.aws.services.cloudtrail.model.AdvancedFieldSelector;
import io.floci.aws.services.cloudtrail.model.AggregationConfiguration;
import io.floci.aws.services.cloudtrail.model.DataResource;
import io.floci.aws.services.cloudtrail.model.EventSelector;
import io.floci.aws.services.cloudtrail.model.InsightSelector;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Shared JSON parsing for CloudTrail's selectors and aggregation configurations. Used by the
 * {@code AWS::CloudTrail::Trail} CFN provisioner so it accepts the same shapes the
 * control-plane actions do.
 */
public final class CloudTrailSelectorJson {

    private static final Set<String> INSIGHT_TYPES = Set.of("ApiCallRateInsight", "ApiErrorRateInsight");
    private static final Set<String> EVENT_CATEGORIES = Set.of("Management", "Data");
    private static final Set<String> AGGREGATION_TEMPLATES =
            Set.of("API_ACTIVITY", "RESOURCE_ACCESS", "USER_ACTIONS");

    private CloudTrailSelectorJson() {
    }

    public static List<EventSelector> parseEventSelectors(JsonNode selectorsNode) {
        List<EventSelector> result = new ArrayList<>();
        if (selectorsNode == null || !selectorsNode.isArray()) {
            return result;
        }
        for (JsonNode sel : selectorsNode) {
            String readWriteType = sel.hasNonNull("ReadWriteType") ? JsonNodes.asText(sel.path("ReadWriteType")) : "All";
            Boolean includeManagement = sel.hasNonNull("IncludeManagementEvents")
                    ? JsonNodes.asBoolean(sel.path("IncludeManagementEvents"), false) : null;
            List<String> excludeManagement = extractStringList(sel, "ExcludeManagementEventSources");
            List<DataResource> dataResources = new ArrayList<>();
            if (sel.has("DataResources")) {
                for (JsonNode dr : sel.path("DataResources")) {
                    String type = JsonNodes.asText(dr.path("Type"), null);
                    List<String> values = extractStringList(dr, "Values");
                    dataResources.add(new DataResource(type, values));
                }
            }
            result.add(new EventSelector(readWriteType, includeManagement, dataResources,
                    excludeManagement.isEmpty() ? null : excludeManagement));
        }
        return result;
    }

    public static List<AdvancedEventSelector> parseAdvancedEventSelectors(JsonNode selectorsNode) {
        List<AdvancedEventSelector> result = new ArrayList<>();
        if (selectorsNode == null || !selectorsNode.isArray()) {
            return result;
        }
        for (JsonNode sel : selectorsNode) {
            String name = sel.has("Name") ? JsonNodes.asText(sel.path("Name"), null) : null;
            List<AdvancedFieldSelector> fieldSelectors = new ArrayList<>();
            if (sel.has("FieldSelectors")) {
                for (JsonNode fs : sel.path("FieldSelectors")) {
                    fieldSelectors.add(new AdvancedFieldSelector(
                            JsonNodes.asText(fs.path("Field"), null),
                            extractStringList(fs, "Equals"),
                            extractStringList(fs, "NotEquals"),
                            extractStringList(fs, "StartsWith"),
                            extractStringList(fs, "NotStartsWith"),
                            extractStringList(fs, "EndsWith"),
                            extractStringList(fs, "NotEndsWith")));
                }
            }
            result.add(new AdvancedEventSelector(name, fieldSelectors));
        }
        return result;
    }

    /** {@code InsightSelectors} of PutInsightSelectors and of a stack's trail. */
    public static List<InsightSelector> parseInsightSelectors(JsonNode selectorsNode) {
        List<InsightSelector> result = new ArrayList<>();
        for (JsonNode selector : selectorsNode) {
            String type = JsonNodes.asText(selector.path("InsightType"), null);
            if (type == null || !INSIGHT_TYPES.contains(type)) {
                throw new AwsException("InvalidInsightSelectorsException",
                        "InsightType must be ApiCallRateInsight or ApiErrorRateInsight.", 400);
            }
            List<String> categories = extractStringList(selector, "EventCategories");
            requireOneOf(categories, EVENT_CATEGORIES, "EventCategories");
            result.add(new InsightSelector(type, categories.isEmpty() ? null : categories));
        }
        return result;
    }

    /** {@code AggregationConfigurations} of PutEventConfiguration and of a stack's trail. */
    public static List<AggregationConfiguration> parseAggregationConfigurations(JsonNode configurationsNode) {
        List<AggregationConfiguration> result = new ArrayList<>();
        for (JsonNode configuration : configurationsNode) {
            String category = JsonNodes.asText(configuration.path("EventCategory"), null);
            List<String> templates = extractStringList(configuration, "Templates");
            if (!"Data".equals(category)) {
                throw invalid("EventCategory of an aggregation configuration must be Data.");
            }
            if (templates.isEmpty() || templates.size() > 50) {
                throw invalid("An aggregation configuration has from 1 to 50 Templates.");
            }
            requireOneOf(templates, AGGREGATION_TEMPLATES, "Templates");
            result.add(new AggregationConfiguration(category, templates));
        }
        if (result.size() > 1) {
            throw invalid("A trail has at most 1 aggregation configuration.");
        }
        return result;
    }

    private static void requireOneOf(List<String> values, Set<String> known, String member) {
        if (!known.containsAll(values)) {
            throw invalid(member + " must be of " + new TreeSet<>(known) + ".");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    private static List<String> extractStringList(JsonNode node, String fieldName) {
        List<String> result = new ArrayList<>();
        if (node != null && node.has(fieldName)) {
            node.path(fieldName).forEach(n -> result.add(JsonNodes.asText(n)));
        }
        return result;
    }
}
