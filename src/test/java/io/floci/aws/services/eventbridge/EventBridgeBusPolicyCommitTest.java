package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess.KeyUse;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A bus's policy is an authorization input IAM reads from the stored bus: a store that refuses the write must leave the
 * policy it evaluates unchanged, and every writer of the bus takes one lock, so two PutPermission calls cannot lose a
 * statement between them and no writer stores the bus with a policy another has not yet had accepted.
 */
class EventBridgeBusPolicyCommitTest {
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AtomicBoolean refuse = new AtomicBoolean();

    private EventBridgeService service(StorageBackend<String, EventBus> buses) {
        return new EventBridgeService(buses, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), MAPPER, null,
                mock(TargetDispatcher.class), mock(ReplayDispatcher.class), new ResourceGroupsTaggingService(null),
                mock(AppSyncTargetValidator.class), allowServiceRoles());
    }

    private InMemoryStorage<String, EventBus> refusingStore() {
        return new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, EventBus value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the bus store refused the write");
                }
                super.put(key, value);
            }
        };
    }

    @Test
    void aRefusedPermissionWriteLeavesThePolicyIamReads() {
        EventBridgeService service = service(refusingStore());
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        service.putPermission("guarded", "events:PutEvents", "111122223333", "first", null, null, REGION);
        String accepted = service.findBusPolicy(arn).orElseThrow();
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.putPermission("guarded", "events:PutEvents", "444455556666", "second", null, null, REGION));
        assertEquals(Optional.of(accepted), service.findBusPolicy(arn));
        assertThrows(IllegalStateException.class, () -> service.removePermission("guarded", "first", false, REGION));
        assertEquals(Optional.of(accepted), service.findBusPolicy(arn));
        assertThrows(IllegalStateException.class, () -> service.removePermission("guarded", null, true, REGION));
        assertEquals(Optional.of(accepted), service.findBusPolicy(arn));

        refuse.set(false);
        service.putPermission("guarded", "events:PutEvents", "444455556666", "second", null, null, REGION);
        assertTrue(service.findBusPolicy(arn).orElseThrow().contains("second"));
    }

    @Test
    void aRefusedWholePolicyWriteLeavesThePolicyIamReads() {
        EventBridgeService service = service(refusingStore());
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        service.putPermission("guarded", null, null, null, null, "{\"Version\":\"2012-10-17\",\"Statement\":[]}",
                REGION);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.putPermission("guarded", null, null, null, null,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"open\"}]}", REGION));

        assertEquals(Optional.of("{\"Version\":\"2012-10-17\",\"Statement\":[]}"), service.findBusPolicy(arn));
    }

    /** Two PutPermission calls on a bus take turns: the second reads the policy the first stored, and keeps its statement. */
    @Test
    void aSecondPermissionWaitsForTheFirstAndKeepsItsStatement() throws Exception {
        ParkingStore<EventBus> buses = new ParkingStore<>();
        EventBridgeService service = service(buses);
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        buses.parkNextWrite();

        assertOperationWaitsForParkedStore(buses,
                () -> service.putPermission("guarded", "events:PutEvents", "111122223333", "first", null, null, REGION),
                () -> service.putPermission("guarded", "events:PutEvents", "444455556666", "second", null, null, REGION));

        String policy = service.findBusPolicy(arn).orElseThrow();
        assertTrue(policy.contains("first") && policy.contains("second"), policy);
    }

    /** As above for whole statements, which two bus policies of one stack add at the same time. */
    @Test
    void aSecondStatementWaitsForTheFirstAndKeepsIt() throws Exception {
        ParkingStore<EventBus> buses = new ParkingStore<>();
        EventBridgeService service = service(buses);
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        ObjectNode statement = MAPPER.createObjectNode().put("Effect", "Allow").put("Principal", "*")
                .put("Action", "events:PutEvents").put("Resource", arn);
        buses.parkNextWrite();

        assertOperationWaitsForParkedStore(buses,
                () -> service.putPolicyStatement("guarded", "first", statement, REGION),
                () -> service.putPolicyStatement("guarded", "second", statement, REGION));

        JsonNode statements = MAPPER.readTree(service.findBusPolicy(arn).orElseThrow()).path("Statement");
        assertEquals(List.of("first", "second"), List.of(statements.path(0).path("Sid").asString(),
                statements.path(1).path("Sid").asString()));
    }

    @Test
    void aBusUpdateAndATagWriteWaitForAPermissionWriteInFlight() throws Exception {
        ParkingStore<EventBus> buses = new ParkingStore<>();
        EventBridgeService service = service(buses);
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        buses.parkNextWrite();

        assertOperationWaitsForParkedStore(buses,
                () -> service.putPermission("guarded", "events:PutEvents", "111122223333", "first", null, null, REGION),
                () -> service.updateEventBus("guarded", "described", null, KeyUse.UNASKED, null, null, REGION));

        assertEquals("described", service.describeEventBus("guarded", REGION).getDescription());
        assertTrue(service.findBusPolicy(arn).orElseThrow().contains("first"));
    }

    @Test
    void aBusTagWriteWaitsForAPermissionWriteInFlight() throws Exception {
        ParkingStore<EventBus> buses = new ParkingStore<>();
        EventBridgeService service = service(buses);
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        buses.parkNextWrite();

        assertOperationWaitsForParkedStore(buses,
                () -> service.putPermission("guarded", "events:PutEvents", "111122223333", "first", null, null, REGION),
                () -> service.tagResource(arn, Map.of("env", "dev"), REGION));

        assertEquals(Map.of("env", "dev"), service.describeEventBus("guarded", REGION).getTags());
        assertTrue(service.findBusPolicy(arn).orElseThrow().contains("first"));
    }

    @Test
    void aPutPermissionGivenAPolicyStoresExactlyThatPolicy() {
        EventBridgeService service = service(new InMemoryStorage<>());
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"given\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"111122223333\"},\"Action\":\"events:PutEvents\",\"Resource\":\"" + arn
                + "\"}]}";

        service.putPermission("guarded", null, null, null, null, policy, REGION);

        assertEquals(Optional.of(policy), service.findBusPolicy(arn));
    }

    /** The refusals AWS's emulator evaluation suite records. The one for a missing Principal is worded after them. */
    @Test
    void permissionsThatMixTheirFormsOrNameNeitherChangeNothing() {
        EventBridgeService service = service(new InMemoryStorage<>());
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();
        service.putPermission("guarded", "events:PutEvents", "111122223333", "keep", null, null, REGION);
        Optional<String> before = service.findBusPolicy(arn);

        String mixed = "Action, Principal, StatementId and Condition could not be combined with Policy parameter.";
        assertRefused(mixed, () -> service.putPermission("guarded", null, null, "x", null, "{}", REGION));
        assertRefused(mixed, () -> service.putPermission("guarded", null, null, null, "{}", "{}", REGION));
        assertRefused("Parameter(s) Action must be specified.",
                () -> service.putPermission("guarded", null, null, null, null, null, REGION));
        assertRefused("Parameter(s) Principal must be specified.",
                () -> service.putPermission("guarded", "events:PutEvents", null, "x", null, null, REGION));
        assertRefused("Parameter(s) StatementId must be specified.",
                () -> service.putPermission("guarded", "events:PutEvents", "111122223333", null, null, null, REGION));
        assertRefused("Provided value in parameter 'action' is not supported.",
                () -> service.putPermission("guarded", "events:DeleteRule", "111122223333", "x", null, null, REGION));
        assertRefused("StatementId could not be combined with All parameter.",
                () -> service.removePermission("guarded", "keep", true, REGION));
        assertRefused("Parameter(s) StatementId must be specified.",
                () -> service.removePermission("guarded", null, false, REGION));

        assertEquals(before, service.findBusPolicy(arn));
    }

    @Test
    void aStatementTheBusHadBeforeIsRestoredWhateverItSays() {
        EventBridgeService service = service(new InMemoryStorage<>());
        String arn = service.createEventBus("guarded", null, null, Map.of(), REGION).getArn();

        service.restorePermission("guarded", "events:DeleteRule", "111122223333", "before", null, REGION);

        assertTrue(service.findBusPolicy(arn).orElseThrow().contains("events:DeleteRule"));
    }

    private static void assertRefused(String message, Executable request) {
        AwsException refused = assertThrows(AwsException.class, request);
        assertEquals(message, refused.getMessage());
        assertEquals("ValidationException", refused.getErrorCode());
    }
}
