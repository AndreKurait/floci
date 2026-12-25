package io.floci.aws.core.common;

import java.util.Locale;

/** Normalization of the path of a request's URI, still percent-encoded. */
public final class UriPaths {

    private UriPaths() {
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
