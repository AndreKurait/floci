package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/**
 * Supplies the resource policy set on a Kinesis stream or registered consumer with {@code PutResourcePolicy} to IAM
 * policy evaluation, owned by the account its ARN names. In that account an explicit Deny in the policy refuses the
 * request and an Allow naming the caller is enough. For a caller of another account the policy and the caller's own
 * identity-based policies must both allow, as the Amazon Kinesis Data Streams Developer Guide gives it: "When the
 * principal and the resource are in separate AWS accounts, you must also use an identity-based policy to grant the
 * principal access to the resource."
 */
@ApplicationScoped
public class KinesisResourcePolicyProvider implements ResourcePolicyProvider {

    private final KinesisService kinesis;
    private final ObjectMapper objectMapper;

    @Inject
    public KinesisResourcePolicyProvider(KinesisService kinesis, ObjectMapper objectMapper) {
        this.kinesis = kinesis;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> arn = ResourcePolicyProvider.regionalArn(resourceArn, "kinesis");
        if (arn.isEmpty()) {
            return List.of();
        }
        return ResourcePolicyProvider.attached(objectMapper, resourceArn,
                kinesis.storedResourcePolicy(resourceArn, arn.get().region()).orElse(null));
    }
}
