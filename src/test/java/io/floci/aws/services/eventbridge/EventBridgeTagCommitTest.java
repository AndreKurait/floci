package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The tags of a bus and of a rule are authorization inputs IAM reads from the stored resource: a store that refuses a
 * tag write must leave the tags it reads unchanged, and every writer of a rule takes the one lock its tag writes take.
 */
class EventBridgeTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:queue";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AtomicBoolean refuse = new AtomicBoolean();

    private EventBridgeService service(StorageBackend<String, EventBus> buses, StorageBackend<String, Rule> rules) {
        return new EventBridgeService(buses, rules, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), MAPPER, null,
                mock(TargetDispatcher.class), mock(ReplayDispatcher.class), new ResourceGroupsTaggingService(null),
                mock(AppSyncTargetValidator.class), allowServiceRoles());
    }

    private <T> InMemoryStorage<String, T> refusingStore() {
        return new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, T value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the store refused the write");
                }
                super.put(key, value);
            }
        };
    }

    @Test
    void aBusAndARuleAreHeldWithTagsAndWithout() {
        EventBridgeService service = service(new InMemoryStorage<>(), new InMemoryStorage<>());
        String root = "arn:aws:events:us-east-1:000000000000:";
        assertEquals(Optional.of(true), service.holds(root + "event-bus/default"));
        assertEquals(Map.of(), service.storedTags(root + "event-bus/default"));

        service.createEventBus("orders", null, null, tags(), REGION);
        service.createEventBus("plain", null, null, null, REGION);
        for (String bus : List.of("default", "orders")) {
            service.putRule("tagged", bus, "{\"source\":[\"x\"]}", null, RuleState.ENABLED, null, null, tags(), REGION);
            service.putRule("plain", bus, "{\"source\":[\"x\"]}", null, RuleState.ENABLED, null, null, null, REGION);
        }
        for (String held : List.of("event-bus/orders", "event-bus/plain", "rule/tagged", "rule/plain",
                "rule/orders/tagged", "rule/orders/plain")) {
            assertEquals(Optional.of(true), service.holds(root + held), held);
            assertEquals(Optional.of(false), service.holds((root + held).replace(REGION, "eu-central-1")), held);
        }
        for (String absent : List.of("event-bus/absent", "rule/absent", "rule/orders/absent", "rule/plain/tagged")) {
            assertEquals(Optional.of(false), service.holds(root + absent), absent);
        }
        for (String unknown : List.of(root + "rule/default/plain", root + "archive/plain", root + "connection/plain/1",
                root.replace("arn:aws:", "arn:aws-cn:") + "rule/plain", "arn:aws:sqs:us-east-1:000000000000:plain")) {
            assertEquals(Optional.empty(), service.holds(unknown), unknown);
        }
    }

    /** Each account has a default bus, and none of another's buses and rules. */
    @Test
    void aBusAndARuleAreHeldInTheAccountTheirArnNamesAlone() {
        EventBridgeService service = service(
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000"),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000"));
        service.createEventBus("orders", null, null, null, REGION);
        service.putRule("plain", "orders", "{\"source\":[\"x\"]}", null, RuleState.ENABLED, null, null, null, REGION);
        for (String held : List.of("event-bus/orders", "rule/orders/plain")) {
            assertEquals(Optional.of(true), service.holds("arn:aws:events:us-east-1:000000000000:" + held), held);
            assertEquals(Optional.of(false), service.holds("arn:aws:events:us-east-1:111111111111:" + held), held);
        }
        assertEquals(Optional.of(true), service.holds("arn:aws:events:us-east-1:111111111111:event-bus/default"));
    }

    @Test
    void aRefusedBusTagOrUntagWriteLeavesTheTagsIamReads() {
        EventBridgeService service = service(this.<EventBus>refusingStore(), new InMemoryStorage<>());
        String arn = service.createEventBus("guarded", null, null, tags(), REGION).getArn();
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x"), REGION));
        assertEquals(tags(), service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env"), REGION));
        assertEquals(tags(), service.storedTags(arn));

        refuse.set(false);
        service.untagResource(arn, List.of("owner"), REGION);
        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }

    @Test
    void aRefusedRuleTagOrUntagWriteLeavesTheTagsIamReads() {
        EventBridgeService service = service(new InMemoryStorage<>(), this.<Rule>refusingStore());
        String arn = service.putRule("guarded", null, "{\"source\":[\"x\"]}", null, RuleState.ENABLED, null, null,
                tags(), REGION).getArn();
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x"), REGION));
        assertEquals(tags(), service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env"), REGION));
        assertEquals(tags(), service.storedTags(arn));

        refuse.set(false);
        service.untagResource(arn, List.of("owner"), REGION);
        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }

    /** Every writer of a rule takes the lock a rule tag write holds, so none stores the rule under a tag write in flight. */
    @ParameterizedTest
    @ValueSource(strings = {"untag", "disableRule", "putRule", "putTargets", "removeTargets", "deleteRule"})
    void aWriteOfTheRuleWaitsForATagWriteInFlight(String other) throws Exception {
        ParkingStore<Rule> rules = new ParkingStore<>();
        EventBridgeService service = service(new InMemoryStorage<>(), rules);
        String arn = service.putRule("guarded", null, "{\"source\":[\"x\"]}", null, RuleState.ENABLED, null, null,
                tags(), REGION).getArn();
        if ("removeTargets".equals(other)) {
            service.putTargets("guarded", null, List.of(new Target("t1", QUEUE, null, null)), REGION);
        }
        rules.parkNextWrite();
        Runnable waiting = switch (other) {
            case "untag" -> () -> service.untagResource(arn, List.of("owner"), REGION);
            case "disableRule" -> () -> service.disableRule("guarded", null, REGION);
            case "putRule" -> () -> service.putRule("guarded", null, "{\"source\":[\"y\"]}", null, RuleState.ENABLED,
                    "described", null, null, REGION);
            case "putTargets" -> () -> service.putTargets("guarded", null,
                    List.of(new Target("t1", QUEUE, null, null)), REGION);
            case "removeTargets" -> () -> service.removeTargets("guarded", null, List.of("t1"), REGION);
            default -> () -> service.deleteRule("guarded", null, REGION);
        };

        assertOperationWaitsForParkedStore(rules, () -> service.tagResource(arn, Map.of("env", "dev"), REGION),
                waiting);

        if ("untag".equals(other)) {
            assertEquals(Map.of("env", "dev"), service.storedTags(arn));
        }
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
