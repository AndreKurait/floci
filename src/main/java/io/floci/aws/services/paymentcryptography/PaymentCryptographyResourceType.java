package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes owned by this service. */
public enum PaymentCryptographyResourceType implements ArnResourcePrefix {
    ALIAS("alias/"),
    KEY("key/");

    private final String prefix;

    PaymentCryptographyResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
