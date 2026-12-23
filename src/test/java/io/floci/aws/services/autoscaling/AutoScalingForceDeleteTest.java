package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2Service;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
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
        AutoScalingService service = new AutoScalingService(null, mock(ElbV2Service.class), config, null);
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, GROUP, null, "lt-test", null, "1", null, 0, 3, 2, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
        Ec2Service ec2 = mock(Ec2Service.class);
        service.ec2Service = ec2;
        AutoScalingGroup group = service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst();
        for (String id : List.of("i-1", "i-2")) {
            AsgInstance member = new AsgInstance();
            member.setInstanceId(id);
            member.setLifecycleState("InService");
            group.getInstances().add(member);
        }
        service.saveAutoScalingGroupIfPresent(group);
        doAnswer(call -> {
            assertEquals(List.of(), service.describeAutoScalingGroups(REGION, List.of(GROUP)), "The group goes first");
            return null;
        }).when(ec2).awaitFreedInterfaces(anyString(), any(), any());

        service.deleteAutoScalingGroup(REGION, GROUP, true);

        verify(ec2).terminateInstances(REGION, List.of("i-1"));
        verify(ec2).terminateInstances(REGION, List.of("i-2"));
        verify(ec2, times(awaitsInstances ? 1 : 0))
                .awaitFreedInterfaces(REGION, List.of("i-1", "i-2"), Duration.ofSeconds(25));
    }
}
