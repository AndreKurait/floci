package io.floci.aws.services.floci.duck;

import io.floci.aws.core.common.AwsException;

import java.util.regex.Pattern;

/**
 * The locations Floci names in SQL it sends floci-duck, as reads of a table or an object, and the one way each is
 * written into that SQL.
 *
 * <p>floci-duck runs a request's setup SQL in a trusted phase, before it locks the request down, and DuckDB binds a
 * view's read when it creates it, so a location in that SQL is read from floci-duck's network position with no
 * egress check. httpfs also reads S3 settings from an {@code s3://} path's query string. AWS reads table data from
 * Amazon S3 alone. So a location that reaches floci-duck has to be an {@code s3://}, {@code s3a://} or {@code s3n://}
 * URI naming a bucket, with no query string, fragment or control character.
 *
 * <p>The bucket is held to the characters S3 has ever allowed in a name (letters, digits, dots, hyphens and
 * underscores, at most 255, beginning with a letter or digit) rather than to its DNS rules, which Floci does not
 * enforce when a bucket is created. A quote is allowed, as S3 allows it in a key: every location is written as a
 * DuckDB string literal by {@link #literal} or {@link #exactLiteral}, through {@link FlociDuckClient#literal}, so it
 * is read as data and cannot end the literal.
 */
public final class DuckLocations {

    /**
     * The schemes DuckDB reads as S3 ({@link FlociDuckClient#READ_PREFIXES}), a bucket of the characters S3 has
     * allowed in a name, and a key with none of the refused characters.
     */
    private static final Pattern LOCATION = Pattern.compile(
            "(?:s3|s3a|s3n)://[A-Za-z0-9][A-Za-z0-9._-]{0,254}(?:/[^?#\\p{Cc}\\u2028\\u2029]*)?");

    private DuckLocations() {
    }

    /** Whether floci-duck may be given {@code location} to read. */
    public static boolean readable(String location) {
        return location != null && LOCATION.matcher(location).matches();
    }

    /**
     * {@code location}, which {@code what} names, when floci-duck may read it; refused otherwise, with a message that
     * does not repeat the location.
     */
    public static String require(String location, String what) {
        if (!readable(location)) {
            throw new AwsException("InvalidRequestException", what + " is not a location Floci reads: it must be an "
                    + "s3://, s3a:// or s3n:// URI naming a bucket, with no query string, fragment or control "
                    + "character.", 400);
        }
        return location;
    }

    /**
     * {@code location} followed by {@code suffix} (a glob such as {@code /**}, or nothing) as a DuckDB string literal,
     * once {@link #require} accepts the location.
     */
    public static String literal(String location, String suffix, String what) {
        return FlociDuckClient.literal(require(location, what) + suffix);
    }

    /**
     * {@code location} as a DuckDB string literal that names that one object, once {@link #require} accepts it: its
     * glob characters are bracketed, so DuckDB matches them as themselves.
     */
    public static String exactLiteral(String location, String what) {
        return FlociDuckClient.literal(require(location, what).replace("[", "[[]").replace("*", "[*]"));
    }
}
