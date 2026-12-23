package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AutoScalingLifecycleHookNotificationTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "test-asg";
    private static final String LAUNCHING = "autoscaling:EC2_INSTANCE_LAUNCHING";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:hooks";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:hooks";
    private static final String ROLE = "arn:aws:iam::000000000000:role/hook";

    private AutoScalingLifecycleNotifier notifier;
    private AutoScalingService service;
    private String groupArn;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        notifier = mock(AutoScalingLifecycleNotifier.class);
        service = new AutoScalingService(null, null, config, null, null, notifier);
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        AutoScalingGroup group = service.createAutoScalingGroup(REGION, GROUP, null, "lt-original", null, "1", null,
                0, 3, 1, 300, List.of(REGION + "a"), List.of("subnet-12345678"), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());
        groupArn = group.getAutoScalingGroupArn();
    }

    @Test
    void aHookWithATargetAndARoleIsTestedForTheGroupBeforeItIsStored() {
        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, "metadata", null, null);

        verify(notifier).testNotification(groupArn, GROUP, QUEUE, ROLE);
        LifecycleHook stored = hook("hook");
        assertEquals(QUEUE, stored.getNotificationTargetArn());
        assertEquals(ROLE, stored.getRoleArn());
    }

    @Test
    void aHookThatTheTargetOrTheRoleRefusesIsNotStored() {
        doThrow(new AwsException("ValidationError", "refused", 400)).when(notifier)
                .testNotification(groupArn, GROUP, TOPIC, ROLE);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, TOPIC, ROLE, null, null, null));

        assertEquals("refused", refused.getMessage());
        assertTrue(service.describeLifecycleHooks(REGION, GROUP, null).isEmpty());
    }

    @Test
    void aRefusedUpdateLeavesTheStoredHookAsItWas() {
        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, 60, null);
        doThrow(new AwsException("ValidationError", "refused", 400)).when(notifier)
                .testNotification(groupArn, GROUP, TOPIC, ROLE);

        assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, GROUP, "hook", null, TOPIC, null, null, 120, null));

        LifecycleHook stored = hook("hook");
        assertEquals(QUEUE, stored.getNotificationTargetArn());
        assertEquals(60, stored.getHeartbeatTimeout());
    }

    @Test
    void anUpdateOfTheRoleTestsTheTargetTheHookAlreadyHas() {
        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, null, null);
        String other = "arn:aws:iam::000000000000:role/other";

        service.putLifecycleHook(REGION, GROUP, "hook", null, null, other, null, null, null);

        verify(notifier).testNotification(groupArn, GROUP, QUEUE, other);
        assertEquals(other, hook("hook").getRoleArn());
    }

    @Test
    void anUpdateOfTheTargetTestsItWithTheRoleTheHookAlreadyHas() {
        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, null, null);

        service.putLifecycleHook(REGION, GROUP, "hook", null, TOPIC, null, null, null, null);

        verify(notifier).testNotification(groupArn, GROUP, TOPIC, ROLE);
        assertEquals(TOPIC, hook("hook").getNotificationTargetArn());
    }

    @Test
    void anUpdateOfOtherSettingsTestsNothing() {
        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, null, null);

        service.putLifecycleHook(REGION, GROUP, "hook", null, null, null, "metadata", 90, "ABANDON");

        verify(notifier, times(1)).testNotification(groupArn, GROUP, QUEUE, ROLE);
        assertEquals("ABANDON", hook("hook").getDefaultResult());
    }

    @Test
    void anEmptyTargetRemovesTheTargetAndTestsNothing() {
        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, null, null);

        service.putLifecycleHook(REGION, GROUP, "hook", null, "", null, null, null, null);

        verify(notifier, times(1)).testNotification(groupArn, GROUP, QUEUE, ROLE);
        assertNull(hook("hook").getNotificationTargetArn());
        assertEquals(ROLE, hook("hook").getRoleArn());
    }

    @Test
    void aHookWithoutATargetOrARoleSendsNothing() {
        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, null, null, null, null, null);

        verifyNoInteractions(notifier);
        assertEquals(1, service.describeLifecycleHooks(REGION, GROUP, null).size());
    }

    @Test
    void aTargetThatIsNeitherATopicNorAQueueIsStoredWithoutATest() {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:hook";

        service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, function, ROLE, null, null, null);

        verifyNoMoreInteractions(notifier);
        assertEquals(function, hook("hook").getNotificationTargetArn());
    }

    @Test
    void aRequestThatIsInvalidFailsBeforeAnythingIsSent() {
        assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, GROUP, "hook", "autoscaling:OTHER", QUEUE, ROLE, null, null,
                        null));
        assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, 5, null));
        assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, null, "MAYBE"));
        assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, GROUP, "bad name!", LAUNCHING, QUEUE, ROLE, null, null, null));
        assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, "missing", "hook", LAUNCHING, QUEUE, ROLE, null, null, null));
        assertThrows(AwsException.class,
                () -> service.putLifecycleHook(REGION, GROUP, "hook", null, QUEUE, ROLE, null, null, null));

        verify(notifier, times(0)).testNotification(any(), any(), any(), any());
        assertTrue(service.describeLifecycleHooks(REGION, GROUP, null).isEmpty());
    }

    @Test
    void aServiceWithoutANotifierStoresTheHookAsBefore() {
        AutoScalingService plain = new AutoScalingService();
        plain.regionResolver = new RegionResolver(REGION, "000000000000");
        plain.createAutoScalingGroup(REGION, GROUP, null, "lt-original", null, "1", null, 0, 3, 1, 300,
                List.of(REGION + "a"), List.of("subnet-12345678"), List.of(), List.of(), "EC2", 0,
                List.of("Default"), Map.of(), Map.of(), AsgOptionalFields.none());

        plain.putLifecycleHook(REGION, GROUP, "hook", LAUNCHING, QUEUE, ROLE, null, null, null);

        assertEquals(QUEUE, plain.describeLifecycleHooks(REGION, GROUP, null).get(0).getNotificationTargetArn());
    }

    private LifecycleHook hook(String name) {
        return service.describeLifecycleHooks(REGION, GROUP, List.of(name)).get(0);
    }
}
