package io.floci.aws.core.common;

import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/** Ids in the formats X-Ray uses in an {@code X-Amzn-Trace-Id} header. */
public final class XRayTraceIds {

    private static final int TRACE_RANDOM_BYTES = 12;
    private static final Pattern ROOT = Pattern.compile("1-[0-9a-fA-F]{8}-[0-9a-fA-F]{24}");
    private static final Pattern PARENT = Pattern.compile("[0-9a-fA-F]{16}");

    private XRayTraceIds() {
    }

    /**
     * The fields of an {@code X-Amzn-Trace-Id} header that X-Ray reads. A field the header lacks, or
     * carries in a malformed form, is null.
     */
    public record Header(String root, String parent, String sampled) {
    }

    /** {@code 1-<8 hex digits of epoch seconds>-<24 random hex digits>}. */
    public static String traceId(long epochSeconds) {
        byte[] id = new byte[TRACE_RANDOM_BYTES];
        ThreadLocalRandom.current().nextBytes(id);
        return "1-" + String.format("%08x", epochSeconds) + "-" + HexFormat.of().formatHex(id);
    }

    /** 16 random lowercase hex digits, never all zeros. */
    public static String segmentId() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long value;
        do {
            value = random.nextLong();
        } while (value == 0);
        return HexFormat.of().toHexDigits(value);
    }

    /** Reads {@code Root}, {@code Parent} and {@code Sampled} from a header value; the first of each wins. */
    public static Header parse(String header) {
        String root = null;
        String parent = null;
        String sampled = null;
        if (header != null) {
            for (String part : header.split(";")) {
                String field = part.trim();
                int equals = field.indexOf('=');
                if (equals < 0) {
                    continue;
                }
                String key = field.substring(0, equals);
                String value = field.substring(equals + 1);
                if ("Root".equals(key) && root == null && ROOT.matcher(value).matches()) {
                    root = value;
                } else if ("Parent".equals(key) && parent == null && PARENT.matcher(value).matches()) {
                    parent = value;
                } else if ("Sampled".equals(key) && sampled == null
                        && ("0".equals(value) || "1".equals(value))) {
                    sampled = value;
                }
            }
        }
        return new Header(root, parent, sampled);
    }

    /** {@code Root=<root>;Parent=<parent>;Sampled=<sampled>}, without the fields that are null. */
    public static String format(String root, String parent, String sampled) {
        StringBuilder header = new StringBuilder("Root=").append(root);
        if (parent != null) {
            header.append(";Parent=").append(parent);
        }
        if (sampled != null) {
            header.append(";Sampled=").append(sampled);
        }
        return header.toString();
    }
}
