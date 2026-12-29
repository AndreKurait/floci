package io.floci.aws.services.sagemaker;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy of a SageMaker model package group to IAM policy evaluation, with the account that owns
 * the group, also of one that has no policy, so that another account's request on it is decided across accounts.
 */
@ApplicationScoped
public class SageMakerResourcePolicyProvider implements ResourcePolicyProvider {

    private final SageMakerModelPackageGroupService groups;
    private final ObjectMapper mapper;

    @Inject
    public SageMakerResourcePolicyProvider(SageMakerModelPackageGroupService groups, ObjectMapper mapper) {
        this.groups = groups;
        this.mapper = mapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return groups.ofArn(resourceArn)
                .map(group -> ResourcePolicyProvider.attached(mapper, resourceArn, groups.policyOf(group)))
                .orElse(List.of());
    }
}
