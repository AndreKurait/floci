package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum GuardDutyResourceType implements ArnResourcePrefix {
    MALWARE_PROTECTION_PLAN("malware-protection-plan/"),
    DETECTOR("detector/");

    private final String prefix;

    GuardDutyResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
