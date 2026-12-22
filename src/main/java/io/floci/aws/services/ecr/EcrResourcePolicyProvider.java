package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.services.iam.RequestBodyReader;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Supplies the policies ECR holds on a repository to IAM policy evaluation, owned by the account its ARN names: the
 * repository's own policy and its registry's, which grants replication into the registry and pull through cache on the
 * repositories its statements name. A call on another account's repository is judged by them beside the caller's own
 * policies, as AWS judges it, and refused when that repository holds neither.
 */
@ApplicationScoped
public class EcrResourcePolicyProvider implements ResourcePolicyProvider {

    private static final String DESCRIBE_REPOSITORIES_TARGET =
            "AmazonEC2ContainerRegistry_V20150921.DescribeRepositories";

    private final EcrService ecr;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;

    public EcrResourcePolicyProvider(EcrService ecr) {
        this(ecr, JacksonConfig.jsonMapper());
    }

    public EcrResourcePolicyProvider(EcrService ecr, ObjectMapper objectMapper) {
        this(ecr, objectMapper, null);
    }

    @Inject
    public EcrResourcePolicyProvider(EcrService ecr, ObjectMapper objectMapper, RegionResolver regionResolver) {
        this.ecr = ecr;
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String action, String resourceArn) {
        if (!"ecr:DescribeRepositories".equals(action) || !"*".equals(resourceArn)) {
            return getResourcePolicies(credentialScope, resourceArn);
        }
        ContainerRequestContext request = ResteasyRequests.current();
        if (regionResolver == null || request == null
                || !DESCRIBE_REPOSITORIES_TARGET.equals(request.getHeaderString("X-Amz-Target"))) {
            return List.of();
        }
        String selected = JsonNodes.asText(
                RequestBodyReader.objectDocument(request, objectMapper).path("registryId"), null);
        String owner = ecr.registryIdFor(selected);
        if (!AccountResolver.isAccountId(owner)) {
            if (selected != null && !selected.isBlank()) {
                throw new AwsException("InvalidParameterException", "registryId must be a 12 digit account ID", 400);
            }
            return List.of();
        }
        return List.of(new ResourcePolicy(
                ecr.storedRegistryPolicy(owner, regionResolver.getRegion()).orElse(null), owner));
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "ecr");
        if (parsed.isEmpty()
                || !parsed.get().resource().startsWith(EcrResourceType.REPOSITORY.prefix())) {
            return List.of();
        }
        List<ResourcePolicy> policies = new ArrayList<>(
                ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        ecr.storedRepositoryPolicy(resourceArn).orElse(null)));
        ecr.storedRegistryPolicy(parsed.get().accountId(), parsed.get().region())
                .filter(policy -> !policy.isBlank())
                .ifPresent(policy -> policies.add(new ResourcePolicy(policy, parsed.get().accountId())));
        if (policies.isEmpty()) {
            policies.add(new ResourcePolicy(null, parsed.get().accountId()));
        }
        return policies;
    }
}
