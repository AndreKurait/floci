package io.floci.aws.services.eks;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The last lines a k3s node container wrote, made fit for Floci's own log: at most {@link #MAX_LINES} lines of at
 * most {@link #MAX_LINE_LENGTH} characters, with each line that may carry a credential replaced by
 * {@link #WITHHELD}. A node's output can reach logs that are published, as CI's are, and k3s, containerd and what
 * runs in the guest can print a join or service account token, a bearer token, AWS credentials, a password, a
 * private key or kubeconfig client data. Control characters and terminal escape sequences are removed first, so
 * that a line can neither hide a credential from the match nor forge or overwrite other lines of the log.
 */
public final class EksNodeLogTail {

    /** How many of the node's last lines are kept. */
    public static final int MAX_LINES = 40;
    static final int MAX_LINE_LENGTH = 300;
    public static final String WITHHELD = "[line withheld: it may hold a credential]";

    /** ANSI escape sequences: CSI sequences, then any other two-character escape. */
    private static final Pattern ESCAPE_SEQUENCE = Pattern.compile("\\x1B\\[[0-?]*[ -/]*[@-~]|\\x1B[@-_]");
    /** Every C0 control character but tab and newline, DEL, and the C1 controls. */
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x08\\x0B-\\x1F\\x7F\\x80-\\x9F]");

    /** Matched anywhere in a cleaned line, whatever its case, before the line is shortened. */
    private static final Pattern CREDENTIAL = Pattern.compile(String.join("|",
            "\\btoken\\b",
            "K10[0-9a-f]+::",
            "\\bbearer\\b",
            "authorization",
            "passw(?:or)?d",
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----",
            "client-(?:certificate|key)-data",
            "\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b",
            "secret[_-]?access[_-]?key",
            "x-amz-",
            "\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"), Pattern.CASE_INSENSITIVE);

    private EksNodeLogTail() {
    }

    /** The last lines of {@code output}, cleaned and filtered; empty when there is no output. */
    public static String of(String output) {
        if (output == null) {
            return "";
        }
        String cleaned = CONTROL.matcher(ESCAPE_SEQUENCE.matcher(output).replaceAll("")).replaceAll("").strip();
        if (cleaned.isEmpty()) {
            return "";
        }
        List<String> lines = List.of(cleaned.split("\n", -1));
        List<String> kept = new ArrayList<>();
        for (String line : lines.subList(Math.max(0, lines.size() - MAX_LINES), lines.size())) {
            if (CREDENTIAL.matcher(line).find()) {
                kept.add(WITHHELD);
            } else if (line.length() > MAX_LINE_LENGTH) {
                kept.add(line.substring(0, MAX_LINE_LENGTH) + " [...]");
            } else {
                kept.add(line);
            }
        }
        return String.join("\n", kept);
    }
}
