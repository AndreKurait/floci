package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DeadlineCharSequence;
import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Checks the values a stack operation is given against what the template declares of its parameters: their names, their
 * types and the constraints beside them. The refusals are worded as AWS's evaluation suite records them.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/parameters-section-structure.html">Parameters</a>
 * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/cloudformation/check_parameter_constraint_violations_rejected.py">The recorded refusals</a>
 */
final class ParameterConstraints {

    private static final Logger LOG = Logger.getLogger(ParameterConstraints.class);
    private static final int MAX_VALUE_LENGTH = 4096;
    private static final long PATTERN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(1);

    private ParameterConstraints() {
    }

    /**
     * The {@code Parameters} of the template that a stack was deployed with, and the stack's values. A value that the
     * stack has although that template refuses it is one from before values were checked, and doesn't stop an update.
     */
    record Deployed(JsonNode declared, Map<String, String> values) {

        static final Deployed NOTHING = new Deployed(MissingNode.getInstance(), Map.of());

        private boolean has(String name, String value) {
            return value.equals(values.get(name));
        }
    }

    /** The refusal of values for names that {@code declared} does not have, if there are any. */
    static Optional<AwsException> undeclared(JsonNode declared, Map<String, String> values, Deployed deployed) {
        List<String> undeclared = values.keySet().stream().filter(name -> !declared.has(name))
                .filter(name -> deployed.declared().has(name) || !deployed.has(name, values.get(name))).toList();
        return undeclared.isEmpty() ? Optional.empty() : Optional.of(refusal(
                "Parameters: [" + String.join(", ", undeclared) + "] do not exist in the template"));
    }

    /**
     * The refusal of the first value, in the order of {@code declarations}, that its declaration does not take.
     *
     * @param areOfTemplate whether a template gives the {@code values}, that of the parent of a nested stack
     */
    static Optional<AwsException> violated(Map<String, JsonNode> declarations, Map<String, String> values,
            Deployed deployed, boolean areOfTemplate) {
        return declarations.entrySet().stream().filter(declared -> values.get(declared.getKey()) != null)
                .map(declared -> violation(declared.getKey(), declared.getValue(), values.get(declared.getKey()),
                        deployed, areOfTemplate))
                .flatMap(Optional::stream).findFirst().map(ParameterConstraints::refusal);
    }

    private static Optional<String> violation(String name, JsonNode declaration, String value, Deployed deployed,
            boolean isOfTemplate) {
        if (!deployed.has(name, value)) {
            return violation(name, declaration, value, isOfTemplate);
        }
        JsonNode former = deployed.declared().path(name);
        Optional<String> formerly = violation(name, former, value, isOfTemplate);
        return violation(name, declaration, value, isOfTemplate || isUnquoted(former.path("Default"), value))
                .filter(violation -> !formerly.equals(Optional.of(violation)));
    }

    private static Optional<String> violation(String name, JsonNode declaration, String value,
            boolean isOfTemplate) {
        if (value.length() > MAX_VALUE_LENGTH) {
            String shown = JsonNodes.asBoolean(declaration.path("NoEcho"), false) ? NoEchoParameters.MASK : value;
            return Optional.of("Template format error: Parameter '" + name + "' default value '" + shown
                    + "' length is greater than " + MAX_VALUE_LENGTH + ".");
        }
        String type = JsonNodes.asText(declaration.path("Type"), "String");
        List<String> members = members(type, value);
        boolean isNumeric = "Number".equals(type) || "List<Number>".equals(type);
        if (isNumeric && members.stream().anyMatch(member -> number(member).isEmpty())) {
            return Optional.of("Parameter '" + name + "' must be a number.");
        }
        Optional<String> violated = violatedConstraint(declaration, type, members, isOfTemplate);
        String description = JsonNodes.asText(declaration.path("ConstraintDescription"), "");
        return violated.map(constraint -> description.isEmpty() ? "Parameter '" + name + "' " + constraint
                : "Parameter " + name + " failed to satisfy constraint: " + description);
    }

    private static Optional<String> violatedConstraint(JsonNode declaration, String type, List<String> members,
            boolean areOfTemplate) {
        Predicate<String> mayBeUnquoted = member -> mayBeUnquoted(member, declaration.path("Default"), areOfTemplate);
        JsonNode allowed = declaration.path("AllowedValues");
        if (allowed.isArray() && !members.stream().allMatch(member -> allowed.valueStream()
                .anyMatch(value -> isSame(value, member, mayBeUnquoted.test(member))))) {
            return Optional.of("must be one of AllowedValues");
        }
        String pattern = JsonNodes.asText(declaration.path("AllowedPattern"), "");
        List<String> texts = members.stream().filter(Predicate.not(mayBeUnquoted)).toList();
        if (!pattern.isEmpty() && !matches(pattern, texts)) {
            return Optional.of("must match pattern " + pattern);
        }
        if ("Number".equals(type)) {
            return violatedRange(declaration, number(members.getFirst()).orElseThrow());
        }
        return CloudFormationTemplateEngine.isListParameterType(type) || texts.isEmpty() ? Optional.empty()
                : violatedLength(declaration, texts.getFirst().length());
    }

    /**
     * Whether the value may be what YAML makes of a number or a boolean that a template has without quotes. How that
     * was written isn't known, so it isn't held against a pattern or a length: a {@code Default} of 000000000000 is 0.
     */
    private static boolean mayBeUnquoted(String value, JsonNode defaultValue, boolean isOfTemplate) {
        return isUnquoted(defaultValue, value)
                || isOfTemplate && CloudFormationYamlParser.unquoted(value).filter(value::equals).isPresent();
    }

    private static boolean isUnquoted(JsonNode defaultValue, String value) {
        return defaultValue.isValueNode() && !defaultValue.isString()
                && JsonNodes.asText(defaultValue).equals(value);
    }

    /** Whether an allowed value is the given one, or reads the same where one of the two has no quotes. */
    private static boolean isSame(JsonNode allowed, String given, boolean mayGivenBeUnquoted) {
        String text = JsonNodes.asText(allowed);
        return text.equals(given)
                || !allowed.isString() && CloudFormationYamlParser.unquoted(given).filter(text::equals).isPresent()
                || mayGivenBeUnquoted && CloudFormationYamlParser.unquoted(text).filter(given::equals).isPresent();
    }

    private static Optional<String> violatedRange(JsonNode declaration, BigDecimal given) {
        String min = JsonNodes.asText(declaration.path("MinValue"), "");
        if (number(min).filter(least -> given.compareTo(least) < 0).isPresent()) {
            return Optional.of("must be a number not less than " + min);
        }
        String max = JsonNodes.asText(declaration.path("MaxValue"), "");
        return number(max).filter(most -> given.compareTo(most) > 0)
                .map(most -> "must be a number not greater than " + max);
    }

    private static Optional<String> violatedLength(JsonNode declaration, int length) {
        int min = JsonNodes.asInt(declaration.path("MinLength"), 0);
        if (length < min) {
            return Optional.of("must contain at least " + min + " characters");
        }
        int max = JsonNodes.asInt(declaration.path("MaxLength"), Integer.MAX_VALUE);
        return length > max ? Optional.of("must contain at most " + max + " characters") : Optional.empty();
    }

    /**
     * What the constraints are checked against: each member of a list, and otherwise the whole value. Of a parameter
     * read from Parameter Store that is its name there: "CloudFormation validates them against the parameter keys you
     * specify, but not their values".
     *
     * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cloudformation-supplied-parameter-types.html">Supplied parameter types</a>
     */
    private static List<String> members(String type, String value) {
        if (type.startsWith("AWS::SSM::") || !CloudFormationTemplateEngine.isListParameterType(type)) {
            return List.of(value);
        }
        return value.isBlank() ? List.of() : Arrays.stream(value.split(",", -1)).map(String::strip).toList();
    }

    private static Optional<BigDecimal> number(String value) {
        try {
            return Optional.of(new BigDecimal(value.strip()));
        } catch (NumberFormatException e) {
            LOG.debugv("Not a number: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Whether the pattern matches the whole of each member. One that can't be read or decided in time matches none, and
     * one that is too deep for the stack, as a group that repeats over a long value, isn't decided against it.
     */
    private static boolean matches(String expression, List<String> members) {
        try {
            Pattern pattern = Pattern.compile(expression);
            long deadline = System.nanoTime() + PATTERN_TIMEOUT_NANOS;
            return members.stream().allMatch(member -> pattern.matcher(
                    new DeadlineCharSequence(member, deadline, "AllowedPattern timed out")).matches());
        } catch (PatternSyntaxException | IllegalStateException e) {
            LOG.debugv("The AllowedPattern {0} was not matched: {1}", expression, e.getMessage());
            return false;
        } catch (StackOverflowError e) {
            LOG.debugv("The value is too long for the AllowedPattern {0}: {1}", expression, e.toString());
            return true;
        }
    }

    private static AwsException refusal(String message) {
        return new AwsException("ValidationError", message, 400);
    }
}
