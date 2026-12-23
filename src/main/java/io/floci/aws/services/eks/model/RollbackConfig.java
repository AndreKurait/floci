package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** How long EKS waits for a version rollback before it cancels it: 120 to 10080 minutes, 720 when it isn't named. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RollbackConfig(Integer timeoutMinutes) {

    /** Whether the timeout is one EKS takes. */
    public boolean valid() {
        return timeoutMinutes == null || (timeoutMinutes >= 120 && timeoutMinutes <= 10080);
    }
}
