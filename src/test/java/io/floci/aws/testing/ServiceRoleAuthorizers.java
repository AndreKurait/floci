package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.inject.Instance;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A real {@link ServiceRoleAuthorizer} outside the container, for the tests of what it decides for a service. */
public final class ServiceRoleAuthorizers {

    private ServiceRoleAuthorizers() {
    }

    /** An authorizer over the roles {@code iam} holds and the policies {@code policies} give, no resource with keys. */
    public static ServiceRoleAuthorizer over(EmulatorConfig config, IamService iam,
                                             ResourcePolicyProvider... policies) {
        return over(config, iam, NoResourceKeys.resolver(), policies);
    }

    /** As above, with the condition keys {@code resourceKeys} gives the resources. */
    @SuppressWarnings("unchecked")
    public static ServiceRoleAuthorizer over(EmulatorConfig config, IamService iam,
                                             IamConditionContextResolver resourceKeys,
                                             ResourcePolicyProvider... policies) {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(policies).iterator());
        return new ServiceRoleAuthorizer(config, iam,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator),
                new RoleResourceAccessAuthorizer(iam, evaluator, providers, new ResourceArnBuilder(), resourceKeys,
                        new PassedRoleLookups(iam, List.of())));
    }

    /**
     * Every bucket as one of the account {@code owner} in {@code region}, null for one not known, with the policy
     * {@code policy}, null for none.
     */
    public static ResourcePolicyProvider buckets(String owner, String region, String policy) {
        return new ResourcePolicyProvider() {
            @Override
            public List<ResourcePolicy> getResourcePolicies(String scope, String resourceArn) {
                return "s3".equals(scope) ? List.of(new ResourcePolicy(policy, owner)) : List.of();
            }

            @Override
            public String resourceRegion(String scope, String resourceArn) {
                return "s3".equals(scope) ? region : null;
            }
        };
    }
}
