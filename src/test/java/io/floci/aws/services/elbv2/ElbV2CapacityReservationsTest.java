package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.ReservedCapacity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ElbV2CapacityReservationsTest {

    private static final Instant NOON = Instant.parse("2026-03-01T12:00:00Z");

    @ParameterizedTest
    @CsvSource({"application, 100, 15000", "network, 5500, 90000"})
    void aReservationIsWithinTheLimitsOfItsType(String type, int least, int most) {
        LoadBalancer balancer = balancer(type);
        assertEquals(least, ElbV2CapacityReservations.reserve(balancer, least, false, NOON).capacityUnits());
        assertEquals(most, ElbV2CapacityReservations.reserve(balancer, most, false, NOON).capacityUnits());
        assertRefused("InvalidConfigurationRequest", balancer, least - 1, false, NOON);
        assertRefused("CapacityUnitsLimitExceeded", balancer, most + 1, false, NOON);
    }

    @Test
    void theGuideOfAGatewayLoadBalancerHasNoMaximum() {
        assertEquals(90_001, ElbV2CapacityReservations.reserve(balancer("gateway"), 90_001, false, NOON)
                .capacityUnits());
        assertRefused("InvalidConfigurationRequest", balancer("gateway"), 5_499, false, NOON);
    }

    @Test
    void onlyANetworkLoadBalancerWithATlsListenerHasNoReservation() {
        assertRefused("OperationNotPermitted", balancer("network"), 5_500, true, NOON);
        assertEquals(5_500, ElbV2CapacityReservations.reserve(balancer("gateway"), 5_500, true, NOON).capacityUnits());
    }

    @Test
    void aReservationIsLoweredTwiceADay() {
        LoadBalancer balancer = balancer("application");
        reserve(balancer, 500, NOON);
        reserve(balancer, 400, NOON);
        reserve(balancer, 450, NOON);
        assertEquals(1, balancer.getReservedCapacity().decreasesOn(NOON));
        ReservedCapacity lowest = reserve(balancer, 300, NOON.plusSeconds(60));
        assertEquals(new ReservedCapacity(300, NOON.plusSeconds(60), 2, NOON.plusSeconds(60)), lowest);

        Instant evening = NOON.plus(Duration.ofHours(11));
        assertRefused("CapacityDecreaseRequestLimitExceeded", balancer, 299, false, evening);
        reserve(balancer, 350, evening);
        assertRefused("CapacityDecreaseRequestLimitExceeded", balancer, 349, false, evening);

        Instant tomorrow = NOON.plus(Duration.ofHours(12));
        assertEquals(1, reserve(balancer, 200, tomorrow).decreasesOn(tomorrow));
    }

    private static ReservedCapacity reserve(LoadBalancer balancer, int units, Instant now) {
        balancer.setReservedCapacity(ElbV2CapacityReservations.reserve(balancer, units, false, now));
        return balancer.getReservedCapacity();
    }

    private static void assertRefused(String code, LoadBalancer balancer, int units, boolean tls, Instant now) {
        assertEquals(code, assertThrows(AwsException.class,
                () -> ElbV2CapacityReservations.reserve(balancer, units, tls, now)).getErrorCode());
    }

    private static LoadBalancer balancer(String type) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerName("reserved");
        balancer.setType(type);
        balancer.setAvailabilityZones(Stream.of("us-east-1a", "us-east-1b").map(name -> {
            AvailabilityZone zone = new AvailabilityZone();
            zone.setZoneName(name);
            return zone;
        }).toList());
        return balancer;
    }
}
