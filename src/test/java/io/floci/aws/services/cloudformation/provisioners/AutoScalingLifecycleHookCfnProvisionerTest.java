package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The Auto Scaling lifecycle-hook CFN provisioner in isolation. */
class AutoScalingLifecycleHookCfnProvisionerTest {

    private final AutoScalingService autoScaling = mock(AutoScalingService.class);
    private final AutoScalingLifecycleHookCfnProvisioner provisioner =
            new AutoScalingLifecycleHookCfnProvisioner(autoScaling);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Hook");
        r.setResourceType("AWS::AutoScaling::LifecycleHook");
        r.setAttributes(new HashMap<>());
        return r;
    }

    @Test
    void hookIsPutOnTheGroupAndNamesThePhysicalId() {
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook")
                .put("LifecycleTransition", "autoscaling:EC2_INSTANCE_TERMINATING")
                .put("NotificationTargetARN", "arn:aws:sns:us-east-1:000000000000:drain")
                .put("RoleARN", "arn:aws:iam::000000000000:role/asg-hook")
                .put("NotificationMetadata", "drain-me")
                .put("HeartbeatTimeout", 120)
                .put("DefaultResult", "CONTINUE");

        provisioner.provision(r, props, ctx());

        verify(autoScaling).putLifecycleHook("us-east-1", "the-asg", "the-hook",
                "autoscaling:EC2_INSTANCE_TERMINATING",
                "arn:aws:sns:us-east-1:000000000000:drain",
                "arn:aws:iam::000000000000:role/asg-hook",
                "drain-me", 120, "CONTINUE");
        assertEquals("the-hook", r.getPhysicalId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDroppedTimeoutAndResultGoBackToTheirDefaults(boolean declaredBefore) throws Exception {
        StackResource r = resource();
        r.setPhysicalId("the-hook");
        String before = declaredBefore ? """
                {"AutoScalingGroupName": "the-asg", "LifecycleHookName": "the-hook", "HeartbeatTimeout": 120,
                 "DefaultResult": "CONTINUE", "NotificationMetadata": "drain-me"}
                """ : """
                {"AutoScalingGroupName": "the-asg", "LifecycleHookName": "the-hook"}
                """;

        provisioner.provision(r, mapper.createObjectNode().put("AutoScalingGroupName", "the-asg")
                        .put("LifecycleHookName", "the-hook"),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", "the-hook", before));

        verify(autoScaling).putLifecycleHook("us-east-1", "the-asg", "the-hook", null, null, null, null,
                declaredBefore ? 3600 : null, declaredBefore ? "ABANDON" : null);
    }

    @Test
    void aTimeoutFromAParameterIsResolved() {
        ObjectNode template = mapper.createObjectNode().put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook");
        template.putObject("HeartbeatTimeout").put("Fn::Sub", "120");

        provisioner.provision(resource(), template, ProvisionContexts.standalone(null, null));

        verify(autoScaling).putLifecycleHook("us-east-1", "the-asg", "the-hook", null, null, null, null, 120, null);
    }

    @Test
    void aHeartbeatTimeoutGivenAsAParameterReachesTheHook() {
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook");
        ObjectNode heartbeatRef = props.putObject("HeartbeatTimeout").put("Ref", "Heartbeat");
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();
        when(engine.resolve(heartbeatRef)).thenReturn("120");

        provisioner.provision(resource(), props,
                new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack"));

        verify(autoScaling).putLifecycleHook("us-east-1", "the-asg", "the-hook",
                null, null, null, null, 120, null);
    }

    @Test
    void hookWithoutNameGetsAGeneratedName() {
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "the-asg");

        provisioner.provision(r, props, ctx());

        // <stack>-<logicalId>-<suffix>
        assertEquals("my-stack-Hook", r.getPhysicalId().replaceAll("-[0-9a-f]{12}$", ""));
        assertTrue(r.getPhysicalId().length() <= 255);
        verify(autoScaling).putLifecycleHook("us-east-1", "the-asg", r.getPhysicalId(),
                null, null, null, null, null, null);
    }

    @Test
    void anUnnamedHookKeepsTheNameItsFirstExecutionGenerated() {
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "the-asg");

        provisioner.provision(r, props, ctx());
        String firstName = r.getPhysicalId();
        provisioner.provision(r, props, update(firstName, props));

        // A fresh name on the second pass leaves the first hook on the group, still firing,
        // with nothing in the stack referencing it.
        assertEquals(firstName, r.getPhysicalId());
        verify(autoScaling, times(2)).putLifecycleHook("us-east-1", "the-asg", firstName,
                null, null, null, null, null, null);
    }

    // Catches: a create that puts over a hook already on the group and counts it as the stack's own.
    @Test
    void aCreateNamingAHookAlreadyOnTheGroupIsRefusedBeforeAnythingIsWritten() {
        StackResource r = resource();
        when(autoScaling.describeLifecycleHooks("us-east-1", "the-asg", List.of("the-hook")))
                .thenReturn(List.of(new LifecycleHook()));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook")
                .put("LifecycleTransition", "autoscaling:EC2_INSTANCE_TERMINATING"), ctx()));

        assertEquals("AlreadyExists", e.getErrorCode());
        assertTrue(e.getMessage().contains("the-asg|the-hook"), e.getMessage());
        verify(autoScaling, never()).putLifecycleHook(anyString(), anyString(), anyString(), any(), any(), any(),
                any(), any(), any());
        assertEquals(null, r.getPhysicalId());
        assertEquals(null, r.getAttributes().get("AutoScalingGroupName"));
    }

    // Catches: the stack's own hook refused on its next update because it is on the group.
    @Test
    void anUpdateOfTheHookTheStackMadeIsNotRefused() {
        StackResource r = resource();
        r.setPhysicalId("the-hook");
        when(autoScaling.describeLifecycleHooks(anyString(), anyString(), any()))
                .thenReturn(List.of(new LifecycleHook()));

        provisioner.provision(r, mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook")
                .put("HeartbeatTimeout", 300), update("the-hook", mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg").put("LifecycleHookName", "the-hook")));

        verify(autoScaling).putLifecycleHook(eq("us-east-1"), eq("the-asg"), eq("the-hook"), any(), any(), any(),
                any(), eq(300), any());
        assertEquals("the-hook", r.getPhysicalId());
    }

    @Test
    void aCreateNamingAHookThatIsNotOnTheGroupGoesThrough() {
        StackResource r = resource();

        provisioner.provision(r, mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook"), ctx());

        verify(autoScaling).describeLifecycleHooks("us-east-1", "the-asg", List.of("the-hook"));
        assertEquals("the-hook", r.getPhysicalId());
    }

    @Test
    void anotherHookNameMakesANewHookAndTheUndoDeletesItFromItsGroupOnly() {
        StackResource r = resource();
        ObjectNode first = mapper.createObjectNode().put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "first-hook");
        provisioner.provision(r, first, ctx());

        r = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode()
                .put("AutoScalingGroupName", "other-asg").put("LifecycleHookName", "second-hook"),
                update("first-hook", first));

        assertEquals("second-hook", r.getPhysicalId());
        assertEquals("other-asg", r.getAttributes().get("AutoScalingGroupName"));
        verify(autoScaling).putLifecycleHook("us-east-1", "other-asg", "second-hook", null, null, null, null, null, null);
        verify(autoScaling, never()).deleteLifecycleHook(anyString(), anyString(), anyString());

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("first-hook", r.getPhysicalId());
        assertEquals("the-asg", r.getAttributes().get("AutoScalingGroupName"));
        verify(autoScaling).deleteLifecycleHook("us-east-1", "other-asg", "second-hook");
        verify(autoScaling, never()).deleteLifecycleHookByName(anyString(), anyString());
    }

    @Test
    void aReplacedHookIsDeletedFromTheGroupItWasOn() {
        StackResource r = resource();
        ObjectNode first = mapper.createObjectNode().put("AutoScalingGroupName", "first-asg");
        provisioner.provision(r, first, ctx());
        String name = r.getPhysicalId();

        r = ProvisionContexts.provisionUpdate(provisioner, r,
                mapper.createObjectNode().put("AutoScalingGroupName", "second-asg"), update(name, first));
        assertNotEquals(name, r.getPhysicalId());
        assertTrue(provisioner.completeUpdate(r).complete());

        verify(autoScaling).deleteLifecycleHook("us-east-1", "first-asg", name);
        verify(autoScaling, never()).deleteLifecycleHookByName(anyString(), anyString());
    }

    @Test
    void aNamedHookNeedsAnotherNameToMoveToAnotherGroup() {
        StackResource r = resource();
        ObjectNode first = mapper.createObjectNode().put("AutoScalingGroupName", "first-asg")
                .put("LifecycleHookName", "the-hook");
        provisioner.provision(r, first, ctx());

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("AutoScalingGroupName", "second-asg").put("LifecycleHookName", "the-hook"),
                update("the-hook", first)));

        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing."
                + " Rename the-hook and update the stack again.", e.getMessage());
        assertEquals("first-asg", r.getAttributes().get("AutoScalingGroupName"));
    }

    private static ProvisionContext update(String hookName, ObjectNode previous) {
        return ProvisionContexts.standalone(hookName, previous);
    }

    @Test
    void provisionRecordsTheOwningGroupForDelete() {
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook");

        provisioner.provision(r, props, ctx());

        assertEquals("the-asg", r.getAttributes().get("AutoScalingGroupName"));
    }

    @Test
    void deleteScopesToTheOwningGroup() {
        StackResource r = resource();
        provisioner.provision(r, mapper.createObjectNode()
                .put("AutoScalingGroupName", "the-asg")
                .put("LifecycleHookName", "the-hook"), ctx());

        provisioner.delete(r, "us-east-1");

        // Hook names are unique only within a group; the by-name form would also remove an
        // identically named hook belonging to an unrelated Auto Scaling group.
        verify(autoScaling).deleteLifecycleHook("us-east-1", "the-asg", "the-hook");
        verify(autoScaling, never()).deleteLifecycleHookByName(anyString(), anyString());
    }

    @Test
    void deleteFallsBackToTheNameWhenNoGroupWasRecorded() {
        StackResource r = resource();
        r.setPhysicalId("the-hook");

        provisioner.delete(r, "us-east-1");

        verify(autoScaling).deleteLifecycleHookByName("us-east-1", "the-hook");
        verify(autoScaling, never()).deleteLifecycleHook(anyString(), anyString(), anyString());
    }

    @Test
    void deleteRemovesTheHookByName() {
        provisioner.delete("AWS::AutoScaling::LifecycleHook", "the-hook", "us-east-1");
        verify(autoScaling).deleteLifecycleHookByName("us-east-1", "the-hook");
    }

    @Test
    void deleteWithoutPhysicalIdIsSkipped() {
        provisioner.delete("AWS::AutoScaling::LifecycleHook", null, "us-east-1");
        provisioner.delete("AWS::AutoScaling::LifecycleHook", "  ", "us-east-1");
        verifyNoInteractions(autoScaling);
    }
}
