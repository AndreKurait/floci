package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codepipeline.CodePipelineService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The CodePipeline CFN provisioner in isolation, with the service mocked. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CodePipelineCfnProvisionerTest {

    private final CodePipelineService service = mock(CodePipelineService.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodePipelineCfnProvisioner provisioner =
            new CodePipelineCfnProvisioner(service, mock(RegionResolver.class), mapper);

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "cfn-stack");
    }

    /** The context of an update of {@code priorPhysicalId} that starts from the template with {@code priorProperties}. */
    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "cfn-stack", priorPhysicalId,
                event -> { }, priorProperties);
    }

    /**
     * The context of a rollback that puts the previous properties back, over {@code failedTemplate}, the
     * properties the failed update applied. {@code failedEngine} resolves them; null reads them as they are.
     */
    private ProvisionContext restoringCtx(String priorPhysicalId, JsonNode failedTemplate,
                                          CloudFormationTemplateEngine failedEngine) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "cfn-stack", priorPhysicalId,
                event -> { }, failedTemplate, null, null, failedEngine, null, null, new CfnPassedRoles(null, true),
                null);
    }

    /** Makes the pipeline report the inbound transition of {@code stage} as closed with {@code reason}, or open. */
    private void liveTransition(String stage, boolean closed, String reason) {
        ObjectNode state = mapper.createObjectNode();
        ObjectNode transition = state.putArray("stageStates").addObject().put("stageName", stage)
                .putObject("inboundTransitionState");
        transition.put("enabled", !closed);
        if (reason != null) {
            transition.put("disabledReason", reason);
        }
        when(service.handle(eq("GetPipelineState"), any(), any(), any())).thenReturn(state);
    }

    private ObjectNode gateClosedBy(ObjectNode props, String reason) {
        ObjectNode transition = props.putArray("DisableInboundStageTransitions").addObject().put("StageName", "Gate");
        if (reason != null) {
            transition.put("Reason", reason);
        }
        return props;
    }

    private StackResource resource(String type) {
        StackResource r = new StackResource();
        r.setLogicalId("MyResource");
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ObjectNode pipelineProps(String name) {
        ObjectNode props = mapper.createObjectNode();
        if (name != null) {
            props.put("Name", name);
        }
        props.put("RoleArn", "arn:aws:iam::000000000000:role/cp");
        props.putObject("ArtifactStore").put("Type", "S3").put("Location", "bucket");
        ObjectNode stage = props.putArray("Stages").addObject();
        stage.put("Name", "Gate");
        ObjectNode action = stage.putArray("Actions").addObject();
        action.put("Name", "HumanGate");
        action.putObject("ActionTypeId")
                .put("Category", "Approval").put("Owner", "AWS").put("Provider", "Manual").put("Version", "1");
        action.putObject("Configuration")
                .put("ProjectName", "installer-build").put("Owner", "awslabs");
        return props;
    }

    @Test
    void pipelinePropertiesAreLoweredAndVersionExposedForGetAtt() {
        when(service.handle(eq("CreatePipeline"), any(), eq("us-east-1"), eq("000000000000")))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 1)));
        StackResource r = resource("AWS::CodePipeline::Pipeline");

        provisioner.provision(r, pipelineProps("the-pipeline"), ctx());

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("CreatePipeline"), request.capture(), eq("us-east-1"), eq("000000000000"));
        JsonNode declaration = request.getValue().path("pipeline");
        assertEquals("the-pipeline", declaration.path("name").asString());
        assertEquals("arn:aws:iam::000000000000:role/cp", declaration.path("roleArn").asString());
        assertEquals("S3", declaration.path("artifactStore").path("type").asString());
        JsonNode action = declaration.path("stages").get(0).path("actions").get(0);
        assertEquals("Approval", action.path("actionTypeId").path("category").asString());
        // Configuration keys are provider-defined strings the executors match verbatim —
        // they must survive the PascalCase→camelCase transform untouched.
        assertEquals("installer-build", action.path("configuration").path("ProjectName").asString());
        assertEquals("awslabs", action.path("configuration").path("Owner").asString());

        assertEquals("the-pipeline", r.getPhysicalId());
        assertEquals("1", r.getAttributes().get("Version"));
    }

    @Test
    void pipelineWithoutNameGetsGeneratedPhysicalName() {
        when(service.handle(eq("CreatePipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 1)));
        StackResource r = resource("AWS::CodePipeline::Pipeline");

        provisioner.provision(r, pipelineProps(null), ctx());

        assertTrue(r.getPhysicalId().startsWith("cfn-stack-MyResource-"));
    }

    @Test
    void existingPhysicalIdRoutesToUpdatePipeline() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("the-pipeline");

        provisioner.provision(r, pipelineProps("the-pipeline"), ctx());

        verify(service).handle(eq("UpdatePipeline"), any(), eq("us-east-1"), eq("000000000000"));
        assertEquals("2", r.getAttributes().get("Version"));
    }

    @Test
    void disabledInboundTransitionsAreApplied() {
        when(service.handle(eq("CreatePipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 1)));
        ObjectNode props = pipelineProps("gated");
        props.putArray("DisableInboundStageTransitions").addObject()
                .put("StageName", "Gate").put("Reason", "hold");
        StackResource r = resource("AWS::CodePipeline::Pipeline");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("DisableStageTransition"), request.capture(), any(), any());
        assertEquals("Gate", request.getValue().path("stageName").asString());
        assertEquals("hold", request.getValue().path("reason").asString());
    }

    @Test
    void webhookExposesUrlForGetAtt() {
        when(service.handle(eq("PutWebhook"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("webhook", mapper.createObjectNode()
                        .put("url", "http://localhost:4566/codepipeline/webhooks/hook")));
        when(service.handle(eq("ListWebhooks"), any(), any(), any())).thenReturn(mapper.createObjectNode());
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "hook");
        props.put("TargetPipeline", "the-pipeline");
        props.put("TargetAction", "Source");
        StackResource r = resource("AWS::CodePipeline::Webhook");

        provisioner.provision(r, props, ctx());

        assertEquals("hook", r.getPhysicalId());
        assertEquals("http://localhost:4566/codepipeline/webhooks/hook", r.getAttributes().get("Url"));
    }

    @Test
    void customActionTypeBuildsCompositePhysicalId() {
        when(service.handle(eq("CreateCustomActionType"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode());
        ObjectNode props = mapper.createObjectNode();
        props.put("Category", "Build");
        props.put("Provider", "MyBuilder");
        props.put("Version", "2");
        StackResource r = resource("AWS::CodePipeline::CustomActionType");

        provisioner.provision(r, props, ctx());

        assertEquals("Build|Custom|MyBuilder|2", r.getPhysicalId());
    }

    @Test
    void customActionTypeIdentityChangeCreatesNewAndLeavesTheOldToTheCleanup() {
        when(service.handle(eq("CreateCustomActionType"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode());
        ObjectNode props = mapper.createObjectNode();
        props.put("Category", "Build");
        props.put("Provider", "MyBuilder");
        props.put("Version", "3");
        StackResource r = resource("AWS::CodePipeline::CustomActionType");
        // Previously provisioned under Version "2" — an update to Version "3" changes identity.
        r.setPhysicalId("Build|Custom|MyBuilder|2");

        provisioner.provision(r, props, ctx());

        verify(service).handle(eq("CreateCustomActionType"), any(), eq("us-east-1"), eq("000000000000"));
        verify(service, never()).handle(eq("DeleteCustomActionType"), any(), any(), any());
        assertEquals("Build|Custom|MyBuilder|3", r.getPhysicalId());
    }

    @Test
    void removedTransitionRestrictionIsReEnabledOnUpdate() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        // Previously deployed by this stack with "Gate" disabled; this update's template no
        // longer lists it, so it must be re-enabled (tracked via the stack-owned attribute,
        // never an externally-disabled stage this resource never claimed).
        ObjectNode props = pipelineProps("gated");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "Gate");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("EnableStageTransition"), request.capture(), eq("us-east-1"), eq("000000000000"));
        assertEquals("Gate", request.getValue().path("stageName").asString());
    }

    // Catches: a rollback that replays the previous properties started from the resource's own record of
    // what it disabled, which names the stages before the failed update, so a stage the failed update
    // disabled stayed disabled after the rollback.
    @Test
    void replayEnablesAStageTheFailedUpdateDisabled() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        ObjectNode failedTemplate = gateClosedBy(pipelineProps("gated"), "hold");
        liveTransition("Gate", true, "hold");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, pipelineProps("gated"), restoringCtx("gated", failedTemplate, null));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("EnableStageTransition"), request.capture(), eq("us-east-1"), eq("000000000000"));
        assertEquals("Gate", request.getValue().path("stageName").asString());
    }

    // Catches: with rollback disabled a failed update left the stage it had closed closed, and the next update,
    // whose template closes none, found no record of it and left it closed, too.
    @Test
    void theUpdateAfterAFailedOneOpensAStageThatOneClosed() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        ObjectNode failedTemplate = gateClosedBy(pipelineProps("gated"), "hold");
        liveTransition("Gate", true, "hold");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, pipelineProps("gated"),
                ProvisionContexts.afterAFailedUpdate(ProvisionContexts.standalone("gated", failedTemplate)));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("EnableStageTransition"), request.capture(), any(), any());
        assertEquals("Gate", request.getValue().path("stageName").asString());
    }

    // Catches: a replay that opened every stage the failed template listed also opened one an operator had
    // closed by hand before the update, which a waiting execution then went through. The update leaves such a
    // stage as the operator closed it, so its reason is not the one the failed template gave.
    @Test
    void replayLeavesClosedAStageAnOperatorClosedBeforeTheFailedUpdate() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        ObjectNode failedTemplate = gateClosedBy(pipelineProps("gated"), "hold");
        liveTransition("Gate", true, "closed by hand for a freeze");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, pipelineProps("gated"), restoringCtx("gated", failedTemplate, null));

        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
        verify(service, never()).handle(eq("DisableStageTransition"), any(), any(), any());
        assertEquals("", r.getAttributes().get("__FlociCodePipelineDisabledStages"));
    }

    // Catches: a replay that could not read the transitions guessed, and opened a stage it could not tell
    // the failed update's own from an operator's.
    @Test
    void replayLeavesClosedAStageWhoseTransitionItCannotRead() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        when(service.handle(eq("GetPipelineState"), any(), any(), any()))
                .thenThrow(new IllegalStateException("unreadable"));
        ObjectNode failedTemplate = gateClosedBy(pipelineProps("gated"), "hold");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, pipelineProps("gated"), restoringCtx("gated", failedTemplate, null));

        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
    }

    // Catches: a replay that read the failed template as it was written saw no list where the list, or a stage
    // name in it, came from Fn::If or Ref, and left the stage the failed update closed closed.
    @Test
    void replayReadsTheFailedTemplatesTransitionsWithTheEngineOfItsDeployment() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        ObjectNode failedTemplate = pipelineProps("gated");
        failedTemplate.putObject("DisableInboundStageTransitions").putArray("Fn::If")
                .add("Hold").add("never read as it is");
        CloudFormationTemplateEngine failedEngine = mock(CloudFormationTemplateEngine.class);
        when(failedEngine.resolveNode(any())).thenAnswer(inv -> gateClosedBy(pipelineProps("gated"), "hold"));
        liveTransition("Gate", true, "hold");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, pipelineProps("gated"), restoringCtx("gated", failedTemplate, failedEngine));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("EnableStageTransition"), request.capture(), eq("us-east-1"), eq("000000000000"));
        assertEquals("Gate", request.getValue().path("stageName").asString());
    }

    // Catches: a rollback that continues, which has no failed template, opened a stage it knew nothing of.
    @Test
    void aContinuedRollbackOpensNoStageTheRecordDoesNotName() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        liveTransition("Gate", true, "hold");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, pipelineProps("gated"), restoringCtx("gated", null, null));

        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
    }

    // Catches: an update that closed a stage an operator had already closed wrote its own reason over the
    // operator's and recorded the stage as the stack's, so a later update or a rollback opened it.
    @Test
    void anUpdateLeavesAStageAnOperatorClosedAsItIsAndDoesNotRecordIt() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        liveTransition("Gate", true, "closed by hand for a freeze");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, gateClosedBy(pipelineProps("gated"), "hold"), ctx());

        verify(service, never()).handle(eq("DisableStageTransition"), any(), any(), any());
        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
        assertEquals("", r.getAttributes().get("__FlociCodePipelineDisabledStages"));
    }

    @Test
    void anUpdateClosesAnOpenStageAndRecordsIt() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        liveTransition("Gate", false, null);
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, gateClosedBy(pipelineProps("gated"), "hold"), ctx());

        verify(service).handle(eq("DisableStageTransition"), any(), any(), any());
        assertEquals("Gate", r.getAttributes().get("__FlociCodePipelineDisabledStages"));
    }

    // Catches: an update that dropped a stage the stack had held closed asked to open the stage that was no
    // longer there, which the service refuses, and the update failed.
    @Test
    void anUpdateDoesNotOpenAStageThePipelineNoLongerHas() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "Removed");

        provisioner.provision(r, pipelineProps("gated"), ctx());

        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
        assertEquals("", r.getAttributes().get("__FlociCodePipelineDisabledStages"));
    }

    // Catches: an update that opened the gates it dropped before it closed the new ones. A new entry for a stage
    // the pipeline does not have is refused, the update fails, the rollback does not replay the failed resource,
    // and the dropped gate stayed open although the update never completed.
    @Test
    void aRefusedNewEntryLeavesTheDroppedGateAsItWas() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        when(service.handle(eq("DisableStageTransition"), any(), any(), any()))
                .thenThrow(new AwsException("StageNotFoundException", "Stage not found: Missing", 400));
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "Gate");
        ObjectNode props = pipelineProps("gated");
        props.putArray("DisableInboundStageTransitions").addObject()
                .put("StageName", "Missing").put("Reason", "hold");

        AwsException refused = Assertions.assertThrows(AwsException.class,
                () -> provisioner.provision(r, props, ctx()));

        assertEquals("StageNotFoundException", refused.getErrorCode());
        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
        assertEquals("Gate", r.getAttributes().get("__FlociCodePipelineDisabledStages"));
    }

    @Test
    void aDroppedGateIsOpenedOnlyAfterTheNewOnesAreClosed() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "Gate");
        ObjectNode props = pipelineProps("gated");
        ((ArrayNode) props.get("Stages")).addObject().put("Name", "Release");
        props.putArray("DisableInboundStageTransitions").addObject()
                .put("StageName", "Release").put("Reason", "hold");

        provisioner.provision(r, props, ctx());

        InOrder order = inOrder(service);
        order.verify(service).handle(eq("DisableStageTransition"),
                argThat(n -> "Release".equals(n.path("stageName").asString())), any(), any());
        order.verify(service).handle(eq("EnableStageTransition"),
                argThat(n -> "Gate".equals(n.path("stageName").asString())), any(), any());
        assertEquals("Release", r.getAttributes().get("__FlociCodePipelineDisabledStages"));
    }

    // Catches: a replay that enabled every stage the failed update disabled also enabled one the previous
    // template keeps disabled, so a stage held back by the stack was opened by its own rollback.
    @Test
    void replayLeavesAloneAStageTheFailedUpdateDisabledThatThePreviousTemplateKeepsDisabled() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        ObjectNode failedTemplate = gateClosedBy(pipelineProps("gated"), null);
        ObjectNode previousTemplate = gateClosedBy(pipelineProps("gated"), "hold");
        liveTransition("Gate", true, "Disabled by CloudFormation");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "Gate");

        provisioner.provision(r, previousTemplate, restoringCtx("gated", failedTemplate, null));

        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
        verify(service).handle(eq("DisableStageTransition"), any(), any(), any());
    }

    // Catches: a replay that enabled a stage only the failed update had asked EnableStageTransition for a stage
    // the replayed pipeline no longer has, which the service refuses, and the rollback failed.
    @Test
    void replayDoesNotEnableAStageThePreviousTemplateNoLongerHas() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 3)));
        ObjectNode failedTemplate = pipelineProps("gated");
        failedTemplate.putArray("DisableInboundStageTransitions").addObject().put("StageName", "AddedByTheUpdate");
        liveTransition("AddedByTheUpdate", true, "Disabled by CloudFormation");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, pipelineProps("gated"), restoringCtx("gated", failedTemplate, null));

        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
    }

    @Test
    void registerWithThirdPartyReadsResolvedValueNotRawIntrinsic() {
        when(service.handle(eq("PutWebhook"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("webhook",
                        mapper.createObjectNode().put("url", "http://localhost/hook")));
        when(service.handle(eq("ListWebhooks"), any(), any(), any())).thenReturn(mapper.createObjectNode());
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "hook");
        props.put("TargetPipeline", "the-pipeline");
        props.put("TargetAction", "Source");
        // Simulate an unresolved intrinsic (e.g. Fn::If) that only resolves to true —
        // raw props must never be consulted directly for this boolean.
        props.putObject("RegisterWithThirdParty").put("Fn::If", "SomeCondition");
        StackResource r = resource("AWS::CodePipeline::Webhook");
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> {
            ObjectNode resolved = ((ObjectNode) inv.getArgument(0)).deepCopy();
            resolved.put("RegisterWithThirdParty", true);
            return resolved;
        });
        ProvisionContext ctx = new ProvisionContext(engine, "us-east-1", "000000000000", "cfn-stack");

        provisioner.provision(r, props, ctx);

        verify(service).handle(eq("RegisterWebhookWithThirdParty"), any(), any(), any());
    }

    @Test
    void externallyDisabledStageIsNeverReEnabled() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        // This stack has run the tracking code since it was created and never disabled "Gate"
        // itself (empty, non-null attribute) -- some outside actor (a manual gate, a human)
        // disabled it, and an unrelated update must not touch it.
        ObjectNode props = pipelineProps("gated");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");
        r.getAttributes().put("__FlociCodePipelineDisabledStages", "");

        provisioner.provision(r, props, ctx());

        verify(service, never()).handle(eq("EnableStageTransition"), any(), any(), any());
    }

    @Test
    void legacyResourcePredatingTrackingAttributeReconcilesAllDeclaredStages() {
        when(service.handle(matches("(Get|Update)Pipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 2)));
        // A resource stored by a provisioner version predating DISABLED_STAGES_ATTR has no
        // tracking attribute at all -- the very first post-upgrade update must still reconcile
        // (fall back to every declared stage) instead of leaving a removed entry stuck disabled.
        ObjectNode props = pipelineProps("gated");
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("gated");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("EnableStageTransition"), request.capture(), eq("us-east-1"), eq("000000000000"));
        assertEquals("Gate", request.getValue().path("stageName").asString());
    }

    @Test
    void failedTransitionReconciliationDeletesTheNewlyCreatedReplacementPipeline() {
        when(service.handle(eq("CreatePipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 1)));
        when(service.handle(eq("DisableStageTransition"), any(), any(), any()))
                .thenThrow(new RuntimeException("boom"));
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("old-name");
        ObjectNode props = pipelineProps("new-name");
        props.putArray("DisableInboundStageTransitions").addObject()
                .put("StageName", "Gate").put("Reason", "hold");

        RuntimeException thrown = Assertions.assertThrows(RuntimeException.class,
                () -> provisioner.provision(r, props, ctx()));
        assertEquals("boom", thrown.getMessage());

        ArgumentCaptor<JsonNode> deleteRequest = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("DeletePipeline"), deleteRequest.capture(), any(), any());
        assertEquals("new-name", deleteRequest.getValue().path("name").asString());
        // The old pipeline must survive an aborted replacement -- it's still the resource
        // CloudFormation will keep tracking after reverting this failed update.
        verify(service, never()).handle(eq("DeletePipeline"),
                argThat(n -> "old-name".equals(n.path("name").asString())), any(), any());
    }

    @Test
    void pipelineRenameReplacesRatherThanUpdatingWrongResource() {
        when(service.handle(eq("CreatePipeline"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("pipeline",
                        mapper.createObjectNode().put("version", 1)));
        StackResource r = resource("AWS::CodePipeline::Pipeline");
        r.setPhysicalId("old-name");

        provisioner.provision(r, pipelineProps("new-name"), ctx());

        verify(service, never()).handle(eq("UpdatePipeline"), any(), any(), any());
        ArgumentCaptor<JsonNode> createRequest = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("CreatePipeline"), createRequest.capture(), any(), any());
        assertEquals("new-name", createRequest.getValue().path("pipeline").path("name").asString());
        verify(service, never()).handle(eq("DeletePipeline"), any(), any(), any());
        assertEquals("new-name", r.getPhysicalId());
    }

    @Test
    void webhookRenameLeavesTheOldNameToTheCleanupInsteadOfOrphaningIt() {
        StackResource r = renamedWebhook(mapper.createObjectNode());

        verify(service, never()).handle(eq("DeleteWebhook"), any(), any(), any());
        assertEquals("new-hook", r.getPhysicalId());
        assertEquals("old-hook", provisioner.updateCleanupPhysicalId(r));

        provisioner.completeUpdate(r);

        assertEquals(List.of("old-hook"), deletedWebhooks());
    }

    @ParameterizedTest
    @CsvSource({"Pipeline, DeletePipeline, app", "Webhook, DeleteWebhook, hook",
        "CustomActionType, DeleteCustomActionType, Build|Custom|Own|1"})
    void aDeleteThatFailsIsReported(String type, String action, String id) {
        AwsException failure = new AwsException("InternalFailure", "try again", 500);
        when(service.handle(eq(action), any(), any(), any())).thenThrow(failure);

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::CodePipeline::" + type, id, "us-east-1"));

        assertEquals(failure, thrown);
    }

    @Test
    void rolledBackWebhookRenameDeletesTheNewWebhook() {
        StackResource r = renamedWebhook(mapper.createObjectNode());

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("old-hook", r.getPhysicalId());
        assertEquals(List.of("new-hook"), deletedWebhooks());
    }

    @Test
    void anUpdateOfAWebhookKeepsTheTagsGivenOutsideTheStack() {
        String arn = "arn:aws:codepipeline:us-east-1:000000000000:webhook:hook";
        when(service.handle(eq("PutWebhook"), any(), any(), any())).thenReturn(mapper.createObjectNode());
        when(service.storedTags(arn)).thenReturn(Map.of("stack", "old", "outside", "yes"));
        StackResource r = resource("AWS::CodePipeline::Webhook");
        r.setPhysicalId("hook");
        TagFixtures.gave(r, "stack");
        ObjectNode props = mapper.createObjectNode().put("Name", "hook").put("TargetPipeline", "other");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "red");

        provisioner.provision(r, props, new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1",
                "000000000000", "cfn-stack", "hook"));

        ArgumentCaptor<JsonNode> put = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).handle(eq("PutWebhook"), put.capture(), any(), any());
        assertTrue(put.getValue().path("webhook").path("tags").isMissingNode());
        assertEquals(2, put.getValue().path("tags").size());
        verify(service).handle(eq("UntagResource"), argThat(request ->
                "[\"stack\"]".equals(request.path("tagKeys").toString())), any(), any());
        verify(service).handle(eq("TagResource"), argThat(request ->
                "[{\"key\":\"team\",\"value\":\"red\"}]".equals(request.path("tags").toString())), any(), any());
    }

    // Catches: a create or a rename that writes over a webhook of the name, because PutWebhook takes one that is in use.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWebhookSomebodyElseMadeIsNotWrittenOver(boolean renamed) {
        ObjectNode secondPage = mapper.createObjectNode();
        secondPage.putArray("webhooks").addObject().putObject("definition").put("name", "new-hook");
        when(service.handle(eq("ListWebhooks"), argThat(n -> n != null && n.has("nextToken")), any(), any()))
                .thenReturn(secondPage);
        ObjectNode firstPage = mapper.createObjectNode().put("nextToken", "1");
        firstPage.putArray("webhooks").addObject().putObject("definition").put("name", "old-hook");
        when(service.handle(eq("ListWebhooks"), argThat(n -> n != null && !n.has("nextToken")), any(), any()))
                .thenReturn(firstPage);
        StackResource r = resource("AWS::CodePipeline::Webhook");
        r.setPhysicalId(renamed ? "old-hook" : null);
        ObjectNode props = mapper.createObjectNode().put("Name", "new-hook");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props, renamed ? ctx("old-hook", null) : ctx()));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type 'AWS::CodePipeline::Webhook' with identifier 'new-hook' already exists.",
                refused.getMessage());
        assertEquals(renamed ? "old-hook" : null, r.getPhysicalId());
        verify(service, never()).handle(eq("PutWebhook"), any(), any(), any());
    }

    private StackResource renamedWebhook(ObjectNode webhooks) {
        when(service.handle(eq("ListWebhooks"), argThat(n -> n != null && !n.has("nextToken")), any(), any()))
                .thenReturn(webhooks);
        when(service.handle(eq("PutWebhook"), any(), any(), any()))
                .thenReturn(mapper.createObjectNode().set("webhook",
                        mapper.createObjectNode().put("url", "http://localhost/new-hook")));
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "new-hook");
        props.put("TargetPipeline", "the-pipeline");
        props.put("TargetAction", "Source");
        StackResource r = resource("AWS::CodePipeline::Webhook");
        r.setPhysicalId("old-hook");
        provisioner.provision(r, props, ctx("old-hook", null));
        return r;
    }

    private List<String> deletedWebhooks() {
        return Mockito.mockingDetails(service).getInvocations().stream()
                .filter(call -> "DeleteWebhook".equals(call.getArgument(0)))
                .map(call -> call.<JsonNode>getArgument(1).path("name").asString()).toList();
    }
}
