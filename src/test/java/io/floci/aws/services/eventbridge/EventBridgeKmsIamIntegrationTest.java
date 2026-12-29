package io.floci.aws.services.eventbridge;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.KmsKeyFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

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
class EventBridgeKmsIamIntegrationTest {

    private static final String RULE = "orders-rule";
    private static final String PATTERN = "{\"source\":[\"kms.test\"]}";
    private static final String TARGET_ARN = "arn:aws:sqs:us-east-1:000000000000:kms-iam-target";
    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"events:*\",\"kms:*\"],"
            + "\"Resource\":\"*\"}";
    private static final String ALLOWED = "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + "]}";
    private static final String EVENTS_ONLY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"events:*\",\"Resource\":\"*\"}]}";

    /** The account holding the key of the cross-account assertions. */
    private static final String OWNER = "000000004814";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Test
    void aDecryptDenyOnTheKeyRefusesTheRuleOperationsTheGuideLists() throws Exception {
        String key = key();
        String bus = bus(key);
        asUser(denied("kms:Decrypt", key), events -> assertRefused(ruleOperations(events, bus)));
        asUser(ALLOWED, events -> assertAll(ruleOperations(events, bus)));
    }

    @Test
    void aCallerAllowedEventsAloneIsRefusedOnACustomerManagedKey() throws Exception {
        String bus = bus(key());
        asUser(EVENTS_ONLY, events -> assertRefused(ruleOperations(events, bus)));
    }

    @Test
    void anAllowOnTheKeyLetsTheCallerUseTheRuleOperations() throws Exception {
        String key = key();
        String bus = bus(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"events:*\","
                + "\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key
                + "\"}]}";
        asUser(policy, events -> assertAll(ruleOperations(events, bus)));
    }

    @Test
    void aBusNamedByItsArnIsCheckedOnItsKey() throws Exception {
        String key = key();
        String arn = arn(bus(key));
        asUser(denied("kms:Decrypt", key), events -> assertRefused(ruleOperations(events, arn)));
        asUser(ALLOWED, events -> assertAll(ruleOperations(events, arn)));
    }

    /** The key a bus names by an alias is the one the alias points at when the operation runs. */
    @Test
    void aBusNamedByAnAliasIsCheckedOnTheKeyItResolvesTo() throws Exception {
        String first = key();
        String second = key();
        String alias = "alias/events-kms-" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(first)));
        String bus = bus(alias);
        asUser(denied("kms:Decrypt", first), events -> assertRefused(ruleOperations(events, bus)));

        kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(second)));

        asUser(denied("kms:Decrypt", first), events -> assertAll(ruleOperations(events, bus)));
        asUser(denied("kms:Decrypt", second), events -> assertRefused(ruleOperations(events, bus)));
    }

    @Test
    void aBusWithoutACustomerManagedKeyAndTheDefaultBusNeedNoKmsPermission() throws Exception {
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
    void theOperationsTheGuideDoesNotListAreNotChecked() throws Exception {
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
    void theRequestsAreMadeViaEvents() throws Exception {
        String key = key();
        String bus = bus(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"events:*\","
                + "\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"%s\"}}}]}";
        asUser(policy.formatted("events.us-east-1.amazonaws.com"), events -> assertAll(ruleOperations(events, bus)));
        asUser(policy.formatted("sqs.us-east-1.amazonaws.com"), events -> assertRefused(ruleOperations(events, bus)));
    }

    /** The requests carry the bus's ARN as the encryption context, which the key policy conditions on. */
    @Test
    void theRequestsCarryTheBusArnAsTheEncryptionContext() throws Exception {
        String key = key();
        String bus = bus(key);
        String arn = arn(bus);
        String condition = "\"Condition\":{\"StringEquals\":{\"kms:EncryptionContext:aws:events:event-bus:arn\":\"%s\"}}";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"events:*\","
                + "\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key + "\","
                + condition + "}]}";
        asUser(policy.formatted(arn), events -> assertAll(ruleOperations(events, bus)));
        asUser(policy.formatted(arn + "-other"), events -> assertRefused(ruleOperations(events, bus)));
    }

    /**
     * A key of another account needs its policy to name the caller's account as well as the caller's own policies to
     * allow it.
     */
    @Test
    void anotherAccountsKeyNeedsItsKeysPolicy() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "events-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                owner.getSecretAccessKey(), Region.US_EAST_1, endpoint)) {
            String shared = "{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"arn:aws:iam::" + OWNER + ":root\","
                    + "\"arn:aws:iam::000000000000:root\"],\"Service\":\"events.amazonaws.com\"},"
                    + "\"Action\":\"kms:*\",\"Resource\":\"*\"}]}";
            String key = kms.createKey(r -> r.description("shared").policy(shared)).keyMetadata().arn();
            String bus = bus(key);
            kms.putKeyPolicy(r -> r.keyId(key).policy(usedByEvents(OWNER)));

            asUser(ALLOWED, events -> assertRefused(ruleOperations(events, bus)));

            kms.putKeyPolicy(r -> r.keyId(key).policy(shared));

            asUser(ALLOWED, events -> assertAll(ruleOperations(events, bus)));
            asUser(denied("kms:Decrypt", key), events -> assertRefused(ruleOperations(events, bus)));
            asUser(EVENTS_ONLY, events -> assertRefused(ruleOperations(events, bus)));
        }
    }

    @Test
    void aRefusalCarriesTheKmsWordsAndTheAccessDeniedCode() throws Exception {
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
    private static List<Executable> ruleOperations(EventBridgeClient events, String bus) {
        return List.of(
                () -> events.describeRule(r -> r.name(RULE).eventBusName(bus)),
                () -> events.disableRule(r -> r.name(RULE).eventBusName(bus)),
                () -> events.enableRule(r -> r.name(RULE).eventBusName(bus)),
                () -> events.listRules(r -> r.eventBusName(bus)),
                () -> events.listTargetsByRule(r -> r.rule(RULE).eventBusName(bus)),
                () -> events.putRule(r -> r.name(RULE).eventBusName(bus).eventPattern(PATTERN)),
                () -> events.listRuleNamesByTarget(r -> r.targetArn(TARGET_ARN).eventBusName(bus)),
                () -> events.putTargets(r -> r.rule(RULE).eventBusName(bus)
                        .targets(target -> target.id("q").arn(TARGET_ARN))));
    }

    private static void assertRefused(List<Executable> operations) {
        for (Executable operation : operations) {
            EventBridgeException refused = assertThrows(EventBridgeException.class, operation);
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertTrue(refused.getMessage().contains("kms:Decrypt") || refused.getMessage().contains("does not exist"),
                    refused.getMessage());
        }
    }

    /** A policy allowing every EventBridge and KMS action, and denying {@code action} on {@code resource}. */
    private static String denied(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\""
                + action + "\",\"Resource\":\"" + resource + "\"}]}";
    }

    private void asUser(String policy, Consumer<EventBridgeClient> body) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "events-kms-", "p", policy);
                EventBridgeClient client = AwsTestClients.create(EventBridgeClient.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            body.accept(client);
        }
    }

    private <T> T asAdmin(Function<EventBridgeClient, T> body) {
        try (EventBridgeClient admin = AwsTestClients.create(EventBridgeClient.builder(), "test", Region.US_EAST_1,
                endpoint)) {
            return body.apply(admin);
        }
    }

    private void kms(Consumer<KmsClient> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            body.accept(kms);
        }
    }

    private String key() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            return kms.createKey(r -> r.description("event bus key").policy(usedByEvents("000000000000")))
                    .keyMetadata().arn();
        }
    }

    /** The policy of a key of {@code account} that an event bus can be given: EventBridge may use it. */
    private static String usedByEvents(String account) {
        return KmsKeyFixtures.allowing(account, "events.amazonaws.com", List.of("kms:*"));
    }

    private String arn(String bus) {
        return asAdmin(events -> events.describeEventBus(r -> r.name(bus)).arn());
    }

    private static String name(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    /**
     * An event bus of the account encrypted with {@code keyId}, a key's ARN, ID or alias, or with none when it is null,
     * holding the rule {@link #RULE} with the target {@code q}, and the name the bus is addressed by.
     */
    private String bus(String keyId) {
        return asAdmin(events -> {
            String name = name("kms-bus");
            events.createEventBus(r -> {
                r.name(name);
                if (keyId != null) {
                    r.kmsKeyIdentifier(keyId);
                }
            });
            events.putRule(r -> r.name(RULE).eventBusName(name).eventPattern(PATTERN));
            events.putTargets(r -> r.rule(RULE).eventBusName(name).targets(target -> target.id("q").arn(TARGET_ARN)));
            return name;
        });
    }
}
