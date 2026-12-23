package io.floci.aws.services.ses;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum SesResourceType implements ArnResourcePrefix {
    RECEIPT_RULE_SET("receipt-rule-set/"),
    RECEIPT_RULE(":receipt-rule/"),
    TENANT("tenant/"),
    CONFIGURATION_SET("configuration-set/"),
    IDENTITY("identity/"),
    TEMPLATE("template/"),
    REPUTATION_POLICY("reputation-policy/"),
    CONTACT_LIST("contact-list/"),
    CUSTOM_VERIFICATION_EMAIL_TEMPLATE("custom-verification-email-template/"),
    DEDICATED_IP_POOL("dedicated-ip-pool/");

    private final String prefix;

    SesResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
