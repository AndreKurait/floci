package io.floci.aws.services.elbv2;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.model.RuleCondition;

import java.util.List;

/** Admission and linear-time matching of the regular expressions of a listener rule's conditions. */
public final class PathPatternRegexValues {

    private static final int MAX_CONDITION_EVALUATIONS = 3;
    private static final int MAX_RULE_EVALUATIONS = 5;

    private PathPatternRegexValues() {
    }

    /** Validates regex-bearing rules at both public admission paths before mutation. */
    public static void validateConditions(List<RuleCondition> conditions) {
        conditions.forEach(PathPatternRegexValues::requireOwnField);
        if (conditions.stream().allMatch(condition -> condition.regexValues().isEmpty())) {
            return;
        }
        int evaluations = 0;
        for (RuleCondition condition : conditions) {
            int conditionEvaluations = matchEvaluations(condition);
            if (conditionEvaluations > MAX_CONDITION_EVALUATIONS) {
                throw new AwsException("ValidationError",
                        "A condition can have at most three match evaluations.", 400);
            }
            evaluations += conditionEvaluations;
            if (evaluations > MAX_RULE_EVALUATIONS) {
                throw new AwsException("ValidationError",
                        "A rule can only have '5' condition values and regex values", 400);
            }
        }
        for (RuleCondition condition : conditions) {
            if (!condition.regexValues().isEmpty()) {
                validate(condition.regexValues(), globCount(condition) > 0, configOf(condition.getField()));
            }
        }
    }

    /**
     * Gives {@code condition} the {@code RegexValues} beside its field, the short form of those in the configuration
     * of the field, which count where it has any.
     */
    public static void useShortForm(RuleCondition condition, List<String> regexValues) {
        if (regexValues.isEmpty() || !condition.regexValues().isEmpty()) {
            return;
        }
        switch (condition.getField()) {
            case "host-header" -> condition.setHostHeaderRegexValues(regexValues);
            case "http-header" -> condition.setHttpHeaderRegexValues(regexValues);
            case "path-pattern" -> condition.setPathPatternRegexValues(regexValues);
            // The service refuses a condition without a field.
            case null -> { }
            default -> throw new AwsException("ValidationError",
                    "'RegexValues' is not supported for a condition of type '" + condition.getField() + "'", 400);
        }
    }

    private static void requireOwnField(RuleCondition condition) {
        requireField(condition, "path-pattern", condition.getPathPatternRegexValues());
        requireField(condition, "host-header", condition.getHostHeaderRegexValues());
        requireField(condition, "http-header", condition.getHttpHeaderRegexValues());
    }

    private static void requireField(RuleCondition condition, String field, List<String> regexValues) {
        if (!regexValues.isEmpty() && !field.equals(condition.getField())) {
            throw new AwsException("ValidationError",
                    configOf(field) + ".RegexValues requires the " + field + " field.", 400);
        }
    }

    private static String configOf(String field) {
        return switch (field) {
            case "host-header" -> "HostHeaderConfig";
            case "http-header" -> "HttpHeaderConfig";
            default -> "PathPatternConfig";
        };
    }

    /** How many values or regular expressions of {@code condition} a request is compared with. */
    static int matchEvaluations(RuleCondition condition) {
        return condition.regexValues().isEmpty() ? globCount(condition) : condition.regexValues().size();
    }

    private static int globCount(RuleCondition condition) {
        return switch (condition.getField()) {
            case "path-pattern" -> valueCount(condition.getPathPatternValues(), condition.getValues());
            case "host-header" -> valueCount(condition.getHostHeaderValues(), condition.getValues());
            case "http-header" -> condition.getHttpHeaderValues().size();
            case "http-request-method" -> condition.getHttpMethodValues().size();
            case "source-ip" -> condition.getSourceIpValues().size();
            case "query-string" -> condition.getQueryStringValues().size();
            case null, default -> condition.getValues().size();
        };
    }

    private static int valueCount(List<String> configured, List<String> legacy) {
        return configured.isEmpty() ? legacy.size() : configured.size();
    }

    public static void validate(List<String> regexValues, boolean hasGlobValues) {
        validate(regexValues, hasGlobValues, "PathPatternConfig");
    }

    private static void validate(List<String> regexValues, boolean hasGlobValues, String config) {
        if (hasGlobValues) {
            throw new AwsException("ValidationError",
                    "You must provide exactly one of the following: ['Values' 'RegexValues']"
                            + " for config of type '" + config + "'", 400);
        }
        if (regexValues.size() > MAX_CONDITION_EVALUATIONS) {
            throw new AwsException("ValidationError",
                    "A condition can have at most three match evaluations.", 400);
        }
        for (String regex : regexValues) {
            compile(regex, "path-pattern");
        }
    }

    /**
     * Compiles an expression matched against the {@code field} of a request. Host names and header values are compared
     * without regard to case, paths are not.
     */
    static Compiled compile(String regex, String field) {
        if (regex.isEmpty() || regex.length() > 128) {
            throw new AwsException("ValidationError",
                    "Each condition regex value must be between 1 and 128 characters.", 400);
        }
        try {
            Pattern pattern = pattern(regex);
            return new Compiled("path-pattern".equals(field) ? pattern
                    : Pattern.compile(regex, Pattern.CASE_INSENSITIVE));
        } catch (PatternSyntaxException e) {
            throw new AwsException("ValidationError",
                    "One or more provided condition regex values are not valid", 400);
        }
    }

    /** Compiles a regular expression of a listener rule, which cannot have a Unicode character class. */
    static Pattern pattern(String regex) {
        if (hasUnicodeClass(regex)) {
            throw new PatternSyntaxException("Unicode character classes are unsupported", regex);
        }
        return Pattern.compile(regex);
    }

    private static boolean hasUnicodeClass(String regex) {
        boolean quoted = false;
        for (int i = 0; i + 1 < regex.length(); i++) {
            if (regex.charAt(i) != '\\') {
                continue;
            }
            char escaped = regex.charAt(i + 1);
            if (quoted) {
                if (escaped == 'E') {
                    quoted = false;
                    i++;
                }
            } else {
                i++;
                if (escaped == 'Q') {
                    quoted = true;
                } else if (escaped == 'p' || escaped == 'P') {
                    return true;
                }
            }
        }
        return false;
    }

    record Compiled(Pattern pattern) {
        boolean matches(String value) {
            return pattern.matcher(value).matches();
        }
    }
}
