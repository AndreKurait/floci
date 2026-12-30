package io.floci.aws.services.s3.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * One rule of a website configuration's {@code RoutingRules}. A member the request left out is null.
 *
 * @param condition what a request has to meet, null for a rule that applies to every request
 * @param redirect  where the request is redirected to
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WebsiteRoutingRule(Condition condition, Redirect redirect) {

    /** Both members have to be met where both are given. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Condition(String keyPrefixEquals, Integer httpErrorCodeReturnedEquals) {}

    /** A member that is null leaves that part of the request's own URL as it is, and the status 301. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Redirect(String protocol, String hostName, String replaceKeyPrefixWith, String replaceKeyWith,
                           Integer httpRedirectCode) {}
}
