package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The machine has 12,000 MiB available and keeps 8,000 of them, and an instance takes 4,000: there is room for one. */
class Ec2HostMemoryTest {

    private static final String REGION = "us-east-1";
    private final AtomicLong available = new AtomicLong(12_000);
    private final ManualClock clock = new ManualClock(Instant.ofEpochSecond(1_800_000_000));
    private final Ec2Service service = service(8_000, 4_000);

    @Test
    void aLaunchThatLeavesTooLittleIsRefusedAsEc2RefusesOneThatItHasNoHostFor() {
        launch(1, 1);
        AwsException refused = refused(() -> launch(1, 1));
        assertEquals(500, refused.getHttpStatus());
        assertTrue(refused.getMessage().startsWith("We currently do not have sufficient t3.micro capacity in the "
                + "Availability Zone you requested (us-east-1"), refused.getMessage());
        assertEquals(1, alive(), "the refused launch leaves nothing behind");
        available.set(11_000);
        assertEquals(refused.getMessage(), refused(() -> launch(1, 1)).getMessage(),
                "an Auto Scaling group records each message once, so it has no figure that changes");
    }

    @Test
    void whatWasGrantedCountsUntilTheFreeMemoryShowsIt() {
        launch(1, 1);
        clock.advance(Ec2HostMemory.GROWS_FOR.dividedBy(2));
        available.set(14_000);
        launch(1, 1); // half of the first one is still to come: 14,000 - 2,000 - 4,000
        clock.advance(Ec2HostMemory.GROWS_FOR);
        available.set(12_000);
        launch(1, 1);
        available.set(11_999);
        clock.advance(Ec2HostMemory.GROWS_FOR);
        refused(() -> launch(1, 1));
    }

    @Test
    void aReservationHoldsItsPlaceForItsOwnInstance() {
        CapacityReservation open = reserve(1, "open");
        refused(() -> reserve(1, "open"));
        refused(() -> service.runInstances(REGION, "ami-test", "t3.small", 1, 1, null, List.of(), null, null, List.of(),
                null, null));
        launch(1, 1);
        assertEquals(0, reservation(open).getAvailableInstanceCount());
        refused(() -> launch(1, 1));
    }

    @Test
    void aLaunchThatDoesNotNameItsReservationCountsOnce() {
        CapacityReservation first = reserve(1, "targeted");
        launch(1, 1);
        assertEquals(1, reservation(first).getAvailableInstanceCount(), "as on AWS, only a launch that names it takes it");
        refused(() -> launch(1, 1));
        available.set(16_000);
        CapacityReservation second = reserve(1, "targeted");
        refused(() -> service.runInstances(REGION, "ami-test", "t3.small", 1, 1, null, List.of(), null, null, List.of(),
                null, null));
        assertEquals(1, reservation(second).getAvailableInstanceCount());
        launch(1, 1);
    }

    /** Three applications, each with a reservation that it keeps after its launches. */
    @Test
    void reservationsSideBySideArePromisedOnlyUntilTheirLaunches() {
        for (int application = 0; application < 3; application++) {
            available.set(8_000 + 6 * 4_000);
            reserve(6, "targeted");
            for (int instance = 0; instance < 6; instance++) {
                launch(1, 1);
            }
            refused(() -> launch(1, 1));
            clock.advance(Ec2HostMemory.GROWS_FOR);
        }
        available.set(12_000);
        launch(1, 1);
    }

    @Test
    void aLaunchWithAReservedPlaceIsNotAskedForItsMemoryAgain() {
        reserve(1, "targeted");
        available.set(9_000); // something else has taken memory since then
        launch(1, 1);
        refused(() -> launch(1, 1));
    }

    @Test
    void theEndOfAnInstanceDoesNotReserveItsPlaceAgain() {
        reserve(1, "targeted");
        Instance launched = launch(1, 1).getFirst();
        clock.advance(Ec2HostMemory.GROWS_FOR);
        service.terminateInstances(REGION, List.of(launched.getInstanceId()));
        service.runInstances(REGION, "ami-test", "t3.small", 1, 1, null, List.of(), null, null, List.of(), null, null);
    }

    @Test
    void aPlaceThatNobodyUsesCountsForTwoMinutes() {
        CapacityReservation reservation = reserve(1, "targeted");
        clock.advance(Ec2HostMemory.PLACES_COUNT_FOR.minusMillis(1));
        refused(() -> reserve(1, "targeted"));
        clock.advance(Duration.ofMillis(1));
        reserve(1, "targeted");
        assertEquals(1, reservation(reservation).getAvailableInstanceCount(), "it is as good as before for whoever names it");
    }

    @Test
    void anOpenReservationOverRunningInstancesAsksOnlyForThePlacesThatAreLeft() {
        launch(1, 1).getFirst().setState(InstanceState.running());
        clock.advance(Ec2HostMemory.GROWS_FOR);
        available.set(8_000);
        assertEquals(0, reservation(reserve(1, "open")).getAvailableInstanceCount());
        refused(() -> reserve(1, "open"));
    }

    @Test
    void aCancelledReservationGivesItsPlaceBackAndALargerOneNeedsMore() {
        CapacityReservation targeted = reserve(1, "targeted");
        refused(() -> service.modifyCapacityReservation(REGION, targeted.getCapacityReservationId(), 2, null, null, null));
        assertEquals(1, reservation(targeted).getTotalInstanceCount());
        refused(() -> reserve(1, "targeted"));
        service.cancelCapacityReservation(REGION, targeted.getCapacityReservationId());
        CapacityReservation larger = reserve(1, "targeted");
        available.set(16_000);
        service.modifyCapacityReservation(REGION, larger.getCapacityReservationId(), 2, null, null, null);
        refused(() -> reserve(1, "targeted"));
        service.clear();
        reserve(2, "targeted");
    }

    @Test
    void aBatchGetsWhatFitsAndNoneBelowItsMinimum() {
        available.set(20_000);
        assertEquals(3, launch(1, 5).size());
        refused(() -> launch(1, 5));
        available.set(24_000);
        refused(() -> launch(2, 5));
        assertEquals(3, alive());
    }

    @Test
    void aBatchGetsThePlacesThatItReservedAndWhatFitsBesideThem() {
        available.set(24_000);
        reserve(3, "targeted");
        refused(() -> launch(5, 5));
        assertEquals(4, launch(1, 5).size());
    }

    @Test
    void anInstanceThatCannotStartStaysStopped() {
        Instance stopped = new Instance();
        stopped.setInstanceId("i-stopped");
        stopped.setRegion(REGION);
        stopped.setOwnerId("000000000000");
        stopped.setInstanceType("t3.micro");
        stopped.setState(InstanceState.stopped());
        service.putInstanceForTest(stopped);
        available.set(11_999);
        refused(() -> service.startInstances(REGION, List.of("i-stopped")));
        assertEquals("stopped", stopped.getState().getName());
        available.set(12_000);
        service.startInstances(REGION, List.of("i-stopped"));
        refused(() -> launch(1, 1));
    }

    @Test
    void withoutTheSettingNothingIsRefusedAndWithoutAnAmountTheTypeCounts() {
        available.set(0);
        assertEquals(2, service(0, 4_000).runInstances(REGION, "ami-test", "t3.micro", 2, 2, null, List.of(), null, null,
                List.of(), null, null).getInstances().size());
        Ec2Service byType = service(1_000, 0);
        available.set(1_000 + 1_023);
        refused(() -> byType.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), null, null, List.of(),
                null, null));
        available.set(1_000 + 1_024); // a t3.micro has 1 GiB
        byType.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), null, null, List.of(), null, null);
    }

    @Test
    void theFreeMemoryIsWhatTheKernelCallsAvailable() {
        assertEquals(2_048, Ec2HostMemory.available(List.of("MemTotal:       131072000 kB", "MemFree:          524288 kB",
                "MemAvailable:    2097152 kB")));
        assertThrows(IllegalArgumentException.class, () -> Ec2HostMemory.available(List.of("MemFree: 1 kB")));
    }

    private static AwsException refused(Executable request) {
        AwsException refused = assertThrows(AwsException.class, request);
        assertEquals("InsufficientInstanceCapacity", refused.getErrorCode(), refused.getMessage());
        return refused;
    }

    private List<Instance> launch(int least, int most) {
        return service.runInstances(REGION, "ami-test", "t3.micro", least, most, null, List.of(), null, null, List.of(),
                null, null).getInstances();
    }

    private CapacityReservation reserve(int count, String matching) {
        return service.createCapacityReservation(REGION, "t3.micro", "Linux/UNIX", REGION + "a", null, count, null, null,
                null, null, null, matching, null, null);
    }

    private CapacityReservation reservation(CapacityReservation made) {
        return service.describeCapacityReservations(REGION, List.of(made.getCapacityReservationId()), Map.of()).getFirst();
    }

    private long alive() {
        return service.describeInstances(REGION, List.of(), Map.of()).stream().flatMap(one -> one.getInstances().stream())
                .filter(instance -> "pending".equals(instance.getState().getName())).count();
    }

    private Ec2Service service(int keepFreeMb, int instanceMb) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services().ec2().hostMemoryReserveMb()).thenReturn(keepFreeMb);
        when(config.services().ec2().instanceMemoryMb()).thenReturn(instanceMb);
        when(config.services().ec2().mockPublicAddresses())
                .thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        when(config.services().ec2().mockPublicAddress()).thenReturn(Optional.empty());
        AmiImageResolver images = mock(AmiImageResolver.class);
        when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal("floci/base:latest"));
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        doAnswer(call -> {
            call.<Instance>getArgument(0).setState(InstanceState.terminated());
            return null;
        }).when(containers).terminate(any(), any());
        return new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), images,
                mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory("000000000000"),
                clock) {
            @Override
            long availableHostMemoryMb() {
                return available.get();
            }
        };
    }
}
