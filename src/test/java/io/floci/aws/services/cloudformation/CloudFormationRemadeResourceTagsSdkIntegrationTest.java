package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.InsightRule;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.cloudwatch.model.Tag;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update that makes a resource anew gives it the tags of the template, though they did not change: as the
 * replacement under a new name, and under the same name after the resource was deleted outside the stack.
 */
@QuarkusTest
class CloudFormationRemadeResourceTagsSdkIntegrationTest {

    private static final String TAGS = "\"Tags\": [{\"Key\": \"team\", \"Value\": \"kept\"}]";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-remade-tags");

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAlarmMadeAnewHasItsTags(boolean renamed) {
        String name = stack.name();
        String next = renamed ? name + "-next" : name;
        CloudWatchClient cloudWatch = stack.client(CloudWatchClient.builder());
        stack.create(alarm(name, 5));
        if (!renamed) {
            cloudWatch.deleteAlarms(request -> request.alarmNames(name));
        }

        stack.update(alarm(next, 6), "UPDATE_COMPLETE");

        MetricAlarm made = cloudWatch.describeAlarms(request -> request.alarmNames(next)).metricAlarms().getFirst();
        assertEquals(6, made.threshold());
        assertEquals(List.of(teamTag()),
                StackTags.others(cloudWatch.listTagsForResource(request -> request.resourceARN(made.alarmArn())).tags(),
                        Tag::key));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInsightRuleMadeAnewHasItsTags(boolean renamed) {
        String name = stack.name();
        String next = renamed ? name + "-next" : name;
        CloudWatchClient cloudWatch = stack.client(CloudWatchClient.builder());
        String arn = stack.create(insightRule(name, "ENABLED")).outputs().getFirst().outputValue();
        if (!renamed) {
            cloudWatch.deleteInsightRules(request -> request.ruleNames(name));
        }

        stack.update(insightRule(next, "DISABLED"), "UPDATE_COMPLETE");

        assertEquals(List.of("DISABLED"), cloudWatch.describeInsightRules(request -> { }).insightRules().stream()
                .filter(rule -> next.equals(rule.name())).map(InsightRule::state).toList());
        assertEquals(List.of(teamTag()), StackTags.others(cloudWatch.listTagsForResource(
                request -> request.resourceARN(arn.replace(name, next))).tags(), Tag::key));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aScalableTargetMadeAnewHasItsTags(boolean moved) {
        String resourceId = "service/" + stack.name() + "/web";
        String next = moved ? resourceId + "-next" : resourceId;
        ApplicationAutoScalingClient scaling = stack.client(ApplicationAutoScalingClient.builder());
        stack.create(scalableTarget(resourceId, 4));
        if (!moved) {
            scaling.deregisterScalableTarget(request -> request.serviceNamespace("ecs").resourceId(resourceId)
                    .scalableDimension("ecs:service:DesiredCount"));
        }

        stack.update(scalableTarget(next, 5), "UPDATE_COMPLETE");

        ScalableTarget made = scaling.describeScalableTargets(request -> request.serviceNamespace("ecs")
                .resourceIds(next)).scalableTargets().getFirst();
        assertEquals(5, made.maxCapacity());
        assertEquals(Map.of("team", "kept"), StackTags.others(scaling.listTagsForResource(
                request -> request.resourceARN(made.scalableTargetARN())).tags()));
    }

    private static Tag teamTag() {
        return Tag.builder().key("team").value("kept").build();
    }

    private static String alarm(String name, int threshold) {
        return """
                {"Resources": {"R": {"Type": "AWS::CloudWatch::Alarm", "Properties": {
                  "AlarmName": "%s", "Namespace": "App", "MetricName": "Errors", "Statistic": "Sum", "Period": 60,
                  "EvaluationPeriods": 1, "ComparisonOperator": "GreaterThanThreshold", "Threshold": %d, %s}}}}
                """.formatted(name, threshold, TAGS);
    }

    private static String insightRule(String name, String state) {
        return """
                {"Resources": {"R": {"Type": "AWS::CloudWatch::InsightRule", "Properties": {
                  "RuleName": "%s", "RuleState": "%s", "RuleBody": "{'Schema': {'Name': 'CloudWatchLogRule',\
                 'Version': 1}, 'LogGroupNames': ['/g'], 'LogFormat': 'JSON', 'Contribution': {'Keys': ['$.k'],\
                 'Filters': []}, 'AggregateOn': 'Count'}", %s}}},
                 "Outputs": {"Arn": {"Value": {"Fn::GetAtt": ["R", "Arn"]}}}}
                """.replace("'", "\\\"").formatted(name, state, TAGS);
    }

    private static String scalableTarget(String resourceId, int max) {
        return """
                {"Resources": {"R": {"Type": "AWS::ApplicationAutoScaling::ScalableTarget", "Properties": {
                  "ServiceNamespace": "ecs", "ResourceId": "%s", "ScalableDimension": "ecs:service:DesiredCount",
                  "MinCapacity": 1, "MaxCapacity": %d, %s}}}}
                """.formatted(resourceId, max, TAGS);
    }
}
