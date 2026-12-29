package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.verifiedpermissions.model.PolicyStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The customer managed AWS KMS key a policy store and what is inside it are encrypted with
 * (<a href="https://docs.aws.amazon.com/verifiedpermissions/latest/userguide/security-data-protection-cmk.html">user
 * guide</a>). "In addition, to create an encrypted policy store with a customer managed key, or to make API calls to a
 * policy store encrypted by a customer managed key, the IAM user or role which makes the call must also have access to
 * the key." Which permissions that is, and the encryption context they are used with, comes from the generated table
 * ({@link IamAuthorizedActions#forwarded(String, java.util.Set)}). Verified Permissions needs the creator's itself, by
 * the key's policy, which it checks when the store is created alone.
 */
@ApplicationScoped
public class VerifiedPermissionsKeys {

    private static final Logger LOG = Logger.getLogger(VerifiedPermissionsKeys.class);
    private static final String VERIFIED_PERMISSIONS = "verifiedpermissions";
    private static final String CREATE = "CreatePolicyStore";
    /** The pair of the encryption context that Verified Permissions adds itself. */
    private static final String STORE_PAIR = "aws:verifiedpermissions:policy-store-arn";

    private final CallerKeyRequests requests;
    private final ForwardedRequestAuthorizer forwarded;

    @Inject
    public VerifiedPermissionsKeys(CallerKeyRequests requests, ForwardedRequestAuthorizer forwarded) {
        this.requests = requests;
        this.forwarded = forwarded;
    }

    /**
     * Has {@code caller} encrypt the new policy store {@code storeArn} in {@code region} with {@code key}, and requires
     * that Verified Permissions can use the key for it as well.
     *
     * @param context the pairs the request adds to the encryption context
     * @return the ARN of the key itself
     * @throws AwsException {@code ValidationException} for a context that names the pair Verified Permissions adds and
     *         for a key AWS KMS cannot encrypt with, {@code AccessDeniedException} for a missing permission or key
     */
    String use(Caller caller, String key, String storeArn, String region, Map<String, String> context) {
        if (!added(context).equals(context)) {
            throw VerifiedPermissionsService.validation("encryptionContext must not contain " + STORE_PAIR + ".");
        }
        List<Forwarded> uses = uses(CREATE, context);
        String keyArn = require(CREATE, uses, caller, key, storeArn, region, context);
        Caller service = Caller.service(VERIFIED_PERMISSIONS, storeArn, AwsArnUtils.parse(storeArn).accountId());
        if (forwarded.decide(service, uses, keyArn, storeArn, region, context) instanceof Decision.Refused refused) {
            throw denied(CREATE, storeArn, refused.message());
        }
        return keyArn;
    }

    /** Whether {@code operation} is one on a policy store, or on what is inside it, that takes access to its key. */
    static boolean taking(String operation) {
        return !CREATE.equals(operation)
                && !IamAuthorizedActions.forwarded(VERIFIED_PERMISSIONS + ":" + operation).isEmpty();
    }

    /**
     * Has {@code caller} use the customer managed key of {@code store} for {@code operation}; nothing for a store
     * without one.
     *
     * @throws AwsException {@code AccessDeniedException} where the caller may not use the key or it is gone, and
     *         {@code ValidationException} where it is not enabled
     */
    void require(String operation, Caller caller, PolicyStore store, String region) {
        if (store.encryptionKeyArn() != null) {
            // An earlier version kept a pair of that name where a request gave one.
            Map<String, String> context = added(store.encryptionContext());
            require(operation, uses(operation, context), caller, store.encryptionKeyArn(), store.arn(), region,
                    context);
        }
    }

    /** The pairs of {@code context} a request may add. A condition key is read without regard to case. */
    private static Map<String, String> added(Map<String, String> context) {
        Map<String, String> added = new LinkedHashMap<>(context);
        added.keySet().removeIf(STORE_PAIR::equalsIgnoreCase);
        return added;
    }

    private String require(String operation, List<Forwarded> uses, Caller caller, String key, String storeArn,
                           String region, Map<String, String> context) {
        try {
            return requests.requireDataKey(uses, caller, key, storeArn, region, context);
        } catch (AwsException refusal) {
            throw switch (refusal.getErrorCode()) {
                case "AccessDeniedException", "NotFoundException" -> denied(operation, storeArn, refusal.getMessage());
                default -> {
                    LOG.infov("{0} on {1} is refused: {2}", operation, storeArn, refusal.getMessage());
                    yield VerifiedPermissionsService.validation(
                            "Configured AWS KMS key does not have a valid configuration");
                }
            };
        }
    }

    /** AWS's answer to a permission that is missing and to a key that is gone, which doesn't say whose or which. */
    private static AwsException denied(String operation, String storeArn, String reason) {
        LOG.infov("{0} on {1} is refused: {2}", operation, storeArn, reason);
        return new AwsException("AccessDeniedException", "Service or caller is not authorized to use the provided AWS "
                + "KMS key, because the resource does not exist in this Region, no resource-based policies allow "
                + "access, or a resource-based policy explicitly denies access", 400);
    }

    private static List<Forwarded> uses(String operation, Map<String, String> context) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(VERIFIED_PERMISSIONS + ":" + operation,
                context.keySet());
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + operation + " no request to AWS KMS");
        }
        return uses;
    }
}
