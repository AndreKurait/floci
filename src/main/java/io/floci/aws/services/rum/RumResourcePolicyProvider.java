package io.floci.aws.services.rum;

import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the policy CloudWatch RUM holds on an app monitor to IAM policy evaluation, for {@code PutRumEvents} alone:
 * "Resource-based policies on app monitors support the rum:PutRumEvents action", in the CloudWatch user guide's page
 * on them.
 */
@ApplicationScoped
public class RumResourcePolicyProvider implements ResourcePolicyProvider {

    private static final String SERVICE = "rum";

    private final RumDataService data;
    private final ObjectMapper objectMapper;

    @Inject
    public RumResourcePolicyProvider(RumDataService data, ObjectMapper objectMapper) {
        this.data = data;
        this.objectMapper = objectMapper;
    }

    /** No action, so none an app monitor's policy decides. */
    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return List.of();
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String action, String resourceArn) {
        if (!IamAuthorizedActions.actionFor(SERVICE, "PutRumEvents").equals(action)
                || ResourcePolicyProvider.regionalArn(resourceArn, SERVICE).isEmpty()) {
            return List.of();
        }
        return ResourcePolicyProvider.attached(objectMapper, resourceArn,
                data.storedResourcePolicy(resourceArn).orElse(null));
    }
}
