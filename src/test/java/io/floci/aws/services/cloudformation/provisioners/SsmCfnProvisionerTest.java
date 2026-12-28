package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.Parameter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The SSM parameter CFN provisioner in isolation. A create carries the template's tags, and those of
 * its stack, in a put that never overwrites; an update in place removes only the keys the previous template had,
 * keeping tags added outside the template; and a failed stack update puts back what an update in
 * place or a rename changed.
 */
class SsmCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "/app/param";
    private static final String RENAMED = NAME + "-new";
    private static final String TEMPLATE_TAG_KEYS_ATTR = "FlociSsmTemplateTagKeys";
    private static final String ARN = "arn:aws:ssm:us-east-1:000000000000:parameter/app/param";
    private static final String STACK_ID = "arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/1234";
    private static final String STACK_NAME_TAG = "aws:cloudformation:stack-name";
    private static final String STACK_ID_TAG = "aws:cloudformation:stack-id";
    private static final String LOGICAL_ID_TAG = "aws:cloudformation:logical-id";

    private final SsmService ssm = mock(SsmService.class);
    private final SsmCfnProvisioner provisioner = new SsmCfnProvisioner(ssm);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        // Scalar properties and a flat tag map only, so a passthrough engine keeps this isolated.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    /** The context of a resource that a stack with the id {@link #STACK_ID} holds. */
    private static ProvisionContext inAStack(ProvisionContext ctx) {
        when(ctx.engine().stackId()).thenReturn(STACK_ID);
        return ctx;
    }

    /** An update of the parameter the stack holds as {@link #NAME}, which SSM holds as {@code prior}. */
    private ProvisionContext updateCtx(Parameter prior) {
        when(ssm.getParameter(NAME, REGION)).thenReturn(prior);
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), NAME);
    }

    /** As {@link #updateCtx(Parameter)}, from a template that gave the parameter {@code priorProperties}. */
    private ProvisionContext updateCtx(Parameter prior, JsonNode priorProperties) {
        ProvisionContext update = updateCtx(prior);
        return new ProvisionContext(update.engine(), update.region(), update.accountId(), update.stackName(), NAME,
                event -> {}, priorProperties);
    }

    private ProvisionContext updateCtx() {
        return updateCtx(stored("old", Map.of()));
    }

    /** SSM now holds what the update in place wrote: its value, with the settings the write resets. */
    private void afterTheUpdate(Map<String, String> tags) {
        when(ssm.getParameter(NAME, REGION)).thenReturn(stored("v", tags));
    }

    private static Parameter stored(String value, Map<String, String> tags) {
        Parameter parameter = new Parameter(NAME, value, "String");
        parameter.setTags(new HashMap<>(tags));
        return parameter;
    }

    /** The resource as the stack holds it: created with value {@code old} and the given template tag keys. */
    private static StackResource parameter(String physicalId, String templateTagKeys) {
        StackResource r = new StackResource();
        r.setLogicalId("MyParameter");
        r.setResourceType("AWS::SSM::Parameter");
        r.setAttributes(new HashMap<>());
        if (physicalId != null) {
            r.setPhysicalId(physicalId);
            r.getAttributes().putAll(Map.of("Name", physicalId, "Type", "String", "Value", "old", "Arn", ARN));
        }
        if (templateTagKeys != null) {
            r.getAttributes().put(TEMPLATE_TAG_KEYS_ATTR, templateTagKeys);
        }
        return r;
    }

    private ObjectNode props(String... keyValues) {
        ObjectNode props = mapper.createObjectNode()
                .put("Name", NAME)
                .put("Type", "String")
                .put("Value", "v");
        if (keyValues.length > 0) {
            ObjectNode tags = props.putObject("Tags");
            for (int i = 0; i < keyValues.length; i += 2) {
                tags.put(keyValues[i], keyValues[i + 1]);
            }
        }
        return props;
    }

    /** The put of a template with a name, a type, the value {@code v} and at most tags. */
    private static void plainPut(SsmService verified, String name, boolean overwrite, Map<String, String> tags) {
        verified.putParameter(name, "v", "String", null, overwrite, tags, null, null, null, null, null, null, REGION);
    }

    private void neverPut() {
        verify(ssm, never()).putParameter(anyString(), anyString(), anyString(), any(), anyBoolean(), any(), any(),
                any(), any(), any(), any(), any(), anyString());
    }

    private static Map<String, String> visibleAttributes(StackResource r) {
        return r.getAttributes().entrySet().stream()
                .filter(entry -> !entry.getKey().startsWith("__Floci"))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    @Test
    void aCreateInAStackCarriesTheTagsOfTheStackAndRecordsOnlyTheTemplateKeys() {
        StackResource r = parameter(null, null);

        provisioner.provision(r, props("team", "a"), inAStack(ctx()));

        verify(ssm).putParameter(NAME, "v", "String", null, false, Map.of("team", "a", STACK_NAME_TAG, "my-stack",
                STACK_ID_TAG, STACK_ID, LOGICAL_ID_TAG, "MyParameter"),
                null, null, null, null, null, null, REGION);
        assertEquals("team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void anUpdateInAStackWritesTheTagsOfTheStackBesideTheTemplateTags() {
        StackResource r = parameter(NAME, "team");

        provisioner.provision(r, props("team", "b"), inAStack(updateCtx()));

        verify(ssm).addTagsToResource(NAME, Map.of("team", "b"), REGION);
        verify(ssm).addTagsToResource(NAME, Map.of(STACK_NAME_TAG, "my-stack", STACK_ID_TAG, STACK_ID,
                LOGICAL_ID_TAG, "MyParameter"), REGION);
        verify(ssm, never()).removeTagsFromResource(anyString(), any(), anyString());
        assertEquals("team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void aCreateCarriesTheTemplateTagsInAPutThatDoesNotOverwrite() {
        StackResource r = parameter(null, null);

        provisioner.provision(r, props("team", "a", "env", "dev"), ctx());

        plainPut(verify(ssm), NAME, false, Map.of("team", "a", "env", "dev"));
        verify(ssm, never()).addTagsToResource(anyString(), anyMap(), anyString());
        verify(ssm, never()).removeTagsFromResource(anyString(), any(), anyString());
        verify(ssm, never()).getParameter(anyString(), anyString());
        assertEquals("env,team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    private ObjectNode propsWithSettings() {
        return props()
                .put("Description", "a port")
                .put("AllowedPattern", "^[a-z]+$")
                .put("Tier", "Advanced")
                .put("DataType", "hostname")
                .put("Policies", "[{\"Type\":\"Expiration\",\"Version\":\"1.0\"}]");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPutCarriesTheSettingsOfTheTemplate(boolean update) {
        StackResource r = parameter(update ? NAME : null, null);

        provisioner.provision(r, propsWithSettings(), update ? updateCtx() : ctx());

        List<JsonNode> policies = List.of(mapper.createObjectNode().put("Type", "Expiration").put("Version", "1.0"));
        verify(ssm).putParameter(NAME, "v", "String", "a port", update, update ? null : Map.of(), null, "^[a-z]+$",
                "Advanced", policies, "hostname", null, REGION);
    }

    /** The engine resolves an intrinsic that selects {@code AWS::NoValue} to a blank, as this one does. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSettingDroppedWithNoValueIsLeftOutOfThePut(boolean update) {
        StackResource r = parameter(update ? NAME : null, null);
        ObjectNode props = props();
        for (String setting : List.of("Description", "AllowedPattern", "Tier", "DataType", "Policies")) {
            props.putObject(setting).put("Ref", "AWS::NoValue");
        }

        provisioner.provision(r, props, update ? updateCtx() : ctx());

        plainPut(verify(ssm), NAME, update, update ? null : Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "  ", "{\"Type\":\"Expiration\"}"})
    void policiesThatAreNotAJsonArrayFailTheUpdateBeforeItWrites(String policies) {
        StackResource r = parameter(NAME, null);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props().put("Policies", policies), updateCtx()));

        assertEquals("ValidationException", failure.getErrorCode());
        neverPut();
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    /** AWS's handler sends the previous template's settings, and SSM keeps the ones a put does not name. */
    @Test
    void rollingBackAnUpdateLeavesTheDataTypeAndPoliciesThePreviousTemplateDidNotDeclare() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, propsWithSettings(), updateCtx());
        Parameter updated = stored("v", Map.of());
        updated.setDataType("hostname");
        updated.setPolicies(List.of(mapper.createObjectNode().put("Type", "Expiration")));
        when(ssm.getParameter(NAME, REGION)).thenReturn(updated);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ssm).restoreParameter(NAME, "old", "String", null, null, null, null, null, REGION);
    }

    @Test
    void theDescriptionIsStoredOnACreateAndOnAnUpdate() {
        provisioner.provision(parameter(null, null), props().put("Description", "first"), ctx());
        provisioner.provision(parameter(NAME, null), props().put("Description", "second"), updateCtx());

        verify(ssm).putParameter(NAME, "v", "String", "first", false, Map.of(),
                null, null, null, null, null, null, REGION);
        verify(ssm).putParameter(NAME, "v", "String", "second", true, null,
                null, null, null, null, null, null, REGION);
    }

    @Test
    void theAllowedPatternTierPoliciesAndDataTypeAreSentOnACreateAndOnAnUpdate() {
        ObjectNode props = props()
                .put("AllowedPattern", "^v$")
                .put("Tier", "Advanced")
                .put("DataType", "json")
                .put("Policies", "[{\"Type\":\"NoChangeNotification\"}]");
        List<JsonNode> policies = List.of(mapper.createObjectNode().put("Type", "NoChangeNotification"));

        provisioner.provision(parameter(null, null), props, ctx());
        provisioner.provision(parameter(NAME, null), props, updateCtx());

        verify(ssm).putParameter(NAME, "v", "String", null, false, Map.of(),
                null, "^v$", "Advanced", policies, "json", null, REGION);
        verify(ssm).putParameter(NAME, "v", "String", null, true, null,
                null, "^v$", "Advanced", policies, "json", null, REGION);
    }

    @Test
    void policiesThatAreNotAnArrayFailTheResourceBeforeAnythingIsWritten() {
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(parameter(null, null), props().put("Policies", "{}"), ctx()));

        assertEquals("ValidationException", failure.getErrorCode());
        verifyNoInteractions(ssm);
    }

    /**
     * An overwrite without policies keeps the stored ones, so when the previous template declared
     * the data type and the policies, the restore has to clear what the update added.
     */
    @Test
    void rollingBackAnUpdateThatAddedPoliciesAndADataTypeClearsThem() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props().put("DataType", "json").put("Policies", "[{\"Type\":\"Expiration\"}]"),
                updateCtx(stored("old", Map.of()), props().put("DataType", "text").put("Policies", "[]")));
        Parameter updated = stored("v", Map.of());
        updated.setDataType("json");
        updated.setPolicies(List.of(mapper.createObjectNode().put("Type", "Expiration")));
        when(ssm.getParameter(NAME, REGION)).thenReturn(updated);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ssm).restoreParameter(NAME, "old", "String", null, null, null, List.of(), "text", REGION);
    }

    @Test
    void aNameWithSurroundingSpacesIsRecordedAsTheNameSsmStores() {
        StackResource r = parameter(null, null);

        provisioner.provision(r, props().put("Name", " " + NAME + " "), ctx());

        plainPut(verify(ssm), NAME, false, Map.of());
        assertEquals(NAME, r.getPhysicalId());
        assertEquals(NAME, r.getAttributes().get("Name"));
        assertEquals(ARN, r.getAttributes().get("Arn"));
    }

    @Test
    void aPriorPhysicalIdWithSurroundingSpacesIsReplacedByTheStrippedName() {
        String spaced = " " + NAME + " ";
        StackResource r = parameter(spaced, null);
        ProvisionContext create = ctx();
        ProvisionContext update = new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), spaced);

        provisioner.provision(r, props().put("Name", spaced), update);

        verify(ssm, never()).getParameter(anyString(), anyString());
        plainPut(verify(ssm), NAME, false, Map.of());
        verify(ssm, never()).putParameter(anyString(), anyString(), anyString(), any(), eq(true), any(), any(), any(),
                any(), any(), any(), any(), anyString());
        assertEquals(NAME, r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(spaced, provisioner.updateCleanupPhysicalId(r));
        assertFalse(provisioner.retainsFailedUpdateState(r));

        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);
        provisioner.clearUpdate(r);

        assertTrue(cleanup.complete());
        verify(ssm).deleteParameter(spaced, REGION);
        verify(ssm, never()).deleteParameter(NAME, REGION);
    }

    @Test
    void parameterWithoutTagsIsNotTagged() {
        StackResource r = parameter(null, null);

        provisioner.provision(r, props(), ctx());

        plainPut(verify(ssm), NAME, false, Map.of());
        verify(ssm, never()).addTagsToResource(anyString(), anyMap(), anyString());
        verify(ssm, never()).removeTagsFromResource(anyString(), any(), anyString());
        assertFalse(r.getAttributes().containsKey(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void updateRemovesOnlyTheKeyTheTemplateDropped() {
        StackResource r = parameter(NAME, "env,team");

        provisioner.provision(r, props("team", "b"), updateCtx());

        plainPut(verify(ssm), NAME, true, null);
        verify(ssm).removeTagsFromResource(NAME, List.of("env"), REGION);
        verify(ssm).addTagsToResource(NAME, Map.of("team", "b"), REGION);
        assertEquals("team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void updateWithTheTagsPropertyGoneRemovesOnlyTheTemplateKeys() {
        StackResource r = parameter(NAME, "env,team");

        provisioner.provision(r, props(), updateCtx());

        verify(ssm).removeTagsFromResource(eq(NAME),
                argThat(keys -> keys.size() == 2 && keys.containsAll(List.of("team", "env"))), eq(REGION));
        verify(ssm, never()).addTagsToResource(anyString(), anyMap(), anyString());
        assertFalse(r.getAttributes().containsKey(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void updateWithoutRecordedTemplateKeysRemovesNothing() {
        provisioner.provision(parameter(NAME, null), props("team", "b"), updateCtx());

        verify(ssm, never()).removeTagsFromResource(anyString(), any(), anyString());
        verify(ssm).addTagsToResource(NAME, Map.of("team", "b"), REGION);
    }

    /** The snapshot carries the prior value, so it lives under a key Fn::GetAtt cannot name. */
    @Test
    void anUpdateInPlaceKeepsWhatItChangesBeforeItWrites() {
        StackResource r = parameter(NAME, null);

        provisioner.provision(r, props(), updateCtx());

        InOrder order = inOrder(ssm);
        order.verify(ssm).getParameter(NAME, REGION);
        plainPut(order.verify(ssm), NAME, true, null);
        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertEquals(NAME, r.getPhysicalId());
        assertEquals(Map.of("Name", NAME, "Type", "String", "Value", "v", "Arn", ARN), visibleAttributes(r));
    }

    @Test
    void rollingBackAnUpdateInPlaceRestoresTheParameterItsTagsAndItsAttributes() {
        Parameter prior = stored("old", Map.of("team", "a", "env", "dev", "external", "x"));
        prior.setDescription("described outside the stack");
        prior.setAllowedPattern("^[a-z]+$");
        List<JsonNode> policies = List.of(mapper.createObjectNode().put("Type", "Expiration"));
        prior.setPolicies(policies);
        StackResource r = parameter(NAME, "env,team");
        provisioner.provision(r, props("team", "b", "added", "y"), updateCtx(prior, props()
                .put("DataType", "text").put("Policies", "[{\"Type\":\"Expiration\"}]")));
        afterTheUpdate(Map.of("team", "b", "env", "dev", "added", "y", "external", "x"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ssm).restoreParameter(NAME, "old", "String", "described outside the stack", null, "^[a-z]+$",
                policies, "text", REGION);
        verify(ssm).removeTagsFromResource(NAME, List.of("added"), REGION);
        verify(ssm).addTagsToResource(NAME, Map.of("env", "dev", "team", "a"), REGION);
        verify(ssm, never()).addTagsToResource(eq(NAME), argThat(tags -> tags.containsKey("external")), eq(REGION));
        assertEquals(NAME, r.getPhysicalId());
        assertEquals(Map.of("Name", NAME, "Type", "String", "Value", "old", "Arn", ARN,
                TEMPLATE_TAG_KEYS_ATTR, "env,team"), visibleAttributes(r));
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void aRestoreThatFailsKeepsTheSnapshotForTheRetry() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props(), updateCtx());
        afterTheUpdate(Map.of());
        when(ssm.restoreParameter(eq(NAME), eq("old"), eq("String"), any(), any(), any(), any(), any(),
                eq(REGION)))
                .thenThrow(new AwsException("InternalServerError", "simulated", 500))
                .thenReturn(3L);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertEquals("v", r.getAttributes().get("Value"));

        assertTrue(provisioner.rollbackUpdate(r));
        assertFalse(provisioner.retainsFailedUpdateState(r));
        assertEquals("old", r.getAttributes().get("Value"));
    }

    /**
     * A snapshot an earlier update left, as a skipped ContinueUpdateRollback does, describes no
     * update in flight: a provision that fails before it writes leaves nothing to restore, and one
     * that writes snapshots the parameter as it is now.
     */
    @Test
    void aSnapshotAnEarlierUpdateLeftIsDroppedBeforeAnythingElse() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props(), updateCtx(stored("stale", Map.of())));
        StackResource skipped = parameter(NAME, null);
        skipped.getAttributes().put(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR,
                r.getAttributes().get(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR));

        StackResource refused = parameter(NAME, null);
        refused.getAttributes().putAll(skipped.getAttributes());
        assertThrows(AwsException.class, () -> provisioner.provision(refused, props("", "x"), updateCtx()));
        assertFalse(provisioner.retainsFailedUpdateState(refused));

        provisioner.provision(skipped, props(), updateCtx(stored("current", Map.of())));
        afterTheUpdate(Map.of());
        assertTrue(provisioner.rollbackUpdate(skipped));
        verify(ssm).restoreParameter(eq(NAME), eq("current"), eq("String"), any(), any(), any(), any(), any(),
                eq(REGION));
        verify(ssm, never()).restoreParameter(eq(NAME), eq("stale"), anyString(), any(), any(), any(), any(),
                any(), anyString());
    }

    /** AWS's handler checks the parameter exists before an update in place writes it. */
    @Test
    void anUpdateInPlaceOfAParameterDeletedOutsideTheStackFailsBeforeItWrites() {
        when(ssm.getParameter(NAME, REGION)).thenThrow(new AwsException("ParameterNotFound", "gone", 400));
        StackResource r = parameter(NAME, null);
        ProvisionContext create = ctx();
        ProvisionContext update = new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), NAME);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props(), update));

        assertEquals("ParameterNotFound", failure.getErrorCode());
        neverPut();
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    /** A parameter deleted after the update wrote it is not re-created by the rollback, as on AWS. */
    @Test
    void aRestoreOfAParameterDeletedAfterTheUpdateFailsAndKeepsTheSnapshot() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props(), updateCtx());
        when(ssm.getParameter(NAME, REGION)).thenThrow(new AwsException("ParameterNotFound", "gone", 400));

        assertEquals("ParameterNotFound",
                assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r)).getErrorCode());

        verify(ssm, never()).restoreParameter(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                any(), anyString());
        assertTrue(provisioner.retainsFailedUpdateState(r));
    }

    /** An update that failed before its write left nothing to write back, so the rollback adds no version. */
    @Test
    void aRestoreWritesNothingWhenTheParameterStillHoldsItsPriorState() {
        StackResource r = parameter(NAME, "team");
        provisioner.provision(r, props("team", "b"), updateCtx(stored("old", Map.of("team", "a"))));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ssm, never()).restoreParameter(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                any(), anyString());
        verify(ssm).addTagsToResource(NAME, Map.of("team", "a"), REGION);
    }

    /** A stub created nothing, so the parameter that takes over its id is created, not updated. */
    @Test
    void aParameterThatTakesOverAStubIdIsCreated() {
        String stubId = "MyParameter-1a2b3c4d";
        StackResource r = parameter(null, null);
        r.setPhysicalId(stubId);
        r.getAttributes().put("Arn", CfnResourceDispatcher.stubArn("us-east-1", "MyParameter"));
        ProvisionContext create = ctx();
        ProvisionContext update = new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), stubId);
        ObjectNode unnamed = props("team", "a");
        unnamed.remove("Name");

        provisioner.provision(r, unnamed, update);

        verify(ssm, never()).getParameter(anyString(), anyString());
        plainPut(verify(ssm), stubId, false, Map.of("team", "a"));
        assertFalse(provisioner.retainsFailedUpdateState(r));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(ssm).deleteParameter(stubId, REGION);
        assertEquals(stubId, r.getPhysicalId());
    }

    @Test
    void aCommittedUpdateInPlaceSpendsItsSnapshot() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props(), updateCtx());

        assertFalse(provisioner.completeUpdate(r).applicable());

        assertFalse(provisioner.retainsFailedUpdateState(r));
        assertFalse(r.getAttributes().containsKey(CfnRollback.SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR));
    }

    /** A rename never writes the prior parameter, so it neither reads it nor needs it to exist. */
    @Test
    void aRenameCreatesTheReplacementWithoutReadingOrOverwriting() {
        StackResource r = parameter(NAME, "team");

        provisioner.provision(r, props("team", "b").put("Name", RENAMED), updateCtx());

        verify(ssm, never()).getParameter(anyString(), anyString());
        plainPut(verify(ssm), RENAMED, false, Map.of("team", "b"));
        verify(ssm, never()).removeTagsFromResource(anyString(), any(), anyString());
        assertEquals(RENAMED, r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(NAME, provisioner.updateCleanupPhysicalId(r));
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void rollingBackARenameDeletesTheReplacementAndNamesThePriorParameterAgain() {
        StackResource r = parameter(NAME, "team");
        provisioner.provision(r, props("team", "b").put("Name", RENAMED), updateCtx());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ssm).deleteParameter(RENAMED, REGION);
        verify(ssm, never()).deleteParameter(NAME, REGION);
        assertEquals(NAME, r.getPhysicalId());
        assertEquals(Map.of("Name", NAME, "Type", "String", "Value", "old", "Arn", ARN,
                TEMPLATE_TAG_KEYS_ATTR, "team"), visibleAttributes(r));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aCommittedRenameDeletesTheDisplacedParameter() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props().put("Name", RENAMED), updateCtx());

        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);
        provisioner.clearUpdate(r);

        assertTrue(cleanup.complete());
        verify(ssm).deleteParameter(NAME, REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertNull(provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void aReplacingUpdateCannotKeepThePriorParameterName() {
        StackResource r = parameter(NAME, null);
        ProvisionContext current = updateCtx();
        ProvisionContext update = new ProvisionContext(current.engine(), REGION, current.accountId(),
                current.stackName(), NAME, event -> {}, props().put("Name", RENAMED).put("Value", "old"));

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props(), update));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename " + NAME + " and update the stack again.", error.getMessage());
        assertEquals(NAME, r.getPhysicalId());
        neverPut();
        verify(ssm, never()).deleteParameter(anyString(), anyString());
    }

    @Test
    void deleteToleratesOnlyAParameterThatIsAlreadyGone() {
        doThrow(new AwsException("ParameterNotFound", "gone", 400)).when(ssm).deleteParameter(NAME, REGION);
        provisioner.delete("AWS::SSM::Parameter", NAME, REGION);

        doThrow(new AwsException("AccessDeniedException", "denied", 400)).when(ssm).deleteParameter(NAME, REGION);
        assertThrows(AwsException.class, () -> provisioner.delete("AWS::SSM::Parameter", NAME, REGION));
    }

    @Test
    void aResourceWithNothingRecordedHasNoRollback() {
        StackResource r = parameter(NAME, null);

        assertFalse(provisioner.rollbackUpdate(r));
        assertEquals(Set.of("Name", "Type", "Value", "Arn"), r.getAttributes().keySet());
    }

    /**
     * A tag write that fails after the in-place overwrite has already changed the parameter must
     * leave what the rollback needs, so the stack can still put the parameter back.
     */
    @Test
    void aTagWriteThatFailsAfterTheOverwriteLeavesTheSnapshotForTheRollback() {
        StackResource r = parameter(NAME, "team");
        doThrow(new AwsException("AccessDeniedException", "denied", 400))
                .when(ssm).addTagsToResource(NAME, Map.of("team", "new"), REGION);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("team", "new"), updateCtx()));

        assertTrue(provisioner.retainsFailedUpdateState(r));
        afterTheUpdate(Map.of("team", "a"));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(ssm).restoreParameter(eq(NAME), eq("old"), eq("String"), any(), any(), any(), any(), any(),
                eq(REGION));
        assertEquals("old", r.getAttributes().get("Value"));
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    /**
     * A rollback that cannot delete the replacement it created names the prior parameter again but
     * keeps the replacement owed, so the stack delete removes it instead of orphaning it.
     */
    @Test
    void aRollbackWhoseReplacementDeleteFailsKeepsTheReplacementOwedForTheStackDelete() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props().put("Name", RENAMED), updateCtx());
        doThrow(new AwsException("AccessDeniedException", "denied", 400)).when(ssm).deleteParameter(RENAMED, REGION);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals(NAME, r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(RENAMED, provisioner.updateCleanupPhysicalId(r));
        doNothing().when(ssm).deleteParameter(RENAMED, REGION);

        UpdateCleanupResult cleanup = provisioner.completeDeleteCleanup(r);
        provisioner.delete(r, REGION);

        assertTrue(cleanup.complete());
        verify(ssm, times(2)).deleteParameter(RENAMED, REGION);
        verify(ssm).deleteParameter(NAME, REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    /** A displaced parameter whose delete failed stays owed, so the next attempt can still remove it. */
    @Test
    void aDisplacedParameterThatCannotBeDeletedStaysOwedForTheNextAttempt() {
        StackResource r = parameter(NAME, null);
        provisioner.provision(r, props().put("Name", RENAMED), updateCtx());
        doThrow(new AwsException("AccessDeniedException", "denied", 400)).when(ssm).deleteParameter(NAME, REGION);

        UpdateCleanupResult failed = provisioner.completeUpdate(r);
        provisioner.clearUpdate(r);

        assertTrue(failed.applicable());
        assertFalse(failed.complete());
        assertEquals(NAME, failed.previousPhysicalId());
        assertEquals(1, failed.attempts());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(NAME, provisioner.updateCleanupPhysicalId(r));
        assertEquals(RENAMED, r.getPhysicalId());

        doNothing().when(ssm).deleteParameter(NAME, REGION);
        UpdateCleanupResult retried = provisioner.completeUpdate(r);
        provisioner.clearUpdate(r);

        assertTrue(retried.complete());
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertNull(provisioner.updateCleanupPhysicalId(r));
    }
}
