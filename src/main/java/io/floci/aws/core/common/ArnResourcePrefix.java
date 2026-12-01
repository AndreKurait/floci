package io.floci.aws.core.common;

/** A service-owned ARN resource prefix. Partition, region and account remain with ARN builders. */
public interface ArnResourcePrefix {

    String prefix();

    default String resource(String identifier) {
        return prefix() + identifier;
    }
}
