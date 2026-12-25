package io.floci.aws.services.ec2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2Fleet.LaunchedFrom;
import io.floci.aws.services.ec2.Ec2Fleet.Member;
import io.floci.aws.services.ec2.Ec2FleetRequest.Capacity;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs.FleetOverride;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** How a fleet splits and changes its capacity, chooses its launches, and is stored. */
class Ec2FleetTest {

    private static final String CAPACITY = "TargetCapacitySpecification.";

    /** A fleet of 2 On-Demand and 3 Spot units changed: what the request does not name keeps what it has. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "spot,      8, -, -, 2, 6",
            "spot,      4, -, -, 2, 2",
            "spot,      1, -, -, 1, 0",
            "on-demand, 8, -, -, 5, 3",
            "on-demand, 4, -, -, 1, 3",
            "on-demand, 6, 3, -, 3, 3",
            "on-demand, 5, 5, -, 5, 0",
            "spot,      6, -, 2, 2, 4",
            "spot,      7, 3, 4, 3, 4"})
    void aChangedCapacityKeepsWhatTheRequestLeavesOut(String kind, String total, String onDemand, String spot,
                                                      int expectedOnDemand, int expectedSpot) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.putSingle(CAPACITY + "TotalTargetCapacity", total);
        if (onDemand != null) {
            request.putSingle(CAPACITY + "OnDemandTargetCapacity", onDemand);
        }
        if (spot != null) {
            request.putSingle(CAPACITY + "SpotTargetCapacity", spot);
        }
        assertEquals(new Capacity(Integer.parseInt(total), expectedOnDemand, expectedSpot, kind),
                new Capacity(5, 2, 3, kind).modified(request));
    }

    @Test
    void launchesTakeTurnsUnlessTheyHavePriorities() {
        List<FleetOverride> launches = List.of(launch(2.0, null), launch(null, 0.0), launch(null, 0.0),
                launch(0.5, 7.0));
        assertEquals(List.of(1, 2, 3, 0), Ec2LaunchTemplateInputs.fleetLaunchOrder(launches, false, 5));
        assertEquals(List.of(2, 1, 3, 0), Ec2LaunchTemplateInputs.fleetLaunchOrder(launches, true, 5));
        // 2 + 1 + 1 + 0.5 + 2 units.
        assertEquals(List.of(0, 1, 2, 3, 0), Ec2LaunchTemplateInputs.fleetLaunches(launches, 6, false, 100));
        assertEquals(List.of(0, 1), Ec2LaunchTemplateInputs.fleetLaunches(launches, 6, false, 2));
        assertEquals(List.of(), Ec2LaunchTemplateInputs.fleetLaunches(launches, 0, false, 100));
    }

    private static FleetOverride launch(Double weight, Double priority) {
        return new FleetOverride("t3.micro", null, null, null, List.of(), weight, priority, null);
    }

    @Test
    void aStoredFleetReadsBackAsItWas() {
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        sent.putSingle(CAPACITY + "TotalTargetCapacity", "2");
        sent.putSingle("SpotOptions.AllocationStrategy", "diversified");
        sent.putSingle("ValidUntil", "2030-01-01T00:00:00Z");
        sent.putSingle("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", "lt-1");
        sent.putSingle("LaunchTemplateConfigs.1.Overrides.1.WeightedCapacity", "2");
        Ec2FleetRequest request = Ec2FleetRequest.of(sent);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Ec2Fleet fleet = new Ec2Fleet("fleet-1", "111122223333", "us-east-1", now, request, List.of("lt-1"),
                new Ec2Fleet.State(Ec2Fleet.ACTIVE, request.capacity(), "termination", 0, 2, 1, false, "why", null,
                        List.of(new Member("i-1", new LaunchedFrom("lt-1", null, "1", "t3.micro", "ami-1", null, null),
                                "t3.micro", "us-east-1a", "subnet-1", 2, true, true)),
                        List.of(new Ec2Fleet.Event(now, "instanceChange", "launched", null, "i-1"))));
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        assertEquals(fleet, mapper.readValue(mapper.writeValueAsString(fleet), Ec2Fleet.class));
    }
}
