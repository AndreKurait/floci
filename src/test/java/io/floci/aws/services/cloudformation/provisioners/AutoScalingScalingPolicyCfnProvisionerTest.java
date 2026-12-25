package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.autoscaling.model.ScalingPolicyOptions;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Auto Scaling policy CFN provisioner in isolation, against a mocked {@link AutoScalingService}. */
class AutoScalingScalingPolicyCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::AutoScaling::ScalingPolicy";
    private static final String ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:my-asg:my-stack-MyPolicy-abc";

    private final AutoScalingService autoScaling = mock(AutoScalingService.class);
    private final AutoScalingScalingPolicyCfnProvisioner provisioner =
            new AutoScalingScalingPolicyCfnProvisioner(autoScaling);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private static StackResource resource(String priorPhysicalId, String priorPolicyName) {
        return resource(priorPhysicalId, priorPolicyName, priorPolicyName == null ? null : "my-asg");
    }

    private static StackResource resource(String priorPhysicalId, String priorPolicyName, String priorAsgName) {
        StackResource r = new StackResource();
        r.setLogicalId("MyPolicy");
        r.setResourceType(TYPE);
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        if (priorPolicyName != null) {
            r.getAttributes().put("PolicyName", priorPolicyName);
        }
        if (priorAsgName != null) {
            r.getAttributes().put("AutoScalingGroupName", priorAsgName);
        }
        return r;
    }

    private static ScalingPolicy policy(String asgName, String name) {
        ScalingPolicy policy = new ScalingPolicy();
        policy.setAutoScalingGroupName(asgName);
        policy.setPolicyName(name);
        policy.setPolicyArn(ARN);
        return policy;
    }

    @Test
    void createSendsThePropertiesAndRecordsArnAndName() {
        when(autoScaling.putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("SimpleScaling"),
                eq("ChangeInCapacity"), eq(1), eq(60), eq(120), isNull(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "SimpleScaling")
                .put("AdjustmentType", "ChangeInCapacity")
                .put("ScalingAdjustment", 1)
                .put("Cooldown", 60)
                .put("EstimatedInstanceWarmup", 120);
        StackResource r = resource(null, null);

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), name.capture(), eq("SimpleScaling"),
                eq("ChangeInCapacity"), eq(1), eq(60), eq(120), isNull(), any());
        assertTrue(name.getValue().startsWith("my-stack-MyPolicy-"), name.getValue());
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals(name.getValue(), r.getAttributes().get("PolicyName"));
        assertEquals("my-asg", r.getAttributes().get("AutoScalingGroupName"));
    }

    @Test
    void omittedAdjustmentAndCooldownDefaultLikeTheQueryApi() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));

        provisioner.provision(resource(null, null), mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx());

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), isNull(), isNull(),
                eq(0), eq(300), isNull(), isNull(), any());
    }

    @Test
    void targetTrackingConfigurationIsParsed() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "TargetTrackingScaling");
        ObjectNode tracking = props.putObject("TargetTrackingConfiguration").put("TargetValue", 50.0);
        tracking.putObject("PredefinedMetricSpecification").put("PredefinedMetricType", "ASGAverageCPUUtilization");

        provisioner.provision(resource(null, null), props, ctx());

        ArgumentCaptor<ScalingPolicy.TargetTrackingConfiguration> captor =
                ArgumentCaptor.forClass(ScalingPolicy.TargetTrackingConfiguration.class);
        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("TargetTrackingScaling"),
                isNull(), eq(0), eq(300), isNull(), captor.capture(), any());
        assertEquals(50.0, captor.getValue().getTargetValue());
        assertEquals("ASGAverageCPUUtilization",
                captor.getValue().getPredefinedMetricSpecification().getPredefinedMetricType());
    }

    private ScalingPolicyOptions sentOptions() {
        ArgumentCaptor<ScalingPolicyOptions> captor = ArgumentCaptor.forClass(ScalingPolicyOptions.class);
        verify(autoScaling).putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(),
                captor.capture());
        return captor.getValue();
    }

    @Test
    void stepScalingSettingsAreSentToTheService() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "StepScaling")
                .put("AdjustmentType", "PercentChangeInCapacity")
                .put("MetricAggregationType", "Average")
                .put("MinAdjustmentMagnitude", 2);
        ArrayNode steps = props.putArray("StepAdjustments");
        steps.addObject().put("MetricIntervalLowerBound", "0").put("MetricIntervalUpperBound", "10")
                .put("ScalingAdjustment", 1);
        steps.addObject().put("MetricIntervalLowerBound", 10).put("ScalingAdjustment", 3);

        provisioner.provision(resource(null, null), props, ctx());

        ScalingPolicyOptions options = sentOptions();
        assertEquals("Average", options.metricAggregationType());
        assertEquals(2, options.minAdjustmentMagnitude());
        assertEquals(2, options.stepAdjustments().size());
        assertEquals(0.0, options.stepAdjustments().get(0).getMetricIntervalLowerBound());
        assertEquals(10.0, options.stepAdjustments().get(0).getMetricIntervalUpperBound());
        assertEquals(1, options.stepAdjustments().get(0).getScalingAdjustment());
        assertEquals(10.0, options.stepAdjustments().get(1).getMetricIntervalLowerBound());
        assertNull(options.stepAdjustments().get(1).getMetricIntervalUpperBound());
        assertEquals(3, options.stepAdjustments().get(1).getScalingAdjustment());
    }

    @Test
    void predictiveScalingConfigurationIsSentToTheService() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "PredictiveScaling");
        ObjectNode predictive = props.putObject("PredictiveScalingConfiguration")
                .put("Mode", "ForecastOnly")
                .put("SchedulingBufferTime", 300)
                .put("MaxCapacityBreachBehavior", "IncreaseMaxCapacity")
                .put("MaxCapacityBuffer", 20);
        ArrayNode specifications = predictive.putArray("MetricSpecifications");
        ObjectNode pair = specifications.addObject().put("TargetValue", 40);
        pair.putObject("PredefinedMetricPairSpecification").put("PredefinedMetricType", "ASGCPUUtilization");
        ObjectNode custom = specifications.addObject().put("TargetValue", "55.5");
        ArrayNode queries = custom.putObject("CustomizedScalingMetricSpecification").putArray("MetricDataQueries");
        ObjectNode query = queries.addObject().put("Id", "q1").put("Label", "load").put("ReturnData", true);
        ObjectNode stat = query.putObject("MetricStat").put("Stat", "Average").put("Unit", "Percent");
        ObjectNode metric = stat.putObject("Metric").put("Namespace", "AWS/EC2").put("MetricName", "CPUUtilization");
        metric.putArray("Dimensions").addObject().put("Name", "AutoScalingGroupName").put("Value", "my-asg");
        custom.putObject("PredefinedLoadMetricSpecification").put("PredefinedMetricType", "ALBRequestCountPerTarget")
                .put("ResourceLabel", "app/lb/1/targetgroup/tg/2");

        provisioner.provision(resource(null, null), props, ctx());

        ScalingPolicy.PredictiveScalingConfiguration sent = sentOptions().predictiveScalingConfiguration();
        assertEquals("ForecastOnly", sent.getMode());
        assertEquals(300, sent.getSchedulingBufferTime());
        assertEquals("IncreaseMaxCapacity", sent.getMaxCapacityBreachBehavior());
        assertEquals(20, sent.getMaxCapacityBuffer());
        assertEquals(2, sent.getMetricSpecifications().size());
        ScalingPolicy.PredictiveScalingMetricSpecification first = sent.getMetricSpecifications().get(0);
        assertEquals(40.0, first.getTargetValue());
        assertEquals("ASGCPUUtilization", first.getPredefinedMetricPairSpecification().getPredefinedMetricType());
        ScalingPolicy.PredictiveScalingMetricSpecification second = sent.getMetricSpecifications().get(1);
        assertEquals(55.5, second.getTargetValue());
        assertEquals("app/lb/1/targetgroup/tg/2", second.getPredefinedLoadMetricSpecification().getResourceLabel());
        ScalingPolicy.TargetTrackingMetricDataQuery sentQuery = second.getCustomizedScalingMetricDataQueries().get(0);
        assertEquals("q1", sentQuery.getId());
        assertEquals("load", sentQuery.getLabel());
        assertEquals(Boolean.TRUE, sentQuery.getReturnData());
        assertEquals("Average", sentQuery.getMetricStat().getStat());
        assertEquals("CPUUtilization", sentQuery.getMetricStat().getMetric().getMetricName());
        assertEquals("my-asg", sentQuery.getMetricStat().getMetric().getDimensions().get(0).getValue());
        assertTrue(second.getCustomizedLoadMetricDataQueries().isEmpty());
    }

    @Test
    void settingsLeftOutOfTheTemplateAreSentEmptySoAnUpdateClearsThem() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));

        provisioner.provision(resource(null, null), mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx());

        ScalingPolicyOptions options = sentOptions();
        assertNull(options.metricAggregationType());
        assertNull(options.minAdjustmentMagnitude());
        assertTrue(options.stepAdjustments().isEmpty());
        assertNull(options.predictiveScalingConfiguration());
    }

    @Test
    void targetTrackingKeepsItsCustomizedMetricAndDisableScaleIn() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "TargetTrackingScaling");
        ObjectNode tracking = props.putObject("TargetTrackingConfiguration")
                .put("TargetValue", 70.0).put("DisableScaleIn", true);
        tracking.putObject("PredefinedMetricSpecification").put("PredefinedMetricType", "ALBRequestCountPerTarget")
                .put("ResourceLabel", "app/lb/1/targetgroup/tg/2");
        tracking.putObject("CustomizedMetricSpecification").put("MetricName", "Queue").put("Namespace", "Mine")
                .put("Statistic", "Sum").put("Period", 60)
                .putArray("Dimensions").addObject().put("Name", "Q").put("Value", "jobs");

        provisioner.provision(resource(null, null), props, ctx());

        ArgumentCaptor<ScalingPolicy.TargetTrackingConfiguration> captor =
                ArgumentCaptor.forClass(ScalingPolicy.TargetTrackingConfiguration.class);
        verify(autoScaling).putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(),
                captor.capture(), any());
        ScalingPolicy.TargetTrackingConfiguration sent = captor.getValue();
        assertEquals(Boolean.TRUE, sent.getDisableScaleIn());
        assertEquals("app/lb/1/targetgroup/tg/2", sent.getPredefinedMetricSpecification().getResourceLabel());
        assertEquals("Queue", sent.getCustomizedMetricSpecification().getMetricName());
        assertEquals("Sum", sent.getCustomizedMetricSpecification().getStatistic());
        assertEquals(60, sent.getCustomizedMetricSpecification().getPeriod());
        assertEquals("jobs", sent.getCustomizedMetricSpecification().getDimensions().get(0).getValue());
    }

    @Test
    void aStepBoundThatIsNotANumberIsRefused() {
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putArray("StepAdjustments").addObject().put("MetricIntervalLowerBound", "lots").put("ScalingAdjustment", 1);

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(null, null), props, ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("MetricIntervalLowerBound"), e.getMessage());
    }

    @Test
    void updateReusesTheRecordedNameOnTheSameGroup() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));
        StackResource r = resource(ARN, "my-stack-MyPolicy-abc");
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg").put("Cooldown", 120);

        provisioner.provision(r, props, ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), eq(0), eq(120), isNull(), isNull(), any());
        // Identity still comes from the recorded group and name: the only lookup is of that name on that group,
        // to see that the policy held there is this resource's own, never one of the destination's.
        verify(autoScaling).describePolicies(REGION, "my-asg", List.of("my-stack-MyPolicy-abc"));
        assertEquals(ARN, r.getPhysicalId());
        assertEquals("my-stack-MyPolicy-abc", r.getAttributes().get("PolicyName"));
    }

    private void aPolicyIsHeld(String arn) {
        ScalingPolicy held = policy("my-asg", "my-stack-MyPolicy-abc");
        held.setPolicyArn(arn);
        when(autoScaling.describePolicies(REGION, "my-asg", List.of("my-stack-MyPolicy-abc")))
                .thenReturn(List.of(held));
    }

    // Catches: a policy made again under the recorded name after the resource's own went was written over on an
    // update or a rollback's replay, and counted as the stack's own.
    @Test
    void aPolicyHeldUnderTheRecordedNameByAnotherArnIsRefusedNotWrittenOver() {
        aPolicyIsHeld(ARN + "-made-again");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(ARN, "my-stack-MyPolicy-abc"),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN)));

        assertEquals("AlreadyExists", e.getErrorCode());
        assertTrue(e.getMessage().contains(ARN + "-made-again"), e.getMessage());
        verify(autoScaling, never()).putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any());
    }

    // Catches: a create that lands on a policy of the same name on the group rewrote it.
    @Test
    void aCreateOntoAPolicyOfTheGeneratedNameThatExistsIsRefused() {
        when(autoScaling.describePolicies(eq(REGION), eq("my-asg"), anyList()))
                .thenReturn(List.of(policy("my-asg", "generated")));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(null, null), mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx()));

        assertEquals("AlreadyExists", e.getErrorCode());
        verify(autoScaling, never()).putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    void anUpdateOfThePolicyItHoldsByItsOwnArnStillRewritesIt() {
        aPolicyIsHeld(ARN);
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), eq(0), eq(300), isNull(), isNull(), any());
    }

    @Test
    void anUpdateOfAResourceProvisionedBeforeTheGroupWasRecordedStillWorks() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc", null),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), eq(0), eq(300), isNull(), isNull(), any());
    }

    @Test
    void updateOfAPolicyGoneFromTheGroupRecreatesItUnderTheSameName() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), eq(0), eq(300), isNull(), isNull(), any());
    }

    @Test
    void anotherGroupGetsANewPolicyAndTheOldOneIsDeletedOnceTheUpdateIsDone() {
        String moved = ARN + "-moved";
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenAnswer(call -> {
                    ScalingPolicy policy = policy(call.getArgument(1), call.getArgument(2));
                    policy.setPolicyArn(moved);
                    return policy;
                });

        StackResource r = ProvisionContexts.provisionUpdate(provisioner,
                resource(ARN, "my-stack-MyPolicy-abc", "old-asg"),
                mapper.createObjectNode().put("AutoScalingGroupName", "new-asg"),
                ProvisionContexts.standalone(ARN, mapper.createObjectNode().put("AutoScalingGroupName", "old-asg")));

        assertEquals(moved, r.getPhysicalId());
        // The name is a fresh one: a policy of the old name on the new group would be somebody else's.
        assertNotEquals("my-stack-MyPolicy-abc", r.getAttributes().get("PolicyName"));
        verify(autoScaling, never()).deletePolicy(any(), any(), any());

        assertTrue(provisioner.completeUpdate(r).complete());
        verify(autoScaling).deletePolicy(REGION, null, ARN);
    }

    @Test
    void deleteDelegatesByArn() {
        provisioner.delete(TYPE, ARN, REGION);
        verify(autoScaling).deletePolicy(REGION, null, ARN);
    }

    @Test
    void deleteWithoutAPhysicalIdTouchesNothing() {
        provisioner.delete(TYPE, null, REGION);
        verify(autoScaling, never()).deletePolicy(any(), any(), any());
    }
}
