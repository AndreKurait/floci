package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * The customer managed AWS KMS key a gateway is encrypted with. The
 * <a href="https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/gateway-encryption.html">developer guide</a>
 * has the key's policy allow the requests to "the gateway service role", so with IAM enforcement on that role is asked
 * for them, and not whoever creates or updates the gateway. Which they are, and what they send, come from the
 * generated table ({@link IamAuthorizedActions#roleKey}). The codes and texts of the refusals are those AWS's
 * evaluation suite records for {@code CreateGateway}.
 */
@ApplicationScoped
public class BedrockAgentCoreGatewayKeys {

    private static final String AGENTCORE = "bedrock-agentcore";
    private static final String GATEWAY = AGENTCORE + ":" + BedrockAgentCoreResourceType.GATEWAY.stem();

    private final CallerKeyRequests requests;
    private final ServiceRoleAuthorizer serviceRoles;

    @Inject
    public BedrockAgentCoreGatewayKeys(CallerKeyRequests requests, ServiceRoleAuthorizer serviceRoles) {
        this.requests = requests;
        this.serviceRoles = serviceRoles;
    }

    /**
     * Has the gateway {@code gatewayArn} use {@code key} as its service role.
     *
     * @throws AwsException {@code ValidationException} where AgentCore may not assume the role or the role may not use
     *         the key, and {@code AccessDeniedException} with AWS KMS's reason for a key that can't encrypt
     */
    void use(String roleArn, String key, String gatewayArn) {
        if (serviceRoles.refusal(roleArn, AwsArnUtils.parse(gatewayArn).accountId(), ServicePrincipals.of(AGENTCORE),
                gatewayArn, List.of()).isPresent()) {
            throw new AwsException("ValidationException",
                    "Gateway service is not authorized to perform AssumeRole on Gateway role", 400);
        }
        try {
            requests.requireDataKey(IamAuthorizedActions.roleKey(GATEWAY), Caller.role(roleArn), key, gatewayArn);
        } catch (AwsException refusal) {
            throw "AccessDeniedException".equals(refusal.getErrorCode())
                    ? new AwsException("ValidationException", "Failed to encrypt data with the Gateway encryption key, "
                            + refusal.getMessage(), 400)
                    : new AwsException("AccessDeniedException", refusal.getMessage(), 403);
        }
    }
}
