package io.floci.aws.services.elasticbeanstalk.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** When Elastic Beanstalk deletes an application's old versions, and the role it deletes them with. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BeanstalkResourceLifecycle(String serviceRole, Rule maxCount, Rule maxAge) {

    /** The rule that keeps {@code limit} versions, or versions for {@code limit} days. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Rule(Boolean enabled, Integer limit, Boolean deleteSourceFromS3) {
    }

    /** This configuration with what {@code changed} gives in its place. */
    public BeanstalkResourceLifecycle with(BeanstalkResourceLifecycle changed) {
        return new BeanstalkResourceLifecycle(changed.serviceRole == null ? serviceRole : changed.serviceRole,
                changed.maxCount == null ? maxCount : changed.maxCount,
                changed.maxAge == null ? maxAge : changed.maxAge);
    }
}
