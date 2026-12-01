package io.floci.aws.services.glue;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum GlueResourceType implements ArnResourcePrefix {
    CATALOG("catalog/"),
    CONNECTION("connection/"),
    CRAWLER("crawler/"),
    CUSTOM_ENTITY_TYPE("customEntityType/"),
    DATA_QUALITY_RULESET("dataQualityRuleset/"),
    DATABASE("database/"),
    JOB("job/"),
    REGISTRY("registry/"),
    SCHEMA("schema/"),
    TABLE("table/"),
    TRIGGER("trigger/"),
    USER_DEFINED_FUNCTION("userDefinedFunction/"),
    WORKFLOW("workflow/");

    private final String prefix;

    GlueResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
