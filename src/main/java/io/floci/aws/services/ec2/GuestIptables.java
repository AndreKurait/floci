package io.floci.aws.services.ec2;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The rules that a guest's own {@code iptables} service would load at boot from {@value #FILE}, for one interface
 * attached to it. A guest under security-group enforcement holds no {@code CAP_NET_ADMIN}, so it cannot load them.
 *
 * <p>The guest wrote the file and Floci loads it with a right the guest does not have. So a rule is made anew from the
 * few options below, each with a value of a known form, and everything else is refused: nothing passes that names a
 * program, a file or a host. The rules are in chains of their own that only the interface's device enters. They can
 * accept or refuse its packets and change no address, and the security groups are in a table of their own, which every
 * packet passes as well.
 */
final class GuestIptables {

    /** Where the {@code iptables-services} package of Amazon Linux keeps them, as {@code iptables-save} writes them. */
    static final String FILE = "/etc/sysconfig/iptables";
    /** The links that {@code systemctl enable iptables} makes; without one a boot loads nothing. */
    static final List<String> ENABLED = List.of("/etc/systemd/system/basic.target.wants/iptables.service",
            "/etc/systemd/system/multi-user.target.wants/iptables.service");
    static final int MAX_BYTES = 1 << 16;

    private static final Pattern DEVICE = Pattern.compile("[a-z0-9]{1,15}");
    private static final Pattern INDEXED = Pattern.compile("eth\\d{1,3}");
    private static final String BYTE = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final String ADDRESS = BYTE + "(\\." + BYTE + "){3}(/\\d{1,2})?";
    private static final String PORTS = "\\d{1,5}(:\\d{1,5})?";
    // Lists end where those of iptables do. Without an end a long one overflows the stack of the matcher, which is an Error.
    private static final String PORT_LIST = PORTS + "(," + PORTS + "){0,14}";
    private static final String WORDS = "[A-Z]+(,[A-Z]+){0,7}";
    /** Each option a rule may have, with the form of each of its values. */
    private static final Map<String, List<String>> OPTIONS = Map.ofEntries(
            Map.entry("-p", List.of("tcp|udp|icmp")),
            Map.entry("-m", List.of("tcp|udp|icmp|state|conntrack|multiport")),
            Map.entry("-s", List.of(ADDRESS)),
            Map.entry("-d", List.of(ADDRESS)),
            Map.entry("--sport", List.of(PORTS)),
            Map.entry("--dport", List.of(PORTS)),
            Map.entry("--sports", List.of(PORT_LIST)),
            Map.entry("--dports", List.of(PORT_LIST)),
            Map.entry("--icmp-type", List.of("\\d{1,3}(/\\d{1,3})?")),
            Map.entry("--state", List.of(WORDS)),
            Map.entry("--ctstate", List.of(WORDS)),
            Map.entry("--syn", List.of()),
            Map.entry("--tcp-flags", List.of(WORDS, WORDS)),
            Map.entry("-j", List.of("ACCEPT|DROP|REJECT")),
            Map.entry("--reject-with", List.of("icmp-(net|host|port)-(unreachable|prohibited)|icmp-admin-prohibited|tcp-reset")));

    private GuestIptables() {}

    /**
     * A shell script that gives {@code device}, the one of the interface with device index {@code index}, the file's
     * rules in place of those it had. A rule for all interfaces counts for this device only, in its place, and so does
     * the policy of its chain. Rules for another interface are left out, as are those on packets the guest forwards.
     *
     * @throws IllegalStateException when the file is not one whole {@code filter} table, as an empty or a cut-off one is
     *     not, or has anything that Floci does not take over in a rule that could concern the device
     */
    static String load(String file, int index, String device) {
        StringBuilder input = new StringBuilder();
        StringBuilder output = new StringBuilder();
        String last = "";
        boolean begun = false;
        boolean whole = false;
        for (String raw : file.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.equals(begun ? "COMMIT" : "*filter") && !whole) {
                whole = begun;
                begun = true;
                continue;
            }
            if (!begun || whole) {
                throw refused(line);
            }
            String[] words = line.split("\\s+");
            if (line.startsWith(":")) {
                boolean own = !List.of(":INPUT", ":OUTPUT", ":FORWARD").contains(words[0]);
                if (words.length < 2 || words[0].equals(":") || !own && !List.of("ACCEPT", "DROP").contains(words[1])) {
                    throw refused(line);
                }
                if (!own && words[1].equals("DROP") && !words[0].equals(":FORWARD")) {
                    last += "-A " + chain(words[0].substring(1), device, line) + " -j DROP\n";
                }
                continue;
            }
            if (!words[0].equals("-A") || words.length < 4) {
                throw refused(line);
            }
            if (!List.of("INPUT", "OUTPUT", "FORWARD").contains(words[1])) {
                continue; // a chain of the guest's own: a rule that leads there is refused
            }
            String rule = rule(words, "eth" + index, line);
            if (rule != null) {
                (words[1].equals("INPUT") ? input : output).append("-A ").append(chain(words[1], device, line))
                        .append(rule).append('\n');
            }
        }
        if (!whole) {
            throw new IllegalStateException("The guest's " + FILE + " is empty, a link or cut off");
        }
        String in = chain("INPUT", device, device);
        String out = chain("OUTPUT", device, device);
        return "set -e\niptables-restore -w 5 --noflush <<'END-OF-RULES'\n*filter\n:" + in + " - [0:0]\n:" + out + " - [0:0]\n"
                + input + output + last + "COMMIT\nEND-OF-RULES\n"
                + enter("INPUT -i ", in, device) + enter("OUTPUT -o ", out, device);
    }

    /** A shell script that takes the rules of {@code device} away, if it has any. */
    static String unload(String device) {
        String in = chain("INPUT", device, device);
        String out = chain("OUTPUT", device, device);
        return "set -e\n" + leave("INPUT -i ", in, device) + leave("OUTPUT -o ", out, device);
    }

    private static String enter(String side, String chain, String device) {
        String jump = side + device + " -j " + chain;
        return "iptables -w 5 -C " + jump + " 2>/dev/null || iptables -w 5 -A " + jump + "\n";
    }

    private static String leave(String side, String chain, String device) {
        return "if iptables -w 5 -n -L " + chain + " >/dev/null 2>&1; then\n  iptables -w 5 -D " + side + device + " -j " + chain
                + " 2>/dev/null || true\n  iptables -w 5 -F " + chain + "\n  iptables -w 5 -X " + chain + "\nfi\n";
    }

    private static String chain(String of, String device, String line) {
        if (!DEVICE.matcher(device).matches()) {
            throw new IllegalStateException("Unexpected name of a device: " + device);
        }
        return switch (of) {
            case "INPUT" -> "guest-in-" + device;
            case "OUTPUT" -> "guest-out-" + device;
            default -> throw refused(line);
        };
    }

    /** What the rule asks and does, without its interface; null when it is not for the interface {@code own}. */
    private static String rule(String[] words, String own, String line) {
        StringBuilder rule = new StringBuilder();
        String side = words[1].equals("OUTPUT") ? "-o" : "-i";
        boolean forward = words[1].equals("FORWARD");
        boolean other = false;
        boolean named = false;
        boolean known = true;
        boolean quoted = false;
        for (int at = 2; at < words.length; at++) {
            String option = words[at];
            quoted |= option.contains("\"");
            if (option.equals("-i") || option.equals("-o")) {
                String name = at + 1 < words.length ? words[++at] : "";
                if (!name.equals("lo") && !INDEXED.matcher(name).matches() || !forward && !option.equals(side)
                        || quoted) { // it may stand in a comment
                    throw refused(line);
                }
                named |= name.equals(own);
                other |= !name.equals(own);
                continue;
            }
            // An interface in another form, or in the negative, could be this one.
            if (option.equals("!") || option.startsWith("-i") || option.startsWith("-o") || option.contains("interface")) {
                throw refused(line);
            }
            List<String> values = OPTIONS.get(option);
            known &= values != null;
            if (values == null) {
                continue;
            }
            rule.append(' ').append(option);
            for (String form : values) {
                String value = ++at < words.length ? words[at] : "";
                known &= value.matches(form);
                quoted |= value.contains("\"");
                rule.append(' ').append(value);
            }
        }
        if (named && (forward || other)) {
            throw refused(line);
        }
        if (forward || other) {
            return null;
        }
        if (!known || !rule.toString().contains(" -j ")) {
            throw refused(line);
        }
        return rule.toString();
    }

    private static IllegalStateException refused(String line) {
        return new IllegalStateException("The guest's " + FILE + " has a line that Floci does not load: "
                + line.substring(0, Math.min(line.length(), 200)));
    }
}
