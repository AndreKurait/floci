package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.autoscaling.AutoScalingNotifications.Type;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.TerminationObserver;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.GROUP;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.IN_SERVICE;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.REGION;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.STANDBY;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.member;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.ordinaryGroup;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.reportRunningExcept;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which topics a group tells of its launches and terminations, and what it tells them. */
class AutoScalingNotificationsTest {

    private static final int WAIT_MILLIS = 10_000;
    private static final String TIME = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:scaling";
    private static final String OTHER_TOPIC = "arn:aws:sns:us-east-1:000000000000:other";

    private static final String OTHER = "i-0a1b2c3d4e5f60003";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ElbV2Service targets = mock(ElbV2Service.class);
    private final AutoScalingService service = AutoScalingGroupFixtures.service(targets, mock(ElbClassicService.class),
            new AutoScalingEventPublisher(mock(EventBridgeService.class), mapper));
    private final Ec2Service ec2 = service.ec2Service;
    private final SnsService sns = mock(SnsService.class);
    private final AutoScalingTopicAccess access = mock(AutoScalingTopicAccess.class);
    private final AutoScalingNotifications notifications =
            new AutoScalingNotifications(service, ec2, sns, access, mapper);
    private final AutoScalingReconciler reconciler =
            new AutoScalingReconciler(service, ec2, targets, null, null, notifications);
    private final AutoScalingGroup group = ordinaryGroup(service);
    /** The instances EC2 was told to terminate, and whom it tells once they are gone. */
    private final List<String> terminating = new ArrayList<>();
    private Consumer<Instance> onTerminated;

    @BeforeEach
    void runTheGroup() {
        group.setAutoScalingGroupArn("arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:"
                + "11111111-2222-3333-4444-555555555555:autoScalingGroupName/" + GROUP);
        group.setDesiredCapacity(1);
        reportRunningExcept(ec2, Set.of());
        when(sns.topicExists(anyString(), eq(REGION))).thenReturn(true);
        when(access.mayPublish(eq(group), anyString())).thenReturn(true);
        when(access.mayUseKey(eq(group), anyString())).thenReturn(true);
        service.notifications = notifications;
        when(ec2.terminateInstancesWithCompletion(eq(REGION), anyList(), any())).thenAnswer(call -> {
            terminating.addAll(call.getArgument(1));
            onTerminated = call.getArgument(2);
            return List.of();
        });
    }

    @AfterEach
    void stopSending() {
        notifications.stop();
    }

    @Test
    void aPutReplacesTheTypesOfItsOwnTopicOnly() {
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event(), Type.TERMINATE.event()));
        notifications.put(REGION, GROUP, OTHER_TOPIC, List.of(Type.LAUNCH.event()));

        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH_ERROR.event(), Type.LAUNCH_ERROR.event()));

        assertEquals(Map.of(TOPIC, List.of(Type.LAUNCH_ERROR.event()), OTHER_TOPIC, List.of(Type.LAUNCH.event())),
                group.getNotificationTypesByTopic());
        verify(sns, timeout(WAIT_MILLIS).times(2)).publish(eq(TOPIC), any(), anyString(), anyString(), eq(REGION));
    }

    @Test
    void aRefusedPutChangesNothing() {
        String missing = "arn:aws:sns:us-east-1:000000000000:missing";
        // Stubbed before the first put, whose test message goes to the same mock on a thread of its own.
        when(sns.topicExists(missing, REGION)).thenReturn(false);
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));

        assertEquals("\"autoscaling:NOPE\" is not a valid Notification Type.",
                refusal(() -> notifications.put(REGION, GROUP, TOPIC, List.of("autoscaling:NOPE"))));
        assertEquals("Invalid TopicARN: " + missing,
                refusal(() -> notifications.put(REGION, GROUP, missing, List.of(Type.LAUNCH.event()))));
        assertEquals("Invalid TopicARN: scaling",
                refusal(() -> notifications.put(REGION, GROUP, "scaling", List.of(Type.LAUNCH.event()))));
        assertEquals("AutoScalingGroup name not found - absent",
                refusal(() -> notifications.put(REGION, "absent", missing, List.of(Type.LAUNCH.event()))));
        String queue = "arn:aws:sqs:us-east-1:000000000000:scaling";
        assertEquals("Invalid TopicARN: " + queue,
                refusal(() -> notifications.put(REGION, GROUP, queue, List.of(Type.LAUNCH.event()))));
        refusal(() -> notifications.put(REGION, GROUP, null, List.of(Type.LAUNCH.event())));
        refusal(() -> notifications.put(REGION, GROUP, TOPIC, List.of()));
        assertEquals(Map.of(TOPIC, List.of(Type.LAUNCH.event())), group.getNotificationTypesByTopic());
        notifications.put(REGION, GROUP, OTHER_TOPIC, List.of(Type.LAUNCH.event()));
        verify(sns, timeout(WAIT_MILLIS)).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), eq(REGION));
        verify(sns, times(2)).publish(anyString(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void aGroupHasTenTopicsAtMost() {
        Map<String, List<String>> topics = IntStream.range(0, 10).boxed()
                .collect(Collectors.toMap(index -> TOPIC + index, index -> List.of(Type.LAUNCH.event())));
        group.setNotificationTypesByTopic(topics);

        AwsException refused = assertThrows(AwsException.class,
                () -> notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event())));

        assertEquals("LimitExceeded", refused.getErrorCode());
        assertEquals(topics, group.getNotificationTypesByTopic());
        notifications.put(REGION, GROUP, TOPIC + 3, List.of(Type.TERMINATE.event()));
        assertEquals(List.of(Type.TERMINATE.event()), group.getNotificationTypesByTopic().get(TOPIC + 3));
    }

    @Test
    void aPutSendsATestMessage() {
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));

        JsonNode message = sent("Auto Scaling: test notification for group \"web\"");

        assertEquals(List.of("Service", "Time", "RequestId", "Event", "AccountId", "AutoScalingGroupName",
                "AutoScalingGroupARN"), List.copyOf(message.propertyNames()));
        assertEquals("AWS Auto Scaling", message.path("Service").asString());
        assertTrue(message.path("Time").asString().matches(TIME), message.toString());
        assertFalse(message.path("RequestId").asString().isEmpty());
        assertEquals(GROUP, message.path("AutoScalingGroupName").asString());
        assertEquals("autoscaling:TEST_NOTIFICATION", message.path("Event").asString());
        assertEquals("000000000000", message.path("AccountId").asString());
        assertEquals(group.getAutoScalingGroupArn(), message.path("AutoScalingGroupARN").asString());
        assertFalse(message.has("ActivityId"));
    }

    @Test
    void aScaleInTellsTheTopicsThatAskedForTerminations() {
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE.event()),
                OTHER_TOPIC, List.of(Type.LAUNCH.event())));

        reconciler.reconcile(group);
        verify(sns, never()).publish(anyString(), any(), anyString(), anyString(), anyString());
        end(IN_SERVICE);

        JsonNode message = sent("Auto Scaling: termination for group \"web\"");
        assertEquals("autoscaling:EC2_INSTANCE_TERMINATE", message.path("Event").asString());
        assertEquals(IN_SERVICE, message.path("EC2InstanceId").asString());
        assertEquals("InProgress", message.path("StatusCode").asString());
        assertEquals("AutoScalingGroup", message.path("Origin").asString());
        assertEquals("EC2", message.path("Destination").asString());
        assertEquals("Terminating EC2 instance: " + IN_SERVICE, message.path("Description").asString());
        assertEquals(mapper.readTree("{\"Subnet ID\": \"subnet-0abc\", \"Availability Zone\": \"us-east-1a\"}"),
                message.path("Details"));
        assertEquals(service.describeScalingActivities(REGION, GROUP).getFirst().getActivityId(),
                message.path("ActivityId").asString());
        sendAnotherMessage();
        verify(sns, never()).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), anyString());
    }

    @Test
    void aRefusedTerminationIsToldOnceHoweverOftenItRepeats() {
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE_ERROR.event())));
        doThrow(new AwsException("OperationNotPermitted", "no", 400)).when(ec2)
                .terminateInstancesWithCompletion(eq(REGION), anyList(), any());

        reconciler.reconcile(group);
        reconciler.reconcile(group);

        JsonNode message = sent("Auto Scaling: termination error for group \"web\"");
        assertEquals("Failed", message.path("StatusCode").asString());
        assertEquals("no", message.path("StatusMessage").asString());
        assertEquals(IN_SERVICE, message.path("EC2InstanceId").asString());
    }

    @Test
    void aTopicThatRefusesTheMessageDoesNotHoldBackTheOthers() {
        when(sns.publish(eq(TOPIC), any(), anyString(), anyString(), anyString()))
                .thenThrow(new AwsException("NotFound", "Topic does not exist", 404));

        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));
        notifications.put(REGION, GROUP, OTHER_TOPIC, List.of(Type.LAUNCH.event()));

        verify(sns, timeout(WAIT_MILLIS)).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), eq(REGION));
    }

    /** Catches: an instance that ends without its message, as EC2's call then failed for another one. */
    @Test
    void aScaleInTellsOfTheInstanceThatEndsAlthoughItsCallFailed() {
        group.getInstances().add(member(OTHER, "InService"));
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE.event())));
        failOnceEnding(IN_SERVICE);

        reconciler.reconcile(group);
        onTerminated.accept(ended(IN_SERVICE));

        assertEquals(List.of(IN_SERVICE), toldAsTerminated(1));
        assertEquals(List.of(STANDBY, OTHER), group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        reconciler.reconcile(group);
        end(OTHER);
        assertEquals(List.of(IN_SERVICE, OTHER), toldAsTerminated(2));
    }

    /** Its event needs an activity, which only the call that ended it gives it. */
    @Test
    void anExitedInstanceLeavesWithItsActivityAlthoughItsCallFailed() {
        reportRunningExcept(ec2, Set.of(IN_SERVICE));
        failOnceEnding(IN_SERVICE);

        reconciler.reconcile(group);

        assertEquals(List.of(), terminating, "One call was enough");
        assertTrue(service.describeScalingActivities(REGION, GROUP).stream().anyMatch(activity ->
                ("Terminating EC2 instance: " + IN_SERVICE).equals(activity.getDescription())));
        assertEquals(List.of(STANDBY), group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
    }

    @Test
    void anUnhealthyReturnFromStandbyIsToldOfAlthoughItsCallFailed() {
        group.getInstances().add(member(OTHER, "InService"));
        group.getInstances().stream().filter(member -> !STANDBY.equals(member.getInstanceId()))
                .forEach(member -> {
                    member.setLifecycleState("Pending");
                    member.setStandbyActivityId("act-" + member.getInstanceId());
                });
        group.setDesiredCapacity(2);
        reportRunningExcept(ec2, Set.of(IN_SERVICE, OTHER));
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE.event())));
        failOnceEnding(IN_SERVICE);

        reconciler.reconcile(group);
        onTerminated.accept(ended(IN_SERVICE));

        assertEquals(List.of(IN_SERVICE), toldAsTerminated(1));
        assertEquals(List.of(STANDBY, OTHER), group.getInstances().stream().map(AsgInstance::getInstanceId).toList());
    }

    /** Catches: instances of a deleted group that end without their messages, as the call that ended them failed. */
    @Test
    void aDeletionTellsOfEveryInstanceThatEndsAlthoughItsCallFailed() {
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE.event(), Type.LAUNCH.event())));
        failOnceEnding(IN_SERVICE, STANDBY);

        assertThrows(IllegalStateException.class, () -> service.deleteAutoScalingGroupIfPresent(REGION, GROUP));
        onTerminated.accept(ended(IN_SERVICE));
        onTerminated.accept(ended(STANDBY));

        assertEquals(List.of(IN_SERVICE, STANDBY), toldAsTerminated(2));
        service.deleteAutoScalingGroupIfPresent(REGION, GROUP);
        // Messages leave in order, so once this one is sent, all those before it were.
        notifications.send(group, Type.LAUNCH, activity("Successful", null), List.of());
        sent("Auto Scaling: launch for group \"web\"");
        assertEquals(List.of(IN_SERVICE, STANDBY), toldAsTerminated(2), "The deletion tried again tells of none twice");
    }

    @Test
    void aTopicThatNoLongerLetsAutoScalingInGetsNothing() {
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(OTHER_TOPIC, List.of(Type.TERMINATE.event())));
        when(access.mayPublish(group, OTHER_TOPIC)).thenReturn(false);

        reconciler.reconcile(group);
        end(IN_SERVICE);

        sendAnotherMessage();
        verify(sns, never()).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), anyString());
        assertEquals("Invalid TopicARN: " + OTHER_TOPIC,
                refusal(() -> notifications.put(REGION, GROUP, OTHER_TOPIC, List.of(Type.LAUNCH.event()))));
    }

    @Test
    void aTerminationTellsTheTopicsTheGroupHadWhenItsInstanceWasTaken() {
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE.event())));

        reconciler.reconcile(group);
        notifications.delete(REGION, GROUP, TOPIC);
        end(IN_SERVICE);

        assertEquals(IN_SERVICE, sent("Auto Scaling: termination for group \"web\"").path("EC2InstanceId").asString());
    }

    @Test
    void aTerminationThatWasRefusedBeforeItEndedIsToldAsDone() {
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE.event())));
        ScalingActivity refusedOnce = activity("Failed", "no");
        refusedOnce.setCause(null);

        notifications.onceEnded(group).accept(ended(IN_SERVICE), refusedOnce);

        JsonNode message = sent("Auto Scaling: termination for group \"web\"");
        assertEquals("InProgress", message.path("StatusCode").asString());
        assertEquals(50, message.path("Progress").asInt());
        assertEquals("\"\"", message.path("StatusMessage").toString());
        assertEquals("\"\"", message.path("Cause").toString());
    }

    @Test
    void aLaunchTellsTheTopicsThatAskedForItOnceTheInstanceIsInService() {
        group.getInstances().add(member("i-new", "Pending"));
        group.setDesiredCapacity(2);
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.LAUNCH.event(), Type.TERMINATE.event()),
                OTHER_TOPIC, List.of(Type.TERMINATE.event(), Type.LAUNCH_ERROR.event())));

        reconciler.reconcile(group);

        assertEquals("i-new", sent("Auto Scaling: launch for group \"web\"").path("EC2InstanceId").asString());
        sendAnotherMessage();
        verify(sns, never()).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), anyString());
    }

    @Test
    void aMessageTellsOfTheActivityAndTheInstance() {
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.LAUNCH.event())));
        AsgInstance launched = member(IN_SERVICE, "InService");
        launched.setAvailabilityZone("us-east-1a");
        when(ec2.getInstance(REGION, IN_SERVICE)).thenReturn(Optional.of(ended(IN_SERVICE)));

        notifications.send(group, Type.LAUNCH, activity("Successful", null), List.of(launched));

        JsonNode message = sent("Auto Scaling: launch for group \"web\"");
        assertTrue(message.path("Time").asString().matches(TIME), message.toString());
        assertEquals(mapper.readTree("""
                {"Service":"AWS Auto Scaling","Time":"%1$s","RequestId":"act-1",
                "Event":"autoscaling:EC2_INSTANCE_LAUNCH","AccountId":"000000000000","AutoScalingGroupName":"web",
                "AutoScalingGroupARN":"%2$s","ActivityId":"act-1","Description":"What was done.",
                "Cause":"Why it was done.","StartTime":"2021-01-19T00:35:40.123Z","EndTime":"%1$s",
                "StatusCode":"InProgress","StatusMessage":"","Progress":50,"EC2InstanceId":"%3$s",
                "Details":{"Subnet ID":"subnet-0abc","Availability Zone":"us-east-1a"},
                "Origin":"EC2","Destination":"AutoScalingGroup"}""".formatted(message.path("Time").asString(),
                group.getAutoScalingGroupArn(), IN_SERVICE)), message);
    }

    @Test
    void aFailureIsToldWithItsReasonOncePerInstanceOrOnceWithoutAny() {
        group.setNotificationTypesByTopic(Map.of(TOPIC,
                List.of(Type.LAUNCH_ERROR.event(), Type.TERMINATE_ERROR.event())));
        ScalingActivity failed = activity("Failed", "Not enough capacity.");

        notifications.send(group, Type.LAUNCH_ERROR, failed, List.of());
        notifications.send(group, Type.LAUNCH, failed, List.of());
        notifications.send(group, Type.TERMINATE_ERROR, failed, group.getInstances());

        ArgumentCaptor<String> messages = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> subjects = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(WAIT_MILLIS).times(3)).publish(eq(TOPIC), any(), messages.capture(), subjects.capture(),
                eq(REGION));
        assertEquals(List.of("Auto Scaling: launch error for group \"web\"",
                "Auto Scaling: termination error for group \"web\"",
                "Auto Scaling: termination error for group \"web\""), subjects.getAllValues());
        List<JsonNode> told = messages.getAllValues().stream().map(mapper::readTree).toList();
        assertEquals("autoscaling:EC2_INSTANCE_LAUNCH_ERROR", told.getFirst().path("Event").asString());
        assertEquals("What was done.", told.getFirst().path("Description").asString());
        assertEquals("Why it was done.", told.getFirst().path("Cause").asString());
        assertEquals("Failed", told.getFirst().path("StatusCode").asString());
        assertEquals("Not enough capacity.", told.getFirst().path("StatusMessage").asString());
        assertEquals(100, told.getFirst().path("Progress").asInt());
        assertFalse(told.getFirst().has("EC2InstanceId"));
        assertEquals(IN_SERVICE, told.get(1).path("EC2InstanceId").asString());
        assertEquals(STANDBY, told.get(2).path("EC2InstanceId").asString());
    }

    @Test
    void aTopicThatCannotBeToldDoesNotHoldBackTheNextOfTheSameMessage() {
        String broken = "arn:aws:sns:us-east-1:000000000000:broken";
        String sealed = "arn:aws:sns:us-east-1:000000000000:sealed";
        String abroad = "arn:aws:sns:eu-west-1:000000000000:scaling";
        when(access.mayPublish(group, broken)).thenThrow(new IllegalStateException("The role cannot be made."));
        when(access.mayUseKey(group, sealed)).thenReturn(false);
        Map<String, List<String>> topics = new LinkedHashMap<>();
        List.of(broken, sealed, abroad).forEach(topic -> topics.put(topic, List.of(Type.LAUNCH.event())));
        group.setNotificationTypesByTopic(topics);

        notifications.send(group, Type.LAUNCH, activity("Successful", null), List.of());

        verify(sns, timeout(WAIT_MILLIS)).publish(eq(abroad), any(), anyString(), anyString(), eq("eu-west-1"));
        verify(sns, never()).publish(eq(broken), any(), anyString(), anyString(), anyString());
        verify(sns, never()).publish(eq(sealed), any(), anyString(), anyString(), anyString());
    }

    @Test
    void aLongGroupNameShortensTheSubjectToWhatSnsTakes() {
        group.setAutoScalingGroupName("g".repeat(255));
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.LAUNCH.event())));

        notifications.send(group, Type.LAUNCH, activity("Successful", null), List.of());

        String start = "Auto Scaling: launch for group \"";
        sent(start + "g".repeat(100 - start.length()));
    }

    /** EC2's next call ends these instances and then fails, the one after it works. */
    private void failOnceEnding(String... instanceIds) {
        when(ec2.terminateInstancesWithCompletion(eq(REGION), anyList(), any())).thenAnswer(call -> {
            TerminationObserver observer = call.getArgument(2);
            onTerminated = observer;
            for (String instanceId : instanceIds) {
                observer.ending(ended(instanceId));
            }
            throw new IllegalStateException("The routes did not follow.");
        }).thenAnswer(call -> {
            terminating.addAll(call.getArgument(1));
            onTerminated = call.getArgument(2);
            return List.of();
        });
    }

    private List<String> toldAsTerminated(int count) {
        ArgumentCaptor<String> messages = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(WAIT_MILLIS).times(count)).publish(eq(TOPIC), any(), messages.capture(),
                eq("Auto Scaling: termination for group \"web\""), eq(REGION));
        return messages.getAllValues().stream().map(message -> mapper.readTree(message).path("EC2InstanceId").asString())
                .toList();
    }

    private void end(String instanceId) {
        assertEquals(List.of(instanceId), terminating);
        onTerminated.accept(ended(instanceId));
    }

    private static Instance ended(String instanceId) {
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        instance.setOwnerId("000000000000");
        instance.setRegion(REGION);
        instance.setState(InstanceState.terminated());
        instance.setSubnetId("subnet-0abc");
        instance.setPlacement(new Placement(REGION + "a"));
        return instance;
    }

    private static ScalingActivity activity(String status, String message) {
        ScalingActivity activity = new ScalingActivity();
        activity.setActivityId("act-1");
        activity.setDescription("What was done.");
        activity.setCause("Why it was done.");
        activity.setStartTime(Instant.parse("2021-01-19T00:35:40.123Z"));
        activity.setStatusCode(status);
        activity.setStatusMessage(message);
        return activity;
    }

    /** Messages leave in order, so once this one is sent, all those before it were. */
    private void sendAnotherMessage() {
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));
        sent("Auto Scaling: test notification for group \"web\"");
    }

    private JsonNode sent(String subject) {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(WAIT_MILLIS)).publish(eq(TOPIC), any(), message.capture(), eq(subject), eq(REGION));
        return mapper.readTree(message.getValue());
    }

    private static String refusal(Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("ValidationError", refused.getErrorCode());
        return refused.getMessage();
    }
}
