package io.floci.aws.services.ec2;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * An EC2 Fleet as it is stored: the request that made it, the ids of the launch templates its configs named then, and
 * where it stands.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Ec2Fleet(String fleetId, String accountId, String region, Instant createTime, Ec2FleetRequest request,
                       List<String> launchTemplateIds, State state) {

    static final String SUBMITTED = "submitted";
    static final String ACTIVE = "active";
    static final String MODIFYING = "modifying";
    static final String DELETED = "deleted";
    static final String DELETED_RUNNING = "deleted_running";
    static final String DELETED_TERMINATING = "deleted_terminating";

    /**
     * Where the fleet stands. {@code placedOnDemand} and {@code placedSpot} are the units it has ever launched, and
     * {@code launches} the number of those launches; {@code members} are the instances it still has, or, of an instant
     * fleet, had; {@code error} is why its last launch or termination failed, null when it did not.
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record State(String fleetState, Ec2FleetRequest.Capacity capacity, String excessCapacityTerminationPolicy,
                        double placedOnDemand, double placedSpot, int launches, boolean expired, String error,
                        Instant endedAt, List<Member> members, List<Event> events) {

        public State {
            members = members == null ? List.of() : List.copyOf(members);
            events = events == null ? List.of() : List.copyOf(events);
        }

        State withFleetState(String changed) {
            return new State(changed, capacity, excessCapacityTerminationPolicy, placedOnDemand, placedSpot, launches,
                    expired, error, endedAt, members, events);
        }

        State withCapacity(Ec2FleetRequest.Capacity changed, String policy) {
            return new State(fleetState, changed, policy, placedOnDemand, placedSpot, launches, expired, error,
                    endedAt, members, events);
        }

        State withError(String changed) {
            return new State(fleetState, capacity, excessCapacityTerminationPolicy, placedOnDemand, placedSpot,
                    launches, expired, changed, endedAt, members, events);
        }

        State withMembers(List<Member> changed) {
            return new State(fleetState, capacity, excessCapacityTerminationPolicy, placedOnDemand, placedSpot,
                    launches, expired, error, endedAt, changed, events);
        }

        State withEvents(List<Event> changed) {
            return new State(fleetState, capacity, excessCapacityTerminationPolicy, placedOnDemand, placedSpot,
                    launches, expired, error, endedAt, members, changed);
        }

        State withPlaced(double onDemand, double spot, int count) {
            return new State(fleetState, capacity, excessCapacityTerminationPolicy, onDemand, spot, count, expired,
                    error, endedAt, members, events);
        }

        State asExpired() {
            return new State(fleetState, capacity, excessCapacityTerminationPolicy, placedOnDemand, placedSpot,
                    launches, true, error, endedAt, members, events);
        }

        State endedAt(Instant when) {
            return new State(DELETED, capacity, excessCapacityTerminationPolicy, placedOnDemand, placedSpot, launches,
                    expired, null, when, members, events);
        }
    }

    /**
     * An instance of the fleet: the launch it came from, where it was placed, the units it fills and whether it is
     * {@code live}, which one shutting down no longer is.
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Member(String instanceId, LaunchedFrom from, String instanceType, String availabilityZone,
                         String subnetId, double units, boolean spot, boolean live) {

        Member ending() {
            return new Member(instanceId, from, instanceType, availabilityZone, subnetId, units, spot, false);
        }
    }

    /** The launch template version and the parameters an instance was launched with. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LaunchedFrom(String launchTemplateId, String launchTemplateName, String launchTemplateVersion,
                               String instanceType, String imageId, String subnetId, String availabilityZone) {
    }

    /** An entry of the fleet's history. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Event(Instant timestamp, String eventType, String eventSubType, String description,
                        String instanceId) {
    }

    Ec2Fleet withContext(String context) {
        return Objects.equals(context, request.context()) ? this : new Ec2Fleet(fleetId, accountId, region, createTime,
                request.withContext(context), launchTemplateIds, state);
    }

    Ec2Fleet with(State changed) {
        return new Ec2Fleet(fleetId, accountId, region, createTime, request, launchTemplateIds, changed);
    }

    public boolean instant() {
        return Ec2FleetRequest.INSTANT.equals(request.type());
    }

    boolean maintains() {
        return Ec2FleetRequest.MAINTAIN.equals(request.type());
    }

    /** Whether the fleet still launches. */
    boolean launching() {
        return !instant() && (ACTIVE.equals(state.fleetState()) || MODIFYING.equals(state.fleetState()));
    }

    boolean deleting() {
        return DELETED_RUNNING.equals(state.fleetState()) || DELETED_TERMINATING.equals(state.fleetState());
    }

    /** Whether the fleet is deleted, or will be without ending its instances. */
    public boolean over() {
        return DELETED.equals(state.fleetState()) || DELETED_RUNNING.equals(state.fleetState());
    }

    /** Whether the fleet has not come yet to what its last change made of it. */
    public boolean modifying() {
        return MODIFYING.equals(state.fleetState());
    }

    /** Whether its last launch or termination failed, so that it may never come to it. */
    public boolean fails() {
        return state.error() != null;
    }

    /** The instances of the fleet that are not ending. */
    public List<Member> live() {
        return state.members().stream().filter(Member::live).toList();
    }

    double fulfilled(boolean onDemandAlone) {
        return live().stream().filter(member -> !onDemandAlone || !member.spot()).mapToDouble(Member::units).sum();
    }

    /**
     * The units of the kind the fleet still has to launch. Only a {@code maintain} fleet replaces an instance that
     * ended, and only a Spot Instance, as AWS has it "maintain your desired Spot capacity by replenishing interrupted
     * Spot Instances".
     */
    double missing(boolean spot) {
        if (!launching()) {
            return 0;
        }
        return spot ? state.capacity().spot() - (maintains() ? fulfilled(false) - fulfilled(true) : state.placedSpot())
                : state.capacity().onDemand() - state.placedOnDemand();
    }

    /** The Spot Instances a {@code maintain} fleet has too many of, the newest first, unless it leaves them running. */
    List<Member> excess() {
        if (!launching() || !Ec2FleetRequest.TERMINATION.equals(state.excessCapacityTerminationPolicy())) {
            return List.of();
        }
        double units = fulfilled(false) - fulfilled(true);
        List<Member> excess = new ArrayList<>();
        for (Member member : live().reversed()) {
            if (member.spot() && units - member.units() >= state.capacity().spot()) {
                excess.add(member);
                units -= member.units();
            }
        }
        return excess;
    }

    /** What DescribeFleets calls the progress of the fleet; an instant fleet's is always {@code fulfilled}. */
    String activityStatus() {
        if (instant()) {
            return "fulfilled";
        }
        if (state.error() != null) {
            return "error";
        }
        if (!excess().isEmpty() || DELETED_TERMINATING.equals(state.fleetState())) {
            return "pending_termination";
        }
        return SUBMITTED.equals(state.fleetState()) || missing(false) > 0 || missing(true) > 0
                ? "pending_fulfillment" : "fulfilled";
    }
}
