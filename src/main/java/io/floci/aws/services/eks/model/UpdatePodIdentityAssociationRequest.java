package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdatePodIdentityAssociationRequest(
        String roleArn,
        String clientRequestToken,
        String targetRoleArn,
        Boolean disableSessionTags,
        String policy,
        WorkloadIdentityConfig workloadIdentityConfig
) {
    public UpdatePodIdentityAssociationRequest(String roleArn, String clientRequestToken, String targetRoleArn,
                                               Boolean disableSessionTags, String policy) {
        this(roleArn, clientRequestToken, targetRoleArn, disableSessionTags, policy, null);
    }
}
