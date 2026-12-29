package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * Checks the AWS KMS permission a caller of a rule operation needs for an event bus encrypted with a customer managed
 * key, as the Amazon EventBridge User Guide gives it ("Encrypting event buses with AWS KMS keys"): "to perform certain
 * event bus actions on an event bus encrypted using a customer managed key, you must have kms:Decrypt permission for
 * the specified customer managed key", for DescribeRule, DisableRule, EnableRule, ListRules, ListTargetsByRule,
 * PutRule, ListRuleNamesByTarget and PutTargets. Which operations those are, what the request carries (the encryption
 * context holding the bus's ARN) and the service it is made through come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); {@link ForwardedRequestAuthorizer} decides them for the caller, by the
 * caller's policies and the key's own, as KMS does.
 *
 * <p>The guide leaves open, and nothing here decides: what PutEvents needs of its caller, the key's state, and the
 * error a refusal is answered with. A refusal is {@code AccessDeniedException}, as the other refusals of an IAM check
 * on a JSON 1.1 service are. The key an event bus is given is {@link EventBridgeKeyAccess}'s, with the requests
 * EventBridge makes as its own principal.
 */
@ApplicationScoped
public class EventBusKeyAuthorizer {

    private static final String ACCESS_DENIED = "AccessDeniedException";

    private final ForwardedRequestAuthorizer forwarded;
    private final EventBridgeService eventBridgeService;

    @Inject
    public EventBusKeyAuthorizer(ForwardedRequestAuthorizer forwarded, EventBridgeService eventBridgeService) {
        this.forwarded = forwarded;
        this.eventBridgeService = eventBridgeService;
    }

    /**
     * Checks {@code caller} for {@code operation} on the event bus {@code busName} names (a name or an ARN, the default
     * bus when blank) in a request made in {@code region}. The key is the bus's, so one the bus gives by a name is read
     * in the bus's account, and for another account's bus both its key's policy and the caller's own decide. A bus that
     * does not exist, or has no customer managed key, is not decided.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller's policies or the key's refuse it, or when IAM
     *         enforcement is on and KMS holds no such key
     */
    public void require(Caller caller, String operation, String busName, String region) {
        eventBridgeService.findEncryptedBus(busName, region)
                .flatMap(bus -> refusal(caller, operation, bus))
                .ifPresent(refusal -> {
                    throw refusal;
                });
    }

    /**
     * The refusal of {@code operation} on {@code busArn}, another account's event bus, for an operation no policy of
     * that bus can allow: the Service Authorization Reference gives ListRules and ListRuleNamesByTarget no resource
     * type, so AWS decides them in the caller's own account alone.
     */
    AwsException notAcrossAccounts(Caller caller, String operation, String busArn) {
        String action = "events:" + operation;
        return new AwsException(ACCESS_DENIED, AccessDeniedMessages.notAuthorized(forwarded.callerArn(caller), action,
                busArn, PolicyType.RESOURCE_BASED_POLICY.noAllow(action)), 400);
    }

    private Optional<AwsException> refusal(Caller caller, String operation, EventBus bus) {
        return switch (forwarded.decide(caller, uses(operation), bus.getKmsKeyIdentifier(), bus.getArn())) {
            case Decision.Allowed allowed -> Optional.empty();
            case Decision.Refused refused -> Optional.of(new AwsException(ACCESS_DENIED, refused.message(), 400));
            case Decision.NoSuchKey missing -> Optional.of(new AwsException(ACCESS_DENIED,
                    "Key '" + missing.name() + "' does not exist", 400));
        };
    }

    /** What the operation asks of KMS; a table giving it nothing would leave it unchecked. */
    private static List<IamAuthorizedActions.Forwarded> uses(String operation) {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("events:" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives no key action for " + operation);
        }
        return uses;
    }
}
