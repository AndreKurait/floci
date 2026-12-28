package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.SuspendedState;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Application Auto Scaling CFN provisioner in isolation. The cases that matter are the
 * composite target id, since that is both {@code Ref} and the link a policy follows to its target,
 * and that the policy configuration blocks survive the trip from template to service unchanged.
 */
class ApplicationAutoScalingCfnProvisionerTest {

    private static final String TARGET_ID = "service/my-cluster/my-service|ecs:service:DesiredCount|ecs";

    private final ApplicationAutoScalingService service = mock(ApplicationAutoScalingService.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ApplicationAutoScalingCfnProvisioner provisioner =
            new ApplicationAutoScalingCfnProvisioner(service, mapper);

    /** Stands in for the template's parameters, so {"Ref": "TargetCpu"} has something to become. */
    private static final Map<String, String> REFS = Map.of("TargetCpu", "70", "Env", "prod", "Suspend", "true");

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = resolveNode(inv.getArgument(0));
            return node == null || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> resolveNode(inv.getArgument(0)));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    /** The engine's job in miniature: replace every {"Ref": name} anywhere in the tree. */
    private JsonNode resolveNode(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return node;
        }
        if (node.isObject()) {
            JsonNode ref = node.get("Ref");
            if (ref != null && node.size() == 1) {
                return mapper.getNodeFactory().textNode(REFS.getOrDefault(ref.asString(), ""));
            }
            ObjectNode out = mapper.createObjectNode();
            node.properties().iterator().forEachRemaining(e -> out.set(e.getKey(), resolveNode(e.getValue())));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            node.forEach(child -> out.add(resolveNode(child)));
            return out;
        }
        return node;
    }

    private ObjectNode targetProps() {
        return mapper.createObjectNode()
                .put("ServiceNamespace", "ecs")
                .put("ResourceId", "service/my-cluster/my-service")
                .put("ScalableDimension", "ecs:service:DesiredCount")
                .put("MinCapacity", 1)
                .put("MaxCapacity", 4);
    }

    private ScalingPolicy aPolicy(String arn) {
        ScalingPolicy policy = new ScalingPolicy();
        policy.setPolicyArn(arn);
        policy.setPolicyName("cpu-target-tracking");
        policy.setServiceNamespace("ecs");
        policy.setResourceId("service/my-cluster/my-service");
        policy.setScalableDimension("ecs:service:DesiredCount");
        return policy;
    }

    @Test
    void aScalableTargetRegistersAndRefsAsTheCompositeId() {
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");

        provisioner.provision(r, targetProps(), ctx());

        verify(service).registerScalableTarget("ecs", "service/my-cluster/my-service",
                "ecs:service:DesiredCount", 1, 4, null, null, Map.of(), "us-east-1");
        // CloudFormation's Ref for a scalable target is resourceId|scalableDimension|serviceNamespace.
        assertEquals(TARGET_ID, r.getPhysicalId());
        assertEquals(TARGET_ID, r.getAttributes().get("Id"));
    }

    private static final String OTHER_TARGET_ID = "service/other-cluster/other-service|ecs:service:DesiredCount|ecs";
    private static final String POLICY_ARN = "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc";
    private static final String OTHER_POLICY_ARN = "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:def";

    private void aTargetIsRegistered(String resourceId) {
        when(service.describeScalableTargets("ecs", List.of(resourceId), "ecs:service:DesiredCount", "us-east-1"))
                .thenReturn(List.of(new ScalableTarget()));
    }

    // Catches: a create naming a target that is already registered merged into it and counted it as the stack's own.
    @Test
    void aCreateNamingARegisteredTargetIsRefusedBeforeAnythingIsWritten() {
        aTargetIsRegistered("service/my-cluster/my-service");
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, targetProps(), ctx()));

        assertEquals("AlreadyExists", e.getErrorCode());
        assertTrue(e.getMessage().contains(TARGET_ID), e.getMessage());
        verify(service, never()).registerScalableTarget(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertNull(r.getPhysicalId());
    }

    // Catches: a move onto a registered target merged into that target and left the stack holding it as its own.
    @Test
    void aMoveOntoARegisteredTargetIsRefusedBeforeAnythingIsWritten() {
        aTargetIsRegistered("service/my-cluster/my-service");
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, targetProps(),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", OTHER_TARGET_ID,
                        targetProps().put("ResourceId", "service/other-cluster/other-service").toString())));

        assertEquals("AlreadyExists", e.getErrorCode());
        verify(service, never()).registerScalableTarget(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertNull(r.getPhysicalId());
    }

    @Test
    void anUpdateKeepingItsOwnTargetStillRegistersIt() throws Exception {
        aTargetIsRegistered("service/my-cluster/my-service");
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");
        r.setPhysicalId(TARGET_ID);

        provisioner.provision(r, targetProps().put("MaxCapacity", 8),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", TARGET_ID, targetProps().toString()));

        verify(service).registerScalableTarget("ecs", "service/my-cluster/my-service",
                "ecs:service:DesiredCount", 1, 8, null, null, Map.of(), "us-east-1");
        assertEquals(TARGET_ID, r.getPhysicalId());
    }

    private void aPolicyExists(String arn) {
        ScalingPolicy held = aPolicy(arn);
        when(service.describeScalingPolicies("ecs", "service/my-cluster/my-service", "ecs:service:DesiredCount",
                List.of("cpu-target-tracking"), "us-east-1")).thenReturn(List.of(held));
    }

    private ObjectNode policyProps() {
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "cpu-target-tracking")
                .put("PolicyType", "TargetTrackingScaling")
                .put("ScalingTargetId", TARGET_ID);
        props.putObject("TargetTrackingScalingPolicyConfiguration")
                .put("TargetValue", 60)
                .putObject("PredefinedMetricSpecification")
                .put("PredefinedMetricType", "ECSServiceAverageCPUUtilization");
        return props;
    }

    // Catches: a create naming a policy that already exists rewrote it and counted it as the stack's own.
    @Test
    void aCreateNamingAPolicyThatExistsIsRefusedBeforeAnythingIsWritten() {
        aPolicyExists(POLICY_ARN);
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, policyProps(), ctx()));

        assertEquals("AlreadyExists", e.getErrorCode());
        assertTrue(e.getMessage().contains(POLICY_ARN), e.getMessage());
        verify(service, never()).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertNull(r.getPhysicalId());
    }

    // Catches: a move onto the name of another policy rewrote that policy and left the stack holding it as its own.
    @Test
    void aMoveOntoAPolicyThatExistsIsRefusedBeforeAnythingIsWritten() {
        aPolicyExists(OTHER_POLICY_ARN);
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, policyProps(),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", POLICY_ARN,
                        policyProps().put("PolicyName", "another-name").toString())));

        assertEquals("AlreadyExists", e.getErrorCode());
        verify(service, never()).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    // Catches: an update, or a rollback's replay, wrote over a policy somebody made again under the same name
    // after the resource's own policy was gone, and counted it as the stack's own.
    @Test
    void aPolicyMadeAgainUnderTheNameAfterTheResourcesOwnWentIsNotWrittenOver() {
        aPolicyExists(OTHER_POLICY_ARN);
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, policyProps(),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", POLICY_ARN,
                        policyProps().toString())));

        assertEquals("AlreadyExists", e.getErrorCode());
        verify(service, never()).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anUpdateKeepingItsOwnPolicyStillRewritesIt() throws Exception {
        aPolicyExists(POLICY_ARN);
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy(POLICY_ARN));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");

        provisioner.provision(r, policyProps(), ProvisionContexts.update("us-east-1", "000000000000", "my-stack",
                POLICY_ARN, policyProps().toString()));

        verify(service).putScalingPolicy(eq("cpu-target-tracking"), eq("TargetTrackingScaling"), eq("ecs"),
                eq("service/my-cluster/my-service"), eq("ecs:service:DesiredCount"), any(), isNull(), isNull(),
                eq("us-east-1"));
        assertEquals(POLICY_ARN, r.getPhysicalId());
    }

    @Test
    void aPolicyFollowsScalingTargetIdBackToItsTargetsTriple() {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "cpu-target-tracking")
                .put("PolicyType", "TargetTrackingScaling")
                // What `Ref: ServerpublicapiScalableTarget` resolves to.
                .put("ScalingTargetId", TARGET_ID);
        props.putObject("TargetTrackingScalingPolicyConfiguration")
                .put("TargetValue", 60)
                .putObject("PredefinedMetricSpecification")
                .put("PredefinedMetricType", "ECSServiceAverageCPUUtilization");

        provisioner.provision(r, props, ctx());

        verify(service).putScalingPolicy(eq("cpu-target-tracking"), eq("TargetTrackingScaling"),
                eq("ecs"), eq("service/my-cluster/my-service"), eq("ecs:service:DesiredCount"),
                any(), isNull(), isNull(), eq("us-east-1"));
        // Ref on a scaling policy is its ARN, not its name.
        assertEquals("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc", r.getPhysicalId());
        assertEquals("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc", r.getAttributes().get("Arn"));
    }

    @Test
    void theTargetTrackingConfigurationReachesTheServiceIntact() {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "cpu")
                .put("PolicyType", "TargetTrackingScaling")
                .put("ScalingTargetId", TARGET_ID);
        props.putObject("TargetTrackingScalingPolicyConfiguration")
                .put("TargetValue", 60)
                .put("ScaleInCooldown", 300)
                .putObject("PredefinedMetricSpecification")
                .put("PredefinedMetricType", "ECSServiceAverageCPUUtilization");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<TargetTrackingConfiguration> captor =
                ArgumentCaptor.forClass(TargetTrackingConfiguration.class);
        verify(service).putScalingPolicy(any(), any(), any(), any(), any(), captor.capture(), isNull(), isNull(), any());
        assertEquals(60.0, captor.getValue().getTargetValue());
        assertEquals(300, captor.getValue().getScaleInCooldown());
        assertEquals("ECSServiceAverageCPUUtilization",
                captor.getValue().getPredefinedMetricSpecification().getPredefinedMetricType());
    }

    @Test
    void aPolicyMayNameItsTargetDirectlyInsteadOfReferencingIt() {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode props = targetProps().put("PolicyName", "step").put("PolicyType", "StepScaling");
        props.putObject("StepScalingPolicyConfiguration").put("AdjustmentType", "ChangeInCapacity");

        provisioner.provision(r, props, ctx());

        verify(service).putScalingPolicy(eq("step"), eq("StepScaling"), eq("ecs"),
                eq("service/my-cluster/my-service"), eq("ecs:service:DesiredCount"),
                isNull(), any(), isNull(), eq("us-east-1"));
    }

    @Test
    void aScalingTargetIdThatIsNotTheCompositeIsRefused() {
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "cpu")
                .put("PolicyType", "TargetTrackingScaling")
                .put("ScalingTargetId", "just-a-service-name");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertTrue(e.getMessage().contains("resourceId|scalableDimension|serviceNamespace"), e.getMessage());
    }

    @Test
    void deletingTheTargetDeregistersItsTriple() {
        provisioner.delete(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, TARGET_ID, "us-east-1");

        // Order matters: the composite is resourceId|dimension|namespace, the call is (namespace, id, dimension).
        verify(service).deregisterScalableTarget("ecs", "service/my-cluster/my-service",
                "ecs:service:DesiredCount", "us-east-1");
    }

    @Test
    void deletingAPolicyResolvesItsArnBackToTheNameAndTriple() {
        String arn = "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc";
        when(service.findPolicyByArn(arn, "us-east-1")).thenReturn(Optional.of(aPolicy(arn)));

        provisioner.delete(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, arn, "us-east-1");

        verify(service).deleteScalingPolicy("cpu-target-tracking", "ecs",
                "service/my-cluster/my-service", "ecs:service:DesiredCount", "us-east-1");
    }

    @Test
    void aPolicyAlreadyGoneIsNotAnError() {
        String arn = "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:gone";
        when(service.findPolicyByArn(arn, "us-east-1")).thenReturn(Optional.empty());

        // Deregistering a target takes its policies with it, so the stack's own policy delete that
        // follows finds nothing. That is a normal teardown ordering, not a failure.
        provisioner.delete(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, arn, "us-east-1");
    }

    @Test
    void aTargetWithoutItsCapacityBoundsIsRefused() {
        // MinCapacity and MaxCapacity are required by the resource schema. Registering without them
        // would leave a target that never scales, which is worse than refusing the template.
        for (String missing : new String[] {"MinCapacity", "MaxCapacity"}) {
            ObjectNode props = targetProps();
            props.remove(missing);
            StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");

            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
            assertTrue(e.getMessage().contains(missing), e.getMessage());
        }
    }

    @Test
    void aPolicyWithoutItsNameOrTypeIsRefused() {
        for (String missing : new String[] {"PolicyName", "PolicyType"}) {
            ObjectNode props = mapper.createObjectNode()
                    .put("PolicyName", "cpu")
                    .put("PolicyType", "TargetTrackingScaling")
                    .put("ScalingTargetId", TARGET_ID);
            props.remove(missing);
            StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");

            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
            assertTrue(e.getMessage().contains(missing), e.getMessage());
        }
    }

    @Test
    void aTargetAlreadyDeregisteredIsNotAnError() {
        doThrow(new AwsException("ObjectNotFoundException", "No scalable target found", 400))
                .when(service).deregisterScalableTarget(any(), any(), any(), any());

        // Its own policies deregister with it, so a stack teardown can reach this twice.
        provisioner.delete(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, TARGET_ID, "us-east-1");
    }

    @Test
    void anIntrinsicInsideTheTargetTrackingBlockIsResolvedRatherThanReadRaw() {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "cpu")
                .put("PolicyType", "TargetTrackingScaling")
                .put("ScalingTargetId", TARGET_ID);
        ObjectNode config = props.putObject("TargetTrackingScalingPolicyConfiguration");
        config.putObject("TargetValue").put("Ref", "TargetCpu");
        config.putObject("PredefinedMetricSpecification")
                .put("PredefinedMetricType", "ECSServiceAverageCPUUtilization");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<TargetTrackingConfiguration> captor =
                ArgumentCaptor.forClass(TargetTrackingConfiguration.class);
        verify(service).putScalingPolicy(any(), any(), any(), any(), any(), captor.capture(), isNull(), isNull(), any());
        // Read raw, {"Ref": "TargetCpu"} is a non-null node whose asDouble() is 0, so the guard
        // passes and the policy silently targets 0% rather than failing.
        assertEquals(70.0, captor.getValue().getTargetValue());
    }

    @Test
    void aPredictiveScalingConfigurationReachesTheServiceIntact() {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "predictive")
                .put("PolicyType", "PredictiveScaling")
                .put("ScalingTargetId", TARGET_ID);
        ObjectNode config = props.putObject("PredictiveScalingPolicyConfiguration").put("SchedulingBufferTime", "600");
        config.putArray("MetricSpecifications").addObject()
                .putObject("TargetValue").put("Ref", "TargetCpu");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<PredictiveScalingConfiguration> captor =
                ArgumentCaptor.forClass(PredictiveScalingConfiguration.class);
        verify(service).putScalingPolicy(any(), any(), any(), any(), any(), isNull(), isNull(), captor.capture(), any());
        assertEquals(600, captor.getValue().schedulingBufferTime());
        assertEquals(70.0, captor.getValue().metricSpecifications().getFirst().targetValue());
    }

    @Test
    void anIntrinsicInsideSuspendedStateIsResolvedToo() {
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");
        ObjectNode props = targetProps();
        props.putObject("SuspendedState").putObject("DynamicScalingInSuspended").put("Ref", "Suspend");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<SuspendedState> captor = ArgumentCaptor.forClass(SuspendedState.class);
        verify(service).registerScalableTarget(any(), any(), any(), any(), any(), any(),
                captor.capture(), any(), any());
        // The flag itself, not just that a block arrived: read raw, {"Ref": "Suspend"} is an
        // object whose asBoolean() is false, and the block is an object either way.
        assertTrue(captor.getValue().isDynamicScalingInSuspended());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDroppedSuspendedStateResumesScaling(boolean declaredBefore) throws Exception {
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");
        r.setPhysicalId(TARGET_ID);
        ObjectNode before = targetProps();
        if (declaredBefore) {
            before.putObject("SuspendedState").put("DynamicScalingInSuspended", true);
        }

        provisioner.provision(r, targetProps(),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", TARGET_ID, before.toString()));

        ArgumentCaptor<SuspendedState> captor = ArgumentCaptor.forClass(SuspendedState.class);
        verify(service).registerScalableTarget(any(), any(), any(), any(), any(), any(),
                captor.capture(), any(), any());
        assertEquals(declaredBefore, captor.getValue() != null);
        if (declaredBefore) {
            assertFalse(captor.getValue().isDynamicScalingInSuspended());
        }
    }

    @Test
    void theTargetsTagsAreRegisteredRatherThanDropped() {
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALABLE_TARGET, "Target");
        ObjectNode props = targetProps();
        ArrayNode tags = props.putArray("Tags");
        tags.addObject().put("Key", "Owner").put("Value", "platform");
        tags.addObject().put("Key", "Env").putObject("Value").put("Ref", "Env");

        provisioner.provision(r, props, ctx());

        verify(service).registerScalableTarget(any(), any(), any(), any(), any(), any(), any(),
                eq(Map.of("Owner", "platform", "Env", "prod")), any());
    }

    private ObjectNode predictiveProps(JsonNode targetValue) {
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "forecast")
                .put("PolicyType", "PredictiveScaling")
                .put("ScalingTargetId", TARGET_ID);
        ObjectNode config = props.putObject("PredictiveScalingPolicyConfiguration");
        config.put("Mode", "ForecastAndScale").put("SchedulingBufferTime", 120);
        ObjectNode specification = config.putArray("MetricSpecifications").addObject();
        specification.set("TargetValue", targetValue);
        specification.putObject("PredefinedMetricPairSpecification")
                .put("PredefinedMetricType", "ECSServiceCPUUtilization");
        return props;
    }

    /** The configuration the service was given, under the names the API gives its members. */
    private Map<String, Object> capturedPredictiveConfiguration() {
        ArgumentCaptor<PredictiveScalingConfiguration> captor =
                ArgumentCaptor.forClass(PredictiveScalingConfiguration.class);
        verify(service).putScalingPolicy(any(), any(), any(), any(), any(), isNull(), isNull(),
                captor.capture(), any());
        return mapper.convertValue(captor.getValue(), new TypeReference<Map<String, Object>>() {
        });
    }

    @Test
    void thePredictiveScalingConfigurationReachesTheServiceWithItsNamesIntact() {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");

        provisioner.provision(r, predictiveProps(mapper.getNodeFactory().numberNode(50)), ctx());

        Map<String, Object> config = capturedPredictiveConfiguration();
        assertEquals("ForecastAndScale", config.get("Mode"));
        assertEquals(120, config.get("SchedulingBufferTime"));
        Map<?, ?> specification = (Map<?, ?>) ((List<?>) config.get("MetricSpecifications")).get(0);
        assertEquals(50.0, specification.get("TargetValue"));
        assertEquals(Map.of("PredefinedMetricType", "ECSServiceCPUUtilization"),
                specification.get("PredefinedMetricPairSpecification"));
    }

    @Test
    void anIntrinsicInsideThePredictiveScalingBlockIsResolvedRatherThanReadRaw() {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode targetValue = mapper.createObjectNode().put("Ref", "TargetCpu");

        provisioner.provision(r, predictiveProps(targetValue), ctx());

        Map<?, ?> specification =
                (Map<?, ?>) ((List<?>) capturedPredictiveConfiguration().get("MetricSpecifications")).get(0);
        assertEquals(70.0, specification.get("TargetValue"));
    }

    @Test
    void theServiceRefusesAPredictiveScalingConfigurationWithoutMetricSpecifications() throws Exception {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("ValidationException", "refused by the service", 400));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode props = mapper.createObjectNode()
                .put("PolicyName", "forecast")
                .put("PolicyType", "PredictiveScaling")
                .put("ScalingTargetId", TARGET_ID);
        props.putObject("PredictiveScalingPolicyConfiguration").put("Mode", "ForecastOnly");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("refused by the service", e.getMessage());
        assertEquals("ForecastOnly", capturedPredictiveConfiguration().get("Mode"));
    }

    @Test
    void anUpdateAppliesTheChangedPredictiveScalingConfiguration() throws Exception {
        when(service.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(aPolicy("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc"));
        StackResource r = resource(ApplicationAutoScalingCfnProvisioner.SCALING_POLICY, "Policy");
        ObjectNode before = predictiveProps(mapper.getNodeFactory().numberNode(40));
        ObjectNode after = predictiveProps(mapper.getNodeFactory().numberNode(55));
        ((ObjectNode) after.get("PredictiveScalingPolicyConfiguration")).put("Mode", "ForecastOnly");

        provisioner.provision(r, after, ProvisionContexts.update("us-east-1", "000000000000", "my-stack",
                "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:abc", before.toString()));

        Map<String, Object> config = capturedPredictiveConfiguration();
        assertEquals("ForecastOnly", config.get("Mode"));
        Map<?, ?> specification = (Map<?, ?>) ((List<?>) config.get("MetricSpecifications")).get(0);
        assertEquals(55.0, specification.get("TargetValue"));
    }
}
