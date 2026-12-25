package io.floci.aws.services.ec2;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs.FleetConfig;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs.FleetOverride;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.core.MultivaluedMap;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A CreateFleet request as the fleet serves it and its authorization reads it, from the wire names of the Query
 * request. {@code spotOptions} and {@code onDemandOptions} hold the members sent, by their path below the structure;
 * {@code digest} is what the same request under its client token has to give again.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Ec2FleetRequest(String type, Capacity capacity, List<FleetConfig> configs,
                              String excessCapacityTerminationPolicy, boolean terminateInstancesWithExpiration,
                              boolean replaceUnhealthyInstances, Instant validFrom, Instant validUntil,
                              Map<String, String> spotOptions, Map<String, String> onDemandOptions, String context,
                              String clientToken, String digest) {

    static final String INSTANT = "instant";
    static final String MAINTAIN = "maintain";
    static final String TERMINATION = "termination";

    private static final String CAPACITY = "TargetCapacitySpecification.";
    private static final String STRATEGY = "AllocationStrategy";
    private static final Set<String> TYPES = Set.of(INSTANT, MAINTAIN, "request");
    private static final Set<String> EXCESS_POLICIES = Set.of(TERMINATION, "no-termination");
    private static final Set<String> UNITS = Set.of("units", "vcpu", "memory-mib");
    private static final int MAX_CONFIGS = 50;
    private static final List<String> SPOT_OPTIONS = List.of(STRATEGY,
            "MaintenanceStrategies.CapacityRebalance.ReplacementStrategy",
            "MaintenanceStrategies.CapacityRebalance.TerminationDelay", "InstanceInterruptionBehavior",
            "InstancePoolsToUseCount", "SingleInstanceType", "SingleAvailabilityZone", "MinTargetCapacity",
            "MaxTotalPrice");
    private static final List<String> ON_DEMAND_OPTIONS = List.of(STRATEGY,
            "CapacityReservationOptions.UsageStrategy", "SingleInstanceType", "SingleAvailabilityZone",
            "MinTargetCapacity", "MaxTotalPrice");
    /** {@code lowestPrice} is how DescribeFleets writes the default. */
    private static final Set<String> SPOT_STRATEGIES = Set.of("lowest-price", "lowestPrice", "diversified",
            "capacity-optimized", "capacity-optimized-prioritized", "price-capacity-optimized");
    private static final Set<String> ON_DEMAND_STRATEGIES = Set.of("lowest-price", "lowestPrice", "prioritized");
    /** What an override may give any fleet. */
    private static final Set<String> OVERRIDES = Set.of("InstanceType", "SubnetId", "AvailabilityZone",
            "WeightedCapacity", "Priority", "MaxPrice");
    /** What an override may give an instant fleet beside them; its {@code Placement} is authorized, not applied. */
    private static final Set<String> INSTANT_OVERRIDES = Set.of("ImageId", "BlockDeviceMapping", "Placement");
    /** The members a request sent again under its client token has to give alike. */
    private static final List<String> IDEMPOTENT = List.of("Type", CAPACITY, "LaunchTemplateConfigs.", "SpotOptions.",
            "OnDemandOptions.", "TagSpecification", "Valid", "ExcessCapacity", "TerminateInstances",
            "ReplaceUnhealthy", "Context");

    /**
     * How a fleet splits its target capacity: {@code onDemand} and {@code spot} together are {@code total}, what the
     * request gives neither being of its default type.
     */
    @RegisterForReflection
    public record Capacity(int total, int onDemand, int spot, String defaultType) {

        static final String SPOT = "spot";
        private static final String ON_DEMAND = "on-demand";

        private static Capacity of(int total, Integer onDemand, Integer spot, String defaultType) {
            int given = (onDemand == null ? 0 : onDemand) + (spot == null ? 0 : spot);
            if (given > total) {
                throw invalid("TotalTargetCapacity must be at least OnDemandTargetCapacity and SpotTargetCapacity "
                        + "together.");
            }
            int rest = total - given;
            boolean spotRest = SPOT.equals(defaultType);
            return new Capacity(total, (onDemand == null ? 0 : onDemand) + (spotRest ? 0 : rest),
                    (spot == null ? 0 : spot) + (spotRest ? rest : 0), defaultType);
        }

        /** The capacity ModifyFleet's request changes this one to, which itself says what the request leaves out. */
        Capacity modified(MultivaluedMap<String, String> p) {
            Integer total = count(p, "TotalTargetCapacity");
            if (total == null) {
                throw missing(CAPACITY + "TotalTargetCapacity");
            }
            Integer newOnDemand = count(p, "OnDemandTargetCapacity");
            Integer newSpot = count(p, "SpotTargetCapacity");
            String type = defaultType(p, defaultType);
            // The kind the request leaves out stays as it is, as far as the total has room, and the default type
            // takes the rest: what the caller did not name is not ended.
            if (newSpot == null && (newOnDemand != null || !SPOT.equals(type))) {
                newSpot = room(total, newOnDemand, spot);
            } else if (newOnDemand == null) {
                newOnDemand = room(total, newSpot, onDemand);
            }
            return of(total, newOnDemand, newSpot, type);
        }

        private static int room(int total, Integer taken, int wanted) {
            return Math.clamp((long) total - (taken == null ? 0 : taken), 0, wanted);
        }

        private static Integer count(MultivaluedMap<String, String> p, String name) {
            Integer count = Ec2QueryProtocol.intParam(p, CAPACITY + name);
            if (count != null && count < 0) {
                throw invalid(CAPACITY + name + " must not be negative.");
            }
            return count;
        }

        private static String defaultType(MultivaluedMap<String, String> p, String otherwise) {
            String type = oneOf(p, CAPACITY + "DefaultTargetCapacityType", Set.of(ON_DEMAND, SPOT));
            return type == null ? otherwise : type;
        }
    }

    /**
     * Reads the request.
     *
     * @throws AwsException for what AWS refuses, or what a fleet of the type cannot do here
     */
    public static Ec2FleetRequest of(MultivaluedMap<String, String> p) {
        String type = type(p);
        Capacity capacity = capacity(p);
        List<FleetConfig> configs = Ec2LaunchTemplateInputs.fleetConfigs(p);
        if (configs.isEmpty()) {
            throw missing("LaunchTemplateConfigs");
        }
        if (configs.size() > MAX_CONFIGS) {
            throw invalid("A fleet takes at most " + MAX_CONFIGS + " LaunchTemplateConfigs.");
        }
        requireOverrides(p, INSTANT.equals(type));
        String unit = oneOf(p, CAPACITY + "TargetCapacityUnitType", UNITS);
        if (unit != null && !"units".equals(unit)) {
            // AWS takes another one only beside InstanceRequirements.
            throw new AwsException("UnsupportedOperation", "The target capacity unit type " + unit
                    + " is not supported.", 400);
        }
        String policy = excessPolicy(p);
        boolean replaces = Boolean.TRUE.equals(Ec2QueryProtocol.boolParam(p, "ReplaceUnhealthyInstances"));
        if (!MAINTAIN.equals(type) && (policy != null || replaces)) {
            throw invalid((policy != null ? "ExcessCapacityTerminationPolicy" : "ReplaceUnhealthyInstances")
                    + " is supported only for fleets of type maintain.");
        }
        oneOf(p, "SpotOptions." + STRATEGY, SPOT_STRATEGIES);
        oneOf(p, "OnDemandOptions." + STRATEGY, ON_DEMAND_STRATEGIES);
        Instant from = time(p, "ValidFrom");
        Instant until = time(p, "ValidUntil");
        if (until != null && !until.isAfter(from == null ? Instant.EPOCH : from)) {
            throw invalid("ValidUntil must be after ValidFrom.");
        }
        return new Ec2FleetRequest(type, capacity, configs,
                MAINTAIN.equals(type) && policy == null ? TERMINATION : policy,
                Boolean.TRUE.equals(Ec2QueryProtocol.boolParam(p, "TerminateInstancesWithExpiration")), replaces, from,
                until, options(p, "SpotOptions.", SPOT_OPTIONS), options(p, "OnDemandOptions.", ON_DEMAND_OPTIONS),
                text(p, "Context"), text(p, "ClientToken"), text(p, "ClientToken") == null ? null : digest(p));
    }

    Ec2FleetRequest withContext(String changed) {
        return new Ec2FleetRequest(type, capacity, configs, excessCapacityTerminationPolicy,
                terminateInstancesWithExpiration, replaceUnhealthyInstances, validFrom, validUntil, spotOptions,
                onDemandOptions, changed, clientToken, digest);
    }

    /** The type the request makes: AWS makes a {@code maintain} fleet of one that gives none. */
    static String type(MultivaluedMap<String, String> p) {
        String type = oneOf(p, "Type", TYPES);
        return type == null ? MAINTAIN : type;
    }

    /** The capacity the request asks for, which only a {@code maintain} fleet may leave at 0. */
    static Capacity capacity(MultivaluedMap<String, String> p) {
        Integer total = Capacity.count(p, "TotalTargetCapacity");
        if (total == null || total == 0 && !MAINTAIN.equals(type(p))) {
            throw missing(CAPACITY + "TotalTargetCapacity");
        }
        return Capacity.of(total, Capacity.count(p, "OnDemandTargetCapacity"),
                Capacity.count(p, "SpotTargetCapacity"), Capacity.defaultType(p, Capacity.ON_DEMAND));
    }

    /** What the request says of the instances a smaller capacity leaves over, null for nothing. */
    static String excessPolicy(MultivaluedMap<String, String> p) {
        return oneOf(p, "ExcessCapacityTerminationPolicy", EXCESS_POLICIES);
    }

    /** Whether the instances of the kind are launched in the order of their overrides' priorities. */
    boolean byPriority(boolean spot) {
        return byPriority((spot ? spotOptions : onDemandOptions).get(STRATEGY));
    }

    private static boolean byPriority(String strategy) {
        return "prioritized".equals(strategy) || "capacity-optimized-prioritized".equals(strategy);
    }

    /**
     * The launches, as positions in {@code launches}, the request may make, each once: of an instant fleet those that
     * fill its capacity now, and every one of another, which launches as its instances end and its capacity changes,
     * when no caller is there to be asked.
     */
    static List<Integer> reached(MultivaluedMap<String, String> p, List<FleetOverride> launches) {
        if (!INSTANT.equals(type(p))) {
            return IntStream.range(0, launches.size()).boxed().toList();
        }
        Capacity capacity = capacity(p);
        // Past one round the launches only repeat.
        return Stream.concat(Ec2LaunchTemplateInputs.fleetLaunches(launches, capacity.onDemand(),
                        byPriority(p.getFirst("OnDemandOptions." + STRATEGY)), launches.size()).stream(),
                Ec2LaunchTemplateInputs.fleetLaunches(launches, capacity.spot(),
                        byPriority(p.getFirst("SpotOptions." + STRATEGY)), launches.size()).stream())
                .distinct().toList();
    }

    /** Refuses an override Floci would leave out: the instances would not be those the request asks for. */
    private static void requireOverrides(MultivaluedMap<String, String> p, boolean instant) {
        for (String name : p.keySet()) {
            String[] path = name.split("\\.");
            if (path.length > 4 && "LaunchTemplateConfigs".equals(path[0]) && "Overrides".equals(path[2])
                    && !OVERRIDES.contains(path[4]) && !(instant && INSTANT_OVERRIDES.contains(path[4]))) {
                throw new AwsException("UnsupportedOperation", "The launch template override " + path[4]
                        + " is not supported for a fleet of type " + (instant ? "instant." : "maintain or request."),
                        400);
            }
            if (!instant && name.endsWith(".SubnetId") && p.getFirst(name) != null && p.getFirst(name).contains(",")) {
                throw new AwsException("UnsupportedOperation",
                        "Give each subnet a launch template override of its own.", 400);
            }
        }
    }

    private static Map<String, String> options(MultivaluedMap<String, String> p, String prefix, List<String> names) {
        Map<String, String> options = new LinkedHashMap<>();
        for (String name : names) {
            String value = text(p, prefix + name);
            if (value != null) {
                options.put(name, value);
            }
        }
        return options;
    }

    private static String digest(MultivaluedMap<String, String> p) {
        return Digests.sha256Hex(new ArrayList<>(p.keySet()).stream().sorted()
                .filter(name -> IDEMPOTENT.stream().anyMatch(name::startsWith))
                .map(name -> name + "=" + p.getFirst(name)).collect(Collectors.joining("\n")));
    }

    static String oneOf(MultivaluedMap<String, String> p, String name, Set<String> values) {
        String value = text(p, name);
        if (value != null && !values.contains(value)) {
            throw invalid("Value (" + value + ") for parameter " + name + " is invalid. Valid values: "
                    + String.join(", ", values.stream().sorted().toList()));
        }
        return value;
    }

    private static Instant time(MultivaluedMap<String, String> p, String name) {
        String value = text(p, name);
        try {
            return value == null ? null : Instant.parse(value);
        } catch (DateTimeException refused) {
            throw invalid("Value (" + value + ") for parameter " + name + " is invalid.");
        }
    }

    private static String text(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        return value == null || value.isBlank() ? null : value;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    private static AwsException missing(String name) {
        return new AwsException("MissingParameter", "The request must contain the parameter " + name + ".", 400);
    }
}
