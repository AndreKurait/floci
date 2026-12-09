package io.floci.aws.services.iot;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum IotResourceType implements ArnResourcePrefix {
    THING_TYPE("thingtype/"),
    AUTHORIZER("authorizer/"),
    CERTIFICATE("cert/"),
    DOMAIN_CONFIGURATION("domainconfiguration/"),
    POLICY("policy/"),
    RULE("rule/"),
    THING("thing/"),
    THING_GROUP("thinggroup/"),
    JOB("job/"),
    JOB_TEMPLATE("jobtemplate/"),
    PACKAGE("package/"),
    CLIENT("client/"),
    TOPIC("topic/"),
    COMMAND("command/"),
    TOPIC_FILTER("topicfilter/");

    private final String prefix;

    IotResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
