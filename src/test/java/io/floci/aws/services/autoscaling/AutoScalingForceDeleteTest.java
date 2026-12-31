package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2Service;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AutoScalingForceDeleteTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "force-deleted";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void waitsForItsInstancesOnlyWithTheSetting(boolean awaitsInstances) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        when(config.services().autoscaling().forceDeleteAwaitsInstances()).thenReturn(awaitsInstances);
        Ec2Service ec2 = mock(Ec2Service.class);
        AutoScalingService service = service(config, ec2);
        doAnswer(call -> {
            assertFalse(Thread.holdsLock(service.lockFor(REGION + "::" + GROUP)), "the wait holds up only the answer");
            return null;
        }).when(ec2).awaitFreedInterfaces(anyString(), any(), any());
        // A deletion that has ended before the answer is not waited for, with the setting or without it.
        CountDownLatch answered = new CountDownLatch(1);
        doAnswer(call -> {
            answered.await(10, TimeUnit.SECONDS);
            return List.of();
        }).when(ec2).awaitTerminated(anyString(), any(), any());

        service.deleteAutoScalingGroup(REGION, GROUP, true);

        verify(ec2, times(awaitsInstances ? 1 : 0))
                .awaitFreedInterfaces(REGION, List.of("i-1", "i-2"), Duration.ofSeconds(25));
        answered.countDown();
        verify(ec2, timeout(10_000)).terminateInstances(REGION, List.of("i-1", "i-2"));
    }

    /** Catches: an instance that EC2 no longer has keeps the others of its group running. */
    @Test
    void theOthersEndWhenEc2NoLongerHasOneOfTheInstances() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        when(config.services().autoscaling().forceDeleteAwaitsInstances()).thenReturn(true);
        Ec2Service ec2 = mock(Ec2Service.class);
        AutoScalingService service = service(config, ec2);
        AwsException missing = new AwsException("InvalidInstanceID.NotFound", "No such instance", 400);
        when(ec2.terminateInstances(REGION, List.of("i-1", "i-2"))).thenThrow(missing);
        when(ec2.terminateInstances(REGION, List.of("i-1"))).thenThrow(missing);

        service.deleteAutoScalingGroupIfPresent(REGION, GROUP);

        verify(ec2).terminateInstances(REGION, List.of("i-2"));
        assertEquals(List.of(), service.describeAutoScalingGroups(REGION, List.of(GROUP)));
    }

    /** One with a group of the instances i-1 and i-2. */
    private static AutoScalingService service(EmulatorConfig config, Ec2Service ec2) {
        AutoScalingService service = new AutoScalingService(null, mock(ElbV2Service.class), config, null);
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, GROUP, null, "lt-test", null, "1", null, 0, 3, 2, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
        service.ec2Service = ec2;
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst();
        for (String id : List.of("i-1", "i-2")) {
            AsgInstance member = new AsgInstance();
            member.setInstanceId(id);
            member.setLifecycleState("InService");
            group.getInstances().add(member);
        }
        service.saveAutoScalingGroupIfPresent(group);
        return service;
    }
}
