package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * How a stack set operation went in one account and Region.
 *
 * @param organizationalUnitId the target of a stack set with service-managed permissions that covers the account
 * @param status               PENDING, RUNNING, SUCCEEDED, FAILED or CANCELLED
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StackSetOperationResult(String account, String region, String organizationalUnitId, String status,
                                      String statusReason) {

    public StackSetOperationResult with(String newStatus, String newReason) {
        return new StackSetOperationResult(account, region, organizationalUnitId, newStatus, newReason);
    }
}
