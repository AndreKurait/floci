package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.eventbridge.EventBridgeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AutoScalingEventPublisherTest {
    private static final String ACCOUNT = "815670000071";
    private static final String REGION = "cn-north-1";
    private static final Instant NOW = Instant.parse("2026-11-13T00:00:00Z");
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EventBridgeService bus = mock(EventBridgeService.class);
    private final AutoScalingEventPublisher publisher =
            new AutoScalingEventPublisher(bus, mapper, Clock.fixed(NOW, ZoneOffset.UTC));
    private final BlockingQueue<Map<String, Object>> received = new LinkedBlockingQueue<>();

    @AfterEach
    void stop() {
        publisher.stop();
    }

    @Test
    void launchPreservesPartitionOwnershipPlacementAndDocumentedDetails() throws Exception {
        capture();
        publisher.start();
        Instance instance = instance();
        ScalingActivity activity = activity();
        publisher.launched(group(), instance, activity, null);

        Map<String, Object> event = take();
        assertEquals("aws.autoscaling", event.get("Source"));
        assertEquals("EC2 Instance Launch Successful", event.get("DetailType"));
        assertEquals(ACCOUNT, event.get("Account"));
        assertEquals(REGION, event.get("Region"));
        assertEquals("default", event.get("EventBusName"));
        assertEquals(NOW, event.get("Time"));
        JsonNode resources = mapper.valueToTree(event.get("Resources"));
        assertEquals(group().getAutoScalingGroupArn(), resources.get(0).asText());
        assertEquals("arn:aws-cn:ec2:cn-north-1:" + ACCOUNT + ":instance/i-owned", resources.get(1).asText());
        JsonNode detail = mapper.readTree((String) event.get("Detail"));
        assertEquals("i-owned", detail.path("EC2InstanceId").asText());
        assertEquals("owned-group", detail.path("AutoScalingGroupName").asText());
        assertEquals("activity-owned", detail.path("ActivityId").asText());
        assertEquals("desired capacity change", detail.path("Cause").asText());
        assertEquals("cn-north-1a", detail.path("Details").path("Availability Zone").asText());
        assertEquals("subnet-owned", detail.path("Details").path("Subnet ID").asText());
        assertEquals("EC2", detail.path("Origin").asText());
        assertEquals("AutoScalingGroup", detail.path("Destination").asText());
        assertEquals(NOW, Instant.parse(detail.path("StartTime").asText()));
        assertEquals(NOW, Instant.parse(detail.path("EndTime").asText()));
    }

    @Test
    void launchLifecycleActionNamesTheGroupAndCarriesTheDocumentedDetails() throws Exception {
        capture();
        publisher.start();
        publisher.launchLifecycleAction(group(), hook("my-hook", "metadata"), "i-owned", "token-1",
                NOW.plusNanos(123456789));

        Map<String, Object> event = take();
        assertEquals("aws.autoscaling", event.get("Source"));
        assertEquals("EC2 Instance-launch Lifecycle Action", event.get("DetailType"));
        assertEquals(ACCOUNT, event.get("Account"));
        assertEquals(REGION, event.get("Region"));
        assertEquals("default", event.get("EventBusName"));
        assertEquals(NOW, event.get("Time"));
        JsonNode resources = mapper.valueToTree(event.get("Resources"));
        assertEquals(1, resources.size());
        assertEquals(group().getAutoScalingGroupArn(), resources.get(0).asText());
        JsonNode detail = mapper.readTree((String) event.get("Detail"));
        assertEquals(8, detail.size());
        assertEquals("token-1", detail.path("LifecycleActionToken").asText());
        assertEquals("owned-group", detail.path("AutoScalingGroupName").asText());
        assertEquals("my-hook", detail.path("LifecycleHookName").asText());
        assertEquals("i-owned", detail.path("EC2InstanceId").asText());
        assertEquals("autoscaling:EC2_INSTANCE_LAUNCHING", detail.path("LifecycleTransition").asText());
        assertEquals("metadata", detail.path("NotificationMetadata").asText());
        assertEquals("EC2", detail.path("Origin").asText());
        assertEquals("AutoScalingGroup", detail.path("Destination").asText());
    }

    @Test
    void launchLifecycleActionLeavesOutNotificationMetadataTheHookDoesNotHave() throws Exception {
        capture();
        publisher.start();
        publisher.launchLifecycleAction(group(), hook("my-hook", null), "i-owned", "token-1", NOW);
        publisher.launchLifecycleAction(group(), hook("empty-hook", ""), "i-owned", "token-2", NOW);

        for (int sent = 0; sent < 2; sent++) {
            JsonNode detail = mapper.readTree((String) take().get("Detail"));
            assertEquals(7, detail.size());
            assertFalse(detail.has("NotificationMetadata"));
        }
    }

    @Test
    void launchLifecycleActionOfAGroupWithoutAnArnDoesNotFailTheLaunch() throws Exception {
        capture();
        publisher.start();
        AutoScalingGroup unnamed = new AutoScalingGroup();
        unnamed.setAutoScalingGroupName("owned-group");

        assertDoesNotThrow(() -> publisher.launchLifecycleAction(unnamed, hook("my-hook", null), "i-owned", "token-1",
                NOW));

        assertNull(received.poll(100, TimeUnit.MILLISECONDS));
    }

    @Test
    void terminationKeepsCapturedGroupAfterDeletionAndMutation() throws Exception {
        capture();
        AutoScalingGroup group = group();
        AutoScalingEventPublisher.Termination completed = publisher.termination(group, List.of("i-owned"), null);
        completed.activity(List.of("i-owned"), activity());
        group.setAutoScalingGroupName("other");
        group.setAutoScalingGroupArn("invalid");
        group.setRegion("us-west-2");
        Instance instance = instance();
        instance.setState(InstanceState.terminated());
        completed.accept(instance);
        instance.setSubnetId("changed-after-queue");
        publisher.start();

        Map<String, Object> event = take();
        JsonNode detail = mapper.readTree((String) event.get("Detail"));
        assertEquals("EC2 Instance Terminate Successful", event.get("DetailType"));
        assertEquals("owned-group", detail.path("AutoScalingGroupName").asText());
        assertEquals("subnet-owned", detail.path("Details").path("Subnet ID").asText());
        assertEquals("AutoScalingGroup", detail.path("Origin").asText());
        assertEquals("EC2", detail.path("Destination").asText());
        assertEquals(REGION, event.get("Region"));
        assertEquals(ACCOUNT, event.get("Account"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"launch", "terminate"})
    void successEventsUseDocumentedWholeSecondTimestamps(String transition) throws Exception {
        capture();
        AutoScalingEventPublisher fractional = new AutoScalingEventPublisher(bus, mapper,
                Clock.fixed(NOW.plusSeconds(1).plusNanos(987654321), ZoneOffset.UTC));
        fractional.start();
        try {
            ScalingActivity activity = activity();
            activity.setStartTime(NOW.plusNanos(123456789));
            Instance instance = instance();
            if ("launch".equals(transition)) {
                fractional.launched(group(), instance, activity, null);
            } else {
                instance.setState(InstanceState.terminated());
                AutoScalingEventPublisher.Termination termination = fractional.termination(group(), List.of("i-owned"), null);
                termination.activity(List.of("i-owned"), activity);
                termination.accept(instance);
            }

            Map<String, Object> event = take();
            assertEquals(NOW.plusSeconds(1), event.get("Time"));
            JsonNode detail = mapper.readTree((String) event.get("Detail"));
            assertEquals(NOW.toString(), detail.path("StartTime").asText());
            assertEquals(NOW.plusSeconds(1).toString(), detail.path("EndTime").asText());
        } finally {
            fractional.stop();
        }
    }

    @Test
    void pendingLaunchAndUnfinishedTerminationDoNotReachBus() throws Exception {
        capture();
        publisher.start();
        Instance instance = instance();
        instance.setState(InstanceState.pending());
        publisher.launched(group(), instance, activity(), null);
        instance.setState(InstanceState.shuttingDown());
        AutoScalingEventPublisher.Termination termination = publisher.termination(group(), List.of("i-owned"), null);
        termination.activity(List.of("i-owned"), activity());
        termination.accept(instance);

        assertNull(received.poll(100, TimeUnit.MILLISECONDS));
        verifyNoInteractions(bus);
    }

    @Test
    void wrongAccountOrRegionAndInvalidGroupDoNotReachBus() throws Exception {
        capture();
        publisher.start();
        Instance instance = instance();
        instance.setOwnerId("999999999999");
        publisher.launched(group(), instance, activity(), null);
        instance.setOwnerId(ACCOUNT);
        instance.setRegion("us-east-1");
        publisher.launched(group(), instance, activity(), null);
        AutoScalingGroup invalid = group();
        invalid.setAutoScalingGroupArn("invalid");
        instance.setState(InstanceState.terminated());
        assertNull(publisher.termination(invalid, List.of("i-owned"), null));

        assertNull(received.poll(100, TimeUnit.MILLISECONDS));
        verifyNoInteractions(bus);
    }

    @Test
    void busFailureDoesNotStopLaterEventsOrEscapeTheProducer() throws Exception {
        when(bus.putEvents(anyList(), eq(REGION))).thenThrow(new IllegalStateException("bus unavailable"))
                .thenAnswer(call -> {
                    List<Map<String, Object>> entries = call.getArgument(0);
                    received.add(entries.getFirst());
                    return new EventBridgeService.PutEventsResult(0, List.of());
                });
        publisher.start();

        assertDoesNotThrow(() -> publisher.launched(group(), instance(), activity(), null));
        assertDoesNotThrow(() -> publisher.launched(group(), instance(), activity(), null));

        assertNotNull(take());
        verify(bus, times(2)).putEvents(anyList(), eq(REGION));
    }

    @Test
    void nativeCompletionWaitsForActualActivityMetadata() throws Exception {
        capture();
        publisher.start();
        AutoScalingEventPublisher.Termination termination = publisher.termination(group(), List.of("i-owned"), null);
        Instance instance = instance();
        instance.setState(InstanceState.terminated());
        termination.accept(instance);
        assertNull(received.poll(100, TimeUnit.MILLISECONDS));

        termination.activity(List.of("i-owned"), activity());

        JsonNode detail = mapper.readTree((String) take().get("Detail"));
        assertEquals("activity-owned", detail.path("ActivityId").asText());
    }


    @ParameterizedTest
    @ValueSource(strings = {"launch", "native-first", "activity-first"})
    void completionDoesNotPrecedeActivityAcrossClockRollback(String transition) throws Exception {
        capture();
        publisher.start();
        ScalingActivity activity = activity();
        Instant started = NOW.plusSeconds(30);
        activity.setStartTime(started);
        Instance instance = instance();
        if ("launch".equals(transition)) {
            publisher.launched(group(), instance, activity, null);
        } else {
            instance.setState(InstanceState.terminated());
            AutoScalingEventPublisher.Termination termination =
                    publisher.termination(group(), List.of("i-owned"), null);
            if ("native-first".equals(transition)) {
                termination.accept(instance);
                assertNull(received.poll(100, TimeUnit.MILLISECONDS));
                termination.activity(List.of("i-owned"), activity);
            } else {
                termination.activity(List.of("i-owned"), activity);
                assertNull(received.poll(100, TimeUnit.MILLISECONDS));
                termination.accept(instance);
            }
        }

        Map<String, Object> event = take();
        JsonNode detail = mapper.readTree((String) event.get("Detail"));
        assertEquals(started, Instant.parse(detail.path("StartTime").asText()));
        assertEquals(started, Instant.parse(detail.path("EndTime").asText()));
        assertEquals(started, event.get("Time"));
    }

    @Test
    void aLaunchTellsTheListenerWhatItsNotificationNeeds() {
        List<AutoScalingLifecycleNotifier.Scaling> told = new ArrayList<>();

        publisher.launched(group(), instance(), activity(), told::add);

        assertEquals(1, told.size());
        AutoScalingLifecycleNotifier.Scaling scaling = told.getFirst();
        assertEquals("autoscaling:EC2_INSTANCE_LAUNCH", scaling.event());
        assertEquals("activity-owned", scaling.activityId());
        assertEquals("Launching a new EC2 instance: i-owned", scaling.description());
        assertEquals("desired capacity change", scaling.cause());
        assertEquals(NOW, scaling.started());
        assertEquals(NOW, scaling.ended());
        assertEquals("InProgress", scaling.statusCode());
        assertEquals("", scaling.statusMessage());
        assertEquals(50, scaling.progress());
        assertEquals("i-owned", scaling.instanceId());
        assertEquals("subnet-owned", scaling.subnetId());
        assertEquals("cn-north-1a", scaling.zone());
    }

    @Test
    void aTerminationTellsTheListenerOnlyOnceTheInstanceIsGone() {
        List<AutoScalingLifecycleNotifier.Scaling> told = new ArrayList<>();
        AutoScalingEventPublisher.Termination termination = publisher.termination(group(), List.of("i-owned"),
                told::add);
        termination.activity(List.of("i-owned"), activity());
        Instance instance = instance();
        instance.setState(InstanceState.shuttingDown());
        termination.accept(instance);
        assertTrue(told.isEmpty());

        instance.setState(InstanceState.terminated());
        termination.accept(instance);

        assertEquals(1, told.size());
        assertEquals("autoscaling:EC2_INSTANCE_TERMINATE", told.getFirst().event());
        assertEquals("Terminating EC2 instance: i-owned", told.getFirst().description());
        assertEquals("i-owned", told.getFirst().instanceId());
        assertEquals("subnet-owned", told.getFirst().subnetId());
    }

    @Test
    void aLaunchThatIsStillPendingTellsNoOne() {
        List<AutoScalingLifecycleNotifier.Scaling> told = new ArrayList<>();
        Instance instance = instance();
        instance.setState(InstanceState.pending());

        publisher.launched(group(), instance, activity(), told::add);

        assertTrue(told.isEmpty());
    }

    @Test
    void theListenerIsToldTheTimeToTheMillisecondAndItsFailureDoesNotHoldBackTheEvent() throws Exception {
        capture();
        AutoScalingEventPublisher fractional = new AutoScalingEventPublisher(bus, mapper,
                Clock.fixed(NOW.plusSeconds(1).plusNanos(987654321), ZoneOffset.UTC));
        fractional.start();
        try {
            List<AutoScalingLifecycleNotifier.Scaling> told = new ArrayList<>();
            ScalingActivity activity = activity();
            activity.setStartTime(NOW.plusNanos(123456789));

            fractional.launched(group(), instance(), activity, told::add);
            fractional.launched(group(), instance(), activity, scaling -> {
                throw new IllegalStateException("The notifier is gone.");
            });

            assertEquals(NOW.plusSeconds(1).plusNanos(987654321), told.getFirst().ended());
            assertEquals(NOW.plusNanos(123456789), told.getFirst().started());
            take();
            take();
        } finally {
            fractional.stop();
        }
    }

    private void capture() {
        when(bus.putEvents(anyList(), eq(REGION))).thenAnswer(call -> {
            List<Map<String, Object>> entries = call.getArgument(0);
            received.add(entries.getFirst());
            return new EventBridgeService.PutEventsResult(0, List.of());
        });
    }

    private Map<String, Object> take() throws InterruptedException {
        Map<String, Object> result = received.poll(3, TimeUnit.SECONDS);
        assertNotNull(result, "Expected a queued event to reach the default bus");
        return result;
    }

    private static AutoScalingGroup group() {
        AutoScalingGroup group = new AutoScalingGroup();
        group.setAutoScalingGroupName("owned-group");
        group.setRegion(REGION);
        group.setAutoScalingGroupArn("arn:aws-cn:autoscaling:cn-north-1:" + ACCOUNT
                + ":autoScalingGroup:owned:autoScalingGroupName/owned-group");
        return group;
    }

    private static LifecycleHook hook(String name, String metadata) {
        LifecycleHook hook = new LifecycleHook();
        hook.setLifecycleHookName(name);
        hook.setAutoScalingGroupName("owned-group");
        hook.setLifecycleTransition("autoscaling:EC2_INSTANCE_LAUNCHING");
        hook.setNotificationMetadata(metadata);
        return hook;
    }

    private static Instance instance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-owned");
        instance.setOwnerId(ACCOUNT);
        instance.setRegion(REGION);
        instance.setState(InstanceState.running());
        instance.setSubnetId("subnet-owned");
        Placement placement = new Placement();
        placement.setAvailabilityZone("cn-north-1a");
        instance.setPlacement(placement);
        return instance;
    }

    private static ScalingActivity activity() {
        ScalingActivity activity = new ScalingActivity();
        activity.setActivityId("activity-owned");
        activity.setStartTime(NOW);
        activity.setCause("desired capacity change");
        return activity;
    }
}
