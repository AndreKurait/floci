package io.floci.aws.core.common;

/** A service-owned ARN resource prefix. Partition, region and account remain with ARN builders. */
public interface ArnResourcePrefix {

    String prefix();

    /** Resource kind without its trailing separator, for legacy and malformed-selector recognition. */
    default String stem() {
        String value = prefix();
        return value.endsWith("/") || value.endsWith(":") ? value.substring(0, value.length() - 1) : value;
    }

    /**
     * Resource kind alone, without a leading or a trailing separator: the word a pattern alternation or a path segment
     * names. For a prefix such as {@code /jobruns/} this is {@code jobruns}, which {@link #stem()} keeps the leading
     * slash of.
     */
    default String segment() {
        String value = stem();
        return value.startsWith("/") ? value.substring(1) : value;
    }

    default String resource(String identifier) {
        return prefix() + identifier;
    }

    /** Finds an exact resource kind within its owning category, or null for an unknown kind. */
    static <E extends Enum<E> & ArnResourcePrefix> E forStem(E[] types, String stem) {
        for (E type : types) {
            if (type.stem().equals(stem)) {
                return type;
            }
        }
        return null;
    }
}
