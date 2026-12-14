package io.floci.aws.services.ecr;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Evaluates repository API requests against the target registry's policy and owner, including
 * absent repositories, so an identity grant alone cannot authorize cross-account access.
 */
@ApplicationScoped
public class EcrResourcePolicyProvider implements ResourcePolicyProvider {

    private final EcrService service;
    private final ObjectMapper objectMapper;

    @Inject
    public EcrResourcePolicyProvider(EcrService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        if (!AwsArnUtils.isArnFor(resourceArn, "ecr")) {
            return List.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        if (!arn.accountId().matches("\\d{12}") || arn.region().isBlank()
                || !arn.resource().startsWith(EcrResourceType.REPOSITORY.prefix())) {
            return List.of();
        }
        String name = arn.resource().substring(EcrResourceType.REPOSITORY.prefix().length());
        String policy = service.registryRepository(name, arn.accountId(), arn.region())
                .map(Repository::getRepositoryPolicyText)
                // A repository policy names no Resource: the repository it is attached to is implied.
                .map(document -> ResourcePolicyProvider.withResource(objectMapper, document, resourceArn))
                .orElse(null);
        return List.of(new ResourcePolicy(policy, arn.accountId()));
    }
}
