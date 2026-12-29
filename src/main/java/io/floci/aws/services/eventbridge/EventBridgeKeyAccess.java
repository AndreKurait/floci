package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.secretsmanager.ManagedSecretCallerAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.function.BiFunction;

/**
 * Whether an event bus, an archive or a connection may be encrypted with the customer managed key a request gives it.
 *
 * <p>With IAM enforcement on, whoever makes the request needs the permissions on the key that AWS lists for the
 * operation ({@link IamAuthorizedActions#forwarded}). For an event bus and an archive EventBridge needs its own, as its
 * service principal ({@link IamAuthorizedActions#principalKey}): those the key policies in the
 * <a href="https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-encryption-event-bus-cmkey.html">guide</a> give
 * it. A connection's key is used by AWS Secrets Manager, on behalf of the caller alone, who needs Secrets Manager's own
 * permissions for the connection's secret, too.
 *
 * <p>The key itself is looked at whether enforcement is on or off, as far as an AWS source says what EventBridge
 * answers: one that is not symmetric is refused, and so is an alias an event bus is given that names no key. With
 * enforcement off every other key AWS KMS has no use of is taken as it is. What an operation asks for the key an event
 * bus already has is {@link EventBusKeyAuthorizer}'s.
 */
@ApplicationScoped
public class EventBridgeKeyAccess {

    private static final Logger LOG = Logger.getLogger(EventBridgeKeyAccess.class);
    private static final String EVENTS = "events";
    private static final String ACCESS_DENIED = "AccessDeniedException";
    private static final String NOT_FOUND = "NotFoundException";
    private static final List<String> WRITE_VALUE_ACTIONS =
            List.of("secretsmanager:GetSecretValue", "secretsmanager:PutSecretValue");
    private static final List<String> CREATE_SECRET_ACTIONS = List.of("secretsmanager:CreateSecret",
            "secretsmanager:GetSecretValue", "secretsmanager:PutSecretValue");

    private final CallerKeyRequests requests;
    private final ForwardedRequestAuthorizer forwarded;
    private final ManagedSecretCallerAccess secrets;

    @Inject
    public EventBridgeKeyAccess(CallerKeyRequests requests, ForwardedRequestAuthorizer forwarded,
                                ManagedSecretCallerAccess secrets) {
        this.requests = requests;
        this.forwarded = forwarded;
        this.secrets = secrets;
    }

    /** What an operation asks before it gives an event bus, an archive or a connection a key. */
    @FunctionalInterface
    public interface KeyUse {

        /** For what puts back the key it found, and has nobody to ask. */
        KeyUse UNASKED = (holderArn, key) -> { };

        /**
         * Refuses the use of {@code key}, by its ID, its ARN or an alias.
         *
         * @param holderArn what the encryption context names: the event bus, an archive's too, or a connection's secret
         * @throws AwsException {@code AccessDeniedException}, or {@code ValidationException}
         */
        void require(String holderArn, String key);

        /**
         * Refuses taking {@code key} off the event bus that has it.
         *
         * @throws AwsException {@code AccessDeniedException}, or {@code ValidationException}
         */
        default void requireTakenOff(String busArn, String key) { }

        /**
         * Refuses having the secret of a connection written: {@code secretArn} given a new value, or for null the one
         * {@code name} made, with {@code key}, which may be null.
         *
         * @throws AwsException {@code AccessDeniedException}
         */
        default void requireSecret(String name, String secretArn, String key, String region) { }

        /**
         * As {@link #require}, for a new value of the connection's secret {@code secretArn} under the {@code key} the
         * connection has, which the request doesn't name.
         */
        default void requireWrite(String secretArn, String key) { }

        /** As {@link #require}, where {@code key} may name none. */
        default void requireNamed(String holderArn, String key) {
            if (key != null && !key.isBlank()) {
                require(holderArn, key);
            }
        }
    }

    /**
     * The use {@code CreateEventBus} or {@code UpdateEventBus}, the {@code operation}, makes of a key for a bus.
     * Taking a bus's key off it is an update of "an event bus encrypted using a customer managed key" too, which the
     * guide has the same permissions for; with enforcement off nothing is asked, whatever became of the key.
     */
    public KeyUse ofEventBus(Caller caller, String operation) {
        return new KeyUse() {
            @Override
            public void require(String busArn, String key) {
                requireOwn(operation, busArn, requireCallers(operation, caller, busArn, key, true),
                        EventBridgeKeyAccess::busKeyDenied);
            }

            @Override
            public void requireTakenOff(String busArn, String key) {
                if (forwarded.enforces()) {
                    requireCallers(operation, caller, busArn, key, true);
                }
            }
        };
    }

    /**
     * The use {@code CreateArchive} or {@code UpdateArchive}, the {@code operation}, makes of a key for an archive of
     * an event bus, which is what the key is used for, as for the bus itself.
     */
    public KeyUse ofArchive(Caller caller, String operation) {
        return (busArn, key) -> requireOwn(operation, busArn, requireCallers(operation, caller, busArn, key, false),
                EventBridgeKeyAccess::archiveKeyDenied);
    }

    /**
     * The use {@code CreateConnection} or {@code UpdateConnection}, the {@code operation}, makes of a key and of the
     * connection's secret: "To successfully create or update a connection, you must use an account that has permission
     * to use Secrets Manager"
     * (<a href="https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-target-connection-auth.html">guide</a>).
     * The actions are those the handler of {@code AWS::Events::Connection} needs for the operation.
     */
    public KeyUse ofConnection(Caller caller, String operation) {
        return new KeyUse() {
            @Override
            public void require(String secretArn, String key) {
                requireCallers(operation, caller, secretArn, key, false);
            }

            /**
             * The permissions the guide's page on a connection's key asks for "on your behalf" to store what a
             * connection is given: those of CreateConnection.
             */
            @Override
            public void requireWrite(String secretArn, String key) {
                if (forwarded.enforces()) {
                    requireCallers("CreateConnection", caller, secretArn, key, false);
                }
            }

            @Override
            public void requireSecret(String name, String secretArn, String key, String region) {
                try {
                    if (secretArn == null) {
                        secrets.requireMayCreate(caller, EVENTS, CREATE_SECRET_ACTIONS, name, List.of(), key, region);
                        return;
                    }
                    secrets.requireMay(caller, EVENTS, "secretsmanager:UpdateSecret", secretArn, key);
                    WRITE_VALUE_ACTIONS.forEach(action -> secrets.requireMay(caller, EVENTS, action, secretArn));
                } catch (AwsException refusal) {
                    throw "AccessDenied".equals(refusal.getErrorCode())
                            ? new AwsException(ACCESS_DENIED, refusal.getMessage(), 400) : refusal;
                }
            }
        };
    }

    /**
     * Requires that {@code caller} may have {@code key} used, and that it can be.
     *
     * @param knownAlias whether an alias has to name a key with enforcement off too
     * @return the ARN of the key, or {@code key} where there is none and none is asked for
     */
    private String requireCallers(String operation, Caller caller, String holderArn, String key, boolean knownAlias) {
        try {
            return requests.requireKey("events:" + operation, caller, key, holderArn);
        } catch (AwsException refusal) {
            if (NOT_FOUND.equals(refusal.getErrorCode()) && !forwarded.enforces()
                    && !(knownAlias && isAlias(key))) {
                LOG.debugv("The key {0} given to {1} is not there: {2}", key, holderArn, refusal.getMessage());
                return key;
            }
            throw switch (refusal.getErrorCode()) {
                case ACCESS_DENIED -> new AwsException(ACCESS_DENIED, refusal.getMessage(), 400);
                case NOT_FOUND -> EventBridgeErrors.invalidKey(refusal.getMessage());
                case "InvalidKeyUsageException" -> EventBridgeErrors.unusableKey(arnOf(key, holderArn),
                        "Specified KMS Key is not symmetric.");
                default -> EventBridgeErrors.unusableKey(arnOf(key, holderArn), refusal.getMessage());
            };
        }
    }

    /**
     * Requires that the policy of {@code key} lets EventBridge itself make its requests, in their order, for the event
     * bus and its account: a condition on their source holds the key to "the specified bus or account", as the guide's
     * page on key policies has it.
     */
    private void requireOwn(String operation, String busArn, String key,
                            BiFunction<String, String, AwsException> denied) {
        Caller own = Caller.service(EVENTS, busArn, AwsArnUtils.parse(busArn).accountId());
        for (Forwarded use : IamAuthorizedActions.principalKey(EVENTS, operation)) {
            if (!(forwarded.decide(own, List.of(use), key, busArn) instanceof Decision.Allowed)) {
                throw denied.apply(use.action(), key);
            }
        }
    }

    private static AwsException busKeyDenied(String action, String key) {
        return new AwsException(ACCESS_DENIED, "Access to call " + action + " is denied. Reason: "
                + ServicePrincipals.of(EVENTS) + " is not authorized to perform: " + action + " on " + key
                + " because the resource does not exist in this Region, no resource-based policies allow access, or a "
                + "resource-based policy explicitly denies access", 400);
    }

    private static AwsException archiveKeyDenied(String action, String key) {
        String request = action.substring(action.indexOf(':') + 1);
        return new AwsException("ValidationException", "KMS returned an access denied exception when calling the "
                + request + " API for the key with ARN " + key + ". Please ensure that "
                + ServicePrincipals.of(EVENTS) + " has permissions to access " + request + ".", 400);
    }

    private static boolean isAlias(String key) {
        return (AwsArnUtils.isArnFor(key, "kms") ? AwsArnUtils.parse(key).resource() : key)
                .startsWith(KmsResourceType.ALIAS.prefix());
    }

    /**
     * The ARN of a key given by its ID or of an alias given by its name, in the account and Region of what it is given
     * to: what EventBridge names in a refusal and reports of an event bus. An ARN stays as it is.
     */
    static String arnOf(String key, String holderArn) {
        if (AwsArnUtils.isArn(key)) {
            return key;
        }
        AwsArnUtils.Arn holder = AwsArnUtils.parse(holderArn);
        return AwsArnUtils.Arn.of("kms", holder.region(), holder.accountId(),
                isAlias(key) ? key : KmsResourceType.KEY.resource(key)).toString();
    }
}
