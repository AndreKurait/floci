package io.floci.aws.services.elasticbeanstalk.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** An application's {@code ResourceLifecycleConfig}: the rules its old versions are deleted by, and the role used. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ResourceLifecycle(String serviceRole, Rule maxCount, Rule maxAge) {

    /** {@code limit} is the {@code MaxCount} or the {@code MaxAgeInDays}; null when the request gave none. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Rule(Boolean enabled, Integer limit, Boolean deleteSourceFromS3) {

        /** What a stored rule leaves out is off. */
        public Rule {
            enabled = Boolean.TRUE.equals(enabled);
            deleteSourceFromS3 = Boolean.TRUE.equals(deleteSourceFromS3);
        }

        /** A limit below 1, which earlier versions of Floci stored, would keep no version, so it deletes none. */
        public boolean applies() {
            return enabled && limit != null && limit >= 1;
        }
    }

    /** These settings with {@code changes} over them, each part {@code changes} leaves out kept. */
    public ResourceLifecycle with(ResourceLifecycle changes) {
        return new ResourceLifecycle(changes.serviceRole == null ? serviceRole : changes.serviceRole,
                changes.maxCount == null ? maxCount : changes.maxCount,
                changes.maxAge == null ? maxAge : changes.maxAge);
    }
}
