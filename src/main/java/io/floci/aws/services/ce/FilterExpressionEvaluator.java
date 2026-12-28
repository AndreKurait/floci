package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.UsageLine;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Recursive evaluator for the AWS Cost Explorer {@code Expression} shape, of a request's filter and of a cost
 * category's rule: {@code {And, Or, Not, Dimensions, Tags, CostCategories, ProductAttributes}}.
 * <p>
 * MatchOptions supported:
 * <ul>
 *   <li>{@code EQUALS} — exact equality (default)</li>
 *   <li>{@code ABSENT} — a tag or a cost category that the line has no value for</li>
 *   <li>{@code STARTS_WITH}, {@code ENDS_WITH}, {@code CONTAINS} — a part of the value</li>
 *   <li>{@code CASE_SENSITIVE} — paired with the others, AWS treats it as the default</li>
 *   <li>{@code CASE_INSENSITIVE} — ignores case</li>
 * </ul>
 */
final class FilterExpressionEvaluator {

    static final List<String> ROOTS =
            List.of("And", "Or", "Not", "Dimensions", "Tags", "CostCategories", "ProductAttributes");

    /** What AWS names an account's own costs, those of other sellers aside. */
    private static final String BILLING_ENTITY = "AWS";

    /** Refuses an expression that lacks what it matches by, whether or not there is a cost to match. */
    static void check(JsonNode expression) {
        if (expression == null) {
            return;
        }
        List<String> roots = roots(expression);
        if (roots.size() > 1) {
            throw moreThanOneRoot();
        }
        for (String root : roots) {
            JsonNode operand = expression.path(root);
            switch (root) {
                case "And", "Or" -> operand.forEach(FilterExpressionEvaluator::check);
                case "Not" -> check(operand);
                case "Dimensions", "Tags", "CostCategories" -> checkCondition(root, operand);
                default -> { }
            }
        }
    }

    private static void checkCondition(String root, JsonNode condition) {
        boolean keyed = !JsonNodes.asText(condition.path("Key"), "").isEmpty();
        if (!"Dimensions".equals(root) && isAbsent(condition)) {
            if (!readValues(condition.path("Values")).isEmpty()) {
                throw new AwsException("ValidationException",
                        root + " filter must not specify Values with the ABSENT match option.", 400);
            }
        } else if ("CostCategories".equals(root)) {
            if (!keyed || condition.path("Values").isEmpty()) {
                throw new AwsException("ValidationException", "CostCategories filter requires a Key and Values.", 400);
            }
        } else if (!keyed) {
            throw new AwsException("ValidationException", root + " filter requires a Key.", 400);
        }
    }

    /** Whether {@code line} meets an expression that {@link #check} or {@link CostCategoryRules} let through. */
    static boolean matches(JsonNode expression, UsageLine line, CostCategoryValues categories) {
        if (expression == null || expression.isNull() || expression.isMissingNode()) {
            return true;
        }
        List<String> roots = roots(expression);
        if (roots.isEmpty()) {
            return true;
        }
        JsonNode operand = expression.path(roots.getFirst());
        return switch (roots.getFirst()) {
            case "And" -> {
                for (JsonNode child : operand) {
                    if (!matches(child, line, categories)) {
                        yield false;
                    }
                }
                yield true;
            }
            case "Or" -> {
                for (JsonNode child : operand) {
                    if (matches(child, line, categories)) {
                        yield true;
                    }
                }
                yield false;
            }
            case "Not" -> !matches(operand, line, categories);
            case "Dimensions" -> matchDimensions(operand, line, categories);
            case "Tags" -> matchTags(operand, line);
            case "CostCategories" -> matchCostCategories(operand, line, categories);
            // AWS has product attributes of Amazon Bedrock's costs only, and Floci's costs have none.
            default -> readValues(operand.path("MatchOptions")).contains("ABSENT")
                    && "AmazonBedrock".equals(line.service());
        };
    }

    /** The operators an expression has, an empty one aside. */
    static List<String> roots(JsonNode expression) {
        return ROOTS.stream().filter(root -> expression.path(root).isContainer() && !expression.path(root).isEmpty())
                .toList();
    }

    static AwsException moreThanOneRoot() {
        return new AwsException("ValidationException", "Expression has more than one roots. Only one root operator is "
                + "allowed for each expression: And, Or, Not, Dimensions, Tags, CostCategories", 400);
    }

    private static boolean matchDimensions(JsonNode node, UsageLine line, CostCategoryValues categories) {
        String key = JsonNodes.asText(node.path("Key"), "");
        String actual = "LINKED_ACCOUNT_NAME".equals(key) ? categories.accountName(line) : dimensionValue(key, line);
        return valueMatches(actual, node);
    }

    private static boolean matchTags(JsonNode node, UsageLine line) {
        String key = JsonNodes.asText(node.path("Key"), "");
        if (key.isEmpty()) {
            return isAbsent(node) && (line.tags() == null || line.tags().isEmpty());
        }
        String actual = line.tags() == null ? null : line.tags().get(key);
        return isAbsent(node) ? actual == null : valueMatches(actual, node);
    }

    private static boolean matchCostCategories(JsonNode node, UsageLine line, CostCategoryValues categories) {
        String key = JsonNodes.asText(node.path("Key"), "");
        if (isAbsent(node)) {
            return key.isEmpty() ? categories.of(line).isEmpty() : categories.value(key, line) == null;
        }
        JsonNode values = node.path("Values");
        String actual = categories.value(key, line);
        // An empty value is that of the group of costs without one.
        return actual == null ? values.valueStream().anyMatch(value -> JsonNodes.asText(value, "").isEmpty())
                : !readValues(values).isEmpty() && valueMatches(actual, node);
    }

    /** Whether the condition is for lines without a value; it names none then. */
    private static boolean isAbsent(JsonNode node) {
        return readValues(node.path("MatchOptions")).contains("ABSENT");
    }

    private static boolean valueMatches(String actual, JsonNode node) {
        Set<String> values = readValues(node.path("Values"));
        if (values.isEmpty()) {
            return actual != null;
        }
        if (actual == null) {
            return false;
        }
        Set<String> options = readValues(node.path("MatchOptions"));
        boolean ignoresCase = options.contains("CASE_INSENSITIVE");
        String subject = ignoresCase ? actual.toLowerCase(Locale.ROOT) : actual;
        for (String value : values) {
            if (valueMatches(subject, ignoresCase ? value.toLowerCase(Locale.ROOT) : value, options)) {
                return true;
            }
        }
        return false;
    }

    private static boolean valueMatches(String actual, String value, Set<String> options) {
        if (options.contains("CONTAINS")) {
            return actual.contains(value);
        }
        if (options.contains("STARTS_WITH")) {
            return actual.startsWith(value);
        }
        return options.contains("ENDS_WITH") ? actual.endsWith(value) : actual.equals(value);
    }

    /** Maps a Cost Explorer dimension name to the equivalent {@link UsageLine} field. */
    static String dimensionValue(String dimension, UsageLine line) {
        return switch (dimension) {
            case "SERVICE", "SERVICE_CODE" -> line.service();
            case "REGION" -> line.region();
            case "USAGE_TYPE" -> line.usageType();
            case "OPERATION" -> line.operation();
            case "RECORD_TYPE" -> line.recordType();
            case "LINKED_ACCOUNT", "PAYER_ACCOUNT", "LINKED_ACCOUNT_NAME" -> line.linkedAccountId();
            case "RESOURCE_ID" -> line.resourceId();
            case "BILLING_ENTITY" -> BILLING_ENTITY;
            default -> null;
        };
    }

    static Set<String> readValues(JsonNode arr) {
        Set<String> out = new HashSet<>();
        if (arr.isArray()) {
            for (JsonNode v : arr) {
                if (!v.isNull() && !JsonNodes.asText(v).isEmpty()) {
                    out.add(JsonNodes.asText(v));
                }
            }
        }
        return out;
    }

    private FilterExpressionEvaluator() {}
}
