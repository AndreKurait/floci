package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A stack gives and takes the tags of its resources only as a caller may who has the rights to those. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationTagSpecificationIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TAG = "{\"Key\": \"team\", \"Value\": \"red\"}";

    @Test
    void aCapacityReservationIsTaggedOnlyByWhoMayTag() {
        String reservation = """
                "InstanceType": "m5.large", "InstancePlatform": "Linux/UNIX", "AvailabilityZone": "us-east-1a",
                "InstanceCount": 1, "TagSpecifications": [{"ResourceType": "capacity-reservation", "Tags": [%s]}]""";
        tagsAreAskedFor(resource("AWS::EC2::CapacityReservation", reservation.formatted("")),
                resource("AWS::EC2::CapacityReservation", reservation.formatted(TAG)),
                "ec2:CreateCapacityReservation", "ec2:CreateTags", "ec2:DeleteTags");
    }

    @Test
    void aLaunchTemplateIsTaggedOnlyByWhoMayTag() {
        String template = """
                "LaunchTemplateData": {"InstanceType": "t3.micro"},
                "TagSpecifications": [{"ResourceType": "launch-template", "Tags": [%s]}]""";
        tagsAreAskedFor(resource("AWS::EC2::LaunchTemplate", template.formatted("")),
                resource("AWS::EC2::LaunchTemplate", template.formatted(TAG)),
                "ec2:CreateLaunchTemplate", "ec2:CreateTags", "ec2:DeleteTags");
    }

    @Test
    void aDetectorIsTaggedOnlyByWhoMayTag() {
        String detector = "\"Enable\": true, \"Tags\": [%s]";
        tagsAreAskedFor(resource("AWS::GuardDuty::Detector", detector.formatted("")),
                resource("AWS::GuardDuty::Detector", detector.formatted(TAG)),
                "guardduty:CreateDetector", "guardduty:TagResource", "guardduty:UntagResource");
    }

    /** A stack's queue is checked with the tags of its template as its own, as one made with a request is. */
    @Test
    void aQueueIsMadeWithTheTagsOfItsTemplateAsItsOwn() {
        String queue = resource("AWS::SQS::Queue", "\"QueueName\": \"own-tags-" + suffix + "\", \"Tags\": [" + TAG
                + "]");
        String others = allow("sqs:TagQueue", "sqs:GetQueueUrl", "sqs:GetQueueAttributes", "sqs:ListQueueTags");
        assertCreateRefused(caller(STACKS_ONLY, others, allow("sqs:CreateQueue"), makingFor("Deny", "red")), queue,
                "sqs:CreateQueue", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, others, makingFor("Allow", "blue")), queue, "sqs:CreateQueue", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, others, makingFor("Allow", "red")), queue, "CREATE_COMPLETE");
    }

    /** {@code effect} for making a queue tagged with the {@code team}. */
    private static String makingFor(String effect, String team) {
        return "{\"Effect\": \"" + effect + "\", \"Action\": \"sqs:CreateQueue\", \"Resource\": \"*\", \"Condition\": "
                + "{\"StringEquals\": {\"aws:ResourceTag/team\": \"" + team + "\"}}}";
    }

    private void tagsAreAskedFor(String untagged, String tagged, String create, String tag, String untag) {
        assertCreateRefused(caller(STACKS_ONLY, allow(create)), tagged, tag, "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create)), untagged, "CREATE_COMPLETE");
        updateRefused(caller(STACKS_ONLY, allow(untag)), tagged, tag);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(tag, untag)), tagged, "UPDATE_COMPLETE");
        updateRefused(caller(STACKS_ONLY, allow(create)), untagged, untag);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(untag)), untagged, "UPDATE_COMPLETE");
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }
}
