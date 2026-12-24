package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.VpnTunnel;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The options a caller gives for one tunnel of a VPN connection: read by name, so that the EC2 API and a stack share
 * them, and checked against the values VpnTunnelOptionsSpecification lists. An option not given is absent.
 */
public record VpnTunnelOptions(String insideCidr, String preSharedKey, Map<String, String> settings,
                               Map<String, List<String>> permitted, Map<String, String> logging) {

    static final VpnTunnelOptions NONE = new VpnTunnelOptions(null, null, Map.of(), Map.of(), Map.of());

    static final List<String> LOG_OPTIONS = List.of("LogEnabled", "LogGroupArn", "LogOutputFormat", "BgpLogEnabled",
            "BgpLogGroupArn", "BgpLogOutputFormat");
    static final String INSIDE_RANGE = "169.254.0.0/16";
    static final List<String> RESERVED_INSIDE_CIDRS = List.of("169.254.0.0/30", "169.254.1.0/30", "169.254.2.0/30",
            "169.254.3.0/30", "169.254.4.0/30", "169.254.5.0/30", "169.254.169.252/30");

    private static final Pattern PRE_SHARED_KEY = Pattern.compile("[A-Za-z1-9._][A-Za-z0-9._]{7,63}");
    private static final String PHASE_1_LIFETIME = "Phase1LifetimeSeconds";
    private static final String PHASE_2_LIFETIME = "Phase2LifetimeSeconds";
    private static final String REKEY_MARGIN = "RekeyMarginTimeSeconds";
    private static final Map<String, Range> RANGES = ranges();
    private static final Map<String, List<String>> CHOICES = Map.of(
            "DPDTimeoutAction", List.of("clear", "none", "restart"),
            "StartupAction", List.of("add", "start"),
            "EnableTunnelLifecycleControl", List.of("true", "false"));
    private static final List<String> ENCRYPTION = List.of("AES128", "AES256", "AES128-GCM-16", "AES256-GCM-16");
    private static final List<String> INTEGRITY = List.of("SHA1", "SHA2-256", "SHA2-384", "SHA2-512");
    /** The options that list what a tunnel permits, by the name of one element, each with its values. */
    static final Map<String, List<String>> PERMITTED = permittedValues();

    private record Range(int least, int most, int byDefault) {
    }

    private static Map<String, Range> ranges() {
        Map<String, Range> ranges = new LinkedHashMap<>();
        ranges.put(PHASE_1_LIFETIME, new Range(900, 28800, 28800));
        ranges.put(PHASE_2_LIFETIME, new Range(900, 3600, 3600));
        ranges.put(REKEY_MARGIN, new Range(60, 1800, 270));
        ranges.put("RekeyFuzzPercentage", new Range(0, 100, 100));
        ranges.put("ReplayWindowSize", new Range(64, 2048, 1024));
        ranges.put("DPDTimeoutSeconds", new Range(30, Integer.MAX_VALUE, 30));
        return ranges;
    }

    private static Map<String, List<String>> permittedValues() {
        Map<String, List<String>> values = new LinkedHashMap<>();
        values.put("Phase1EncryptionAlgorithm", ENCRYPTION);
        values.put("Phase2EncryptionAlgorithm", ENCRYPTION);
        values.put("Phase1IntegrityAlgorithm", INTEGRITY);
        values.put("Phase2IntegrityAlgorithm", INTEGRITY);
        values.put("Phase1DHGroupNumber",
                List.of("2", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "35"));
        values.put("Phase2DHGroupNumber",
                List.of("2", "5", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "35", "36", "37"));
        values.put("IKEVersion", List.of("ikev1", "ikev2"));
        return values;
    }

    /**
     * @param single the value of an option, by its name in the API
     * @param listed the values of an option that lists what the tunnel permits, by the name of one element
     * @param log    the value of a CloudWatch log option
     */
    public static VpnTunnelOptions read(UnaryOperator<String> single, Function<String, List<String>> listed,
                                        UnaryOperator<String> log) {
        String insideCidr = given(single.apply("TunnelInsideCidr"));
        if (insideCidr != null && !(Ipv4Cidrs.isIpv4(insideCidr) && insideCidr.endsWith("/30")
                && Ipv4Cidrs.contains(INSIDE_RANGE, insideCidr)
                && RESERVED_INSIDE_CIDRS.stream().noneMatch(reserved -> Ipv4Cidrs.overlaps(reserved, insideCidr)))) {
            throw invalid("TunnelInsideCidr", insideCidr);
        }
        String key = given(single.apply("PreSharedKey"));
        if (key != null && !PRE_SHARED_KEY.matcher(key).matches()) {
            throw new AwsException("InvalidParameterValue", "The pre-shared key must be 8 to 64 characters from A-Z, "
                    + "a-z, 0-9, '.' and '_', and must not start with 0.", 400);
        }
        Map<String, String> settings = new LinkedHashMap<>();
        RANGES.forEach((name, range) -> {
            String value = given(single.apply(name));
            if (value != null) {
                int number = number(name, value);
                if (number < range.least() || number > range.most()) {
                    throw invalid(name, value);
                }
                settings.put(name, String.valueOf(number));
            }
        });
        CHOICES.forEach((name, choices) -> take(name, single.apply(name), choices, settings));
        Map<String, List<String>> permitted = new LinkedHashMap<>();
        PERMITTED.forEach((name, values) -> {
            List<String> chosen = listed.apply(name);
            chosen.stream().filter(value -> !values.contains(value)).findFirst().ifPresent(value -> {
                throw invalid(name, value);
            });
            if (!chosen.isEmpty()) {
                permitted.put(name, chosen);
            }
        });
        Map<String, String> logging = new LinkedHashMap<>();
        for (String name : LOG_OPTIONS) {
            take(name, log.apply(name), name.endsWith("Enabled") ? List.of("true", "false")
                    : name.endsWith("Format") ? List.of("json", "text") : null, logging);
        }
        return new VpnTunnelOptions(insideCidr, key, settings, permitted, logging);
    }

    /** Whether the options given here differ from those of {@code tunnel}. */
    public boolean changes(VpnTunnel tunnel) {
        return !merged(tunnel).equals(tunnel);
    }

    /** {@code tunnel} with the options given here in place of its own; those not given stay. */
    VpnTunnel appliedTo(VpnTunnel tunnel) {
        VpnTunnel changed = merged(tunnel);
        int phase2 = value(changed, PHASE_2_LIFETIME);
        if (phase2 >= value(changed, PHASE_1_LIFETIME)) {
            throw invalid(PHASE_2_LIFETIME, String.valueOf(phase2));
        }
        int margin = value(changed, REKEY_MARGIN);
        if (margin > phase2 / 2) {
            throw invalid(REKEY_MARGIN, String.valueOf(margin));
        }
        return changed;
    }

    private VpnTunnel merged(VpnTunnel tunnel) {
        return new VpnTunnel(tunnel.outsideIpAddress(), insideCidr == null ? tunnel.insideCidr() : insideCidr,
                preSharedKey == null ? tunnel.preSharedKey() : preSharedKey, merged(tunnel.settings(), settings),
                merged(tunnel.permitted(), permitted), merged(tunnel.logging(), logging));
    }

    private static int value(VpnTunnel tunnel, String name) {
        String given = tunnel.settings().get(name);
        return given == null ? RANGES.get(name).byDefault() : Integer.parseInt(given);
    }

    private static <T> Map<String, T> merged(Map<String, T> before, Map<String, T> given) {
        Map<String, T> merged = new LinkedHashMap<>(before);
        merged.putAll(given);
        return merged;
    }

    private static void take(String name, String value, List<String> choices, Map<String, String> into) {
        String given = given(value);
        if (given != null) {
            if (choices != null && !choices.contains(given)) {
                throw invalid(name, given);
            }
            into.put(name, given);
        }
    }

    private static int number(String name, String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " is not a valid integer.", 400);
        }
    }

    private static String given(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static AwsException invalid(String name, String value) {
        return new AwsException("InvalidParameterValue",
                "Value (" + value + ") for parameter " + name + " is invalid.", 400);
    }
}
