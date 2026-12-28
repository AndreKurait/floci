package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.model.ScheduledAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The scheduled action provisioner over a mocked Redshift scheduled action service. */
class RedshiftScheduledActionCfnProvisionerTest {

    private static final String TYPE = "AWS::Redshift::ScheduledAction";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/scheduler";
    private static final String NIGHTLY = "cron(0 22 * * ? *)";
    private static final String MORNING = "cron(0 6 * * ? *)";
    private static final String SNAPSHOT = RedshiftScheduledActionCfnProvisioner.SNAPSHOT_ATTR;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RedshiftScheduledActionService scheduledActions = mock(RedshiftScheduledActionService.class);
    private final RedshiftScheduledActionCfnProvisioner provisioner =
            new RedshiftScheduledActionCfnProvisioner(scheduledActions, CfnResourceAccesses.unchecked());
    private final CfnResourceAccess access = CfnResourceAccesses.enforcing("""
            {"Statement": [{"Effect": "Allow", "Resource": "*", "Action": "*"}, {"Effect": "Deny",
            "Action": "redshift:PauseCluster", "Resource": "arn:aws:redshift:*:*:cluster:prod"}]}""");
    private final CfnResourceDispatcher checked = new CfnResourceDispatcher(mapper,
            new CloudFormationResourceRegistry(List.of(new RedshiftScheduledActionCfnProvisioner(scheduledActions,
                    access))), mock(CfnDynamicReferences.class), null, access);

    RedshiftScheduledActionCfnProvisionerTest() {
        when(scheduledActions.createScheduledAction(any()))
                .thenAnswer(call -> new ScheduledAction(call.getArgument(0, ScheduledAction.class)));
        when(scheduledActions.restoreScheduledAction(any()))
                .thenAnswer(call -> new ScheduledAction(call.getArgument(0, ScheduledAction.class)));
        when(scheduledActions.upcomingInvocations(any(), eq(5)))
                .thenReturn(List.of(Instant.parse("2026-11-20T22:00:00Z"), Instant.parse("2026-11-21T22:00:00Z")));
    }

    @Test
    void createSetsRefAndEverySchemaAttribute() {
        StackResource resource = resource();

        provisioner.provision(resource, props("nightly", NIGHTLY), create());

        ScheduledAction request = created();
        assertEquals("nightly", request.getScheduledActionName());
        assertEquals(ROLE, request.getIamRole());
        assertEquals(NIGHTLY, request.getSchedule());
        assertEquals(ScheduledAction.PAUSE_CLUSTER, request.getTargetActionType());
        assertEquals("analytics", request.getClusterIdentifier());
        assertTrue(request.isEnabled());
        assertEquals("nightly", resource.getPhysicalId());
        assertEquals(Set.of("State", "NextInvocations"), resource.getAttributes().keySet().stream()
                .filter(attribute -> !attribute.startsWith("__Floci")).collect(Collectors.toSet()));
        assertEquals("ACTIVE", resource.getAttributes().get("State"));
        assertEquals(json("[\"2026-11-20T22:00:00Z\", \"2026-11-21T22:00:00Z\"]"),
                provisioner.attributeValue(TYPE, "NextInvocations", resource.getAttributes().get("NextInvocations")));
    }

    @Test
    void createPassesTheDescriptionTheWindowAndADisabledState() {
        ObjectNode props = props("morning", MORNING)
                .put("ScheduledActionDescription", "resume before work")
                .put("StartTime", "2026-12-01T00:00:00Z")
                .put("EndTime", "2027-01-01T00:00:00Z")
                .put("Enable", false);
        props.putObject("TargetAction").putObject("ResumeCluster").put("ClusterIdentifier", "analytics");
        StackResource resource = resource();

        provisioner.provision(resource, props, create());

        ScheduledAction request = created();
        assertEquals("resume before work", request.getDescription());
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), request.getStartTime());
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"), request.getEndTime());
        assertEquals(ScheduledAction.RESUME_CLUSTER, request.getTargetActionType());
        assertFalse(request.isEnabled());
        assertEquals("DISABLED", resource.getAttributes().get("State"));
    }

    @Test
    void aTemplateTheServiceCannotTakeIsRefusedBeforeItIsCalled() {
        ObjectNode both = props("both", NIGHTLY);
        both.withObject("TargetAction").putObject("ResumeCluster").put("ClusterIdentifier", "analytics");
        ObjectNode noCluster = props("no-cluster", NIGHTLY);
        noCluster.putObject("TargetAction").putObject("PauseCluster");
        ObjectNode unnamed = props("unnamed", NIGHTLY);
        unnamed.remove("ScheduledActionName");

        assertEquals("InvalidScheduledAction", refusal(both));
        assertEquals("ValidationError", refusal(noCluster));
        assertEquals("ValidationError", refusal(props("late", NIGHTLY).put("StartTime", "tomorrow")));
        assertEquals("ValidationError", refusal(unnamed));
        verify(scheduledActions, never()).createScheduledAction(any());
    }

    @Test
    void whichTargetIsSupportedIsLeftForTheServiceToSay() {
        doThrow(new AwsException("ScheduledActionTypeUnsupported", "unsupported", 400))
                .when(scheduledActions).createScheduledAction(any());
        ObjectNode resize = props("resize", NIGHTLY);
        resize.putObject("TargetAction").putObject("ResizeCluster").put("ClusterIdentifier", "analytics");

        assertEquals("ScheduledActionTypeUnsupported", refusal(resize));
        assertEquals("ResizeCluster", created().getTargetActionType());
    }

    @Test
    void anUpdateModifiesTheActionInPlaceWithoutResendingAnUnchangedSchedule() throws Exception {
        stored(action("nightly", NIGHTLY, true));
        when(scheduledActions.modifyScheduledAction(any(), eq(false))).thenReturn(action("nightly", NIGHTLY, false));
        StackResource resource = resource();
        resource.setPhysicalId("nightly");

        provisioner.provision(resource, props("nightly", NIGHTLY).put("Enable", false),
                update("nightly", props("nightly", NIGHTLY)));

        ScheduledAction changes = modified(false);
        assertEquals("nightly", changes.getScheduledActionName());
        assertNull(changes.getSchedule());
        assertEquals(ROLE, changes.getIamRole());
        assertEquals(ScheduledAction.PAUSE_CLUSTER, changes.getTargetActionType());
        verify(scheduledActions, never()).createScheduledAction(any());
        assertEquals("nightly", resource.getPhysicalId());
        assertEquals("DISABLED", resource.getAttributes().get("State"));
    }

    @Test
    void aRolledBackInPlaceUpdateRestoresThePriorActionAndItsAttributes() throws Exception {
        ScheduledAction prior = action("nightly", NIGHTLY, true);
        prior.setDescription("pause at night");
        stored(prior);
        when(scheduledActions.modifyScheduledAction(any(), eq(false))).thenReturn(action("nightly", MORNING, false));
        StackResource resource = resource();
        resource.setPhysicalId("nightly");
        provisioner.provision(resource, props("nightly", MORNING).put("Enable", false),
                update("nightly", props("nightly", NIGHTLY)));
        assertEquals(MORNING, modified(false).getSchedule());
        assertEquals("DISABLED", resource.getAttributes().get("State"));

        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<ScheduledAction> restored = ArgumentCaptor.forClass(ScheduledAction.class);
        verify(scheduledActions).restoreScheduledAction(restored.capture());
        assertEquals("nightly", restored.getValue().getScheduledActionName());
        assertEquals(NIGHTLY, restored.getValue().getSchedule());
        assertEquals("pause at night", restored.getValue().getDescription());
        assertEquals("analytics", restored.getValue().getClusterIdentifier());
        assertTrue(restored.getValue().isEnabled());
        assertEquals("ACTIVE", resource.getAttributes().get("State"));
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateOfAnActionDeletedOutsideTheStackFailsAsNotFound() throws Exception {
        when(scheduledActions.getScheduledAction("nightly"))
                .thenThrow(new AwsException("ScheduledActionNotFound", "gone", 400));
        StackResource resource = resource();
        resource.setPhysicalId("nightly");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("nightly", MORNING), update("nightly", props("nightly", NIGHTLY))));

        assertEquals("ScheduledActionNotFound", failure.getErrorCode());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aNewNameReplacesTheActionAndTheCommittedUpdateDeletesTheOldOne() throws Exception {
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned("nightly"),
                props("renamed", NIGHTLY), update("nightly", props("nightly", NIGHTLY)));

        assertEquals("renamed", created().getScheduledActionName());
        verify(scheduledActions, never()).modifyScheduledAction(any(), any());
        assertEquals("renamed", replaced.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(replaced));
        assertEquals("nightly", provisioner.updateCleanupPhysicalId(replaced));
        verify(scheduledActions, never()).deleteScheduledAction(any());

        provisioner.completeUpdate(replaced);

        verify(scheduledActions).deleteScheduledAction("nightly");
    }

    @Test
    void aRolledBackReplacementDeletesTheNewActionAndNamesTheOldOneAgain() throws Exception {
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned("nightly"),
                props("renamed", NIGHTLY).put("Enable", false), update("nightly", props("nightly", NIGHTLY)));
        assertEquals("DISABLED", replaced.getAttributes().get("State"));

        assertTrue(provisioner.rollbackUpdate(replaced));

        assertEquals("nightly", replaced.getPhysicalId());
        assertEquals("ACTIVE", replaced.getAttributes().get("State"));
        verify(scheduledActions).deleteScheduledAction("renamed");
        verify(scheduledActions, never()).deleteScheduledAction("nightly");
    }

    @Test
    void aStubFromBeforeTheProvisionerExistedBecomesARealAction() throws Exception {
        StackResource stub = resource();
        stub.setPhysicalId("Nightly-0a1b2c3d");
        stub.getAttributes().put("Arn", CfnResourceDispatcher.stubArn(REGION, "Nightly"));

        provisioner.provision(stub, props("nightly", NIGHTLY), update("Nightly-0a1b2c3d", props("nightly", NIGHTLY)));

        assertEquals("nightly", created().getScheduledActionName());
        verify(scheduledActions, never()).modifyScheduledAction(any(), any());
        assertEquals("nightly", stub.getPhysicalId());
    }

    @Test
    void anUpdateThatChangesNothingLeavesTheActionAndHasNothingToUndo() throws Exception {
        StackResource resource = resource();
        provisioner.provision(resource, props("nightly", NIGHTLY), create());

        provisioner.provision(resource, props("nightly", NIGHTLY), update("nightly", props("nightly", NIGHTLY)));

        verify(scheduledActions, never()).modifyScheduledAction(any(), any());
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(scheduledActions, never()).restoreScheduledAction(any());
    }

    @Test
    void aNameInUseFailsTheCreateAsAnyTypesDoes() {
        doThrow(new AwsException("ScheduledActionAlreadyExists", "taken", 400))
                .when(scheduledActions).createScheduledAction(any());

        assertEquals("AlreadyExists", refusal(props("nightly", NIGHTLY)));
    }

    /** A scheduled action needs the right to the operation it runs, on its cluster, where the stack sets either. */
    @ParameterizedTest
    @CsvSource({"PauseCluster, prod, , , false", "PauseCluster, dev, , , true", "ResumeCluster, prod, , , true",
            "PauseCluster, prod, PauseCluster, prod, true", "PauseCluster, prod, PauseCluster, dev, false",
            "PauseCluster, prod, ResumeCluster, prod, false"})
    void aScheduledActionIsCheckedOnTheOperationItRuns(String type, String cluster, String heldType,
                                                       String heldCluster, boolean allowed) {
        when(scheduledActions.getScheduledAction(anyString())).thenReturn(target(heldType, heldCluster));

        StackResource made = provisionChecked(type, cluster, heldType, heldCluster);

        assertEquals(allowed ? "CREATE_COMPLETE" : "CREATE_FAILED", made.getStatus(), made.getStatusReason());
        if (!allowed) {
            assertTrue(made.getStatusReason().contains("is not authorized to perform: redshift:PauseCluster on "
                    + "resource: arn:aws:redshift:us-east-1:000000000000:cluster:prod"), made.getStatusReason());
        }
    }

    /** A rollback that gives the action its former operation needs the right to it as an update does. */
    @ParameterizedTest
    @CsvSource({"PauseCluster, false", "ResumeCluster, true"})
    void aRollbackIsCheckedOnTheOperationItGivesBack(String heldType, boolean allowed) {
        when(scheduledActions.getScheduledAction(anyString())).thenReturn(target(heldType, "prod"));
        StackResource changed = provisionChecked("PauseCluster", "dev", heldType, "prod");
        when(scheduledActions.getScheduledAction(anyString())).thenReturn(target("PauseCluster", "dev"));

        if (allowed) {
            assertTrue(checked.rollbackUpdate(changed));
        } else {
            assertThrows(AwsException.class, () -> checked.rollbackUpdate(changed));
        }
        verify(scheduledActions, times(allowed ? 1 : 0)).restoreScheduledAction(any());
    }

    @Test
    void deleteToleratesOnlyAMissingAction() {
        doThrow(new AwsException("ScheduledActionNotFound", "gone", 400))
                .when(scheduledActions).deleteScheduledAction("gone");
        doThrow(new AwsException("InternalFailure", "broken", 500))
                .when(scheduledActions).deleteScheduledAction("broken");

        assertDoesNotThrow(() -> provisioner.delete(TYPE, "gone", REGION));
        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, "broken", REGION));
    }

    private StackResource provisionChecked(String type, String cluster, String heldType, String heldCluster) {
        when(scheduledActions.modifyScheduledAction(any(), any()))
                .thenAnswer(call -> new ScheduledAction(call.getArgument(0, ScheduledAction.class)));
        return checked.provision("Nightly", TYPE, targeting(type, cluster), CloudFormationTemplateEngine.standalone(
                        ACCOUNT, REGION, "test-stack", mapper, value -> value), REGION, ACCOUNT, "test-stack",
                heldType == null ? null : "nightly", Map.of(), event -> { },
                heldType == null ? null : targeting(heldType, heldCluster), null, null, null, null, null, null);
    }

    private static ScheduledAction target(String type, String cluster) {
        ScheduledAction action = new ScheduledAction();
        action.setScheduledActionName("nightly");
        action.setTargetActionType(type);
        action.setClusterIdentifier(cluster);
        return action;
    }

    private JsonNode targeting(String type, String cluster) {
        return mapper.readTree("""
                {"ScheduledActionName": "nightly", "Schedule": "cron(0 1 * * ? *)",
                "TargetAction": {"%s": {"ClusterIdentifier": "%s"}}}""".formatted(type, cluster));
    }

    private String refusal(ObjectNode props) {
        return assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, create())).getErrorCode();
    }

    private ScheduledAction created() {
        ArgumentCaptor<ScheduledAction> request = ArgumentCaptor.forClass(ScheduledAction.class);
        verify(scheduledActions).createScheduledAction(request.capture());
        return request.getValue();
    }

    private ScheduledAction modified(Boolean enable) {
        ArgumentCaptor<ScheduledAction> changes = ArgumentCaptor.forClass(ScheduledAction.class);
        verify(scheduledActions).modifyScheduledAction(changes.capture(), eq(enable));
        return changes.getValue();
    }

    /** The action the provisioner reads before it modifies it. */
    private void stored(ScheduledAction action) {
        when(scheduledActions.getScheduledAction(action.getScheduledActionName())).thenReturn(action);
    }

    private static ScheduledAction action(String name, String schedule, boolean enabled) {
        ScheduledAction action = new ScheduledAction();
        action.setScheduledActionName(name);
        action.setIamRole(ROLE);
        action.setSchedule(schedule);
        action.setTargetActionType(ScheduledAction.PAUSE_CLUSTER);
        action.setClusterIdentifier("analytics");
        action.setEnabled(enabled);
        return action;
    }

    /** A template's properties: a pause of the {@code analytics} cluster on {@code schedule}. */
    private ObjectNode props(String name, String schedule) {
        ObjectNode props = mapper.createObjectNode()
                .put("ScheduledActionName", name)
                .put("IamRole", ROLE)
                .put("Schedule", schedule);
        props.putObject("TargetAction").putObject("PauseCluster").put("ClusterIdentifier", "analytics");
        return props;
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Nightly");
        resource.setResourceType(TYPE);
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    /** The resource as an earlier create left it. */
    private static StackResource provisioned(String name) {
        StackResource resource = resource();
        resource.setPhysicalId(name);
        resource.getAttributes().put("State", "ACTIVE");
        resource.getAttributes().put("NextInvocations", "");
        return resource;
    }

    private static ProvisionContext create() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "my-stack", null);
    }

    private static ProvisionContext update(String priorPhysicalId, ObjectNode priorProperties) throws Exception {
        return ProvisionContexts.update(REGION, ACCOUNT, "my-stack", priorPhysicalId, priorProperties.toString());
    }
}
