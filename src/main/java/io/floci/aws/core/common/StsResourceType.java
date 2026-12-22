package io.floci.aws.core.common;

/** STS ARN resource prefixes shared by service consumers. */
public enum StsResourceType implements ArnResourcePrefix {
    ASSUMED_ROLE("assumed-role/"),
    FEDERATED_USER("federated-user/");

    private final String prefix;

    StsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
