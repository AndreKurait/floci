package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service.BusPolicy;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The event bus resource policy provisioner over a mocked EventBridge V2 service, in us-east-1. */
class EventsV2ResourcePolicyCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private static final String BUS = "arn:aws:events:us-east-1:000000000000:event-busv2/orders/abcdefghijklmnopqrstuvwxy";
    private static final String OTHER = "arn:aws:events:us-east-1:000000000000:event-busv2/billing/abcdefghijklmnopqrstuvwxy";
    private static final String SNAPSHOT = CfnRollback.EVENTS_V2_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final String TYPE = "AWS::EventsV2::ResourcePolicy";
    private static final String STORED = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String KEPT = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"s1\"}]}";
    private static final JsonNode POLICY = props(BUS);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final EventBridgeV2Service service = mock(EventBridgeV2Service.class);
    private final CfnResourceAccess access = mock(CfnResourceAccess.class);
    private final EventsV2ResourcePolicyCfnProvisioner provisioner =
            new EventsV2ResourcePolicyCfnProvisioner(service, access);
    private final AwsException refused = new AwsException("AccessDenied", "not authorized to perform", 403);

    @Test
    void aCreateStoresTheTemplatesDocumentCreateOnlyAndExposesTheRevision() {
        busExists(BUS);
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(null, null));

        verify(service).putResourcePolicy(argThat(request -> BUS.equals(request.path("ResourceArn").asString())
                && "NO_POLICY".equals(request.path("ExpectedRevisionId").asString())
                && "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"s1\"}]}"
                        .equals(request.path("PolicyDocument").asString())), eq(REGION));
        assertEquals(BUS, resource.getPhysicalId());
        assertEquals("rev-1", resource.getAttributes().get("RevisionId"));
    }

    @Test
    void aCreateForAMissingBusFailsAsAResourceThatDoesNotExist() {
        when(service.findEventBus(BUS, REGION)).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), POLICY, standalone(null, null)));

        assertEquals("Resource does not exist", refused.getMessage());
        verify(service, never()).putResourcePolicy(any(), anyString());
    }

    @Test
    void aCreateForABusThatHasAPolicyFailsAsAlreadyExists() {
        busExists(BUS);
        when(service.putResourcePolicy(any(), eq(REGION)))
                .thenThrow(new AwsException("ConflictException", "conflict", 409));

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), POLICY, standalone(null, null)));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type '" + TYPE + "' with identifier '" + BUS + "' already exists.",
                refused.getMessage());
    }

    @Test
    void aRevisionIdTheTemplateSetsIsRefusedAsReadOnly() {
        JsonNode stamped = json("{\"EventBusArn\": \"" + BUS + "\", \"PolicyDocument\": {\"Statement\": []},"
                + " \"RevisionId\": \"x\"}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), stamped, standalone(null, null)));

        assertEquals("RevisionId is a ReadOnly property which cannot be specified in the template",
                refused.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void aPolicyDocumentWrittenAsAStringIsRefused() {
        JsonNode text = json("{\"EventBusArn\": \"" + BUS + "\", \"PolicyDocument\": \"{}\"}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), text, standalone(null, null)));

        assertEquals("Property [PolicyDocument] expected type: JSONObject, found: String", refused.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void anUpdateWritesANewRevisionEvenWhenTheStoredFormStaysTheSame() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-2"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(BUS, POLICY));

        verify(service).putResourcePolicy(argThat(request -> request != null
                && "rev-1".equals(request.path("ExpectedRevisionId").asString())), eq(REGION));
        assertEquals("rev-2", resource.getAttributes().get("RevisionId"));
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateWithAnotherDocumentReplacesThePolicyAndARollbackPutsTheStoredOneBack() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", STORED, "rev-1"));
        when(service.putResourcePolicy(argThat(request -> request != null
                && "rev-1".equals(request.path("ExpectedRevisionId").asString())), eq(REGION)))
                .thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-2"));
        when(service.putResourcePolicy(argThat(request -> request != null
                && STORED.equals(request.path("PolicyDocument").asString())), eq(REGION)))
                .thenReturn(new BusPolicy(BUS, "default", STORED, "rev-3"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(BUS, POLICY));

        assertEquals("rev-2", resource.getAttributes().get("RevisionId"));
        assertFalse(provisioner.hasReplacementUpdate(resource), "the same bus updates in place");
        assertEquals(new UpdateCleanupResult(true, true, null, 0, null), provisioner.completeUpdate(resource));

        assertTrue(provisioner.rollbackUpdate(resource));

        assertEquals("rev-3", resource.getAttributes().get("RevisionId"));
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateOfABusWithoutAPolicyCreatesItAndARollbackDeletesIt() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION)))
                .thenThrow(new AwsException("ResourceNotFoundException", "none", 404));
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));
        StackResource resource = resource();

        provisioner.provision(resource, POLICY, standalone(BUS, POLICY));
        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service).deleteResourcePolicy(argThat(request -> BUS.equals(request.path("ResourceArn").asString())),
                eq(REGION));
    }

    @Test
    void anUpdateToAnotherBusCreatesItsPolicyAndOwesTheOldOneADelete() {
        busExists(OTHER);
        when(service.putResourcePolicy(any(), eq(REGION)))
                .thenReturn(new BusPolicy(OTHER, "default", KEPT, "rev-9"));
        StackResource previous = resource();
        previous.setPhysicalId(BUS);

        StackResource resource = ProvisionContexts.provisionUpdate(provisioner, previous, props(OTHER),
                standalone(BUS, POLICY));

        assertEquals(OTHER, resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals(BUS, provisioner.updateCleanupPhysicalId(resource));
        verify(service, never()).getResourcePolicy(any(), anyString());
    }

    @Test
    void aDeleteTakesAMissingPolicyAsDeleted() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(service).deleteResourcePolicy(any(), eq(REGION));

        provisioner.delete(TYPE, BUS, REGION);

        verify(service).deleteResourcePolicy(any(), eq(REGION));
    }

    @Test
    void aDeleteOfAStubFromBeforeThisProvisionerTouchesNothing() {
        provisioner.delete(TYPE, "Pol-0123abcd", REGION);

        verifyNoInteractions(service);
        verifyNoInteractions(access);
    }

    @Test
    void aCreateAsksToPutTheDocumentBeforeItReadsOrWritesAnyBus() {
        busExists(BUS);
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));

        provisioner.provision(resource(), POLICY, standalone(null, null));

        InOrder order = inOrder(access, service);
        order.verify(access).require("events:PutResourcePolicy", putAsk(BUS, KEPT), REGION);
        order.verify(service).findEventBus(BUS, REGION);
        order.verify(service).putResourcePolicy(any(), eq(REGION));
        verify(access, never()).require(eq("events:DeleteResourcePolicy"), any(), any());
    }

    @Test
    void aRefusedCreateTouchesNoBus() {
        doThrow(refused).when(access).require(eq("events:PutResourcePolicy"), any(), any());
        StackResource resource = resource();

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, POLICY, standalone(null, null)));

        assertEquals("AccessDenied", error.getErrorCode());
        verifyNoInteractions(service);
        assertNull(resource.getPhysicalId());
    }

    @Test
    void anUpdateInPlaceAsksToPutOnTheBusOnly() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", STORED, "rev-1"));
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-2"));

        provisioner.provision(resource(), POLICY, standalone(BUS, POLICY));

        InOrder order = inOrder(access, service);
        order.verify(access).require("events:PutResourcePolicy", putAsk(BUS, KEPT), REGION);
        order.verify(service).getResourcePolicy(any(), eq(REGION));
        verify(access, never()).require(eq("events:DeleteResourcePolicy"), any(), any());
    }

    @Test
    void aReplacementAsksToPutOnTheNewBusAndToDeleteOnTheOneItLeavesBeforeAnyRead() {
        busExists(OTHER);
        when(service.putResourcePolicy(any(), eq(REGION)))
                .thenReturn(new BusPolicy(OTHER, "default", KEPT, "rev-9"));

        provisioner.provision(resource(), props(OTHER), standalone(BUS, POLICY));

        InOrder order = inOrder(access, service);
        order.verify(access).require("events:PutResourcePolicy", putAsk(OTHER, KEPT), REGION);
        order.verify(access).require("events:DeleteResourcePolicy", deleteAsk(BUS), REGION);
        order.verify(service).findEventBus(OTHER, REGION);
        order.verify(service).putResourcePolicy(any(), eq(REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"events:DeleteResourcePolicy", "events:PutResourcePolicy"})
    void aReplacementRefusedTheDeleteOnTheOldBusOrThePutOnTheNewOneTouchesNoBus(String refusedOperation) {
        doThrow(refused).when(access).require(eq(refusedOperation), any(), any());
        StackResource resource = resource();

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props(OTHER), standalone(BUS, POLICY)));

        assertEquals("AccessDenied", error.getErrorCode());
        verifyNoInteractions(service);
        assertNull(resource.getPhysicalId());
    }

    /** A stub from before this type had a provisioner names no bus, so leaving it asks for no delete. */
    @Test
    void aReplacementOfAStubAsksNoDelete() {
        busExists(BUS);
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-1"));

        provisioner.provision(resource(), POLICY, standalone("Pol-0123abcd", null));

        verify(access).require("events:PutResourcePolicy", putAsk(BUS, KEPT), REGION);
        verify(access, never()).require(eq("events:DeleteResourcePolicy"), any(), any());
    }

    @Test
    void completingAReplacementAsksToDeleteTheOldBusPolicyBeforeItIsDeleted() {
        StackResource resource = replaced();
        clearInvocations(access, service);

        provisioner.completeUpdate(resource);

        InOrder order = inOrder(access, service);
        order.verify(access).require("events:DeleteResourcePolicy", deleteAsk(BUS), REGION);
        order.verify(service).deleteResourcePolicy(deleteAsk(BUS), REGION);
    }

    @Test
    void aRefusedDeleteOfTheOldBusPolicyKeepsItWhenAReplacementIsCompleted() {
        StackResource resource = replaced();
        clearInvocations(access, service);
        doThrow(refused).when(access).require(eq("events:DeleteResourcePolicy"), any(), any());

        UpdateCleanupResult result = provisioner.completeUpdate(resource);

        assertFalse(result.complete());
        verify(service, never()).deleteResourcePolicy(any(), anyString());
    }

    @Test
    void aRolledBackReplacementAsksToDeleteThePolicyItPutOnTheNewBus() {
        StackResource resource = replaced();
        clearInvocations(access, service);

        assertTrue(provisioner.rollbackUpdate(resource));

        InOrder order = inOrder(access, service);
        order.verify(access).require("events:DeleteResourcePolicy", deleteAsk(OTHER), REGION);
        order.verify(service).deleteResourcePolicy(deleteAsk(OTHER), REGION);
    }

    @Test
    void aRolledBackUpdateAsksToPutTheEarlierPolicyBack() {
        StackResource resource = updatedInPlace();
        clearInvocations(access, service);

        assertTrue(provisioner.rollbackUpdate(resource));

        InOrder order = inOrder(access, service);
        order.verify(access).require("events:PutResourcePolicy", putAsk(BUS, STORED), REGION);
        order.verify(service).putResourcePolicy(any(), eq(REGION));
    }

    @Test
    void aRefusedPutBackKeepsTheSnapshotAndPutsNothing() {
        StackResource resource = updatedInPlace();
        clearInvocations(access, service);
        doThrow(refused).when(access).require(eq("events:PutResourcePolicy"), any(), any());

        AwsException error = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));

        assertEquals("AccessDenied", error.getErrorCode());
        verifyNoInteractions(service);
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aDeleteAsksToDeleteBeforeItTouchesThePolicy() {
        provisioner.delete(TYPE, BUS, REGION);

        InOrder order = inOrder(access, service);
        order.verify(access).require("events:DeleteResourcePolicy", deleteAsk(BUS), REGION);
        order.verify(service).deleteResourcePolicy(deleteAsk(BUS), REGION);
    }

    @Test
    void aRefusedDeleteLeavesThePolicy() {
        doThrow(refused).when(access).require(eq("events:DeleteResourcePolicy"), any(), any());

        AwsException error = assertThrows(AwsException.class, () -> provisioner.delete(TYPE, BUS, REGION));

        assertEquals("AccessDenied", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void servesNothingWhileTheEventBridgeV2ServiceIsDisabled() {
        assertFalse(provisioner.serviceDisabled());

        when(service.isDisabled()).thenReturn(true);

        assertTrue(provisioner.serviceDisabled());
        assertEquals("floci.services.eventbridgev2.enabled", provisioner.serviceEnabledFlag());
    }

    private void busExists(String arn) {
        when(service.findEventBus(arn, REGION)).thenReturn(Optional.of(mock(EventBusV2.class)));
    }

    /** A resource whose policy moved from {@code BUS} to {@code OTHER}, owing the old one a delete. */
    private StackResource replaced() {
        busExists(OTHER);
        when(service.putResourcePolicy(any(), eq(REGION)))
                .thenReturn(new BusPolicy(OTHER, "default", KEPT, "rev-9"));
        StackResource previous = resource();
        previous.setPhysicalId(BUS);
        return ProvisionContexts.provisionUpdate(provisioner, previous, props(OTHER), standalone(BUS, POLICY));
    }

    /** A resource whose policy was changed in place, with the stored one as its snapshot. */
    private StackResource updatedInPlace() {
        busExists(BUS);
        when(service.getResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", STORED, "rev-1"));
        when(service.putResourcePolicy(any(), eq(REGION))).thenReturn(new BusPolicy(BUS, "default", KEPT, "rev-2"));
        StackResource resource = resource();
        provisioner.provision(resource, POLICY, standalone(BUS, POLICY));
        return resource;
    }

    private static ObjectNode putAsk(String busArn, String document) {
        return MAPPER.createObjectNode().put("ResourceArn", busArn).put("PolicyDocument", document);
    }

    private static ObjectNode deleteAsk(String busArn) {
        return MAPPER.createObjectNode().put("ResourceArn", busArn);
    }

    private static JsonNode props(String bus) {
        return json("{\"EventBusArn\": \"" + bus + "\", \"PolicyDocument\": {\"Version\": \"2012-10-17\","
                + " \"Statement\": [{\"Sid\": \"s1\"}]}}");
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Pol");
        resource.setResourceType(TYPE);
        return resource;
    }
}
