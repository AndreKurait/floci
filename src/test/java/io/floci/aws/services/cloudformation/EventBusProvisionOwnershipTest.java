package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.model.EventBus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Provision-side ownership behaviour for {@code AWS::Events::EventBus}. The delete side is covered
 * by {@link EventBusDeleteOwnershipTest}; both have to agree about what a missing created-time
 * attribute means, or an upgrade wedges the stack in one direction or the other.
 *
 * <p>Note {@code provision} reports failure by returning a {@code CREATE_FAILED} resource rather
 * than throwing, so these assert on status.
 */
class EventBusProvisionOwnershipTest {

    private static final String REGION = "us-east-1";
    private static final String BUS = "orders-bus";
    private static final String CREATED_TIME_ATTR = "FlociEventBusCreatedTime";
    private static final String MANAGED_TAG_KEYS_ATTR = "FlociEventBusManagedTagKeys";
    private static final String MANAGED_POLICY_ATTR = "FlociEventBusManagedPolicy";
    private static final String ROLLBACK_OWNED_ATTR = "__FlociRollbackOwned";
    private static final String ROLLBACK_DELETED_ATTR = "__FlociRollbackDeleted";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private EventBridgeService eventBridgeService;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        eventBridgeService = mock(EventBridgeService.class);
        when(eventBridgeService.policyOf(any())).thenAnswer(call -> call.<EventBus>getArgument(0).getPolicy());
        provisioner = CfnProvisionerFixture.builder()
                .eventBridge(eventBridgeService)
                .objectMapper(MAPPER)
                .build();
    }

    /**
     * A stack provisioned before {@code FlociEventBusCreatedTime} existed is restored without it.
     * Treating that as "ownership changed" made the first UpdateStack after an upgrade fail, leaving
     * the stack stuck for every subsequent update — including no-op ones.
     */
    @Test
    void updateOfBusProvisionedBeforeOwnershipTrackingAdoptsItInsteadOfFailing() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        when(eventBridgeService.describeEventBus(BUS, REGION))
                .thenReturn(bus(Instant.parse("2026-01-01T00:00:00Z")));

        StackResource r = provisionExisting(Map.of());

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(BUS, r.getPhysicalId());
        // and it starts tracking ownership from here on
        assertEquals("2026-01-01T00:00:00Z", r.getAttributes().get(CREATED_TIME_ATTR));
    }

    @Test
    void updateOfTaggedBusProvisionedBeforeTagTrackingAdoptsItInsteadOfFailing() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        EventBus existingBus = bus(Instant.parse("2026-01-01T00:00:00Z"));
        existingBus.setTags(Map.of("environment", "test"));
        when(eventBridgeService.describeEventBus(BUS, REGION)).thenReturn(existingBus);
        JsonNode properties = props(false);
        ((ObjectNode) properties).putArray("Tags")
                .addObject()
                .put("Key", "environment")
                .put("Value", "test");

        StackResource r = provisionExisting(Map.of(), properties);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals("[\"environment\"]", r.getAttributes().get(MANAGED_TAG_KEYS_ATTR));
    }

    @Test
    void updateOfBusProvisionedBeforePolicyTrackingAdoptsUnchangedPolicyWithoutReapplyingIt()
            throws Exception {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        EventBus existingBus = bus(Instant.parse("2026-01-01T00:00:00Z"));
        existingBus.setPolicy("{\"Version\":\"2012-10-17\"}");
        when(eventBridgeService.describeEventBus(BUS, REGION)).thenReturn(existingBus);

        StackResource r = provisionExisting(Map.of(), props(true));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(
                MAPPER.readTree("{\"Version\":\"2012-10-17\"}"),
                MAPPER.readTree(r.getAttributes().get(MANAGED_POLICY_ATTR)));
        verify(eventBridgeService, never())
                .putPermission(anyString(), any(), any(), any(), any(), anyString(), anyString());
    }

    @Test
    void unchangedStringPolicyFromAnOlderStackCanBeUpdated() throws Exception {
        JsonNode policy = props(true).get("Policy");
        String legacyPolicy = MAPPER.writeValueAsString(policy.toString());
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        EventBus existingBus = bus(Instant.parse("2026-01-01T00:00:00Z"));
        existingBus.setPolicy(legacyPolicy);
        when(eventBridgeService.describeEventBus(BUS, REGION)).thenReturn(existingBus);
        ObjectNode properties = MAPPER.createObjectNode().put("Name", BUS).put("Policy", policy.toString());

        StackResource updated = provisionExisting(Map.of(MANAGED_POLICY_ATTR, legacyPolicy), properties);

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals(policy, MAPPER.readTree(updated.getAttributes().get(MANAGED_POLICY_ATTR)));
        verify(eventBridgeService, never()).putPermission(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void changedTrackedPolicyIsPutOnTheOwnedBusAndPutBackByARollback() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        EventBus existingBus = bus(Instant.parse("2026-01-01T00:00:00Z"));
        existingBus.setPolicy("{\"Version\":\"2008-10-17\"}");
        existingBus.setTags(Map.of("version", "0.1.5"));
        when(eventBridgeService.describeEventBus(BUS, REGION)).thenReturn(existingBus);
        JsonNode properties = props(true);
        ((ObjectNode) properties).putArray("Tags")
                .addObject()
                .put("Key", "version")
                .put("Value", "0.1.6");

        StackResource r = provisionExisting(
                Map.of(MANAGED_POLICY_ATTR, "{\"Version\":\"2008-10-17\"}",
                        MANAGED_TAG_KEYS_ATTR, "[\"version\"]"),
                properties);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(eventBridgeService).putPermission(BUS, null, null, null, null, "{\"Version\":\"2012-10-17\"}", REGION);
        assertEquals("{\"Version\":\"2012-10-17\"}", r.getAttributes().get(MANAGED_POLICY_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(eventBridgeService).restoreEventBusPolicy(BUS, "{\"Version\":\"2008-10-17\"}", REGION);
        assertEquals("{\"Version\":\"2008-10-17\"}", r.getAttributes().get(MANAGED_POLICY_ATTR));
    }

    /**
     * Another statement put on the bus after the first principal had been deleted stores the stack's own with that
     * principal's unique ID. The one that is left still names its two.
     */
    @Test
    void aDroppedPolicyLeavesTheBusThoughOneOfItsPrincipalsIsStoredByItsUniqueId() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        String statements = """
                {"Statement":[{"Sid":"stack","Effect":"Allow","Action":"events:PutEvents",
                 "Principal":{"AWS":["%s","arn:aws:iam::111122223333:user/b"]}}%s]}""";
        String other = """
                {"Sid":"other","Effect":"Allow","Principal":"*","Action":"events:PutRule"}""";
        EventBus existingBus = bus(Instant.parse("2026-01-01T00:00:00Z"));
        existingBus.setPolicy(statements.formatted("AIDAIOSFODNN7EXAMPLE", "," + other));
        when(eventBridgeService.describeEventBus(BUS, REGION)).thenReturn(existingBus);

        StackResource r = provisionExisting(Map.of(MANAGED_POLICY_ATTR,
                statements.formatted("arn:aws:iam::111122223333:user/a", "")), props(false));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(eventBridgeService).putPermission(BUS, null, null, null, null, "{\"Statement\":[" + other + "]}",
                REGION);
    }

    /** The update that then drops the policy takes the statement of the skipped rollback off by this record. */
    @Test
    void theStatementOfASkippedRollbackStaysOnRecordWhereTheUpdateLeavesThePolicy() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        when(eventBridgeService.describeEventBus(BUS, REGION)).thenReturn(bus(Instant.parse("2026-01-01T00:00:00Z")));
        JsonNode before = props(true);
        ObjectNode after = ((ObjectNode) props(true)).put("Description", "orders");
        String left = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"left\"}]}";

        StackResource r = provisioner.provision("OrdersBus", "AWS::Events::EventBus", after, engine(), REGION,
                "000000000000", "my-stack", BUS, Map.of(MANAGED_POLICY_ATTR, left), event -> { }, before,
                PropertyChanges.between("AWS::Events::EventBus", true, before, after), null, engine(), null, null,
                null);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(left, r.getAttributes().get(MANAGED_POLICY_ATTR));
        verify(eventBridgeService, never()).putPermission(any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * A tag call that fails after the bus's tags started changing must leave the attempt, snapshot
     * and all, for the rollback walker: restoring the previous resource instead marks the bus as
     * already rolled back and leaves the half-applied tags on it.
     */
    @Test
    void failedTagUpdateKeepsItsSnapshotForTheRollbackWalker() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        EventBus existingBus = bus(Instant.parse("2026-01-01T00:00:00Z"));
        existingBus.setTags(Map.of("version", "0.1.5"));
        when(eventBridgeService.describeEventBus(BUS, REGION)).thenReturn(existingBus);
        doThrow(new AwsException("InternalFailure", "store unavailable", 500))
                .doNothing()
                .when(eventBridgeService).tagResource(anyString(), any(), anyString());
        JsonNode properties = props(false);
        ((ObjectNode) properties).putArray("Tags")
                .addObject()
                .put("Key", "version")
                .put("Value", "0.1.6");

        StackResource r = provisionExisting(Map.of(MANAGED_TAG_KEYS_ATTR, "[\"version\"]"), properties);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eventBridgeService).tagResource(existingBus.getArn(), Map.of("version", "0.1.5"), REGION);
        assertEquals("[\"version\"]", r.getAttributes().get(MANAGED_TAG_KEYS_ATTR));
    }

    /**
     * A logical id whose type changed starts from the bus's attributes, stale tag snapshot included,
     * so only an event bus attempt is kept for that snapshot.
     */
    @Test
    void anotherEventsTypeIsNotKeptForAnInheritedBusTagSnapshot() {
        StackResource policy = new StackResource();
        policy.setLogicalId("OrdersBus");
        policy.setResourceType("AWS::Events::EventBusPolicy");
        policy.setAttributes(new HashMap<>(Map.of("__FlociEventBusUpdateSnapshot", "{}")));

        assertFalse(provisioner.retainsFailedUpdateState(policy));
    }

    /**
     * A bus the failed update never reached carries no snapshot, so its rollback reports false
     * and the stack keeps saying rollback is not implemented, rather than touching its tags.
     */
    @Test
    void aBusWithoutAnUpdateSnapshotIsNotRolledBack() {
        StackResource bus = new StackResource();
        bus.setLogicalId("OrdersBus");
        bus.setResourceType("AWS::Events::EventBus");
        bus.setPhysicalId(BUS);
        bus.setAttributes(new HashMap<>(Map.of(MANAGED_TAG_KEYS_ATTR, "[\"version\"]")));

        assertFalse(provisioner.rollbackUpdate(bus));
        verify(eventBridgeService, never()).tagResource(anyString(), any(), anyString());
        verify(eventBridgeService, never()).untagResource(anyString(), any(), anyString());
        assertEquals("[\"version\"]", bus.getAttributes().get(MANAGED_TAG_KEYS_ATTR));
    }

    @Test
    void updateOfBusRecreatedOutOfBandStillFails() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        when(eventBridgeService.describeEventBus(BUS, REGION))
                .thenReturn(bus(Instant.parse("2026-02-02T00:00:00Z")));

        StackResource r = provisionExisting(Map.of(CREATED_TIME_ATTR, "2026-01-01T00:00:00Z"));

        assertEquals("CREATE_FAILED", r.getStatus());
        assertNull(r.getAttributes().get(ROLLBACK_OWNED_ATTR),
                "a bus this stack no longer owns must not be deleted by rollback");
    }

    /**
     * rollbackCreatedResources skips any resource whose physicalId is still null, so identity has to
     * be recorded before the policy call — otherwise a malformed Policy leaves a live bus that
     * rollback cannot find, and it leaks permanently.
     */
    @Test
    void busIsRollbackDeletableWhenThePolicyCallFails() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), eq(REGION)))
                .thenReturn(bus(Instant.parse("2026-01-01T00:00:00Z")));
        doThrow(new AwsException("MalformedPolicyDocumentException", "bad policy", 400))
                .when(eventBridgeService)
                .putPermission(anyString(), any(), any(), any(), any(), anyString(), anyString());

        StackResource r = provisioner.provision("OrdersBus", "AWS::Events::EventBus", props(true),
                engine(), REGION, "000000000000", "my-stack", null, Map.of());

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals(BUS, r.getPhysicalId(), "physicalId must be recorded before the policy call");
        assertEquals("true", r.getAttributes().get(ROLLBACK_OWNED_ATTR));
    }

    @Test
    void aNewBusIsDeletedAtOnceWhenThePolicyCallFails() {
        StackResource r = provisionWithARefusedPolicy();

        verify(eventBridgeService).deleteEventBus(BUS, REGION);
        assertEquals("CREATE_FAILED", r.getStatus());
        assertNull(r.getAttributes().get(ROLLBACK_OWNED_ATTR), "somebody may have the name when the rollback comes");
        assertEquals("true", r.getAttributes().get(ROLLBACK_DELETED_ATTR));
    }

    /**
     * rollbackCreatedResources skips any resource whose physicalId is still null, so identity has to
     * be recorded before the policy call. Otherwise a bus that could not be deleted at once stays for good.
     */
    @Test
    void busIsRollbackDeletableWhenThePolicyCallAndItsDeleteFail() {
        doThrow(new AwsException("InternalException", "try again", 500))
                .when(eventBridgeService).deleteEventBus(BUS, REGION);

        StackResource r = provisionWithARefusedPolicy();

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals(BUS, r.getPhysicalId(), "physicalId must be recorded before the policy call");
        assertEquals("true", r.getAttributes().get(ROLLBACK_OWNED_ATTR));
        assertNull(r.getAttributes().get(ROLLBACK_DELETED_ATTR));
    }

    private StackResource provisionWithARefusedPolicy() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenReturn(bus(Instant.parse("2026-01-01T00:00:00Z")));
        doThrow(new AwsException("MalformedPolicyDocumentException", "bad policy", 400))
                .when(eventBridgeService)
                .putPermission(anyString(), any(), any(), any(), any(), anyString(), anyString());

        return provisioner.provision("OrdersBus", "AWS::Events::EventBus", props(true),
                engine(), REGION, "000000000000", "my-stack", null, Map.of());
    }

    @Test
    void adoptedBusIsNotMarkedRollbackOwned() {
        when(eventBridgeService.createEventBus(eq(BUS), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400));
        when(eventBridgeService.describeEventBus(BUS, REGION))
                .thenReturn(bus(Instant.parse("2026-01-01T00:00:00Z")));

        StackResource r = provisionExisting(Map.of());

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertNull(r.getAttributes().get(ROLLBACK_OWNED_ATTR),
                "a bus this stack did not create must not be deleted by rollback");
    }

    private StackResource provisionExisting(Map<String, String> existingAttributes) {
        return provisionExisting(existingAttributes, props(false));
    }

    private StackResource provisionExisting(Map<String, String> existingAttributes,
                                            JsonNode properties) {
        return provisioner.provision("OrdersBus", "AWS::Events::EventBus", properties,
                engine(), REGION, "000000000000", "my-stack", BUS, existingAttributes);
    }

    private JsonNode props(boolean withPolicy) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("Name", BUS);
        if (withPolicy) {
            node.set("Policy", MAPPER.createObjectNode().put("Version", "2012-10-17"));
        }
        return node;
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine("000000000000", REGION, "my-stack",
                "stack/id", Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), MAPPER,
                (Function<String, String>) name -> null);
    }

    private EventBus bus(Instant createdTime) {
        return new EventBus(BUS, "arn:aws:events:" + REGION + ":000000000000:event-bus/" + BUS,
                null, createdTime);
    }
}
