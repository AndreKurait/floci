package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What AWS says of a cost category's rules beyond their shape.
 *
 * @see <a href="https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_CostCategoryRule.html">CostCategoryRule</a>
 * @see <a href="https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_CostCategorySplitChargeRule.html">CostCategorySplitChargeRule</a>
 */
final class CostCategoryRules {

    private static final Set<String> DIMENSIONS = Set.of("LINKED_ACCOUNT", "LINKED_ACCOUNT_NAME", "SERVICE",
            "SERVICE_CODE", "RECORD_TYPE", "REGION", "USAGE_TYPE", "BILLING_ENTITY");
    /** Those whose values a rule may give a part of, as it may of tags, cost categories and product attributes. */
    private static final Set<String> DIMENSIONS_BY_PART = Set.of("LINKED_ACCOUNT_NAME", "SERVICE", "USAGE_TYPE");
    private static final Pattern PERCENTAGE = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,20})?");
    private static final Set<String> PARTS = Set.of("CONTAINS", "STARTS_WITH", "ENDS_WITH");

    private CostCategoryRules() {
    }

    static boolean isInherited(JsonNode rule) {
        return "INHERITED_VALUE".equals(JsonNodes.asText(rule.path("Type"), "REGULAR"));
    }

    static void check(JsonNode rules) {
        for (JsonNode rule : rules) {
            if (isInherited(rule)) {
                checkInherited(rule);
            } else if (!rule.hasNonNull("Rule") || !rule.hasNonNull("Value")) {
                throw invalid("A REGULAR rule must have a Rule and a Value.");
            } else {
                checkExpression(rule.path("Rule"));
            }
        }
    }

    private static void checkInherited(JsonNode rule) {
        if (rule.hasNonNull("Rule") || rule.hasNonNull("Value")) {
            throw invalid("An INHERITED_VALUE rule must not have a Rule or a Value.");
        }
        JsonNode inherited = rule.path("InheritedValue");
        String key = JsonNodes.asText(inherited.path("DimensionKey"), "");
        switch (JsonNodes.asText(inherited.path("DimensionName"), "")) {
            case "TAG" -> {
                if (key.isEmpty() || key.length() > 128) {
                    throw invalid("An inherited TAG must have a DimensionKey of at most 128 characters.");
                }
            }
            case "LINKED_ACCOUNT_NAME" -> {
                if (!key.isEmpty()) {
                    throw invalid("An inherited LINKED_ACCOUNT_NAME must not have a DimensionKey.");
                }
            }
            default -> throw invalid("An INHERITED_VALUE rule must have an InheritedValue with a DimensionName.");
        }
    }

    private static void checkExpression(JsonNode expression) {
        List<String> roots = FilterExpressionEvaluator.roots(expression);
        if (roots.isEmpty()) {
            throw invalid("An expression must have one of And, Or, Not, Dimensions, Tags, CostCategories, "
                    + "ProductAttributes.");
        }
        if (roots.size() > 1) {
            throw FilterExpressionEvaluator.moreThanOneRoot();
        }
        String root = roots.getFirst();
        JsonNode operand = expression.path(root);
        switch (root) {
            case "And", "Or" -> operand.forEach(CostCategoryRules::checkExpression);
            case "Not" -> checkExpression(operand);
            default -> checkCondition(root, operand);
        }
    }

    private static void checkCondition(String root, JsonNode condition) {
        String key = JsonNodes.asText(condition.path("Key"), "");
        if (key.isEmpty()) {
            throw invalid(root + " in a rule must have a Key.");
        }
        boolean dimension = "Dimensions".equals(root);
        if (dimension && !DIMENSIONS.contains(key)) {
            throw invalid("Dimension " + key + " is not supported in a rule.");
        }
        Set<String> options = FilterExpressionEvaluator.readValues(condition.path("MatchOptions"));
        boolean absent = options.contains("ABSENT");
        if (options.contains("GREATER_THAN_OR_EQUAL") || absent && !"Tags".equals(root)
                || dimension && !DIMENSIONS_BY_PART.contains(key) && options.stream().anyMatch(PARTS::contains)) {
            throw invalid("Match options " + options.stream().sorted().toList() + " are not supported for "
                    + (dimension ? key : root) + " in a rule.");
        }
        boolean valued = !condition.path("Values").isEmpty();
        if (absent == valued) {
            throw invalid(absent ? "A condition with ABSENT must not have Values."
                    : root + " in a rule must have Values.");
        }
    }

    static void checkSplitCharges(JsonNode splits) {
        Set<String> sources = new HashSet<>();
        Set<String> targets = new HashSet<>();
        for (JsonNode split : splits) {
            if (!sources.add(JsonNodes.asText(split.path("Source")))) {
                throw invalid("A cost category value can be the source of one split charge rule only.");
            }
            split.path("Targets").forEach(target -> targets.add(JsonNodes.asText(target)));
            checkMethod(split);
        }
        if (sources.stream().anyMatch(targets::contains)) {
            throw invalid("A cost category value cannot be a source and a target of split charge rules.");
        }
    }

    private static void checkMethod(JsonNode split) {
        JsonNode parameters = split.path("Parameters");
        if (!"FIXED".equals(JsonNodes.asText(split.path("Method")))) {
            if (!parameters.isEmpty()) {
                throw invalid("ALLOCATION_PERCENTAGES is for the FIXED method only.");
            }
            return;
        }
        JsonNode percentages = parameters.path(0).path("Values");
        if (parameters.size() != 1 || percentages.size() != split.path("Targets").size()) {
            throw invalid("The FIXED method needs one ALLOCATION_PERCENTAGES parameter with a value for each target.");
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode percentage : percentages) {
            sum = sum.add(percentage(JsonNodes.asText(percentage)));
        }
        if (sum.compareTo(BigDecimal.valueOf(100)) != 0) {
            throw invalid("The values of ALLOCATION_PERCENTAGES must add up to 100.");
        }
    }

    private static BigDecimal percentage(String text) {
        if (!PERCENTAGE.matcher(text).matches() || new BigDecimal(text).signum() == 0) {
            throw invalid("Each value of ALLOCATION_PERCENTAGES must be a positive number.");
        }
        return new BigDecimal(text);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
