package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AutoScalingLifecycleActionAnnouncementTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "test-asg";
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String LAUNCHING = "autoscaling:EC2_INSTANCE_LAUNCHING";
    private static final String TERMINATING = "autoscaling:EC2_INSTANCE_TERMINATING";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:hooks";
    private static final String ROLE = "arn:aws:iam::000000000000:role/hook";
    private static final Instant NOW = Instant.parse("2021-01-19T00:35:52.359Z");

    private final AutoScalingEventPublisher publisher = mock(AutoScalingEventPublisher.class);
    private final AutoScalingLifecycleNotifier notifier = mock(AutoScalingLifecycleNotifier.class);
    private AutoScalingService service;
    private AutoScalingGroup group;
    private AsgInstance member;

    @BeforeEach
    void setUp() {
        service = service(publisher, notifier);
        group = group(service);
        member = member(group);
    }

    @Test
    void anInstanceThatStartsWaitingAnnouncesEachLaunchingHookWithItsToken() {
        service.putLifecycleHook(REGION, GROUP, "first", LAUNCHING, QUEUE, ROLE, "metadata", null, null);
        service.putLifecycleHook(REGION, GROUP, "second", LAUNCHING, null, null, null, null, null);

        assertTrue(service.beginLaunchLifecycleActions(group, member, NOW));

        assertEquals("Pending:Wait", member.getLifecycleState());
        String firstToken = member.getLaunchLifecycleActions().get("first").token();
        String secondToken = member.getLaunchLifecycleActions().get("second").token();
        assertFalse(firstToken.equals(secondToken));
        verify(publisher).launchLifecycleAction(eq(group), hookNamed("first"), eq(INSTANCE), eq(firstToken), eq(NOW));
        verify(publisher).launchLifecycleAction(eq(group), hookNamed("second"), eq(INSTANCE), eq(secondToken),
                eq(NOW));
        verify(notifier).launching(eq(group), hookNamed("first"), eq(INSTANCE), eq(firstToken), eq(NOW));
        verify(notifier).launching(eq(group), hookNamed("second"), eq(INSTANCE), eq(secondToken), eq(NOW));
    }

    @Test
    void theAnnouncementCarriesTheHookTheTargetAndTheMetadataOfTheHook() {
        service.putLifecycleHook(REGION, GROUP, "first", LAUNCHING, QUEUE, ROLE, "metadata", null, null);

        service.beginLaunchLifecycleActions(group, member, NOW);

        ArgumentCaptor<LifecycleHook> hook = ArgumentCaptor.forClass(LifecycleHook.class);
        verify(notifier).launching(eq(group), hook.capture(), anyString(), anyString(), any(Instant.class));
        assertEquals(QUEUE, hook.getValue().getNotificationTargetArn());
        assertEquals(ROLE, hook.getValue().getRoleArn());
        assertEquals("metadata", hook.getValue().getNotificationMetadata());
    }

    @Test
    void aTerminatingHookIsNotAnnouncedForALaunch() {
        service.putLifecycleHook(REGION, GROUP, "leaving", TERMINATING, QUEUE, ROLE, null, null, null);

        assertFalse(service.beginLaunchLifecycleActions(group, member, NOW));

        assertEquals("Pending", member.getLifecycleState());
        verifyNoInteractions(publisher);
        verify(notifier, never()).launching(any(), any(), anyString(), anyString(), any());
    }

    @Test
    void aGroupWithoutHooksAnnouncesNothing() {
        assertFalse(service.beginLaunchLifecycleActions(group, member, NOW));

        verifyNoInteractions(publisher);
        verify(notifier, never()).launching(any(), any(), anyString(), anyString(), any());
    }

    @Test
    void aServiceWithoutAPublisherOrANotifierStillHoldsTheInstance() {
        AutoScalingService plain = service(null, null);
        AutoScalingGroup plainGroup = group(plain);
        AsgInstance plainMember = member(plainGroup);
        plain.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, null, null, null, null, null);

        assertTrue(plain.beginLaunchLifecycleActions(plainGroup, plainMember, NOW));

        assertEquals("Pending:Wait", plainMember.getLifecycleState());
    }

    private static LifecycleHook hookNamed(String name) {
        return argThat(hook -> hook != null && name.equals(hook.getLifecycleHookName()));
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

    private static AsgInstance member(AutoScalingGroup group) {
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId(INSTANCE);
        instance.setLifecycleState("Pending");
        instance.setHealthStatus("Healthy");
        group.setInstances(new ArrayList<>(List.of(instance)));
        return instance;
    }
}
