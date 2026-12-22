package io.floci.aws.services.aps;

import java.util.List;
import java.util.regex.Pattern;

/**
 * The lines of the Cortex container's log a failing test's message shows: its last warnings and errors, where
 * Alertmanager logs a notification it could not deliver, with any publish key's secret masked, as the message ends up in
 * public CI logs.
 */
final class CortexLogLines {

    /** A warning or error line of Cortex's log, in JSON as Floci runs it or in logfmt. */
    private static final Pattern WARNING = Pattern.compile("level\"?[:=]\"?(warn|error)");

    /** A secret_key and its value, quoted, JSON-escaped or bare, ahead of the value it masks. */
    private static final Pattern SECRET = Pattern.compile("(secret_key:\\s*(?:\\\\?['\"])?)[^'\"\\s\\\\]+");

    /** The lines a failure's message shows at most. */
    static final int SHOWN = 60;

    private CortexLogLines() {
    }

    /** The last {@value #SHOWN} warning and error lines of {@code log}, or its last lines when none is one, masked. */
    static String shown(String log) {
        List<String> lines = log.lines().toList();
        List<String> warnings = lines.stream().filter(line -> WARNING.matcher(line).find()).toList();
        List<String> picked = warnings.isEmpty() ? lines : warnings;
        return masked(String.join("\n", picked.subList(Math.max(0, picked.size() - SHOWN), picked.size())));
    }

    /** {@code text} with the value of every {@code secret_key} it holds replaced by {@code ***}. */
    static String masked(String text) {
        return SECRET.matcher(text).replaceAll("$1***");
    }
}
