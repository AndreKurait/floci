package io.floci.aws.testing;

import java.util.UUID;

/**
 * Random parts for test resource names, so one test's resources never collide with another's.
 *
 * <p>Each nested class is one format, and a test imports the one its names were written for: a name's length
 * and characters can matter (bucket naming rules, 63-character limits), so the formats are kept apart rather
 * than merged.
 */
public final class UniqueNames {

    private UniqueNames() {
    }

    /** Eight lowercase hexadecimal characters: the start of a random UUID. */
    public static final class Hex8 {

        private Hex8() {
        }

        public static String suffix() {
            return UUID.randomUUID().toString().substring(0, 8);
        }

        /** {@code prefix}, a hyphen and a {@link #suffix()}. */
        public static String unique(String prefix) {
            return prefix + "-" + suffix();
        }
    }

    /** {@link System#nanoTime()} written in base 36: lowercase letters and digits. */
    public static final class Base36Nanos {

        private Base36Nanos() {
        }

        public static String suffix() {
            return Long.toString(System.nanoTime(), 36);
        }

        /** {@code prefix}, a hyphen and a {@link #suffix()}. */
        public static String unique(String prefix) {
            return prefix + "-" + suffix();
        }
    }

    /** {@link System#nanoTime()} written in decimal. */
    public static final class DecimalNanos {

        private DecimalNanos() {
        }

        /** {@code prefix}, a hyphen and the current {@link System#nanoTime()}. */
        public static String unique(String prefix) {
            return prefix + "-" + System.nanoTime();
        }
    }
}
