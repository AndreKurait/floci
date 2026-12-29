package io.floci.aws.services.bedrock;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

/**
 * Whether whoever makes or uses a guardrail may use the customer managed key it is encrypted with. The user guide
 * (https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-permissions-kms.html) lists the permissions those
 * who create and manage such a guardrail need on its key, and those who invoke it, so with IAM enforcement on each is
 * asked for them, by the generated table ({@link IamAuthorizedActions#forwarded}).
 */
@ApplicationScoped
public class GuardrailKeyAccess {

    /** AWS's recorded answer to a create whose use of the key the key policy refuses. */
    private static final String NOT_PERMITTED = "You don't have sufficient permissions for this KMS key.";
    private static final String ACCESS_DENIED = "AccessDeniedException";

    private static final Logger LOG = Logger.getLogger(GuardrailKeyAccess.class);

    private final EmulatorConfig config;
    private final CallerKeyRequests requests;
    private final RegionResolver regions;

    @Inject
    public GuardrailKeyAccess(EmulatorConfig config, CallerKeyRequests requests, RegionResolver regions) {
        this.config = config;
        this.requests = requests;
        this.regions = regions;
    }

    /**
     * Checks that {@code caller} may have the guardrail that {@code request} makes or changes encrypted with the key
     * it names, by its ID, its ARN or an alias, and that the key can encrypt one: the guide says to create a symmetric
     * encryption key.
     *
     * @param operation the request's operation, {@code CreateGuardrail} or {@code UpdateGuardrail}
     * @throws AwsException {@code AccessDeniedException} for a caller who may not, {@code ValidationException} for a
     *         key that cannot be used
     */
    public void requireNamed(String operation, Caller caller, JsonNode request, String region) {
        JsonNode key = request.path("kmsKeyId");
        // The service refuses a member of any other type.
        if (!key.isString() || key.asString().isBlank()) {
            return;
        }
        try {
            requests.requireKey("bedrock:" + operation, caller, key.asString(),
                    regions.buildArn("bedrock", region, BedrockResourceType.GUARDRAIL.prefix() + "*"));
        } catch (AwsException refusal) {
            throw ACCESS_DENIED.equals(refusal.getErrorCode()) ? notPermitted(operation, refusal)
                    : BedrockService.kmsKeyNotUsable();
        }
    }

    /**
     * Checks that {@code caller} may use the key {@code guardrail} is encrypted with for {@code operation}. No AWS
     * source gives the answer for a guardrail whose key is disabled or gone, so with IAM enforcement on it is refused
     * as one the caller may not use, and with it off nothing is checked.
     *
     * @throws AwsException {@code AccessDeniedException}
     */
    public void require(String operation, Caller caller, Guardrail guardrail) {
        if (guardrail.getKmsKeyArn() == null || !config.services().iam().enforcementEnabled()) {
            return;
        }
        try {
            requests.requireKey("bedrock:" + operation, caller, guardrail.getKmsKeyArn(),
                    guardrail.getGuardrailArn());
        } catch (AwsException refusal) {
            throw notPermitted(operation, refusal);
        }
    }

    private static AwsException notPermitted(String operation, AwsException refusal) {
        LOG.infov("Refusing {0} for the key of a guardrail: {1}", operation, refusal.getMessage());
        return new AwsException(ACCESS_DENIED, NOT_PERMITTED, 403);
    }
}
