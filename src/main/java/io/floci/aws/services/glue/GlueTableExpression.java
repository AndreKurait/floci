package io.floci.aws.services.glue;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.Re2jRegex;

import java.util.ArrayList;
import java.util.List;

/**
 * The Expression of Glue's GetTables, matched against a table's whole name. AWS Glue reads it as Hive's metastore
 * reads a table pattern, measured there: first {@code |} divides it into alternatives, also inside parentheses, then
 * each {@code *} stands for any characters, and the rest is a regular expression. So {@code *} is every table,
 * {@code sales*} finds {@code sales} and {@code sales_2020}, and {@code sales.*} only the second, as its {@code .} is
 * one character more. Compiled with RE2, whose size and nesting are bounded.
 */
final class GlueTableExpression {

    static final int MAX_LENGTH = 2048;
    private static final long MAX_COMPILED_SIZE = 10_000L;
    private static final int MAX_NESTING_DEPTH = 1000;

    private final List<Pattern> alternatives;
    private final String tokenScope;

    private GlueTableExpression(List<Pattern> alternatives, String tokenScope) {
        this.alternatives = alternatives;
        this.tokenScope = tokenScope;
    }

    static GlueTableExpression compile(String expression) {
        if (expression == null || expression.isEmpty()) {
            return null;
        }
        if (expression.length() > MAX_LENGTH) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: expression is too long", 400);
        }
        List<Pattern> alternatives = new ArrayList<>();
        for (String alternative : expression.split("\\|")) {
            alternatives.add(compileAlternative(alternative.replace("*", ".*")));
        }
        return new GlueTableExpression(alternatives, Digests.sha256Hex(expression));
    }

    private static Pattern compileAlternative(String regex) {
        try {
            Re2jRegex.size(regex, MAX_COMPILED_SIZE, MAX_NESTING_DEPTH);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: " + e.getMessage(), 400);
        }
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: " + e.getDescription(), 400);
        }
    }

    boolean matches(String tableName) {
        return tableName != null && alternatives.stream().anyMatch(regex -> regex.matcher(tableName).matches());
    }

    String tokenScope() {
        return tokenScope;
    }
}
