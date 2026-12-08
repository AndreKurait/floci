package io.floci.aws.core.common;

/** A service-owned ARN resource prefix. Partition, region and account remain with ARN builders. */
public interface ArnResourcePrefix {

    String prefix();

    /** Resource kind without its trailing separator, for legacy and malformed-selector recognition. */
    default String stem() {
        String value = prefix();
        return value.endsWith("/") || value.endsWith(":") ? value.substring(0, value.length() - 1) : value;
    }

    default String resource(String identifier) {
        return prefix() + identifier;
    }
}
