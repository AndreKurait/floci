package io.floci.aws.services.athena;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The tokens of DuckDB's SQL that Trino's lacks or ends elsewhere, by the rules of DuckDB's own lexer
 * ({@code third_party/libpg_query/scan.l} and {@code Parser::StripUnicodeSpaces}, v1.4.0).
 */
final class DuckDbTokens {

    /** What opens, and closes, a dollar-quoted literal. Every character outside ASCII may be in its tag. */
    private static final Pattern DOLLAR_QUOTE = Pattern.compile(
            "\\$(?:[A-Za-z_\\x{80}-\\x{10FFFF}][A-Za-z0-9_\\x{80}-\\x{10FFFF}]*+)?\\$");
    private static final Pattern NUMBER = Pattern.compile(
            "[0-9](?:[0-9_]*[0-9])?(?:\\.[0-9_]*)?(?:[eE][-+]?[0-9](?:[0-9_]*[0-9])?)?");
    /** The characters outside ASCII that DuckDB reads as a space. */
    private static final String UNICODE_SPACES = "\u00A0\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009"
            + "\u200A\u200B\u202F\u205F\u2060\u3000\uFEFF";

    private DuckDbTokens() {
    }

    /**
     * Index just past the dollar-quoted literal, the {@code E'...'} literal, the name or the number starting at
     * {@code i}, or {@code i} when none starts there. Names and numbers are skipped whole because a {@code $} opens no
     * literal inside a name but does right after a number, and an {@code e} opens one only as a word of its own.
     */
    static int skip(String sql, int i) {
        char c = sql.charAt(i);
        if (c == '$') {
            Matcher opening = DOLLAR_QUOTE.matcher(sql).region(i, sql.length());
            if (!opening.lookingAt()) {
                return i;
            }
            int close = sql.indexOf(opening.group(), opening.end());
            return close < 0 ? sql.length() : close + opening.group().length();
        }
        if (isDigit(c)) {
            Matcher number = NUMBER.matcher(sql).region(i, sql.length());
            return number.lookingAt() ? number.end() : i;
        }
        if (!startsName(c)) {
            return i;
        }
        if ((c == 'e' || c == 'E') && sql.startsWith("'", i + 1)) {
            return skipEscapeString(sql, i + 1);
        }
        int end = i + 1;
        while (end < sql.length() && (startsName(sql.charAt(end)) || isDigit(sql.charAt(end))
                || sql.charAt(end) == '$')) {
            end++;
        }
        return end;
    }

    /** Index just past the literal whose quote is at {@code i}, where a backslash escapes, all its parts included. */
    private static int skipEscapeString(String sql, int i) {
        int j = i + 1;
        while (j < sql.length()) {
            char c = sql.charAt(j);
            if (c == '\\' || c == '\'' && sql.startsWith("''", j)) {
                j += 2;
            } else if (c == '\'') {
                int part = nextPart(sql, j + 1);
                if (part < 0) {
                    return j + 1;
                }
                j = part + 1;
            } else {
                j++;
            }
        }
        return sql.length();
    }

    /**
     * Index of the quote with which a literal that closed before {@code i} goes on, or -1: only spaces and line comments
     * are between its parts, with a line break among them.
     */
    private static int nextPart(String sql, int i) {
        boolean lineBreak = false;
        int j = i;
        while (j < sql.length()) {
            char c = sql.charAt(j);
            if (isLineBreak(c)) {
                lineBreak = true;
                j++;
            } else if (c == ' ' || c == '\t' || c == '\f' || UNICODE_SPACES.indexOf(c) >= 0) {
                j++;
            } else if (sql.startsWith("--", j)) {
                while (j < sql.length() && !isLineBreak(sql.charAt(j))) {
                    j++;
                }
            } else {
                return lineBreak && c == '\'' ? j : -1;
            }
        }
        return -1;
    }

    private static boolean isLineBreak(char c) {
        return c == '\n' || c == '\r';
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean startsName(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || c >= 0x80 && UNICODE_SPACES.indexOf(c) < 0;
    }
}
