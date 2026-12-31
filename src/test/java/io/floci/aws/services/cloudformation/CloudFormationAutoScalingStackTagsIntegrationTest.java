package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.autoscaling.AutoScalingReconciler;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.DeletedGroups;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.autoscaling.model.TagDescription;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Tag;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The tags CloudFormation itself gives an Auto Scaling group, and through the group the instances it launches. */
@QuarkusTest
class CloudFormationAutoScalingStackTagsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-asg-tags");

    @Inject
    AutoScalingService service;

    @Inject
    AutoScalingReconciler reconciler;

    @Inject
    CfnResourceDispatcher dispatcher;

    @Test
    void theGroupAndTheInstancesItLaunchesCarryTheTagsOfTheStack() {
        Map<String, String> stackTags = stackTags(stack.create(template(1, 1)).stackId());

        assertEquals(stackTags, groupTags(true));
        assertEquals(Map.of("owner", "platform"), groupTags(false));

        RequestScopes.runAs(ACCOUNT, REGION, () -> reconciler.reconcile(
                service.describeAutoScalingGroups(REGION, List.of(stack.name())).getFirst()));
        Map<String, String> instanceTags = new HashMap<>(stackTags);
        instanceTags.put("aws:autoscaling:groupName", stack.name());
        List<Instance> instances = stack.client(Ec2Client.builder()).describeInstances(request -> request.filters(
                        Filter.builder().name("tag:aws:cloudformation:stack-name").values(stack.name()).build()))
                .reservations().stream().flatMap(reservation -> reservation.instances().stream()).toList();
        assertEquals(List.of(instanceTags), instances.stream()
                .map(instance -> instance.tags().stream().collect(Collectors.toMap(Tag::key, Tag::value))).toList());
    }

    @Test
    void anUpdateOfTheGroupPutsBackTheStackTagsItLacks() {
        Map<String, String> stackTags = stackTags(stack.create(template(0, 1)).stackId());
        AutoScalingClient autoScaling = stack.client(AutoScalingClient.builder());
        assertThrows(AutoScalingException.class, () -> autoScaling.deleteTags(request -> request.tags(tag -> tag
                .resourceId(stack.name()).resourceType("auto-scaling-group").key("aws:cloudformation:logical-id"))));
        assertThrows(AutoScalingException.class, () -> autoScaling.createOrUpdateTags(request -> request.tags(tag -> tag
                .resourceId(stack.name()).resourceType("auto-scaling-group").key("aws:cloudformation:stack-name")
                .value("another").propagateAtLaunch(false))));
        assertEquals(stackTags, groupTags(true));
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            service.deleteTags(REGION, stack.name(), "auto-scaling-group", List.of("aws:cloudformation:logical-id"));
            service.createOrUpdateTags(REGION, stack.name(), "auto-scaling-group",
                    Map.of("aws:cloudformation:stack-name", "another"), Map.of());
        });

        stack.update(template(0, 2), "UPDATE_COMPLETE");

        assertEquals(stackTags, groupTags(true));
        assertEquals(Map.of("owner", "platform"), groupTags(false));
    }

    /** Cloud Control's CreateResource provisions a group this way. */
    @Test
    void aGroupMadeOutsideAStackHasOnlyItsOwnTags() {
        AutoScalingClient autoScaling = stack.client(AutoScalingClient.builder());
        autoScaling.createLaunchConfiguration(request -> request.launchConfigurationName(stack.name())
                .imageId("ami-12345678").instanceType("t3.micro"));
        ObjectNode group = JacksonConfig.jsonMapper().createObjectNode().put("AutoScalingGroupName", stack.name())
                .put("LaunchConfigurationName", stack.name()).put("MinSize", 0).put("MaxSize", 0);
        group.putArray("AvailabilityZones").add("us-east-1a");
        group.putArray("Tags").addObject().put("Key", "owner").put("Value", "platform").put("PropagateAtLaunch", true);

        RequestScopes.runAs(ACCOUNT, REGION, () -> dispatcher.provisionStandalone(
                "AWS::AutoScaling::AutoScalingGroup", group, REGION, ACCOUNT, null));

        try {
            assertEquals(Map.of("owner", "platform"), groupTags(true));
            assertEquals(Map.of(), groupTags(false));
        } finally {
            autoScaling.deleteAutoScalingGroup(request -> request.autoScalingGroupName(stack.name()).forceDelete(true));
            DeletedGroups.onceGone(() ->
                    autoScaling.deleteLaunchConfiguration(request -> request.launchConfigurationName(stack.name())));
        }
    }

    private Map<String, String> stackTags(String stackId) {
        return Map.of("aws:cloudformation:stack-name", stack.name(), "aws:cloudformation:stack-id", stackId,
                "aws:cloudformation:logical-id", "Fleet");
    }

    private Map<String, String> groupTags(boolean propagated) {
        return stack.client(AutoScalingClient.builder())
                .describeAutoScalingGroups(request -> request.autoScalingGroupNames(stack.name()))
                .autoScalingGroups().getFirst().tags().stream().filter(tag -> tag.propagateAtLaunch() == propagated)
                .collect(Collectors.toMap(TagDescription::key, TagDescription::value));
    }

    private String template(int desired, int maximum) {
        return """
                {"Resources": {
                  "Launch": {"Type": "AWS::AutoScaling::LaunchConfiguration", "Properties": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.micro"}},
                  "Fleet": {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {
                    "AutoScalingGroupName": "%s", "LaunchConfigurationName": {"Ref": "Launch"},
                    "MinSize": 0, "DesiredCapacity": %d, "MaxSize": %d, "AvailabilityZones": ["us-east-1a"],
                    "Tags": [{"Key": "owner", "Value": "platform", "PropagateAtLaunch": false}]}}}}
                """.formatted(stack.name(), desired, maximum);
    }
}
