package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The topics an {@code AWS::AutoScaling::AutoScalingGroup} tells of its instances, through the AWS SDK. */
@QuarkusTest
class CloudFormationAutoScalingNotificationsIntegrationTest {

    private static final String LAUNCH = "autoscaling:EC2_INSTANCE_LAUNCH";
    private static final String TERMINATE = "autoscaling:EC2_INSTANCE_TERMINATE";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-asg-topics");

    private String kept;
    private String added;

    @BeforeEach
    void createTopics() {
        kept = sns().createTopic(request -> request.name(stack.name() + "-kept")).topicArn();
        added = sns().createTopic(request -> request.name(stack.name() + "-added")).topicArn();
    }

    @AfterEach
    void deleteTopics() {
        sns().deleteTopic(request -> request.topicArn(kept));
        sns().deleteTopic(request -> request.topicArn(added));
    }

    @Test
    void anUpdateThatAddsATopicAndIsRefusedRollsBack() {
        stack.create(template(sends(kept, LAUNCH)));

        // The last topic is none, so the group does not send to it when the update rolls back.
        stack.update(template(sends(kept, TERMINATE), sends(added, LAUNCH), sends(added + "-not", LAUNCH)),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(kept + " " + LAUNCH), sent());

        stack.update(template(sends(added, LAUNCH)), "UPDATE_COMPLETE");
        assertEquals(List.of(added + " " + LAUNCH), sent());
    }

    @Test
    void aTopicDeletedOutsideTheStackIsStillTheGroupsAfterARollback() {
        stack.create(template(sends(kept, LAUNCH)));
        sns().deleteTopic(request -> request.topicArn(kept));

        stack.update(template(sends(added, LAUNCH))
                .replace("}}}}", "}}" + CfnStackWaits.failingResourceAfter("Group") + "}}"),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(kept + " " + LAUNCH), sent());
    }

    @Test
    void aTopicWhoseConfigurationWasDeletedOutsideTheStackLeavesTheTemplate() {
        stack.create(template(sends(kept, LAUNCH), sends(added, LAUNCH)));
        scaling().deleteNotificationConfiguration(request -> request.autoScalingGroupName(stack.name())
                .topicARN(kept));

        stack.update(template(sends(added, TERMINATE)), "UPDATE_COMPLETE");

        assertEquals(List.of(added + " " + TERMINATE), sent());
    }

    private AutoScalingClient scaling() {
        return stack.client(AutoScalingClient.builder());
    }

    private SnsClient sns() {
        return stack.client(SnsClient.builder());
    }

    private List<String> sent() {
        return scaling().describeNotificationConfigurations(request -> request.autoScalingGroupNames(stack.name()))
                .notificationConfigurations().stream()
                .map(sent -> sent.topicARN() + " " + sent.notificationType()).toList();
    }

    private static String sends(String topic, String type) {
        return "{\"TopicARN\": \"" + topic + "\", \"NotificationTypes\": [\"" + type + "\"]}";
    }

    private String template(String... notifications) {
        return """
                {"Resources": {
                    "Launch": {"Type": "AWS::AutoScaling::LaunchConfiguration", "Properties": {
                        "ImageId": "ami-11111111", "InstanceType": "t3.micro"}},
                    "Group": {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {
                        "AutoScalingGroupName": "%s", "LaunchConfigurationName": {"Ref": "Launch"},
                        "MinSize": "0", "MaxSize": "0", "AvailabilityZones": ["us-east-1a"],
                        "NotificationConfigurations": [%s]}}}}"""
                .formatted(stack.name(), String.join(", ", notifications));
    }
}
