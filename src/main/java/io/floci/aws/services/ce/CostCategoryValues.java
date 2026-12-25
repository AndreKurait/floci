package io.floci.aws.services.ce;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.UsageLine;
import io.floci.aws.services.ce.model.CostCategory;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * The value each cost category of an account gives a usage line, by the rules in effect when the line starts. A
 * request makes its own, so that all its lines see the same rules.
 */
final class CostCategoryValues {

    private final List<CostCategory> categories;
    private final UnaryOperator<String> accountNames;
    /** The categories being worked out, as rules may name other categories and those the first one again. */
    private final Set<String> pending = new HashSet<>();

    /** @param accountNames the name of the account with an ID, or the ID where it has none */
    CostCategoryValues(List<CostCategory> categories, UnaryOperator<String> accountNames) {
        this.categories = List.copyOf(categories);
        this.accountNames = accountNames;
    }

    boolean isEmpty() {
        return categories.isEmpty();
    }

    /** The categories that give the line a value, by name. */
    Map<String, String> of(UsageLine line) {
        Map<String, String> values = new TreeMap<>();
        for (CostCategory category : categories) {
            String value = value(category, line);
            if (value != null) {
                values.put(category.name(), value);
            }
        }
        return values;
    }

    /** The value the category {@code name} gives the line, or null. */
    String value(String name, UsageLine line) {
        for (CostCategory category : categories) {
            String value = category.name().equals(name) ? value(category, line) : null;
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    String accountName(UsageLine line) {
        return line.linkedAccountId() == null ? null : accountNames.apply(line.linkedAccountId());
    }

    private String value(CostCategory category, UsageLine line) {
        CostCategory.Definition definition = category.effectiveOn(line.periodStart()).orElse(null);
        if (definition == null || !pending.add(category.arn())) {
            return null;
        }
        try {
            for (JsonNode rule : definition.rules()) {
                String value = value(rule, line);
                if (value != null) {
                    return value;
                }
            }
            return definition.defaultValue();
        } finally {
            pending.remove(category.arn());
        }
    }

    private String value(JsonNode rule, UsageLine line) {
        if (!CostCategoryRules.isInherited(rule)) {
            return FilterExpressionEvaluator.matches(rule.path("Rule"), line, this)
                    ? JsonNodes.asText(rule.path("Value")) : null;
        }
        JsonNode inherited = rule.path("InheritedValue");
        if ("LINKED_ACCOUNT_NAME".equals(JsonNodes.asText(inherited.path("DimensionName")))) {
            return accountName(line);
        }
        String tag = line.tags() == null ? null : line.tags().get(JsonNodes.asText(inherited.path("DimensionKey")));
        // A cost category has no empty value: an empty tag names none.
        return tag == null || tag.isEmpty() ? null : tag;
    }
}
