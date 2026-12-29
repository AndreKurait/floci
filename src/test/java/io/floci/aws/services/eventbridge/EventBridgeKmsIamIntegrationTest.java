package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.KmsKeyFixtures;
import io.floci.aws.testing.ServiceKeyTestSupport;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rule operations the Amazon EventBridge User Guide lists ("Encrypting event buses with AWS KMS keys") need the
 * caller to hold {@code kms:Decrypt} on the customer managed key of the event bus they act on, with the bus's ARN as
 * the encryption context. What the guide leaves open, PutEvents and the operations it does not list, is not checked.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class EventBridgeKmsIamIntegrationTest extends ServiceKeyTestSupport<EventBridgeClient> {

    private static final String RULE = "orders-rule";
    private static final String PATTERN = "{\"source\":[\"kms.test\"]}";

    private final String targetArn = "arn:aws:sqs:us-east-1:" + account.id() + ":kms-iam-target";

    EventBridgeKmsIamIntegrationTest() {
        super(EventBridgeClient::builder, "events:*");
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesTheRuleOperationsTheGuideLists() {
        String key = key();
        String bus = bus(key);
        asUser(denied("kms:Decrypt", key), events -> assertRefused(ruleOperations(events, bus)));
        asUser(everything(), events -> assertAll(ruleOperations(events, bus)));
    }

    @Test
    void aCallerAllowedEventsAloneIsRefusedOnACustomerManagedKey() {
        String bus = bus(key());
        asUser(service(), events -> assertRefused(ruleOperations(events, bus)));
    }

    @Test
    void anAllowOnTheKeyLetsTheCallerUseTheRuleOperations() {
        String key = key();
        String bus = bus(key);
        asUser(service(allowed("kms:Decrypt", key)), events -> assertAll(ruleOperations(events, bus)));
    }

    @Test
    void aBusNamedByItsArnIsCheckedOnItsKey() {
        String key = key();
        String arn = arn(bus(key));
        asUser(denied("kms:Decrypt", key), events -> assertRefused(ruleOperations(events, arn)));
        asUser(everything(), events -> assertAll(ruleOperations(events, arn)));
    }

    /** The key a bus names by an alias is the one the alias points at when the operation runs. */
    @Test
    void aBusNamedByAnAliasIsCheckedOnTheKeyItResolvesTo() {
        String first = key();
        String second = key();
        String alias = "alias/events-kms-" + UUID.randomUUID();
        kms.createAlias(r -> r.aliasName(alias).targetKeyId(first));
        String bus = bus(alias);
        asUser(denied("kms:Decrypt", first), events -> assertRefused(ruleOperations(events, bus)));

        kms.updateAlias(r -> r.aliasName(alias).targetKeyId(second));

        asUser(denied("kms:Decrypt", first), events -> assertAll(ruleOperations(events, bus)));
        asUser(denied("kms:Decrypt", second), events -> assertRefused(ruleOperations(events, bus)));
    }

    @Test
    void aBusWithoutACustomerManagedKeyAndTheDefaultBusNeedNoKmsPermission() {
        String plain = bus(null);
        String rule = name("default-rule");
        asUser(denied("kms:*", "*"), events -> {
            assertAll(ruleOperations(events, plain));
            events.listRules(r -> r.limit(10));
            events.putRule(r -> r.name(rule).eventPattern(PATTERN));
            events.describeRule(r -> r.name(rule));
        });
    }

    /**
     * What the guide leaves open stays as it was: it names no KMS permission for PutEvents, and its list of the
     * operations that need one ("These actions include") names none of these.
     */
    @Test
    void theOperationsTheGuideDoesNotListAreNotChecked() {
        String key = key();
        String bus = bus(key);
        asUser(denied("kms:*", key), events -> {
            events.putEvents(r -> r.entries(entry -> entry.eventBusName(bus).source("kms.test").detailType("Sent")
                    .detail("{}")));
            events.describeEventBus(r -> r.name(bus));
            events.removeTargets(r -> r.rule(RULE).eventBusName(bus).ids("q"));
            events.deleteRule(r -> r.name(RULE).eventBusName(bus));
        });
    }

    /** The requests are made via EventBridge, the value of kms:ViaService the guide gives for a bus's key. */
    @Test
    void theRequestsAreMadeViaEvents() {
        String key = key();
        String bus = bus(key);
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "events.us-east-1.amazonaws.com"))),
                events -> assertAll(ruleOperations(events, bus)));
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "sqs.us-east-1.amazonaws.com"))),
                events -> assertRefused(ruleOperations(events, bus)));
    }

    /** The requests carry the bus's ARN as the encryption context, which the key policy conditions on. */
    @Test
    void theRequestsCarryTheBusArnAsTheEncryptionContext() {
        String key = key();
        String bus = bus(key);
        String arn = arn(bus);
        String context = "kms:EncryptionContext:aws:events:event-bus:arn";
        asUser(service(allowed("kms:Decrypt", key, equal(context, arn))),
                events -> assertAll(ruleOperations(events, bus)));
        asUser(service(allowed("kms:Decrypt", key, equal(context, arn + "-other"))),
                events -> assertRefused(ruleOperations(events, bus)));
    }

    /**
     * A key of another account needs its policy to name the caller's account as well as the caller's own policies to
     * allow it.
     */
    @Test
    void anotherAccountsKeyNeedsItsKeysPolicy() {
        KmsClient keys = owner.client(KmsClient.builder());
        String shared = policyOf("""
                {"Effect":"Allow","Principal":{"AWS":["arn:aws:iam::%s:root","arn:aws:iam::%s:root"],
                  "Service":"events.amazonaws.com"},"Action":"kms:*","Resource":"*"}"""
                .formatted(owner.id(), account.id()));
        String key = keys.createKey(r -> r.policy(shared)).keyMetadata().arn();
        String bus = bus(key);
        keys.putKeyPolicy(r -> r.keyId(key).policy(usedByEvents(owner)));

        asUser(everything(), events -> assertRefused(ruleOperations(events, bus)));

        keys.putKeyPolicy(r -> r.keyId(key).policy(shared));

        asUser(everything(), events -> assertAll(ruleOperations(events, bus)));
        asUser(denied("kms:Decrypt", key), events -> assertRefused(ruleOperations(events, bus)));
        asUser(service(), events -> assertRefused(ruleOperations(events, bus)));
    }

    @Test
    void aRefusalCarriesTheKmsWordsAndTheAccessDeniedCode() {
        String key = key();
        String bus = bus(key);
        asUser(denied("kms:Decrypt", key), events -> {
            EventBridgeException refused = assertThrows(EventBridgeException.class,
                    () -> events.describeRule(r -> r.name(RULE).eventBusName(bus)));
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertEquals(400, refused.statusCode());
            assertTrue(refused.getMessage().contains("kms:Decrypt"), refused.getMessage());
        });
    }

    /** One call of each of the eight operations the guide lists, on the bus {@code bus} names. */
    private List<Executable> ruleOperations(EventBridgeClient events, String bus) {
        return List.of(
                () -> events.describeRule(r -> r.name(RULE).eventBusName(bus)),
                () -> events.disableRule(r -> r.name(RULE).eventBusName(bus)),
                () -> events.enableRule(r -> r.name(RULE).eventBusName(bus)),
                () -> events.listRules(r -> r.eventBusName(bus)),
                () -> events.listTargetsByRule(r -> r.rule(RULE).eventBusName(bus)),
                () -> events.putRule(r -> r.name(RULE).eventBusName(bus).eventPattern(PATTERN)),
                () -> events.listRuleNamesByTarget(r -> r.targetArn(targetArn).eventBusName(bus)),
                () -> events.putTargets(r -> r.rule(RULE).eventBusName(bus)
                        .targets(target -> target.id("q").arn(targetArn))));
    }

    private static void assertRefused(List<Executable> operations) {
        for (Executable operation : operations) {
            EventBridgeException refused = assertThrows(EventBridgeException.class, operation);
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertTrue(refused.getMessage().contains("kms:Decrypt") || refused.getMessage().contains("does not exist"),
                    refused.getMessage());
        }
    }

    @Override
    protected String key() {
        return kms.createKey(r -> r.policy(usedByEvents(account))).keyMetadata().arn();
    }

    /** The policy of a key of {@code account} that an event bus can be given: EventBridge may use it. */
    private static String usedByEvents(TestAccount account) {
        return KmsKeyFixtures.allowing(account.id(), "events.amazonaws.com", List.of("kms:*"));
    }

    private String arn(String bus) {
        return admin.describeEventBus(r -> r.name(bus)).arn();
    }

    private static String name(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    /**
     * An event bus of the account encrypted with {@code keyId}, a key's ARN, ID or alias, or with none when it is null,
     * holding the rule {@link #RULE} with the target {@code q}, and the name the bus is addressed by.
     */
    private String bus(String keyId) {
        String name = name("kms-bus");
        admin.createEventBus(r -> r.name(name).kmsKeyIdentifier(keyId));
        admin.putRule(r -> r.name(RULE).eventBusName(name).eventPattern(PATTERN));
        admin.putTargets(r -> r.rule(RULE).eventBusName(name).targets(target -> target.id("q").arn(targetArn)));
        return name;
    }
}
