package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.concurrent.KeyedWorkQueue;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Fleet.Event;
import io.floci.aws.services.ec2.Ec2Fleet.LaunchedFrom;
import io.floci.aws.services.ec2.Ec2Fleet.Member;
import io.floci.aws.services.ec2.Ec2Fleet.State;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs.FleetConfig;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs.FleetOverride;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * EC2 Fleets. An instant fleet launches its instances while its request waits and manages none of them; one of type
 * {@code request} or {@code maintain} launches them afterwards, and a {@code maintain} fleet replaces the Spot
 * Instances that end and follows its target capacity.
 */
@ApplicationScoped
public class Ec2FleetService implements Ec2TaggableResourceProvider {

    private static final Logger LOG = Logger.getLogger(Ec2FleetService.class);

    private static final String ID_PREFIX = "fleet-";
    private static final int MAX_PENDING_FLEETS = 4096;
    /** AWS: "The request is deleted two days after its instances are terminated." */
    private static final Duration DELETED_RETENTION = Duration.ofDays(2);
    private static final Duration HISTORY_RETENTION = Duration.ofHours(48);
    private static final int MAX_EVENTS = 1000;

    static final String FLEET_CHANGE = "fleetRequestChange";
    static final String INSTANCE_CHANGE = "instanceChange";
    static final String ERROR = "error";

    private final AccountAwareStorageBackend<Ec2Fleet> fleets;
    private final Ec2Service ec2;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final KeyedWorkQueue<Key> work;
    /** Held while a fleet is read, changed and stored, and never while an instance is launched or ended. */
    private final Object registry = new Object();
    /** The ids of the fleets a launch is under way for, so that none of them counts as gone before it is known. */
    private final Set<String> launching = new HashSet<>();
    /** Held by a request with a client token, so that the same one sent twice at once makes one fleet. */
    private final KeyedWriteLocks<Key> clientTokens = new KeyedWriteLocks<>();

    private record Key(String accountId, String region, String id) {
    }

    @Inject
    public Ec2FleetService(StorageFactory storageFactory, Ec2Service ec2, RegionResolver regionResolver, Clock clock) {
        this(storageFactory.create("ec2", "ec2-fleets.json", new TypeReference<Map<String, Ec2Fleet>>() {}), ec2,
                regionResolver, clock);
    }

    Ec2FleetService(AccountAwareStorageBackend<Ec2Fleet> fleets, Ec2Service ec2, RegionResolver regionResolver,
                    Clock clock) {
        this.fleets = fleets;
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.work = new KeyedWorkQueue<>("ec2-fleet", 4, MAX_PENDING_FLEETS,
                key -> RequestScopes.runAs(key.accountId(), key.region(), () -> advance(key.region(), key.id())));
    }

    Instant now() {
        return clock.instant();
    }

    /** Stops launching before EC2 removes the instances' containers. */
    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        work.close();
    }

    /** Has every fleet looked at: its instances may have ended, and it may have expired, since the last time. */
    void sweep() {
        for (AccountAwareStorageBackend.AccountEntry<Ec2Fleet> entry : fleets.scanAllAccountEntries(key -> true)) {
            work.submit(new Key(entry.accountId(), entry.value().region(), entry.value().fleetId()));
        }
    }

    /**
     * Creates the fleet the request asks for, or answers the one it made before under the same client token.
     *
     * @param tags those of the fleet itself, and those an instant fleet gives what it launches beside its launch
     *             template's
     */
    public Ec2Fleet create(String region, Ec2FleetRequest request, Ec2FleetTags tags, boolean dryRun) {
        if (request.clientToken() == null || dryRun) {
            return createNew(region, request, tags, dryRun);
        }
        Key token = new Key(regionResolver.getAccountId(), region, request.clientToken());
        try {
            clientTokens.acquire(token);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AwsException("InternalError", "The request was interrupted.", 500);
        }
        try {
            return earlier(region, request)
                    .orElseGet(() -> createNew(region, request, tags, false));
        } finally {
            clientTokens.release(token);
        }
    }

    private Ec2Fleet createNew(String region, Ec2FleetRequest request, Ec2FleetTags tags, boolean dryRun) {
        // Every launch is resolved before a dry run is answered, which says that the request could succeed.
        List<FleetLaunch> launches = new ArrayList<>();
        List<String> templateIds = new ArrayList<>();
        for (FleetConfig config : request.configs()) {
            // AWS needs a version, unlike RunInstances, but answers a dry run that has none.
            if (!dryRun && (config.version() == null || config.version().isBlank())) {
                throw new AwsException("MissingParameter", "Version in LaunchTemplateSpecification is missing.", 400);
            }
            LaunchTemplateData template = ec2.resolveLaunchTemplateData(region, config.launchTemplateId(),
                    config.launchTemplateName(), config.version());
            for (FleetOverride override : config.launches()) {
                launches.add(requireLaunchable(fleetLaunch(region, template, config, override, tags)));
            }
            templateIds.add(Objects.requireNonNullElse(config.launchTemplateId(), ""));
        }
        if (dryRun) {
            throw Ec2Service.dryRunOperation();
        }
        Instant now = clock.instant();
        Ec2Fleet fleet = new Ec2Fleet(ID_PREFIX + UUID.randomUUID(), regionResolver.getAccountId(), region, now, request,
                templateIds, new State(Ec2Fleet.SUBMITTED, request.capacity(),
                        request.excessCapacityTerminationPolicy(), 0, 0, 0, false, null, null, List.of(), List.of()));
        if (fleet.instant()) {
            fleet = launchAtOnce(fleet, launches);
        } else {
            // A name may go to another template later; the fleet keeps the one it was made with.
            fleet = new Ec2Fleet(fleet.fleetId(), fleet.accountId(), region, now, request, request.configs().stream()
                    .map(config -> ec2.launchTemplateForAuthorization(region, config.launchTemplateId(),
                            config.launchTemplateName(), config.version()).getLaunchTemplateId()).toList(),
                    withEvent(fleet.state(), FLEET_CHANGE, Ec2Fleet.SUBMITTED, null, null));
        }
        if (!tags.fleet().isEmpty()) {
            ec2.putTags(region, fleet.fleetId(), new ArrayList<>(tags.fleet()));
        }
        synchronized (registry) {
            fleets.put(key(region, fleet.fleetId()), fleet);
        }
        wake(fleet);
        return fleet;
    }

    private Optional<Ec2Fleet> earlier(String region, Ec2FleetRequest request) {
        Optional<Ec2Fleet> earlier = inRegion(region).stream()
                .filter(fleet -> request.clientToken().equals(fleet.request().clientToken())).findFirst();
        if (earlier.isPresent() && !request.digest().equals(earlier.get().request().digest())) {
            throw new AwsException("IdempotentParameterMismatch", "The client token " + request.clientToken()
                    + " was used by a request with other parameters.", 400);
        }
        return earlier;
    }

    private List<Ec2Fleet> inRegion(String region) {
        return fleets.scan(key -> key.startsWith(region + "::"));
    }

    private void wake(Ec2Fleet fleet) {
        if (!fleet.instant() || fleet.deleting()) {
            work.submit(new Key(fleet.accountId(), fleet.region(), fleet.fleetId()));
        }
    }

    /** The fleets of the ids given, or every one but the instant fleets, which AWS describes only by their id. */
    List<Ec2Fleet> describe(String region, List<String> fleetIds) {
        if (!fleetIds.isEmpty()) {
            return fleetIds.stream().distinct().map(id -> require(region, id)).toList();
        }
        return inRegion(region).stream().filter(fleet -> !fleet.instant())
                .map(fleet -> change(region, fleet.fleetId(), UnaryOperator.identity())).filter(Objects::nonNull)
                .sorted(Comparator.comparing(Ec2Fleet::createTime).thenComparing(Ec2Fleet::fleetId)).toList();
    }

    /** The fleet as it stands now, or the error AWS gives for one the Region does not have. */
    Ec2Fleet require(String region, String fleetId) {
        return find(region, fleetId).orElseThrow(() -> new AwsException("InvalidFleetId.NotFound",
                "The fleet ID '" + fleetId + "' does not exist", 400));
    }

    public Optional<Ec2Fleet> find(String region, String fleetId) {
        return Optional.ofNullable(change(region, fleetId, UnaryOperator.identity()));
    }

    @Override
    public String resourceIdPrefix() {
        return ID_PREFIX.substring(0, ID_PREFIX.length() - 1);
    }

    @Override
    public void requireResource(String region, String resourceId) {
        require(region, resourceId);
    }

    /** Changes a {@code maintain} fleet to what the ModifyFleet request gives; the rest stays as it is. */
    public void modify(String region, String fleetId, MultivaluedMap<String, String> p, boolean dryRun) {
        boolean capacity = Ec2QueryProtocol.anyParamStartsWith(p, "TargetCapacitySpecification.");
        String policy = Ec2FleetRequest.excessPolicy(p);
        String context = p.getFirst("Context");
        if (dryRun) {
            throw Ec2Service.dryRunOperation();
        }
        require(region, fleetId);
        put(region, fleetId, fleet -> {
            requireModifiable(fleet);
            State state = fleet.state();
            return fleet.withContext(context == null ? fleet.request().context() : context).with(state.withCapacity(
                    capacity ? state.capacity().modified(p) : state.capacity(),
                    policy == null ? state.excessCapacityTerminationPolicy() : policy));
        });
    }

    /** Gives a {@code maintain} fleet that is not being deleted the capacity, policy and context it had before. */
    public void restore(String region, String fleetId, Ec2FleetRequest.Capacity capacity, String policy,
                        String context) {
        put(region, fleetId, fleet -> fleet.deleting() || Ec2Fleet.DELETED.equals(fleet.state().fleetState()) ? fleet
                : fleet.withContext(context).with(fleet.state().withCapacity(capacity, policy)));
    }

    /** Applies {@code change} to the fleet and, unless it leaves it as it is, has the fleet follow it. */
    private void put(String region, String fleetId, UnaryOperator<Ec2Fleet> change) {
        Ec2Fleet modified = change(region, fleetId, fleet -> {
            Ec2Fleet changed = change.apply(fleet);
            return changed == fleet ? fleet : changed.with(withEvent(changed.state().withFleetState(
                    Ec2Fleet.MODIFYING), FLEET_CHANGE, "modify_in_progress", null, null));
        });
        if (modified != null) {
            wake(modified);
        }
    }

    private static void requireModifiable(Ec2Fleet fleet) {
        if (!fleet.maintains()) {
            throw new AwsException("InvalidParameterValue", "Only a fleet of type maintain can be modified.", 400);
        }
        if (!Set.of(Ec2Fleet.SUBMITTED, Ec2Fleet.ACTIVE).contains(fleet.state().fleetState())) {
            throw new AwsException("IncorrectState", "The fleet '" + fleet.fleetId() + "' is in the "
                    + fleet.state().fleetState() + " state and cannot be modified.", 400);
        }
    }

    /**
     * Deletes the fleet, ending its instances or leaving them; an instant fleet's are always ended.
     *
     * @return the fleet after it, empty when it was deleted before
     */
    public Optional<Ec2Fleet> delete(String region, String fleetId, boolean terminatesInstances) {
        boolean[] deleted = {false};
        Ec2Fleet after = change(region, fleetId, fleet -> {
            deleted[0] = !fleet.deleting() && !Ec2Fleet.DELETED.equals(fleet.state().fleetState());
            return deleted[0] ? fleet.with(deleting(fleet.state(), terminatesInstances)) : fleet;
        });
        if (!deleted[0] || after == null) {
            return Optional.empty();
        }
        wake(after);
        return Optional.of(after);
    }

    private State deleting(State state, boolean terminatesInstances) {
        String next = terminatesInstances ? Ec2Fleet.DELETED_TERMINATING : Ec2Fleet.DELETED_RUNNING;
        return withEvent(state.withFleetState(next).withError(null), FLEET_CHANGE, next, null, null);
    }

    /**
     * Brings the fleet as far as it gets: launches what it misses, ends what it has too much of. A launch or an end that
     * fails is tried again by a later pass.
     */
    void advance(String region, String fleetId) {
        Set<String> ended = new HashSet<>();
        while (true) {
            Ec2Fleet fleet = change(region, fleetId, UnaryOperator.identity());
            if (fleet == null) {
                return;
            }
            List<Member> ends = (Ec2Fleet.DELETED_TERMINATING.equals(fleet.state().fleetState()) ? fleet.live()
                    : fleet.excess()).stream().filter(member -> ended.add(member.instanceId())).toList();
            if (!ends.isEmpty()) {
                ends.forEach(member -> end(fleet, member));
            } else if (fleet.missing(false) > 0 || fleet.missing(true) > 0) {
                if (!beginsLaunch(fleet)) {
                    return;
                }
                boolean launched;
                try {
                    launched = launchNext(fleet, fleet.missing(false) <= 0);
                } finally {
                    synchronized (registry) {
                        launching.remove(fleetId);
                    }
                }
                if (!launched) {
                    // A fleet deleted meanwhile has nothing under way any more.
                    change(region, fleetId, UnaryOperator.identity());
                    return;
                }
            } else {
                if (Ec2Fleet.MODIFYING.equals(fleet.state().fleetState()) && fleet.excess().isEmpty()) {
                    change(region, fleetId, now -> now.missing(false) > 0 || now.missing(true) > 0
                            || !Ec2Fleet.MODIFYING.equals(now.state().fleetState()) ? now
                            : now.with(withEvent(now.state().withFleetState(Ec2Fleet.ACTIVE), FLEET_CHANGE,
                                    "modify_succeeded", null, null)));
                }
                return;
            }
        }
    }

    /** Whether the fleet still launches, so that one deleted since it was read launches nothing more. */
    private boolean beginsLaunch(Ec2Fleet fleet) {
        synchronized (registry) {
            return fleets.get(key(fleet.region(), fleet.fleetId())).filter(Ec2Fleet::launching).isPresent()
                    && launching.add(fleet.fleetId());
        }
    }

    private void end(Ec2Fleet fleet, Member member) {
        try {
            ec2.terminateInstances(fleet.region(), List.of(member.instanceId()), false);
            change(fleet.region(), fleet.fleetId(), now -> now.with(now.state().withError(null)));
        } catch (RuntimeException failure) {
            // Such as one protected from termination, which stays until the protection is taken off.
            fail(fleet, "The instance " + member.instanceId() + " could not be terminated: " + failure.getMessage());
        }
    }

    private void fail(Ec2Fleet fleet, String error) {
        change(fleet.region(), fleet.fleetId(), now -> {
            if (error.equals(now.state().error())) {
                return now;
            }
            LOG.warnv("The fleet {0} is not as it should be: {1}", fleet.fleetId(), error);
            return now.with(withEvent(now.state().withError(error), ERROR, "spotFleetRequestConfigurationInvalid",
                    error, null));
        });
    }

    /** Launches one instance with the first launch that works; false when none did, or the instance ended at once. */
    private boolean launchNext(Ec2Fleet fleet, boolean spot) {
        List<int[]> positions = new ArrayList<>();
        List<FleetOverride> overrides = new ArrayList<>();
        for (int config = 0; config < fleet.request().configs().size(); config++) {
            List<FleetOverride> launches = fleet.request().configs().get(config).launches();
            for (int override = 0; override < launches.size(); override++) {
                positions.add(new int[] {config, override});
                overrides.add(launches.get(override));
            }
        }
        RuntimeException failure = null;
        for (int next : Ec2LaunchTemplateInputs.fleetLaunchOrder(overrides, fleet.request().byPriority(spot),
                fleet.state().launches())) {
            FleetConfig config = fleet.request().configs().get(positions.get(next)[0]);
            FleetOverride override = overrides.get(next);
            try (EbsKeyUser.Scope role = EbsKeyUser.serviceLinkedRole(ServicePrincipals.of("ec2fleet")).enter()) {
                LaunchTemplateData template = ec2.resolveLaunchTemplateData(fleet.region(),
                        fleet.launchTemplateIds().get(positions.get(next)[0]), null, config.version());
                FleetLaunch launch = requireLaunchable(fleetLaunch(fleet.region(), template, config, override,
                        Ec2FleetTags.NONE));
                Instance launched = launch(fleet, launch, spot).getInstances().getFirst();
                Ec2Fleet after = change(fleet.region(), fleet.fleetId(), now -> now.with(launched(now.state(),
                        member(launched, launch, override, spot))));
                return after != null && after.live().stream()
                        .anyMatch(member -> member.instanceId().equals(launched.getInstanceId()));
            } catch (RuntimeException refused) {
                failure = refused;
            }
        }
        fail(fleet, "An instance could not be launched: " + failure.getMessage());
        return false;
    }

    private State launched(State state, Member member) {
        List<Member> members = new ArrayList<>(state.members());
        members.add(member);
        State after = state.withMembers(members).withError(null).withPlaced(
                state.placedOnDemand() + (member.spot() ? 0 : member.units()),
                state.placedSpot() + (member.spot() ? member.units() : 0), state.launches() + 1);
        return withEvent(after, INSTANCE_CHANGE, "launched", "{\"instanceType\":\"" + member.instanceType()
                + "\",\"image\":\"" + member.from().imageId() + "\",\"availabilityZone\":\""
                + member.availabilityZone() + "\"}", member.instanceId());
    }

    /**
     * Reads the fleet, brings it to what its instances and the clock say, applies {@code change} and stores it if it
     * is another one then. Null for a fleet that is not there, or whose record is due to go, which it does.
     */
    private Ec2Fleet change(String region, String fleetId, UnaryOperator<Ec2Fleet> change) {
        String key = key(region, fleetId);
        synchronized (registry) {
            Ec2Fleet stored = fleets.get(key).orElse(null);
            if (stored == null) {
                return null;
            }
            Ec2Fleet settled = settled(stored);
            if (settled == null) {
                fleets.delete(key);
                ec2.removeTags(region, fleetId);
                return null;
            }
            Ec2Fleet changed = settled(change.apply(settled));
            if (changed != null && changed != stored) {
                fleets.put(key, changed);
            }
            return changed;
        }
    }

    /** {@code fleet} with its instances as they are now, and in the state that and the clock bring it to. */
    private Ec2Fleet settled(Ec2Fleet fleet) {
        Instant now = clock.instant();
        Ec2Fleet settled = withInstancesOf(fleet);
        State state = settled.state();
        if (settled.instant() && Ec2Fleet.ACTIVE.equals(state.fleetState()) && settled.live().isEmpty()) {
            // AWS: "EC2 Fleet considers the request complete once its instances are no longer running".
            return null;
        }
        if (Ec2Fleet.DELETED.equals(state.fleetState())) {
            return state.endedAt().plus(DELETED_RETENTION).isAfter(now) ? settled : null;
        }
        Ec2FleetRequest request = settled.request();
        if (Ec2Fleet.SUBMITTED.equals(state.fleetState())
                && (request.validFrom() == null || !request.validFrom().isAfter(now))) {
            settled = settled.with(withEvent(state.withFleetState(Ec2Fleet.ACTIVE), FLEET_CHANGE, Ec2Fleet.ACTIVE,
                    null, null));
        }
        if (!settled.instant() && !settled.deleting() && request.validUntil() != null
                && !request.validUntil().isAfter(now)) {
            settled = settled.with(deleting(withEvent(settled.state().asExpired(), FLEET_CHANGE, "expired", null, null),
                    request.terminateInstancesWithExpiration()));
        }
        if (settled.deleting() && settled.state().members().isEmpty() && !launching.contains(settled.fleetId())) {
            settled = settled.with(withEvent(settled.state().endedAt(now), FLEET_CHANGE, Ec2Fleet.DELETED, null, null));
        }
        return settled;
    }

    private Ec2Fleet withInstancesOf(Ec2Fleet fleet) {
        List<Member> members = new ArrayList<>();
        State state = fleet.state();
        boolean same = true;
        for (Member member : state.members()) {
            String now = ec2.findInstanceForAccount(fleet.accountId(), fleet.region(), member.instanceId())
                    .map(instance -> instance.getState() == null ? null : instance.getState().getName())
                    .orElse("terminated");
            boolean gone = "terminated".equals(now);
            boolean live = !gone && !"shutting-down".equals(now) && !(fleet.instant() && "stopped".equals(now));
            if (member.live() && !live) {
                state = withEvent(state, INSTANCE_CHANGE, "terminated", null, member.instanceId());
            }
            boolean kept = !gone || fleet.instant() && !fleet.deleting();
            same &= kept && member.live() == live;
            if (kept) {
                members.add(member.live() == live ? member : member.ending());
            }
        }
        return same ? fleet : fleet.with(state.withMembers(members));
    }

    private State withEvent(State state, String type, String subType, String description, String instanceId) {
        Instant now = clock.instant();
        List<Event> events = new ArrayList<>(state.events());
        events.removeIf(event -> event.timestamp().plus(HISTORY_RETENTION).isBefore(now));
        events.add(new Event(now, type, subType, description, instanceId));
        return state.withEvents(events.subList(Math.max(0, events.size() - MAX_EVENTS), events.size()));
    }

    private static String key(String region, String fleetId) {
        return region + "::" + fleetId;
    }

    // ─── Launches ──────────────────────────────────────────────────────────────

    /** Launches the whole capacity of an instant fleet, or nothing: a launch that fails takes back the others. */
    private Ec2Fleet launchAtOnce(Ec2Fleet fleet, List<FleetLaunch> launches) {
        List<FleetOverride> overrides = fleet.request().configs().stream()
                .flatMap(config -> config.launches().stream()).toList();
        List<Member> members = new ArrayList<>();
        List<Reservation> launched = new ArrayList<>();
        try {
            for (boolean spot : new boolean[] {false, true}) {
                int units = spot ? fleet.request().capacity().spot() : fleet.request().capacity().onDemand();
                for (int next : Ec2LaunchTemplateInputs.fleetLaunches(overrides, units,
                        fleet.request().byPriority(spot), Integer.MAX_VALUE)) {
                    Reservation reservation = launch(fleet, launches.get(next), spot);
                    launched.add(reservation);
                    members.add(member(reservation.getInstances().getFirst(), launches.get(next), overrides.get(next),
                            spot));
                }
            }
        } catch (RuntimeException failure) {
            throw rolledBack(fleet.region(), launched, failure);
        }
        State state = fleet.state().withFleetState(Ec2Fleet.ACTIVE);
        for (Member member : members) {
            state = launched(state, member);
        }
        return fleet.with(state);
    }

    private RuntimeException rolledBack(String region, List<Reservation> launched, RuntimeException failure) {
        if (launched.isEmpty()) {
            return failure;
        }
        LOG.warnv("CreateFleet failed after launching instances {0}; rolling them back: {1}",
                launched.stream().map(made -> made.getInstances().getFirst().getInstanceId()).toList(),
                failure.getMessage());
        List<String> leftInstanceIds = new ArrayList<>();
        List<RuntimeException> rollbackFailures = new ArrayList<>();
        for (Reservation reservation : launched) {
            String instanceId = reservation.getInstances().getFirst().getInstanceId();
            try {
                ec2.rollBackLaunch(region, reservation);
            } catch (RuntimeException cleanupFailure) {
                leftInstanceIds.add(instanceId);
                rollbackFailures.add(cleanupFailure);
                LOG.errorv(cleanupFailure, "CreateFleet rollback failed for instance {0}: {1}",
                        instanceId, cleanupFailure.getMessage());
            }
        }
        if (rollbackFailures.isEmpty() || !(failure instanceof AwsException refused)) {
            rollbackFailures.forEach(failure::addSuppressed);
            return failure;
        }
        AwsException enriched = new AwsException(refused.getErrorCode(), refused.getMessage()
                + " CreateFleet rollback incomplete for instance(s): " + String.join(", ", leftInstanceIds),
                refused.getHttpStatus());
        enriched.addSuppressed(failure);
        rollbackFailures.forEach(enriched::addSuppressed);
        return enriched;
    }

    private Reservation launch(Ec2Fleet fleet, FleetLaunch launch, boolean spot) {
        LaunchedFrom from = launch.from();
        // A fleet's client token names the fleet's request, not each of its launches.
        Reservation made = ec2.runInstances(fleet.region(), from.imageId(), from.instanceType(), 1, 1,
                launch.keyName(), launch.securityGroupIds(), from.subnetId(), null, launch.tags().instances(),
                launch.userData(), launch.iamInstanceProfileArn(), launch.associatePublicIpAddress(), null, 0,
                from.availabilityZone(), launch.metadataOptions(), null, launch.encodedUserData(), false, null, null,
                launch.blockDeviceMappings(), spot, null, launch.capacityReservationSpecification(),
                launch.deleteInterface(), launch.shutdownBehavior(), launch.addresses());
        try {
            ec2.recordLaunchOptions(fleet.region(), made.getInstances(), launch.settings());
            // AWS: "For instant fleet types, you can tag volumes that are attached to On-Demand Instances and Spot
            // Instances. You can also tag network interfaces for instant fleet types. For request or maintain fleet
            // types, you can only tag volumes that are attached to On-Demand Instances."
            ec2.tagLaunch(fleet.region(), made, spot && !fleet.instant() ? List.of() : launch.tags().volumes(),
                    fleet.instant() ? launch.tags().networkInterfaces() : List.of());
        } catch (RuntimeException failure) {
            throw rolledBack(fleet.region(), List.of(made), failure);
        }
        return made;
    }

    private static Member member(Instance instance, FleetLaunch launch, FleetOverride override, boolean spot) {
        return new Member(instance.getInstanceId(), launch.from(), instance.getInstanceType(),
                instance.getPlacement() != null ? instance.getPlacement().getAvailabilityZone() : null,
                instance.getSubnetId(), override.units(), spot, true);
    }

    private static FleetLaunch requireLaunchable(FleetLaunch launch) {
        if (launch.from().imageId() == null || launch.from().imageId().isBlank()) {
            throw new AwsException("MissingParameter",
                    "Each fleet launch must specify an ImageId in the launch template or override.", 400);
        }
        if (launch.from().instanceType() == null || launch.from().instanceType().isBlank()) {
            throw new AwsException("MissingParameter",
                    "Each fleet launch must specify an InstanceType in the launch template or override.", 400);
        }
        // The template stored them unchecked; the launch would refuse them, so the dry run does.
        Ec2Service.validateMetadataOptions(launch.metadataOptions());
        Ec2Service.requireValidLaunchDevices(launch.blockDeviceMappings());
        launch.settings().validate();
        return launch;
    }

    /**
     * A launch of a fleet's config with one of its overrides: the override's parameters, its block device mappings
     * merged over its template's, and of its template's, those the launch takes
     * ({@link Ec2LaunchTemplateInputs#fleetTaken}), which its authorization reads too. The tags {@code given} by the
     * fleet's request go over the template's.
     */
    private FleetLaunch fleetLaunch(String region, LaunchTemplateData template, FleetConfig config,
                                    FleetOverride override, Ec2FleetTags given) {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.fleetTaken(template, override);
        LaunchTemplateData.NetworkInterface placed = taken.primaryNetworkInterface();
        String takenSubnetId = placed == null ? null : placed.getSubnetId();
        String availabilityZone = availabilityZone(region, Ec2LaunchTemplateInputs.fleetPlacement(template, override));
        return new FleetLaunch(new LaunchedFrom(config.launchTemplateId(), config.launchTemplateName(),
                config.version(), Ec2LaunchTemplateInputs.fleetInstanceType(template, override),
                firstSet(override.imageId(), taken.getImageId()), firstSet(override.subnetId(), takenSubnetId),
                availabilityZone),
                taken.getKeyName(), template.getUserData(), template.getEncodedUserData(),
                ec2.iamInstanceProfileArn(template), template.effectiveAssociatePublicIpAddress(),
                template.getMetadataOptions(), ec2.templateSecurityGroupIds(region, taken,
                        !template.getNetworkInterfaces().isEmpty(), firstSet(override.subnetId(), takenSubnetId)),
                launchTags(taken, given),
                override.blockDeviceMappings().isEmpty() ? template.getBlockDeviceMappings()
                        : Ec2LaunchTemplateInputs.uncheckedLaunchMappings(template, override.blockDeviceMappings()),
                taken.getCapacityReservationSpecification(), template.effectiveDeleteInterfaceOnTermination(),
                template.getInstanceInitiatedShutdownBehavior(), LaunchAddresses.of(template),
                Ec2InstanceLaunchSettings.ofTemplate(template));
    }

    private static Ec2FleetTags launchTags(LaunchTemplateData taken, Ec2FleetTags given) {
        return new Ec2FleetTags(given.fleet(),
                new ArrayList<>(Ec2QueryHandler.withTemplateTags(taken.getInstanceTags(), given.instances())),
                Ec2QueryHandler.withTemplateTags(taken.tagsForResource(Ec2ResourceType.VOLUME.typeName()),
                        given.volumes()),
                Ec2QueryHandler.withTemplateTags(taken.tagsForResource(Ec2ResourceType.NETWORK_INTERFACE.typeName()),
                        given.networkInterfaces()));
    }

    /**
     * The zone a launch of a fleet is placed in: a subnet its override gives replaces its template's, and so does that
     * subnet's zone the template's zone, which would otherwise refuse a valid override of the subnet alone as naming
     * two zones. Which zone and subnet a launch takes is {@link Ec2LaunchTemplateInputs#fleetPlacement}'s, which IAM's
     * check of its instances reads too.
     */
    private String availabilityZone(String region, Ec2LaunchTemplateInputs.FleetPlacement placement) {
        if (placement.availabilityZone() != null || firstSet(placement.subnetId(), null) == null) {
            return placement.availabilityZone();
        }
        return ec2.requireSubnet(region, placement.subnetId()).getAvailabilityZone();
    }

    private static String firstSet(String first, String fallback) {
        return first != null && !first.isBlank() ? first : fallback;
    }

    private record FleetLaunch(LaunchedFrom from, String keyName, String userData, String encodedUserData,
                               String iamInstanceProfileArn, Boolean associatePublicIpAddress,
                               LaunchTemplateData.MetadataOptions metadataOptions,
                               List<String> securityGroupIds, Ec2FleetTags tags,
                               List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings,
                               LaunchTemplateData.CapacityReservationSpecification capacityReservationSpecification,
                               Boolean deleteInterface, String shutdownBehavior, LaunchAddresses addresses,
                               Ec2InstanceLaunchSettings settings) {
    }
}
