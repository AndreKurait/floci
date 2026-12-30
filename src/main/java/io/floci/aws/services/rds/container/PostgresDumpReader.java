package io.floci.aws.services.rds.container;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits what {@code pg_dumpall} wrote into its statements, by the rules psql reads a script with, so psql need not
 * read the dump itself: a name in it may hold a line break, and a client before August 2025 wrote some names into a
 * comment as they are, where psql takes the rest of the name for a command of its own. Of psql's commands only those
 * {@code pg_dumpall} writes are known, any other one is refused.
 *
 * <p>The text has one character for each byte (ISO 8859-1): a dump may hold databases of several encodings, and all of
 * PostgreSQL's server encodings keep the ASCII characters to themselves.
 */
public final class PostgresDumpReader {

    /** What {@code \connect} opened, null for the part before the first one, with its statements. */
    public record Section(String database, List<Statement> statements) {}

    /** A statement without its comments, with its semicolon, and the rows a {@code COPY} takes from the text. */
    public record Statement(String sql, int rowsFrom, int rowsTo) {

        public boolean hasRows() {
            return rowsFrom >= 0;
        }
    }

    /** An identifier as {@code pg_dump} writes it. */
    public static final String IDENTIFIER = "(?:\"(?:[^\"]|\"\")*+\"|[A-Za-z_\\x80-\\xff][A-Za-z0-9_$\\x80-\\xff]*+)";

    private static final Pattern WORD = Pattern.compile("[A-Za-z_\\x80-\\xff][A-Za-z0-9_$\\x80-\\xff]*+");
    private static final Pattern DOLLAR_QUOTE = Pattern.compile(
            "\\$(?:[A-Za-z_\\x80-\\xff][A-Za-z0-9_\\x80-\\xff]*+)?\\$");
    private static final Pattern PARTITION_ROOT = Pattern.compile("-- load via partition root (?:" + IDENTIFIER
            + "\\.)?" + IDENTIFIER + "(?=\n)");
    private static final String ROLE_COMMENT = "-- User Config \"";
    /** What stands behind the name in such a comment: the first setting, with the name again as SQL has it. */
    private static final Pattern ROLE_COMMENT_END = Pattern.compile("\"\n--\n\nALTER ROLE (" + IDENTIFIER + ") SET ");
    private static final Pattern BEGIN_ATOMIC = Pattern.compile("(?i)begin\\s+atomic(?![A-Za-z0-9_$\\x80-\\xff])");
    private static final Pattern CREATE_ROLE = Pattern.compile("CREATE ROLE (" + IDENTIFIER + ");");
    private static final Pattern CONNECT_NAME = Pattern.compile("\\\\connect (" + WORD.pattern() + ")");
    private static final Pattern CONNECT_STRING = Pattern.compile(
            "\\\\connect -reuse-previous=on \"dbname='((?:[^'\\\\]|\\\\.)*+)'\"");
    private static final Pattern HARMLESS_COMMAND = Pattern.compile(
            "\\\\(?:un)?restrict [A-Za-z0-9]+|\\\\encoding SQL_ASCII");

    private final String text;
    private final Set<String> roles = new HashSet<>();
    private int at;

    private PostgresDumpReader(String text) {
        this.text = text;
    }

    public static List<Section> read(String text) {
        return new PostgresDumpReader(text).sections();
    }

    private List<Section> sections() {
        List<Section> sections = new ArrayList<>();
        Section section = new Section(null, new ArrayList<>());
        sections.add(section);
        while (skipBlank()) {
            if (text.charAt(at) == '\\') {
                String database = connectTarget(line());
                // pg_dump connects once more after the settings of a database.
                if (database != null && !database.equals(section.database())) {
                    section = new Section(database, new ArrayList<>());
                    sections.add(section);
                }
            } else {
                section.statements().add(statement());
            }
        }
        return sections;
    }

    /** The database that one of psql's commands connects to, null for a command that connects to none. */
    private static String connectTarget(String command) {
        Matcher name = CONNECT_NAME.matcher(command);
        if (name.matches()) {
            return name.group(1);
        }
        Matcher connection = CONNECT_STRING.matcher(command);
        if (connection.matches()) {
            // psql reads "" in its quoted argument as one, and libpq a backslash before any character.
            return connection.group(1).replace("\"\"", "\"").replaceAll("\\\\(.)", "$1");
        }
        if (HARMLESS_COMMAND.matcher(command).matches()) {
            return null;
        }
        throw refused("the command " + command.substring(0, Math.min(command.length(), 60)));
    }

    private Statement statement() {
        StringBuilder sql = new StringBuilder();
        List<String> firstWords = new ArrayList<>();
        int parentheses = 0;
        int blocks = 0;
        while (at < text.length()) {
            char c = text.charAt(at);
            if (text.startsWith("--", at)) {
                at = commentEnd();
            } else if (text.startsWith("/*", at)) {
                skipBlockComment();
                sql.append(' ');
            } else if (c == '\'' || c == '"') {
                sql.append(quoted(c, sql));
            } else if (c == '$' && lookingAt(DOLLAR_QUOTE) != null) {
                String quote = lookingAt(DOLLAR_QUOTE);
                int end = indexOf(quote, at + quote.length()) + quote.length();
                sql.append(text, at, end);
                at = end;
            } else if (lookingAt(WORD) != null) {
                String word = lookingAt(WORD);
                if (firstWords.size() < 2) {
                    firstWords.add(word);
                }
                boolean routine = firstWords.equals(List.of("CREATE", "FUNCTION"))
                        || firstWords.equals(List.of("CREATE", "PROCEDURE"));
                String lower = word.toLowerCase(Locale.ROOT);
                if (routine && lower.equals("begin") && !opensBody(sql, blocks)) {
                    // A name. psql counts the word without quotes wherever it stands, and would go on past the end.
                    sql.append("\"begin\"");
                } else {
                    blocks += routine && parentheses == 0 ? blockChange(lower, blocks) : 0;
                    sql.append(word);
                }
                at += word.length();
            } else {
                if (c == '\\') {
                    throw refused("a backslash outside of quotes");
                }
                parentheses += c == '(' ? 1 : c == ')' ? -1 : 0;
                sql.append(c);
                at++;
                if (c == ';' && parentheses == 0 && blocks == 0) {
                    return finished(sql.toString());
                }
            }
        }
        throw refused("a statement without an end");
    }

    /** Whether the word {@code begin} here is the one that opens the body of a function in standard SQL. */
    private boolean opensBody(StringBuilder before, int blocks) {
        return blocks == 0 && !before.toString().endsWith(".") && lookingAt(BEGIN_ATOMIC) != null;
    }

    /** How the body of a function in standard SQL, {@code BEGIN ATOMIC ... END}, goes a level down or up. */
    private static int blockChange(String word, int blocks) {
        return switch (word) {
            case "begin" -> 1;
            case "case" -> blocks > 0 ? 1 : 0;
            case "end" -> blocks > 0 ? -1 : 0;
            default -> 0;
        };
    }

    private Statement finished(String sql) {
        if (sql.startsWith("COPY ") && sql.endsWith(" FROM stdin;")) {
            int from = indexOf("\n", at) + 1;
            int to = text.startsWith("\\.\n", from) ? from : indexOf("\n\\.\n", from) + 1;
            at = to + 3;
            return new Statement(sql, from, to);
        }
        Matcher role = CREATE_ROLE.matcher(sql);
        if (role.matches()) {
            roles.add(unquote(role.group(1)));
        }
        return new Statement(sql, -1, -1);
    }

    private String quoted(char quote, StringBuilder before) {
        int length = before.length();
        boolean escapes = quote == '\'' && length > 0 && Character.toLowerCase(before.charAt(length - 1)) == 'e'
                && (length == 1 || !WORD.matcher(before.substring(length - 2, length)).matches());
        int start = at++;
        while (true) {
            if (at >= text.length()) {
                throw refused("a quoted text without an end");
            }
            char c = text.charAt(at++);
            if (escapes && c == '\\') {
                at++;
            } else if (c == quote) {
                if (at < text.length() && text.charAt(at) == quote) {
                    at++;
                } else {
                    return text.substring(start, at);
                }
            }
        }
    }

    /**
     * The end of a comment, its line's in general. Two comments carry a name as it is, whose line breaks are part of
     * it: the root of a partition, and the role that settings belong to.
     */
    private int commentEnd() {
        String root = lookingAt(PARTITION_ROOT);
        if (root != null) {
            return at + root.length();
        }
        if (text.startsWith(ROLE_COMMENT, at)) {
            return roleCommentEnd(at + ROLE_COMMENT.length());
        }
        int end = text.indexOf('\n', at);
        return end < 0 ? text.length() : end;
    }

    /**
     * A role may have a name that goes on as the text behind another one's comment does, up into the value of that
     * one's setting. The statement behind the comment has the name again, as SQL writes it, and so tells which one it
     * is. Where it fits two of them, nothing can.
     */
    private int roleCommentEnd(int from) {
        Set<Integer> ends = new HashSet<>();
        for (String name : roles) {
            for (String written : List.of(name, name.replaceAll("[\r\n]", " "))) {
                Matcher end = ROLE_COMMENT_END.matcher(text).region(Math.min(from + written.length(), text.length()),
                        text.length());
                if (text.startsWith(written, from) && end.lookingAt() && unquote(end.group(1)).equals(name)) {
                    ends.add(from + written.length() + 1);
                }
            }
        }
        if (ends.size() != 1) {
            throw refused("a comment on the settings of a role that does not tell which one");
        }
        return ends.iterator().next();
    }

    private void skipBlockComment() {
        int depth = 0;
        do {
            if (text.startsWith("/*", at)) {
                depth++;
                at += 2;
            } else if (text.startsWith("*/", at)) {
                depth--;
                at += 2;
            } else if (++at >= text.length()) {
                throw refused("a comment without an end");
            }
        } while (depth > 0);
    }

    /** Goes to the next statement or command; false at the end of the text. */
    private boolean skipBlank() {
        while (at < text.length()) {
            if (Character.isWhitespace(text.charAt(at))) {
                at++;
            } else if (text.startsWith("--", at)) {
                at = commentEnd();
            } else if (text.startsWith("/*", at)) {
                skipBlockComment();
            } else {
                return true;
            }
        }
        return false;
    }

    private String line() {
        int end = text.indexOf('\n', at);
        String line = text.substring(at, end < 0 ? text.length() : end);
        at += line.length();
        return line;
    }

    private String lookingAt(Pattern pattern) {
        Matcher matcher = pattern.matcher(text).region(at, text.length());
        return matcher.lookingAt() ? matcher.group() : null;
    }

    private int indexOf(String part, int from) {
        int index = text.indexOf(part, from);
        if (index < 0) {
            throw refused("a part without an end");
        }
        return index;
    }

    public static String unquote(String identifier) {
        return identifier.startsWith("\"")
                ? identifier.substring(1, identifier.length() - 1).replace("\"\"", "\"") : identifier;
    }

    private static IllegalArgumentException refused(String what) {
        return new IllegalArgumentException("the dump holds " + what + ", which pg_dumpall does not write");
    }
}
