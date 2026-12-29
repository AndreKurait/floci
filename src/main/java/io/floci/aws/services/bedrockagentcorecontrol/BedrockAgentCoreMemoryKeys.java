package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * The customer managed AWS KMS key a memory is encrypted with. Whoever creates the memory needs the permissions the
 * <a href="https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/storage-encryption.html">developer guide</a>
 * gives, which come from the generated table ({@link IamAuthorizedActions#forwarded}), and AWS KMS has to take the
 * requests for the key as it is.
 */
@ApplicationScoped
public class BedrockAgentCoreMemoryKeys {

    private static final Logger LOG = Logger.getLogger(BedrockAgentCoreMemoryKeys.class);
    private static final String CREATE = "bedrock-agentcore:CreateMemory";

    private final CallerKeyRequests requests;

    @Inject
    public BedrockAgentCoreMemoryKeys(CallerKeyRequests requests) {
        this.requests = requests;
    }

    /**
     * Has {@code caller} use {@code key} for the new memory {@code memoryArn}.
     *
     * @throws AwsException {@code ValidationException} naming the first permission AWS KMS refuses. AWS names the
     *         grant for a disabled and for an asymmetric key, which it can't create one on either, so the answer
     *         doesn't tell a key's state from a missing permission
     */
    void use(Caller caller, String key, String memoryArn) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(CREATE);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + CREATE + " no request to AWS KMS");
        }
        for (Forwarded use : uses) {
            try {
                requests.requireDataKey(List.of(use), caller, key, memoryArn);
            } catch (AwsException refusal) {
                LOG.infov("AWS KMS refuses {0} for a new memory: {1}", use.action(), refusal.getMessage());
                throw new AwsException("ValidationException", "Validation failed during CreateMemory: Provided "
                        + "encryption key " + key + " is missing required " + use.action() + " permission.", 400);
            }
        }
    }
}
