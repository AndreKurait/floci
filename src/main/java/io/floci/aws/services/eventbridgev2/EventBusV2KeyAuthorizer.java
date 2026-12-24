package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.IamAuthorizedActions.ForwardedContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Checks the AWS KMS permissions of the caller of CreateEventBus for a Custom Event Bus whose encryption names a
 * customer managed key, as the Amazon EventBridge Custom Event Bus User Guide gives them ("Encryption at Rest for
 * Amazon EventBridge Custom Event Bus", "Configuring permissions to use a Customer Managed KMS Key"). EventBridge
 * validates the key with kms:DescribeKey, and runs kms:GenerateDataKeyWithoutPlaintext, kms:ReEncryptFrom,
 * kms:ReEncryptTo and kms:Decrypt for the bus's branch key, all with the caller's credentials. The bus's ARN is the
 * encryption context of the last four. {@link ForwardedRequestAuthorizer} decides them, by the caller's policies and
 * the key's policy, as KMS does.
 */
@ApplicationScoped
public class EventBusV2KeyAuthorizer {

    private static final String EVENTS_PRINCIPAL = ServicePrincipals.of("events");
    private static final String ENCRYPTION_CONTEXT = "aws:events:event-busv2:arn";
    private static final String ACCESS_DENIED = "AccessDeniedException";
    private static final Forwarded DESCRIBE_KEY = new Forwarded("kms:DescribeKey", "key", "kms:ViaService", "events",
            false, null, null, null, EVENTS_PRINCIPAL, Map.of(), Set.of(), Set.of());
    private static final List<Forwarded> CREATE = List.of(DESCRIBE_KEY,
            key("kms:GenerateDataKeyWithoutPlaintext"), key("kms:ReEncryptFrom"), key("kms:ReEncryptTo"),
            key("kms:Decrypt"));
    private static final List<Forwarded> DECRYPT = List.of(key("kms:Decrypt"));
    /** What EventBridge asks of a key for its own use of the bus: the key policy must grant it to events. */
    private static final List<Forwarded> SERVICE_GRANT = List.of(key("kms:GenerateDataKey"));
    private static final String EVENTS_SERVICE = "events";
    private static final List<Forwarded> ENCRYPT_AND_DECRYPT = List.of(key("kms:Encrypt"), key("kms:Decrypt"));

    private final ForwardedRequestAuthorizer forwarded;

    @Inject
    public EventBusV2KeyAuthorizer(ForwardedRequestAuthorizer forwarded) {
        this.forwarded = forwarded;
    }

    /** The key checks of one caller's requests, made before the service stores the bus. */
    public interface Checks {

        /** Checks {@code keyIdentifier} for the caller of CreateEventBus that is about to store {@code busArn}. */
        void create(String keyIdentifier, String busArn);

        /** Checks {@code keyIdentifier} for the caller of PutEvents or PutRawEvents to the bus {@code busArn}. */
        void publish(String keyIdentifier, String busArn);

        /** Checks {@code keyIdentifier} for the caller of CreateSubscriber or UpdateSubscriber of {@code busArn}. */
        void subscriber(String keyIdentifier, String busArn);

        /**
         * Checks the caller of UpdateEventBus on the bus {@code busArn}, whose key {@code currentKey} the request sets
         * to {@code newKey}; an empty {@code newKey} removes the key, which decrypts with {@code currentKey}.
         */
        void update(String currentKey, String newKey, String busArn);
    }

    /**
     * The checks of the requests {@code caller} makes. Nothing is refused for a bus without a customer managed key.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller may not use the key, or the key is not in KMS
     */
    public Checks by(Caller caller) {
        return new Checks() {
            @Override
            public void create(String keyIdentifier, String busArn) {
                if (keyIdentifier == null || keyIdentifier.isEmpty()) {
                    return;
                }
                require(caller, CREATE, keyIdentifier, busArn);
                requireServiceGrant(keyIdentifier, busArn);
            }

            @Override
            public void update(String currentKey, String newKey, String busArn) {
                requireUpdate(caller, currentKey, newKey, busArn);
            }

            @Override
            public void publish(String keyIdentifier, String busArn) {
                if (keyIdentifier == null || keyIdentifier.isEmpty()) {
                    return;
                }
                require(caller, DECRYPT, keyIdentifier, busArn);
            }

            @Override
            public void subscriber(String keyIdentifier, String busArn) {
                if (keyIdentifier == null || keyIdentifier.isEmpty()) {
                    return;
                }
                require(caller, DECRYPT, keyIdentifier, busArn);
            }
        };
    }

    /**
     * An update validates a key it sets with kms:DescribeKey. Where it changes the key to another one, the caller
     * decrypts with the current key, and encrypts and decrypts with the new one. Where it removes the key, the caller
     * decrypts with the current key: the guide lists moving to an AWS owned key among the UpdateEventBus key changes.
     */
    private void requireUpdate(Caller caller, String currentKey, String newKey, String busArn) {
        String current = Objects.requireNonNullElse(currentKey, "");
        if (newKey.isEmpty()) {
            if (!current.isEmpty()) {
                require(caller, DECRYPT, current, busArn);
            }
            return;
        }
        require(caller, List.of(DESCRIBE_KEY), newKey, busArn);
        requireServiceGrant(newKey, busArn);
        if (current.equals(newKey)) {
            return;
        }
        if (!current.isEmpty()) {
            require(caller, DECRYPT, current, busArn);
        }
        require(caller, ENCRYPT_AND_DECRYPT, newKey, busArn);
    }

    /**
     * The key's policy must let events.amazonaws.com use the key for the bus, as AWS refuses a key that does not:
     * CreateEventBus and UpdateEventBus answer AccessDeniedException, with the bus unchanged.
     */
    private void requireServiceGrant(String keyIdentifier, String busArn) {
        Caller events = Caller.service(EVENTS_SERVICE, busArn, AwsArnUtils.parse(busArn).accountId());
        require(events, SERVICE_GRANT, keyIdentifier, busArn);
    }

    private void require(Caller caller, List<Forwarded> uses, String keyIdentifier, String busArn) {
        switch (forwarded.decide(caller, uses, keyIdentifier, busArn)) {
            case Decision.Allowed allowed -> { }
            case Decision.Refused refused -> throw new AwsException(ACCESS_DENIED, refused.message(), 403);
            case Decision.NoSuchKey missing -> throw new AwsException(ACCESS_DENIED,
                    "The KMS key " + missing.name() + " does not exist.", 403);
        }
    }

    /** A KMS request EventBridge makes for the bus, with its encryption context: the bus's ARN. */
    private static Forwarded key(String action) {
        return new Forwarded(action, "key", "kms:ViaService", "events", false, null, null,
                new ForwardedContext("EncryptionContext", ENCRYPTION_CONTEXT, "resource", null, false),
                EVENTS_PRINCIPAL, Map.of(), Set.of(), Set.of());
    }
}
