package io.floci.aws.services.cloudwatch.logs;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;

import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * One form of the data a data identifier stands for: how it is written, the keywords one of which has to be near it,
 * and what else holds for it. A managed identifier's data is a whole word, so nothing is found inside a longer number
 * or name; what a custom identifier's expression matches is found wherever it is. RE2 expressions take time linear in
 * the text, whatever it holds.
 */
final class SensitiveDataPattern {

    /** "the keyword typically has to be within 30 characters (inclusively) of the data". */
    private static final int PROXIMITY = 30;

    private final Pattern form;
    private final Pattern keywords;
    private final Predicate<String> check;
    private final boolean whole;

    private SensitiveDataPattern(Pattern form, Pattern keywords, Predicate<String> check, boolean whole) {
        this.form = form;
        this.keywords = keywords;
        this.check = check;
        this.whole = whole;
    }

    /** What the expression of a custom data identifier matches, and nothing where it matches no character. */
    static SensitiveDataPattern custom(String regex) {
        return new SensitiveDataPattern(Pattern.compile(regex), null, value -> true, false);
    }

    /** A form of a managed data identifier, {@code keywords} empty for data that needs none near it. */
    static SensitiveDataPattern managed(String regex, List<String> keywords, Predicate<String> check) {
        Pattern near = keywords.isEmpty() ? null : Pattern.compile(keywords.stream()
                .map(SensitiveDataPattern::keyword).collect(Collectors.joining("|")), Pattern.CASE_INSENSITIVE);
        return new SensitiveDataPattern(Pattern.compile(regex), near, check, true);
    }

    /** "variations that are missing the space or that contain an underscore (_) or hyphen (-) instead of the space". */
    private static String keyword(String keyword) {
        return Arrays.stream(keyword.split(" ")).map(Pattern::quote).collect(Collectors.joining("[ _-]?"));
    }

    /** Sets in {@code found} the index of each character of {@code text} that is of such data. */
    void find(String text, BitSet found) {
        BitSet starts = new BitSet();
        BitSet ends = new BitSet();
        if (keywords != null && !nearKeywords(text, starts, ends)) {
            return;
        }
        Matcher matcher = form.matcher(text);
        int from = 0;
        while (from <= text.length() && matcher.find(from)) {
            int start = matcher.start();
            int end = matcher.end();
            boolean near = keywords == null || starts.get(start) || ends.get(end);
            if (end == start) {
                from = end + 1;
            } else if (near && (!whole || isWhole(text, start, end)) && check.test(text.substring(start, end))) {
                found.set(start, end);
                from = end;
            } else {
                from = start + 1;
            }
        }
    }

    /**
     * Sets in {@code starts} where data near a keyword before it can start, and in {@code ends} where data near one
     * after it can end; false when the text has no keyword.
     */
    private boolean nearKeywords(String text, BitSet starts, BitSet ends) {
        Matcher matcher = keywords.matcher(text);
        int from = 0;
        while (from <= text.length() && matcher.find(from)) {
            int start = matcher.start();
            int end = matcher.end();
            if (isWord(text, start, end)) {
                starts.set(end, end + PROXIMITY + 1);
                ends.set(Math.max(0, start - PROXIMITY), start + 1);
            }
            from = start + 1;
        }
        return !starts.isEmpty();
    }

    /** Whether neither side of the data goes on with a letter or a digit. */
    private static boolean isWhole(String text, int start, int end) {
        return (start == 0 || !Character.isLetterOrDigit(text.charAt(start - 1)))
                && (end == text.length() || !Character.isLetterOrDigit(text.charAt(end)));
    }

    /** Whether the keyword is a word of its own, one of those {@code cardNumber} is made of included. */
    private static boolean isWord(String text, int start, int end) {
        return (start == 0 || isBoundary(text.charAt(start - 1), text.charAt(start)))
                && (end == text.length() || isBoundary(text.charAt(end - 1), text.charAt(end)));
    }

    private static boolean isBoundary(char before, char after) {
        return !Character.isLetterOrDigit(before) || !Character.isLetterOrDigit(after)
                || Character.isLowerCase(before) && Character.isUpperCase(after);
    }
}
