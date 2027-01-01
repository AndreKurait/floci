package io.floci.aws.core.common;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Normalization of the path of a request's URI, still percent-encoded. */
public final class UriPaths {

    private static final Pattern REPEATED_SLASHES = Pattern.compile("/{2,}");
    private static final Pattern ENCODED_DOT = Pattern.compile("%2[Ee]");

    private UriPaths() {
    }

    /**
     * The one path that {@code path} names however a server reads it: decoded, without dot segments and with repeated
     * slashes joined. Servers decode a path, join its slashes and remove its dot segments in different orders, and some
     * decode its dots first and its slashes last. So a path with {@code /../} beside an encoded or a repeated slash, or
     * with encoded dots, can name one page for one of them and another for the next. It is empty for such a path, and
     * for one that does not decode; a path without any dot segment has one reading.
     */
    public static Optional<String> singleReading(String path) {
        try {
            String decoded = decoded(path);
            String reading = withoutDotSegments(slashesJoined(decoded));
            String dotsDecoded = ENCODED_DOT.matcher(path).replaceAll(".");
            Stream<String> decodedLast = Stream.of(path, slashesJoined(path), dotsDecoded, slashesJoined(dotsDecoded))
                    .map(UriPaths::withoutDotSegments).map(UriPaths::decoded);
            return Stream.concat(Stream.of(withoutDotSegments(decoded)), decodedLast)
                    .map(UriPaths::slashesJoined)
                    .allMatch(reading::equals) ? Optional.of(reading) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * {@code path} as Floci's own listener has to be sent it. JAX-RS takes a {@code ;} in a segment and what follows it
     * for matrix parameters and drops them, whereas to AWS they are part of the path.
     */
    public static String semicolonsEncoded(String path) {
        return path.replace(";", "%3B");
    }

    private static String slashesJoined(String path) {
        return REPEATED_SLASHES.matcher(path).replaceAll("/");
    }

    private static String decoded(String path) {
        return path.indexOf('%') < 0 ? path : URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /**
     * {@code path} as RFC 3986 section 6.2.2 normalizes it: encoded unreserved characters decoded, the digits of the
     * other escapes in upper case, then its dot segments removed. Repeated and encoded slashes stay; null for null.
     */
    public static String normalized(String path) {
        return path == null ? null : withoutDotSegments(decodeUnreserved(path));
    }

    private static String decodeUnreserved(String path) {
        if (path.indexOf('%') < 0) {
            return path;
        }
        StringBuilder out = new StringBuilder(path.length());
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            int high = c == '%' && i + 2 < path.length() ? hexDigit(path.charAt(i + 1)) : -1;
            int low = high < 0 ? -1 : hexDigit(path.charAt(i + 2));
            if (low < 0) {
                out.append(c);
                continue;
            }
            char encoded = (char) (high * 16 + low);
            if (isUnreserved(encoded)) {
                out.append(encoded);
            } else {
                out.append(path.substring(i, i + 3).toUpperCase(Locale.ROOT));
            }
            i += 2;
        }
        return out.toString();
    }

    /** The value of an ASCII hexadecimal digit, or -1: {@link Character#digit} takes digits of other scripts too. */
    private static int hexDigit(char c) {
        return c < 128 ? Character.digit(c, 16) : -1;
    }

    private static boolean isUnreserved(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '.'
                || c == '_' || c == '~';
    }

    /** RFC 3986 section 5.2.4. */
    public static String withoutDotSegments(String path) {
        String in = path;
        StringBuilder out = new StringBuilder();
        while (!in.isEmpty()) {
            if (in.startsWith("../")) {
                in = in.substring(3);
            } else if (in.startsWith("./") || in.startsWith("/./")) {
                in = in.substring(2);
            } else if (in.equals("/.")) {
                in = "/";
            } else if (in.startsWith("/../")) {
                in = in.substring(3);
                removeLastSegment(out);
            } else if (in.equals("/..")) {
                in = "/";
                removeLastSegment(out);
            } else if (in.equals(".") || in.equals("..")) {
                in = "";
            } else {
                int next = in.indexOf('/', in.startsWith("/") ? 1 : 0);
                int end = next < 0 ? in.length() : next;
                out.append(in, 0, end);
                in = in.substring(end);
            }
        }
        return out.toString();
    }

    private static void removeLastSegment(StringBuilder out) {
        out.setLength(Math.max(out.lastIndexOf("/"), 0));
    }
}
