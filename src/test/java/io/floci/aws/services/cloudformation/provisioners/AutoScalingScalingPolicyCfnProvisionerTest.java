package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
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

    private static final ScalingPolicy.Steps NO_STEPS = ScalingPolicy.Steps.NONE;

    @Test
    void createSendsTheStepsOfAStepPolicy() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "StepScaling")
                .put("AdjustmentType", "PercentChangeInCapacity")
                .put("MinAdjustmentMagnitude", 2)
                .put("MetricAggregationType", "Maximum");
        props.putArray("StepAdjustments")
                .add(mapper.createObjectNode().put("MetricIntervalLowerBound", 0)
                        .put("MetricIntervalUpperBound", 10.5).put("ScalingAdjustment", 25))
                .add(mapper.createObjectNode().put("MetricIntervalLowerBound", 10.5).put("ScalingAdjustment", 50));

        provisioner.provision(resource(null, null), props, ctx());

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("StepScaling"),
                eq("PercentChangeInCapacity"), isNull(), isNull(), isNull(), isNull(),
                eq(new ScalingPolicy.Steps(List.of(new ScalingPolicy.StepAdjustment(0.0, 10.5, 25),
                        new ScalingPolicy.StepAdjustment(10.5, null, 50)), 2, "Maximum", null)), isNull());
    }

    @Test
    void createSendsThePredictiveConfiguration() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "PredictiveScaling");
        props.putObject("PredictiveScalingConfiguration").put("Mode", "ForecastOnly").putArray("MetricSpecifications")
                .addObject().put("TargetValue", "40").putObject("PredefinedMetricPairSpecification")
                .put("PredefinedMetricType", "ASGCPUUtilization");

        provisioner.provision(resource(null, null), props, ctx());

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("PredictiveScaling"), isNull(),
                isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), eq(new PredictiveScalingConfiguration(
                        List.of(new PredictiveScalingConfiguration.MetricSpecification(40.0,
                                new PredictiveScalingConfiguration.PredefinedMetric("ASGCPUUtilization", null),
                                null, null, null, null, null)), "ForecastOnly", null, null, null)));
    }

    @Test
    void createSendsThePropertiesAndRecordsArnAndName() {
        when(autoScaling.putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), eq("SimpleScaling"),
                eq("ChangeInCapacity"), eq(1), eq(60), eq(120), isNull(), eq(NO_STEPS), isNull()))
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
                eq("ChangeInCapacity"), eq(1), eq(60), eq(120), isNull(), eq(NO_STEPS), isNull());
        assertTrue(name.getValue().startsWith("my-stack-MyPolicy-"), name.getValue());
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals(name.getValue(), r.getAttributes().get("PolicyName"));
        assertEquals("my-asg", r.getAttributes().get("AutoScalingGroupName"));
    }

    @Test
    void omittedAdjustmentAndCooldownDefaultLikeTheQueryApi() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));

        provisioner.provision(resource(null, null), mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx());

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), anyString(), isNull(), isNull(),
                isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    @Test
    void targetTrackingConfigurationIsParsed() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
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
                isNull(), isNull(), isNull(), isNull(), captor.capture(), eq(NO_STEPS), isNull());
        assertEquals(50.0, captor.getValue().getTargetValue());
        assertEquals("ASGAverageCPUUtilization",
                captor.getValue().getPredefinedMetricSpecification().getPredefinedMetricType());
    }

    @Test
    void predictiveScalingConfigurationIsSentToTheService() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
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

        ArgumentCaptor<PredictiveScalingConfiguration> captor =
                ArgumentCaptor.forClass(PredictiveScalingConfiguration.class);
        verify(autoScaling).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(NO_STEPS),
                captor.capture());
        PredictiveScalingConfiguration sent = captor.getValue();
        assertEquals("ForecastOnly", sent.mode());
        assertEquals(300, sent.schedulingBufferTime());
        assertEquals("IncreaseMaxCapacity", sent.maxCapacityBreachBehavior());
        assertEquals(20, sent.maxCapacityBuffer());
        assertEquals(2, sent.metricSpecifications().size());
        PredictiveScalingConfiguration.MetricSpecification first = sent.metricSpecifications().get(0);
        assertEquals(40.0, first.targetValue());
        assertEquals("ASGCPUUtilization", first.predefinedMetricPairSpecification().predefinedMetricType());
        PredictiveScalingConfiguration.MetricSpecification second = sent.metricSpecifications().get(1);
        assertEquals(55.5, second.targetValue());
        assertEquals("app/lb/1/targetgroup/tg/2", second.predefinedLoadMetricSpecification().resourceLabel());
        PredictiveScalingConfiguration.MetricDataQuery sentQuery =
                second.customizedScalingMetricSpecification().metricDataQueries().get(0);
        assertEquals("q1", sentQuery.id());
        assertEquals("load", sentQuery.label());
        assertEquals(Boolean.TRUE, sentQuery.returnData());
        assertEquals("Average", sentQuery.metricStat().stat());
        assertEquals("CPUUtilization", sentQuery.metricStat().metric().metricName());
        assertEquals("my-asg", sentQuery.metricStat().metric().dimensions().get(0).value());
        assertNull(second.customizedLoadMetricSpecification());
    }

    @Test
    void targetTrackingKeepsItsCustomizedMetricAndDisableScaleIn() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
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
        verify(autoScaling).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(),
                captor.capture(), any(), any());
        ScalingPolicy.TargetTrackingConfiguration sent = captor.getValue();
        assertEquals(Boolean.TRUE, sent.getDisableScaleIn());
        assertEquals("app/lb/1/targetgroup/tg/2", sent.getPredefinedMetricSpecification().getResourceLabel());
        assertEquals("Queue", sent.getCustomizedMetricSpecification().getMetricName());
        assertEquals("Sum", sent.getCustomizedMetricSpecification().getStatistic());
        assertEquals(60, sent.getCustomizedMetricSpecification().getPeriod());
        assertEquals("jobs", sent.getCustomizedMetricSpecification().getDimensions().get(0).getValue());
    }

    @Test
    void aStepBoundWrittenAsTextIsReadAsANumber() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "generated"));
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putArray("StepAdjustments").addObject().put("MetricIntervalLowerBound", "0")
                .put("MetricIntervalUpperBound", "10").put("ScalingAdjustment", 1);

        provisioner.provision(resource(null, null), props, ctx());

        verify(autoScaling).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                eq(new ScalingPolicy.Steps(List.of(new ScalingPolicy.StepAdjustment(0.0, 10.0, 1)), null, null, null)),
                isNull());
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
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));
        StackResource r = resource(ARN, "my-stack-MyPolicy-abc");
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg").put("Cooldown", 120);

        provisioner.provision(r, props, ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), isNull(), eq(120), isNull(), isNull(), eq(NO_STEPS), isNull());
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
        verify(autoScaling, never()).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    // Catches: a create that lands on a policy of the same name on the group rewrote it.
    @Test
    void aCreateOntoAPolicyOfTheGeneratedNameThatExistsIsRefused() {
        when(autoScaling.describePolicies(eq(REGION), eq("my-asg"), anyList()))
                .thenReturn(List.of(policy("my-asg", "generated")));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(null, null), mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx()));

        assertEquals("AlreadyExists", e.getErrorCode());
        verify(autoScaling, never()).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anUpdateOfThePolicyItHoldsByItsOwnArnStillRewritesIt() {
        aPolicyIsHeld(ARN);
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    /** An adjustment type stored before it was refused comes back with a stack that goes back to it. */
    @Test
    void aStackGoingBackToAnAdjustmentTypeOfNoKindIsNotRefusedIt() {
        aPolicyIsHeld(ARN);
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));
        doThrow(new AwsException("ValidationError", "Valid adjustment types are", 400)).when(autoScaling)
                .requireNewSettings(REGION, "my-asg", "my-stack-MyPolicy-abc", null, "Typo", null);
        ObjectNode former = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg")
                .put("AdjustmentType", "Typo");
        ObjectNode present = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg")
                .put("AdjustmentType", "ChangeInCapacity");

        assertThrows(AwsException.class, () -> provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"), former,
                ProvisionContexts.changing(TYPE, ARN, present, former)));
        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"), former,
                ProvisionContexts.goingBack(TYPE, ARN, present, former));

        verify(autoScaling).putScalingPolicy(any(), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(), eq("Typo"),
                isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    /** The API has no Period for a predictive metric, and a template that names one was taken with it. */
    @Test
    void aPeriodInAPredictiveMetricStopsNeitherAnUpdateNorARollback() {
        aPolicyIsHeld(ARN);
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));
        ObjectNode present = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg")
                .put("PolicyType", "PredictiveScaling");
        ObjectNode query = present.putObject("PredictiveScalingConfiguration").putArray("MetricSpecifications")
                .addObject().put("TargetValue", 40)
                .putObject("CustomizedLoadMetricSpecification").putArray("MetricDataQueries")
                .addObject().put("Id", "load").put("Period", 60);
        query.putObject("MetricStat").put("Stat", "Sum").put("Period", 60)
                .putObject("Metric").put("Namespace", "AWS/EC2").put("MetricName", "CPUUtilization");
        ObjectNode changed = present.deepCopy().put("EstimatedInstanceWarmup", 60);

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"), changed,
                ProvisionContexts.changing(TYPE, ARN, present, changed));
        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"), present,
                ProvisionContexts.goingBack(TYPE, ARN, changed, present));

        PredictiveScalingConfiguration sent = new PredictiveScalingConfiguration(
                List.of(new PredictiveScalingConfiguration.MetricSpecification(40.0, null, null, null, null,
                        new PredictiveScalingConfiguration.CustomizedMetric(List.of(
                                new PredictiveScalingConfiguration.MetricDataQuery("load", null,
                                        new PredictiveScalingConfiguration.MetricStat(
                                                new PredictiveScalingConfiguration.Metric(null, "CPUUtilization",
                                                        "AWS/EC2"), "Sum", null), null, null))), null)),
                null, null, null, null);
        verify(autoScaling).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), eq(60), any(), any(),
                eq(sent));
        verify(autoScaling).putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), isNull(), any(), any(),
                eq(sent));
    }

    @Test
    void anUpdateOfAResourceProvisionedBeforeTheGroupWasRecordedStillWorks() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc", null),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    @Test
    void updateOfAPolicyGoneFromTheGroupRecreatesItUnderTheSameName() {
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(policy("my-asg", "my-stack-MyPolicy-abc"));

        provisioner.provision(resource(ARN, "my-stack-MyPolicy-abc"),
                mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx(ARN));

        verify(autoScaling).putScalingPolicy(eq(REGION), eq("my-asg"), eq("my-stack-MyPolicy-abc"), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq(NO_STEPS), isNull());
    }

    @Test
    void anotherGroupGetsANewPolicyAndTheOldOneIsDeletedOnceTheUpdateIsDone() {
        String moved = ARN + "-moved";
        when(autoScaling.putScalingPolicy(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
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
