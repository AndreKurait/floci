package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * JBoss Logging's {@code infov}, {@code warnv} and their like format with {@link java.text.MessageFormat}, where a single
 * apostrophe starts quoted text: the values behind it are not filled in, and the log shows <code>{0}</code> instead of the
 * reason. A message with values has to double each apostrophe.
 */
class LogMessageApostropheTest {

    private static final Pattern CALL = Pattern.compile("\\bLOG(?:GER)?\\.(?:trace|debug|info|warn|error|fatal|log)v\\(");
    private static final Pattern VALUE = Pattern.compile("\\{\\d");
    private static final Pattern SINGLE_APOSTROPHE = Pattern.compile("(?<!')'(?!')");

    @Test
    void aLogMessageWithValuesDoublesItsApostrophes() throws IOException {
        List<String> wrong = new ArrayList<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
                String text = Files.readString(source);
                Matcher call = CALL.matcher(text);
                while (call.find()) {
                    String message = message(text, call.end());
                    if (VALUE.matcher(message).find() && SINGLE_APOSTROPHE.matcher(message).find()) {
                        wrong.add(source.getFileName() + ":" + text.substring(0, call.start()).lines().count() + " " + message);
                    }
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void findsAnApostropheInAnyPartOfTheMessageAndInNoValue() {
        assertEquals("Floci's {0}", message("LOG.warnv(e, \"Floci's \"\n + \"{0}\", name(\"it's\"));", 10));
        assertEquals("{0} is gone", message("LOG.infov(\"{0} is gone\", 'x', \"it's\");", 10));
        assertEquals("one's twos", message("LOG.infov(one ? \"one's \" : \"twos\", id);", 10));
    }

    /** The string literals of the first argument that has any, joined, from {@code start}, behind the call's bracket. */
    private static String message(String text, int start) {
        StringBuilder message = new StringBuilder();
        int depth = 0;
        for (int at = start; at < text.length(); at++) {
            char next = text.charAt(at);
            if (next == '"' || next == '\'') {
                int end = at + 1;
                while (text.charAt(end) != next) {
                    end += text.charAt(end) == '\\' ? 2 : 1;
                }
                if (next == '"') {
                    message.append(text, at + 1, end);
                }
                at = end;
            } else if ("([{".indexOf(next) >= 0) {
                depth++;
            } else if (")]}".indexOf(next) >= 0 && depth-- == 0) {
                break;
            } else if (next == ',' && depth == 0 && !message.isEmpty()) {
                break;
            }
        }
        return message.toString();
    }
}
