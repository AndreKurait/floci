package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.EventBusV2KeyAuthorizer;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.HashMap;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The EventBridge V2 provisioner in isolation, over a mocked service. */
class EventsV2CfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String BUS = "arn:aws:events:us-east-1:000000000000:event-busv2/orders/abcdefghijklmnopqrstuvwxy";
    private static final String SUBSCRIBER =
            "arn:aws:events:us-east-1:000000000000:subscriber/large/abcdefghijklmnopqrstuvwxy";
    private static final String REPLACEMENT =
            "arn:aws:events:us-east-1:000000000000:subscriber/large/zyxwvutsrqponmlkjihgfedcb";
    private static final Instant NOW = Instant.parse("2026-10-28T12:00:00Z");
    private static final String TARGET = "arn:aws:sqs:us-east-1:000000000000:q";
    private static final String ROLE = "arn:aws:iam::000000000000:role/stack";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final EventBridgeV2Service service = mock(EventBridgeV2Service.class);
    private final ForwardedRequestAuthorizer forwarded = mock(ForwardedRequestAuthorizer.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final EventsV2CfnProvisioner provisioner =
            new EventsV2CfnProvisioner(service, new EventBusV2KeyAuthorizer(forwarded), operationCaller);

    @Test
    void aBusIsCreatedFromItsPropertiesAndSetsRefAndEveryAttribute() throws Exception {
        when(service.createEventBus(any(), eq(REGION), any())).thenReturn(bus("orders"));
        StackResource r = resource(EventsV2CfnProvisioner.EVENT_BUS);

        provisioner.provision(r, json("{\"Name\":\"orders\",\"StorageConfiguration\":{\"RetentionPeriodInDays\":\"30\"},"
                + "\"Tags\":[{\"Key\":\"team\",\"Value\":\"orders\"}]}"), ctx(null));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).createEventBus(request.capture(), eq(REGION), any());
        assertEquals(30, request.getValue().path("StorageConfiguration").path("RetentionPeriodInDays").intValue(),
                "an integer given as a string is the integer the API takes");
        assertEquals("orders", request.getValue().path("Tags").path("team").asString(), "tags are the API's map");
        assertEquals(BUS, r.getPhysicalId());
        assertEquals(BUS, r.getAttributes().get("EventBusArn"));
        assertEquals("ACTIVE", r.getAttributes().get("State"));
        assertEquals(NOW.toString(), r.getAttributes().get("CreationTime"));
        assertEquals(NOW.toString(), r.getAttributes().get("LastModifiedTime"));
    }

    @Test
    void anUpdateKeepingTheBusNameChangesItInPlace() throws Exception {
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.of(bus("orders")));
        when(service.replaceEventBusSettings(eq(BUS), any(), eq(REGION), any())).thenReturn(bus("orders"));

        provisioner.provision(resource(EventsV2CfnProvisioner.EVENT_BUS),
                json("{\"Name\":\"orders\",\"Description\":\"new\"}"), ctx(BUS));

        verify(service).replaceEventBusSettings(eq(BUS), any(), eq(REGION), any());
        verify(service, never()).createEventBus(any(), anyString(), any());
    }

    @Test
    void aBusUnderAKeyIsCheckedForTheStacksOwnCaller() throws Exception {
        when(operationCaller.caller(REGION)).thenReturn(Caller.role(ROLE));
        when(forwarded.decide(any(), any(), anyString(), anyString()))
                .thenReturn(new Decision.Refused("The stack's role may not use the key."));
        when(service.createEventBus(any(), eq(REGION), any())).thenReturn(bus("orders"));

        provisioner.provision(resource(EventsV2CfnProvisioner.EVENT_BUS),
                json("{\"Name\":\"orders\",\"EncryptionConfiguration\":{\"KmsKeyIdentifier\":\"" + KEY + "\"}}"),
                ctx(null));

        ArgumentCaptor<EventBusV2KeyAuthorizer.Checks> checks =
                ArgumentCaptor.forClass(EventBusV2KeyAuthorizer.Checks.class);
        verify(service).createEventBus(any(), eq(REGION), checks.capture());
        AwsException refused = assertThrows(AwsException.class, () -> checks.getValue().create(KEY, BUS));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        verify(forwarded).decide(eq(Caller.role(ROLE)), any(), eq(KEY), eq(BUS));
    }

    @Test
    void rollingBackAnInPlaceBusUpdatePutsBackTheSettingsItHadBefore() throws Exception {
        EventBusV2 before = bus("orders");
        before.setDescription("old");
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.of(before));
        when(service.replaceEventBusSettings(eq(BUS), any(), eq(REGION), any())).thenAnswer(inv -> {
            before.setDescription("new");
            return before;
        });
        when(service.restoreEventBus(any(), eq(REGION))).thenAnswer(inv -> inv.getArgument(0));
        StackResource r = resource(EventsV2CfnProvisioner.EVENT_BUS);
        provisioner.provision(r, json("{\"Name\":\"orders\",\"Description\":\"new\"}"), ctx(BUS));

        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<EventBusV2> restored = ArgumentCaptor.forClass(EventBusV2.class);
        verify(service).restoreEventBus(restored.capture(), eq(REGION));
        assertEquals("old", restored.getValue().getDescription(), "the snapshot is taken before the change");
        assertEquals(BUS, r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(EventsV2CfnProvisioner.UPDATED_PRIOR_ATTR));
    }

    @Test
    void aBusWithoutANameIsAValidationError() {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(EventsV2CfnProvisioner.EVENT_BUS), json("{}"), ctx(null)));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void aSubscriberIsCreatedAndSetsRefAndEveryAttribute() throws Exception {
        when(service.createSubscriber(any(), eq(REGION), any())).thenReturn(subscriber("large", "LATEST"));
        StackResource r = resource(EventsV2CfnProvisioner.SUBSCRIBER);

        provisioner.provision(r, json(subscriberProperties(",\"ResumePosition\":\"LATEST\"")), ctx(null));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).createSubscriber(request.capture(), eq(REGION), any());
        assertEquals("DATA", request.getValue().path("FilterConfiguration").path("Filters").path(0).path("Scope").asString());
        assertFalse(request.getValue().has("ResumePosition"), "the resource type ignores ResumePosition on create");
        assertEquals(SUBSCRIBER, r.getPhysicalId());
        assertEquals(SUBSCRIBER, r.getAttributes().get("SubscriberArn"));
        assertEquals("orders", r.getAttributes().get("BusName"));
        assertEquals(NOW.toString(), r.getAttributes().get("CreationTime"));
        assertEquals(NOW.toString(), r.getAttributes().get("LastModifiedTime"));
    }

    @Test
    void anUpdateKeepingTheSubscribersIdentityChangesItInPlace() throws Exception {
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(subscriber("large", "LATEST")));
        when(service.replaceSubscriberSettings(eq(SUBSCRIBER), any(), eq(REGION), any()))
                .thenReturn(subscriber("large", "LATEST"));

        provisioner.provision(resource(EventsV2CfnProvisioner.SUBSCRIBER),
                json(subscriberProperties(",\"ResumePosition\":\"LATEST\"")), ctx(SUBSCRIBER));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).replaceSubscriberSettings(eq(SUBSCRIBER), request.capture(), eq(REGION), any());
        assertEquals("LATEST", request.getValue().path("ResumePosition").asString());
        verify(service, never()).createSubscriber(any(), anyString(), any());
    }

    @Test
    void anUpdateChangingTheSubscribersNameCreatesItAndLeavesTheOldOneToTheCleanup() throws Exception {
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(subscriber("large", "LATEST")));
        when(service.createSubscriber(any(), eq(REGION), any())).thenReturn(subscriber("renamed", "LATEST"));

        provisioner.provision(resource(EventsV2CfnProvisioner.SUBSCRIBER),
                json(subscriberProperties("").replace("\"large\"", "\"renamed\"")), ctx(SUBSCRIBER));

        verify(service).createSubscriber(any(), eq(REGION), any());
        verify(service, never()).deleteSubscriber(anyString(), anyString());
    }

    /** The target is create-only in the type's schema, so a new one replaces the subscriber. */
    @Test
    void anUpdateChangingTheSubscribersTargetReplacesIt() throws Exception {
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(subscriber("large", "LATEST")));
        when(service.createSubscriber(any(), eq(REGION), any())).thenReturn(subscriber("large", "LATEST"));

        provisioner.provision(resource(EventsV2CfnProvisioner.SUBSCRIBER),
                json(subscriberProperties("").replace(TARGET, TARGET + "-other")), ctx(SUBSCRIBER));

        verify(service, never()).replaceSubscriberSettings(anyString(), any(), anyString(), any());
        verify(service).deleteSubscriber(SUBSCRIBER, REGION);
        verify(service).createSubscriber(any(), eq(REGION), any());
    }

    @Test
    void anUpdateReplacingTheSubscriberUnderItsOwnNameDeletesItBeforeCreatingTheReplacement() throws Exception {
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(subscriber("large", "LATEST")));
        when(service.createSubscriber(any(), eq(REGION), any())).thenReturn(subscriber("large", "LATEST"));

        provisioner.provision(resource(EventsV2CfnProvisioner.SUBSCRIBER),
                json(subscriberProperties(",\"Type\":\"FIFO\"")), ctx(SUBSCRIBER));

        InOrder order = inOrder(service);
        order.verify(service).deleteSubscriber(SUBSCRIBER, REGION);
        order.verify(service).createSubscriber(any(), eq(REGION), any());
    }

    @Test
    void rollingBackASameNameReplacementDeletesTheReplacementAndRecreatesThePriorSubscriber() throws Exception {
        StackResource r = replacedUnderItsOwnName();
        when(service.restoreSubscriber(any(), eq(REGION))).thenAnswer(inv -> inv.getArgument(0));

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(service);
        order.verify(service).deleteSubscriber(REPLACEMENT, REGION);
        ArgumentCaptor<SubscriberV2> restored = ArgumentCaptor.forClass(SubscriberV2.class);
        order.verify(service).restoreSubscriber(restored.capture(), eq(REGION));
        assertEquals(SUBSCRIBER, restored.getValue().getArn());
        assertEquals("UNORDERED", restored.getValue().getType());
        assertEquals(NOW, restored.getValue().getCreationTime());
        assertEquals(SUBSCRIBER, r.getPhysicalId());
        assertEquals(SUBSCRIBER, r.getAttributes().get("SubscriberArn"));
        assertFalse(r.getAttributes().containsKey(EventsV2CfnProvisioner.DELETED_PRIOR_ATTR));
    }

    @Test
    void aRollbackThatCannotRecreateThePriorSubscriberFailsAndKeepsItsSnapshot() throws Exception {
        StackResource r = replacedUnderItsOwnName();
        when(service.restoreSubscriber(any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceNotFoundException", "bus gone", 404));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertTrue(r.getAttributes().containsKey(EventsV2CfnProvisioner.DELETED_PRIOR_ATTR),
                "the snapshot stays for a retried rollback");
    }

    @Test
    void aFailedRestoreKeepsTheFailedStateAndIsRetriedBeforeTheNextUpdate() throws Exception {
        StackResource r = replacedUnderItsOwnName();
        when(service.restoreSubscriber(any(), eq(REGION)))
                .thenThrow(new AwsException("InternalException", "restore unavailable", 500));
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        r.setStatus("UPDATE_FAILED");
        assertTrue(provisioner.retainsFailedUpdateState(r), "the engine must not swap in the pre-update copy");
        assertTrue(provisioner.requiresUpdateRecovery(r));

        SubscriberV2 prior = subscriber("large", "LATEST");
        reset(service);
        when(service.restoreSubscriber(any(), eq(REGION))).thenAnswer(inv -> inv.getArgument(0));
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(prior));
        when(service.replaceSubscriberSettings(eq(SUBSCRIBER), any(), eq(REGION), any())).thenReturn(prior);
        provisioner.provision(r, json(subscriberProperties("")), ctx(SUBSCRIBER));

        InOrder order = inOrder(service);
        order.verify(service).restoreSubscriber(any(), eq(REGION));
        order.verify(service).replaceSubscriberSettings(eq(SUBSCRIBER), any(), eq(REGION), any());
        assertFalse(r.getAttributes().containsKey(EventsV2CfnProvisioner.DELETED_PRIOR_ATTR));
    }

    @Test
    void rollingBackAnInPlaceSubscriberUpdatePutsBackTheSettingsItHadBefore() throws Exception {
        StackResource r = updatedInPlace();
        when(service.restoreSubscriber(any(), eq(REGION))).thenAnswer(inv -> inv.getArgument(0));

        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<SubscriberV2> restored = ArgumentCaptor.forClass(SubscriberV2.class);
        verify(service).restoreSubscriber(restored.capture(), eq(REGION));
        assertEquals("old", restored.getValue().getDescription());
        assertEquals(SUBSCRIBER, r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(EventsV2CfnProvisioner.UPDATED_PRIOR_ATTR));
        verify(service, never()).deleteSubscriber(anyString(), anyString());
    }

    @Test
    void anInPlaceRestoreThatFailsKeepsItsSnapshotForTheNextAttempt() throws Exception {
        StackResource r = updatedInPlace();
        when(service.restoreSubscriber(any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceNotFoundException", "gone", 404));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertTrue(r.getAttributes().containsKey(EventsV2CfnProvisioner.UPDATED_PRIOR_ATTR));
    }

    @Test
    void committingAnInPlaceUpdateDropsTheSnapshot() throws Exception {
        StackResource r = updatedInPlace();
        provisioner.completeUpdate(r);
        assertFalse(r.getAttributes().containsKey(EventsV2CfnProvisioner.UPDATED_PRIOR_ATTR));
    }

    @Test
    void aRollbackOfAnUpdateThatChangedNothingSucceeds() {
        assertTrue(provisioner.rollbackUpdate(resource(EventsV2CfnProvisioner.SUBSCRIBER)));
    }

    /** A subscriber whose description an update changed in place from {@code old}. */
    private StackResource updatedInPlace() throws Exception {
        SubscriberV2 before = subscriber("large", "LATEST");
        before.setDescription("old");
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(before));
        when(service.replaceSubscriberSettings(eq(SUBSCRIBER), any(), eq(REGION), any())).thenAnswer(inv -> {
            before.setDescription("new");
            return before;
        });
        StackResource r = resource(EventsV2CfnProvisioner.SUBSCRIBER);
        provisioner.provision(r, json(subscriberProperties(",\"Description\":\"new\"")), ctx(SUBSCRIBER));
        return r;
    }

    @Test
    void committingASameNameReplacementDropsTheSnapshot() throws Exception {
        StackResource r = replacedUnderItsOwnName();
        provisioner.completeUpdate(r);
        assertFalse(r.getAttributes().containsKey(EventsV2CfnProvisioner.DELETED_PRIOR_ATTR));
    }

    @Test
    void aSameNameReplacementThatFailsToCreateRecreatesThePriorSubscriber() throws Exception {
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(subscriber("large", "LATEST")));
        when(service.createSubscriber(any(), eq(REGION), any()))
                .thenThrow(new AwsException("InvalidInputException", "bad target", 400));
        when(service.restoreSubscriber(any(), eq(REGION))).thenAnswer(inv -> inv.getArgument(0));
        StackResource r = resource(EventsV2CfnProvisioner.SUBSCRIBER);
        r.setPhysicalId(SUBSCRIBER);
        JsonNode properties = json(subscriberProperties(",\"Type\":\"FIFO\""));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, properties, ctx(SUBSCRIBER)));

        assertEquals("InvalidInputException", e.getErrorCode());
        ArgumentCaptor<SubscriberV2> restored = ArgumentCaptor.forClass(SubscriberV2.class);
        verify(service).restoreSubscriber(restored.capture(), eq(REGION));
        assertEquals(SUBSCRIBER, restored.getValue().getArn());
        assertEquals(SUBSCRIBER, r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(EventsV2CfnProvisioner.DELETED_PRIOR_ATTR));
    }

    /** A subscriber resource whose update replaced it under its own name, the prior one deleted first. */
    private StackResource replacedUnderItsOwnName() throws Exception {
        when(service.findSubscriber(SUBSCRIBER, REGION)).thenReturn(Optional.of(subscriber("large", "LATEST")));
        SubscriberV2 replacement = subscriber("large", "LATEST");
        replacement.setArn(REPLACEMENT);
        replacement.setType("FIFO");
        when(service.createSubscriber(any(), eq(REGION), any())).thenReturn(replacement);
        StackResource previous = resource(EventsV2CfnProvisioner.SUBSCRIBER);
        previous.setPhysicalId(SUBSCRIBER);
        StackResource r = ProvisionContexts.provisionUpdate(provisioner, previous,
                json(subscriberProperties(",\"Type\":\"FIFO\"")), ctx(SUBSCRIBER));
        assertEquals(REPLACEMENT, r.getPhysicalId());
        assertTrue(r.getAttributes().containsKey(EventsV2CfnProvisioner.DELETED_PRIOR_ATTR));
        return r;
    }

    @Test
    void aPointInTimeGivenAsAStringIsTheEpochSecondsTheApiTakes() throws Exception {
        when(service.createSubscriber(any(), eq(REGION), any())).thenReturn(subscriber("large", "POINT_IN_TIME"));

        provisioner.provision(resource(EventsV2CfnProvisioner.SUBSCRIBER), json(subscriberProperties(
                ",\"StartingPosition\":\"POINT_IN_TIME\",\"PointInTimeConfiguration\":{\"PointType\":\"TIMESTAMP\","
                        + "\"StartingPoint\":\"1767225600\",\"EndPoint\":1767312000}")), ctx(null));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).createSubscriber(request.capture(), eq(REGION), any());
        JsonNode pointInTime = request.getValue().path("PointInTimeConfiguration");
        assertTrue(pointInTime.path("StartingPoint").isIntegralNumber(), pointInTime.toString());
        assertEquals(1767225600L, pointInTime.path("StartingPoint").longValue());
        assertEquals(1767312000L, pointInTime.path("EndPoint").longValue());
    }

    @Test
    void servesNothingWhileTheEventBridgeV2ServiceIsDisabled() {
        assertFalse(provisioner.serviceDisabled());

        when(service.isDisabled()).thenReturn(true);

        assertTrue(provisioner.serviceDisabled());
        assertEquals("floci.services.eventbridgev2.enabled", provisioner.serviceEnabledFlag());
    }

    @Test
    void deleteToleratesAResourceAlreadyGoneAndPropagatesAnyOtherFailure() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(service).deleteSubscriber(SUBSCRIBER, REGION);
        provisioner.delete(EventsV2CfnProvisioner.SUBSCRIBER, SUBSCRIBER, REGION);

        doThrow(new AwsException("ResourceInUseException", "has subscribers", 409))
                .when(service).deleteEventBus(BUS, REGION);
        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete(EventsV2CfnProvisioner.EVENT_BUS, BUS, REGION));
        assertEquals("ResourceInUseException", e.getErrorCode());
    }

    private String subscriberProperties(String extra) {
        return "{\"Name\":\"large\",\"EventBusArn\":\"" + BUS + "\",\"InvokeConfiguration\":{\"TargetArn\":"
                + "\"" + TARGET + "\",\"RoleArn\":\"arn:aws:iam::000000000000:role/r\"},"
                + "\"FilterConfiguration\":{\"Filters\":[{\"Scope\":\"DATA\",\"Pattern\":\"{}\"}]}" + extra + "}";
    }

    private static EventBusV2 bus(String name) {
        EventBusV2 bus = new EventBusV2();
        bus.setName(name);
        bus.setArn(BUS);
        bus.setState("ACTIVE");
        bus.setCreationTime(NOW);
        bus.setLastModifiedTime(NOW);
        return bus;
    }

    private static SubscriberV2 subscriber(String name, String startingPosition) {
        SubscriberV2 subscriber = new SubscriberV2();
        subscriber.setName(name);
        subscriber.setArn(SUBSCRIBER);
        subscriber.setEventBusArn(BUS);
        subscriber.setType("UNORDERED");
        subscriber.setStartingPosition(startingPosition);
        subscriber.setInvokeConfiguration(MAPPER.createObjectNode().put("TargetArn", TARGET));
        subscriber.setCreationTime(NOW);
        subscriber.setLastModifiedTime(NOW);
        return subscriber;
    }

    @Test
    void aBusThatIsGoneIsCreatedAgainUnderItsKeyOnlyWhenTheStackMayUseIt() throws Exception {
        when(operationCaller.caller(REGION)).thenReturn(Caller.role(ROLE));
        when(forwarded.decide(any(), any(), anyString(), anyString()))
                .thenReturn(new Decision.Refused("The stack's role may not use the key."));
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.empty());
        when(service.createEventBus(any(), eq(REGION), any())).thenReturn(bus("orders"));
        String props = keyed(KEY);

        provisioner.provision(resource(EventsV2CfnProvisioner.EVENT_BUS), json(props), unchanged(BUS, props));

        ArgumentCaptor<EventBusV2KeyAuthorizer.Checks> checks =
                ArgumentCaptor.forClass(EventBusV2KeyAuthorizer.Checks.class);
        verify(service).createEventBus(any(), eq(REGION), checks.capture());
        assertThrows(AwsException.class, () -> checks.getValue().create(KEY, BUS));
    }

    @Test
    void aKeyChangedOutsideTheStackIsPutBackOnlyWhenTheStackMayUseBothKeys() throws Exception {
        String outside = "arn:aws:kms:us-east-1:000000000000:key/outside";
        EventBusV2 current = bus("orders");
        current.setKmsKeyIdentifier(outside);
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.of(current));
        when(operationCaller.caller(REGION)).thenReturn(Caller.role(ROLE));
        when(forwarded.decide(any(), any(), anyString(), anyString()))
                .thenReturn(new Decision.Refused("The stack's role may not use the key."));
        when(service.replaceEventBusSettings(eq(BUS), any(), eq(REGION), any())).thenReturn(current);
        String props = keyed(KEY);

        provisioner.provision(resource(EventsV2CfnProvisioner.EVENT_BUS), json(props), unchanged(BUS, props));

        ArgumentCaptor<EventBusV2KeyAuthorizer.Checks> checks =
                ArgumentCaptor.forClass(EventBusV2KeyAuthorizer.Checks.class);
        verify(service).replaceEventBusSettings(eq(BUS), any(), eq(REGION), checks.capture());
        AwsException refused = assertThrows(AwsException.class,
                () -> checks.getValue().update(outside, KEY, BUS));
        assertEquals("AccessDeniedException", refused.getErrorCode());
    }

    @Test
    void aBusWhoseKeyAndPropertiesAreUnchangedIsNeitherWrittenNorAsked() throws Exception {
        EventBusV2 current = bus("orders");
        current.setKmsKeyIdentifier(KEY);
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.of(current));
        String props = keyed(KEY);

        provisioner.provision(resource(EventsV2CfnProvisioner.EVENT_BUS), json(props), unchanged(BUS, props));

        verify(service, never()).replaceEventBusSettings(any(), any(), any(), any());
        verify(service, never()).createEventBus(any(), any(), any());
        verifyNoInteractions(forwarded);
    }

    @Test
    void aStackThatDropsTheKeyDecryptsWithTheCurrentKeyOrIsRefused() throws Exception {
        EventBusV2 current = bus("orders");
        current.setKmsKeyIdentifier(KEY);
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.of(current));
        when(service.replaceEventBusSettings(eq(BUS), any(), eq(REGION), any())).thenReturn(current);
        when(operationCaller.caller(REGION)).thenReturn(Caller.role(ROLE));
        when(forwarded.decide(any(), any(), anyString(), anyString()))
                .thenReturn(new Decision.Refused("The stack's role may not decrypt the key."));

        provisioner.provision(resource(EventsV2CfnProvisioner.EVENT_BUS), json("{\"Name\":\"orders\"}"),
                withPrior(BUS, keyed(KEY)));

        ArgumentCaptor<EventBusV2KeyAuthorizer.Checks> checks =
                ArgumentCaptor.forClass(EventBusV2KeyAuthorizer.Checks.class);
        verify(service).replaceEventBusSettings(eq(BUS), any(), eq(REGION), checks.capture());
        AwsException refused = assertThrows(AwsException.class, () -> checks.getValue().update(KEY, "", BUS));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        verify(forwarded).decide(eq(Caller.role(ROLE)), any(), eq(KEY), eq(BUS));
    }

    @Test
    void aStackThatCreatesABusUnderAKeyWithoutTheEventsGrantIsRefused() throws Exception {
        when(forwarded.decide(any(), any(), anyString(), anyString())).thenReturn(new Decision.Allowed());
        when(forwarded.decide(argThat((Caller caller) -> caller instanceof Caller.Service), any(), anyString(),
                anyString())).thenReturn(new Decision.Refused("The key's policy does not grant events."));
        when(operationCaller.caller(REGION)).thenReturn(Caller.role(ROLE));
        when(service.createEventBus(any(), eq(REGION), any())).thenReturn(bus("orders"));

        provisioner.provision(resource(EventsV2CfnProvisioner.EVENT_BUS), json(keyed(KEY)), ctx(null));

        ArgumentCaptor<EventBusV2KeyAuthorizer.Checks> checks =
                ArgumentCaptor.forClass(EventBusV2KeyAuthorizer.Checks.class);
        verify(service).createEventBus(any(), eq(REGION), checks.capture());
        AwsException refused = assertThrows(AwsException.class, () -> checks.getValue().create(KEY, BUS));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        verify(forwarded).decide(argThat((Caller caller) -> caller instanceof Caller.Service), any(), eq(KEY), eq(BUS));
    }

    private static String keyed(String key) {
        return "{\"Name\":\"orders\",\"EncryptionConfiguration\":{\"KmsKeyIdentifier\":\"" + key + "\"}}";
    }

    /** An update whose prior properties are {@code props}, so that no property of the bus has changed. */
    private ProvisionContext unchanged(String priorPhysicalId, String props) throws Exception {
        return withPrior(priorPhysicalId, props);
    }

    /** An update whose prior properties are {@code priorProps}, the template being {@code props}. */
    private ProvisionContext withPrior(String priorPhysicalId, String priorProps) throws Exception {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, REGION, "000000000000", "stack", priorPhysicalId, event -> { },
                json(priorProps), null, null, engine, null, null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, REGION, "000000000000", "stack", priorPhysicalId);
    }

    private static StackResource resource(String type) {
        StackResource r = new StackResource();
        r.setLogicalId("Resource");
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private JsonNode json(String value) throws Exception {
        return MAPPER.readTree(value);
    }
}
