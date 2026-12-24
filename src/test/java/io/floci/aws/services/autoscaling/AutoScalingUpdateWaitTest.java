package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.elbv2.ElbV2Service;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * UpdateAutoScalingGroup and CreateAutoScalingGroup with and without {@code update-awaits-instances} and
 * {@code create-awaits-instances} of {@code floci.services.autoscaling}.
 */
class AutoScalingUpdateWaitTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "updated";

    private final AsgInstance first = member("i-1", "InService");
    private final AsgInstance second = member("i-2", "Pending");
    private AutoScalingService service;

    private static AsgInstance member(String id, String state) {
        AsgInstance member = new AsgInstance();
        member.setInstanceId(id);
        member.setLifecycleState(state);
        return member;
    }

    private void start(boolean updateAwaitsInstances) {
        start(updateAwaitsInstances, false);
    }

    private void start(boolean updateAwaitsInstances, boolean createAwaitsInstances) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        when(config.services().autoscaling().updateAwaitsInstances()).thenReturn(updateAwaitsInstances);
        when(config.services().autoscaling().createAwaitsInstances()).thenReturn(createAwaitsInstances);
        service = new AutoScalingService(null, mock(ElbV2Service.class), config, null);
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, GROUP, null, "lt-test", null, "1", null, 0, 3, 1, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
        AutoScalingGroup group = group();
        group.getInstances().addAll(List.of(first, second));
        service.saveAutoScalingGroupIfPresent(group);
    }

    private AutoScalingGroup group() {
        return service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst();
    }

    /** The request that asks for this many instances. */
    private CompletableFuture<Integer> update(int desired) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.putSingle("AutoScalingGroupName", GROUP);
        parameters.putSingle("DesiredCapacity", String.valueOf(desired));
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service);
        return CompletableFuture.supplyAsync(() -> handler.handle("UpdateAutoScalingGroup", parameters, REGION).getStatus());
    }

    @Test
    void withTheSettingItAnswersOnceTheGroupHasItsInstancesInService() throws Exception {
        start(true);
        CompletableFuture<Integer> answer = update(2);
        assertThrows(TimeoutException.class, () -> answer.get(300, TimeUnit.MILLISECONDS));
        second.setLifecycleState("InService");
        assertEquals(200, answer.get(10, TimeUnit.SECONDS));

        CompletableFuture<Integer> fewer = update(1);
        second.setLifecycleState("Terminating");
        assertThrows(TimeoutException.class, () -> fewer.get(300, TimeUnit.MILLISECONDS));
        group().getInstances().remove(second);
        assertEquals(200, fewer.get(10, TimeUnit.SECONDS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNewGroupIsAnsweredWithItsInstancesInServiceOnlyWithTheSetting(boolean createAwaitsInstances) throws Exception {
        start(false, createAwaitsInstances);
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        Map.of("AutoScalingGroupName", "created", "LaunchTemplate.LaunchTemplateId", "lt-test", "LaunchTemplate.Version",
                "1", "MinSize", "0", "MaxSize", "1", "DesiredCapacity", "1", "AvailabilityZones.member.1", REGION + "a")
                .forEach(parameters::putSingle);
        AutoScalingQueryHandler handler = new AutoScalingQueryHandler(service);

        CompletableFuture<Integer> answer = CompletableFuture.supplyAsync(
                () -> handler.handle("CreateAutoScalingGroup", parameters, REGION).getStatus());

        if (createAwaitsInstances) {
            assertThrows(TimeoutException.class, () -> answer.get(300, TimeUnit.MILLISECONDS));
            AutoScalingGroup created = service.describeAutoScalingGroups(REGION, List.of("created")).getFirst();
            created.getInstances().add(member("i-3", "InService"));
            service.saveAutoScalingGroupIfPresent(created);
        }
        assertEquals(200, answer.get(10, TimeUnit.SECONDS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"without the setting", "with launches suspended"})
    void otherwiseItAnswersAtOnce(String otherwise) throws Exception {
        start(!"without the setting".equals(otherwise));
        if ("with launches suspended".equals(otherwise)) {
            service.suspendProcesses(REGION, GROUP, List.of("Launch"));
        }
        assertEquals(200, update(2).get(10, TimeUnit.SECONDS));
        assertEquals("Pending", second.getLifecycleState());
    }
}
