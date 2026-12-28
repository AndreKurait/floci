package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.NotificationConfiguration;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.model.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Which topics of a group's notification configuration are told what, and when: the test notification when a topic is
 * put, an instance that really started or ended, and a scaling activity that failed.
 */
class AutoScalingGroupNotificationServiceTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "test-asg";
    private static final String LAUNCH = "autoscaling:EC2_INSTANCE_LAUNCH";
    private static final String LAUNCH_ERROR = "autoscaling:EC2_INSTANCE_LAUNCH_ERROR";
    private static final String TERMINATE = "autoscaling:EC2_INSTANCE_TERMINATE";
    private static final String TERMINATE_ERROR = "autoscaling:EC2_INSTANCE_TERMINATE_ERROR";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:scaling";
    private static final String OTHER_TOPIC = "arn:aws:sns:us-east-1:000000000000:audit";
    private static final Instant STARTED = Instant.parse("2021-01-19T00:35:40.123Z");
    private static final Instant ENDED = Instant.parse("2021-01-19T00:35:51.987Z");

    private final AutoScalingEventPublisher publisher = mock(AutoScalingEventPublisher.class);
    private final AutoScalingLifecycleNotifier notifier = mock(AutoScalingLifecycleNotifier.class);
    private AutoScalingService service;
    private AutoScalingGroup group;

    @BeforeEach
    void setUp() {
        service = service(publisher, notifier);
        group = group(service);
    }

    @Test
    void aTopicPutIntoTheConfigurationIsSentTheTestNotificationOnEveryPut() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH));
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH, TERMINATE));

        verify(notifier, times(2)).testTopic(group.getAutoScalingGroupArn(), GROUP, group.getServiceLinkedRoleArn(),
                TOPIC);
    }

    @Test
    void aPutThatIsRefusedSendsNothing() {
        assertThrows(AwsException.class, () -> service.putNotificationConfiguration(REGION, GROUP, TOPIC,
                List.of("autoscaling:NOT_AN_EVENT")));
        assertThrows(AwsException.class, () -> service.putNotificationConfiguration(REGION, GROUP, null,
                List.of(LAUNCH)));
        assertThrows(AwsException.class, () -> service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of()));
        assertThrows(AwsException.class, () -> service.putNotificationConfiguration(REGION, "missing", TOPIC,
                List.of(LAUNCH)));

        verifyNoInteractions(notifier);
    }

    @Test
    void aRefusedPutSaysWhyAndChangesNothing() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH));
        when(notifier.refusesTopic(group.getAutoScalingGroupArn(), group.getServiceLinkedRoleArn(), OTHER_TOPIC))
                .thenReturn(true);

        assertEquals("\"autoscaling:NOPE\" is not a valid Notification Type.",
                refusal(GROUP, TOPIC, "autoscaling:NOPE"));
        assertEquals("Invalid TopicARN: " + OTHER_TOPIC, refusal(GROUP, OTHER_TOPIC, LAUNCH));
        assertEquals("AutoScalingGroup name not found - absent", refusal("absent", OTHER_TOPIC, LAUNCH));

        assertEquals(List.of(TOPIC), service.notificationsOf(REGION, GROUP).stream()
                .map(NotificationConfiguration::getTopicArn).toList());
        verify(notifier, never()).testTopic(anyString(), anyString(), any(), eq(OTHER_TOPIC));
    }

    private String refusal(String groupName, String topicArn, String type) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.putNotificationConfiguration(REGION, groupName, topicArn, List.of(type)));
        assertEquals("ValidationError", refused.getErrorCode());
        return refused.getMessage();
    }

    @Test
    void anInstanceThatEndedOutsideTheGroupIsToldAsATermination() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(TERMINATE));
        ScalingActivity activity = service.recordActivity(REGION, GROUP, "Removing stale references.",
                "The instance is gone.", "Successful");

        service.endedOutside(group, activity.getActivityId(), List.of("i-1"));

        ArgumentCaptor<AutoScalingLifecycleNotifier.Scaling> told =
                ArgumentCaptor.forClass(AutoScalingLifecycleNotifier.Scaling.class);
        verify(notifier).scaling(eq(group.getAutoScalingGroupArn()), eq(GROUP), eq(group.getServiceLinkedRoleArn()),
                eq(List.of(TOPIC)), told.capture());
        assertEquals(TERMINATE, told.getValue().event());
        assertEquals("i-1", told.getValue().instanceId());
        assertEquals("InProgress", told.getValue().statusCode());
        assertEquals(50, told.getValue().progress());
    }

    @Test
    void aServiceWithoutANotifierStillStoresTheConfiguration() {
        AutoScalingService plain = service(publisher, null);
        plain.createAutoScalingGroup(REGION, "plain", null, "lt-original", null, "1", null, 0, 3, 1, 300,
                List.of(REGION + "a"), List.of("subnet-12345678"), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());

        assertDoesNotThrow(() -> plain.putNotificationConfiguration(REGION, "plain", TOPIC, List.of(LAUNCH)));

        assertEquals(1, plain.notificationsOf(REGION, "plain").size());
    }

    @Test
    void aLaunchIsToldToTheTopicsThatTakeTheLaunchEventOnly() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH, TERMINATE));
        service.putNotificationConfiguration(REGION, GROUP, OTHER_TOPIC, List.of(TERMINATE, LAUNCH_ERROR));
        Instance instance = new Instance();
        ScalingActivity activity = new ScalingActivity();

        service.instanceLaunched(group, instance, activity);

        Consumer<AutoScalingLifecycleNotifier.Scaling> listener = listener(publisher, "launched");
        assertNotNull(listener);
        AutoScalingLifecycleNotifier.Scaling scaling = scaling(LAUNCH, "i-1");
        listener.accept(scaling);
        verify(notifier).scaling(group.getAutoScalingGroupArn(), GROUP, group.getServiceLinkedRoleArn(),
                List.of(TOPIC), scaling);
    }

    @Test
    void aLaunchNobodyAsksForIsToldToNoOne() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(TERMINATE, LAUNCH_ERROR));

        service.instanceLaunched(group, new Instance(), new ScalingActivity());

        verify(publisher).launched(eq(group), any(Instance.class), any(ScalingActivity.class), isNull());
    }

    @Test
    void aTerminationIsToldToTheTopicsThatTakeTheTerminateEvent() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH));
        service.putNotificationConfiguration(REGION, GROUP, OTHER_TOPIC, List.of(TERMINATE));

        service.terminationObserver(group, List.of("i-1"));

        Consumer<AutoScalingLifecycleNotifier.Scaling> listener = listener(publisher, "termination");
        assertNotNull(listener);
        AutoScalingLifecycleNotifier.Scaling scaling = scaling(TERMINATE, "i-1");
        listener.accept(scaling);
        verify(notifier).scaling(group.getAutoScalingGroupArn(), GROUP, group.getServiceLinkedRoleArn(),
                List.of(OTHER_TOPIC), scaling);
    }

    @Test
    void aTerminationNobodyAsksForIsToldToNoOne() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH));

        service.terminationObserver(group, List.of("i-1"));

        verify(publisher).termination(eq(group), eq(List.of("i-1")), isNull());
    }

    @Test
    void aTerminationStillTellsTheTopicsTheGroupHadWhenItsInstanceWasTaken() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(TERMINATE));
        service.terminationObserver(group, List.of("i-1"));
        Consumer<AutoScalingLifecycleNotifier.Scaling> listener = listener(publisher, "termination");
        service.deleteNotificationConfiguration(REGION, GROUP, TOPIC);

        AutoScalingLifecycleNotifier.Scaling scaling = scaling(TERMINATE, "i-1");
        listener.accept(scaling);

        verify(notifier).scaling(group.getAutoScalingGroupArn(), GROUP, group.getServiceLinkedRoleArn(),
                List.of(TOPIC), scaling);
    }

    @Test
    void aFailedLaunchIsToldOnceToTheTopicsThatTakeTheLaunchErrorEvent() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH_ERROR));
        service.putNotificationConfiguration(REGION, GROUP, OTHER_TOPIC, List.of(LAUNCH, TERMINATE_ERROR));

        String activityId = failed();

        service.scalingFailed(group, LAUNCH_ERROR, activityId, List.of());

        ArgumentCaptor<AutoScalingLifecycleNotifier.Scaling> told =
                ArgumentCaptor.forClass(AutoScalingLifecycleNotifier.Scaling.class);
        verify(notifier).scaling(eq(group.getAutoScalingGroupArn()), eq(GROUP), eq(group.getServiceLinkedRoleArn()),
                eq(List.of(TOPIC)), told.capture());
        AutoScalingLifecycleNotifier.Scaling scaling = told.getValue();
        ScalingActivity recorded = service.activityForEvent(activityId);
        assertEquals(LAUNCH_ERROR, scaling.event());
        assertEquals(activityId, scaling.activityId());
        assertEquals("Launching a new EC2 instance.", scaling.description());
        assertEquals("At the time an instance was started.", scaling.cause());
        assertEquals(recorded.getStartTime(), scaling.started());
        assertEquals(recorded.getEndTime(), scaling.ended());
        assertEquals("Failed", scaling.statusCode());
        assertEquals("Not enough capacity.", scaling.statusMessage());
        assertEquals(100, scaling.progress());
        assertNull(scaling.instanceId());
    }

    @Test
    void aFailedTerminationIsToldOncePerInstanceItConcerned() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(TERMINATE_ERROR));

        service.scalingFailed(group, TERMINATE_ERROR, failed(), List.of("i-1", "i-2"));

        ArgumentCaptor<AutoScalingLifecycleNotifier.Scaling> told =
                ArgumentCaptor.forClass(AutoScalingLifecycleNotifier.Scaling.class);
        verify(notifier, times(2)).scaling(eq(group.getAutoScalingGroupArn()), eq(GROUP),
                eq(group.getServiceLinkedRoleArn()), eq(List.of(TOPIC)), told.capture());
        assertEquals("i-1", told.getAllValues().get(0).instanceId());
        assertEquals("i-2", told.getAllValues().get(1).instanceId());
    }

    @Test
    void aFailureNobodyAsksForIsToldToNoOne() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH, TERMINATE_ERROR));

        service.scalingFailed(group, LAUNCH_ERROR, failed(), List.of());
        service.scalingFailed(group, LAUNCH_ERROR, null, List.of());
        service.scalingFailed(group, LAUNCH_ERROR, "unknown-activity", List.of());

        verify(notifier, never()).scaling(anyString(), anyString(), any(), anyList(), any());
    }

    @Test
    void aNotifierThatFailsNeverFailsTheFailureItWasToldAbout() {
        service.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH_ERROR));
        doThrow(new IllegalStateException("The notifier is gone.")).when(notifier)
                .scaling(anyString(), anyString(), any(), anyList(), any());

        assertDoesNotThrow(() -> service.scalingFailed(group, LAUNCH_ERROR, failed(), List.of()));
    }

    @Test
    void aServiceWithoutANotifierToldOfAFailureOrAScalingDoesNothing() {
        AutoScalingService plain = service(publisher, null);
        AutoScalingGroup plainGroup = group(plain);
        plain.putNotificationConfiguration(REGION, GROUP, TOPIC, List.of(LAUNCH, LAUNCH_ERROR, TERMINATE));

        assertDoesNotThrow(() -> plain.scalingFailed(plainGroup, LAUNCH_ERROR, "any-activity", List.of()));
        plain.instanceLaunched(plainGroup, new Instance(), new ScalingActivity());
        plain.terminationObserver(plainGroup, List.of("i-1"));

        verify(publisher).launched(eq(plainGroup), any(Instance.class), any(ScalingActivity.class), isNull());
        verify(publisher).termination(eq(plainGroup), eq(List.of("i-1")), isNull());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Consumer<AutoScalingLifecycleNotifier.Scaling> listener(AutoScalingEventPublisher publisher,
                                                                           String method) {
        ArgumentCaptor<Consumer<AutoScalingLifecycleNotifier.Scaling>> captured =
                ArgumentCaptor.forClass((Class) Consumer.class);
        if ("launched".equals(method)) {
            verify(publisher).launched(any(AutoScalingGroup.class), any(Instance.class), any(ScalingActivity.class),
                    captured.capture());
        } else {
            verify(publisher).termination(any(AutoScalingGroup.class), anyList(), captured.capture());
        }
        return captured.getValue();
    }

    private static AutoScalingLifecycleNotifier.Scaling scaling(String event, String instanceId) {
        return new AutoScalingLifecycleNotifier.Scaling(event, "act-1", "Description", "Cause", STARTED, ENDED,
                "InProgress", "", 50, instanceId, "subnet-0abc", "us-east-1a");
    }

    /** A failed activity as the reconciler records it, and its id. */
    private String failed() {
        ScalingActivity activity = service.recordActivity(REGION, GROUP, "Launching a new EC2 instance.",
                "At the time an instance was started.", "Failed");
        service.completeActivity(activity.getActivityId(), "Failed", "Not enough capacity.");
        return activity.getActivityId();
    }

    private static AutoScalingService service(AutoScalingEventPublisher publisher,
                                              AutoScalingLifecycleNotifier notifier) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        AutoScalingService result = new AutoScalingService(null, null, config, null, publisher, notifier);
        result.regionResolver = new RegionResolver(REGION, "000000000000");
        return result;
    }

    private static AutoScalingGroup group(AutoScalingService service) {
        return service.createAutoScalingGroup(REGION, GROUP, null, "lt-original", null, "1", null, 0, 3, 1, 300,
                List.of(REGION + "a"), List.of("subnet-12345678"), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
    }
}
