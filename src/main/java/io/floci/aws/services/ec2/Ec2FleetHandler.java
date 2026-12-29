package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.Ec2Fleet.Event;
import io.floci.aws.services.ec2.Ec2Fleet.LaunchedFrom;
import io.floci.aws.services.ec2.Ec2Fleet.Member;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs.FleetConfig;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs.FleetOverride;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.booleanResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getFiltersList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.tagSetXml;

/** The wire shapes of the EC2 Fleet operations, reached through {@link Ec2QueryHandler}. */
class Ec2FleetHandler {

    private static final int MAX_INSTANT_DELETIONS = 25;
    private static final int MAX_LASTING_DELETIONS = 100;
    private static final int PAGE = 1000;
    private static final String TAG_FILTER = "tag:";
    private static final Set<String> FLEET_FILTERS = Set.of("activity-status", "excess-capacity-termination-policy",
            "fleet-state", "replace-unhealthy-instances", "type");
    private static final Map<String, String> EVENT_TYPES = Map.of("fleet-change", Ec2FleetService.FLEET_CHANGE,
            "instance-change", Ec2FleetService.INSTANCE_CHANGE, "service-error", Ec2FleetService.ERROR);

    private final Ec2FleetService fleets;
    private final Ec2Service ec2;
    private final ForwardedRequestAuthorizer access;
    private final RegionResolver regions;
    private final Function<Instant, String> time;

    /** @param access decides whether a caller may end a fleet's instances */
    Ec2FleetHandler(Ec2FleetService fleets, Ec2Service ec2, ForwardedRequestAuthorizer access, RegionResolver regions,
                    Function<Instant, String> time) {
        this.fleets = fleets;
        this.ec2 = ec2;
        this.access = access;
        this.regions = regions;
        this.time = time;
    }

    Response create(MultivaluedMap<String, String> p, String region, Ec2FleetTags tags) {
        Ec2Fleet fleet = fleets.create(region, Ec2FleetRequest.of(p), tags, Ec2QueryHandler.dryRun(p));
        XmlBuilder xml = startResponse("CreateFleet").elem("fleetId", fleet.fleetId());
        if (fleet.instant()) {
            fleetInstances(xml, fleet);
        }
        return endResponse(xml, "CreateFleet");
    }

    Response describe(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = Ec2QueryProtocol.intParam(p, "MaxResults");
        Ec2QueryHandler.checkDryRun(p);
        Ec2DescribePage.refuseIdsWithMaxResults("DescribeFleets", p, maxResults);
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey)
                .filter(name -> !name.startsWith(TAG_FILTER)).toList(), FLEET_FILTERS);
        List<Ec2Fleet> matching = fleets.describe(region, getList(p, "FleetId")).stream()
                .filter(fleet -> filters.stream()
                        .allMatch(filter -> matches(fleet, filter.getKey(), filter.getValue())))
                .toList();
        PaginatedResult<Ec2Fleet> page = page(matching, fleet -> fleet.createTime() + " " + fleet.fleetId(),
                maxResults, p);
        XmlBuilder xml = startResponse("DescribeFleets").start("fleetSet");
        page.items().forEach(fleet -> fleet(xml, fleet));
        return endResponse(xml.end("fleetSet").elem("nextToken", page.nextToken()), "DescribeFleets");
    }

    private boolean matches(Ec2Fleet fleet, String filter, List<String> values) {
        if (filter.startsWith(TAG_FILTER)) {
            return Ec2Service.matchesTagFilter(ec2.resourceTags(fleet.region(), fleet.fleetId()), filter, values,
                    Ec2Service::matchesFilterValue);
        }
        return Ec2Service.matchesFilterValue(values, filtered(fleet, filter));
    }

    /** The value a filter compares; the documented states of {@code fleet-state} have hyphens, those answered not. */
    private static String filtered(Ec2Fleet fleet, String filter) {
        return switch (filter) {
            case "activity-status" -> fleet.activityStatus();
            case "excess-capacity-termination-policy" -> fleet.state().excessCapacityTerminationPolicy();
            case "fleet-state" -> fleet.state().fleetState().replace('_', '-');
            case "replace-unhealthy-instances" -> String.valueOf(fleet.request().replaceUnhealthyInstances());
            default -> fleet.request().type();
        };
    }

    Response describeInstances(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = Ec2QueryProtocol.intParam(p, "MaxResults");
        Ec2QueryHandler.checkDryRun(p, "FleetId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), Set.of("instance-type"));
        Ec2Fleet fleet = fleets.require(region, Ec2QueryHandler.requiredParam(p, "FleetId"));
        if (fleet.instant()) {
            throw new AwsException("InvalidParameterValue", "DescribeFleetInstances does not support fleets of type "
                    + "instant. Use DescribeFleets with the ID of the fleet.", 400);
        }
        PaginatedResult<Member> page = page(fleet.live().stream().filter(member -> filters.stream().allMatch(filter ->
                        Ec2Service.matchesFilterValue(filter.getValue(), member.instanceType()))).toList(),
                Member::instanceId, maxResults, p);
        XmlBuilder xml = startResponse("DescribeFleetInstances").start("activeInstanceSet");
        for (Member member : page.items()) {
            xml.start("item").elem("instanceId", member.instanceId()).elem("instanceType", member.instanceType())
                    .elem("instanceHealth", "healthy").end("item");
        }
        return endResponse(xml.end("activeInstanceSet").elem("fleetId", fleet.fleetId())
                .elem("nextToken", page.nextToken()), "DescribeFleetInstances");
    }

    Response describeHistory(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = Ec2QueryProtocol.intParam(p, "MaxResults");
        Ec2QueryHandler.checkDryRun(p, "FleetId", "StartTime");
        String fleetId = Ec2QueryHandler.requiredParam(p, "FleetId");
        String sentStart = Ec2QueryHandler.requiredParam(p, "StartTime");
        Instant start;
        try {
            start = Instant.parse(sentStart);
        } catch (DateTimeException refused) {
            throw new AwsException("InvalidParameterValue", "Value (" + sentStart
                    + ") for parameter StartTime is invalid.", 400);
        }
        String eventType = EVENT_TYPES.get(Optional.ofNullable(
                Ec2FleetRequest.oneOf(p, "EventType", EVENT_TYPES.keySet())).orElse(""));
        List<Event> events = fleets.require(region, fleetId).state().events().stream()
                .filter(event -> !event.timestamp().isBefore(start))
                .filter(event -> eventType == null || eventType.equals(event.eventType())).toList();
        List<Integer> positions = new ArrayList<>();
        for (int position = 0; position < events.size(); position++) {
            positions.add(position);
        }
        PaginatedResult<Integer> page = page(positions, position -> "%08d".formatted(position), maxResults, p);
        XmlBuilder xml = startResponse("DescribeFleetHistory").start("historyRecordSet");
        for (int position : page.items()) {
            Event event = events.get(position);
            xml.start("item").start("eventInformation").elem("eventDescription", event.description())
                    .elem("eventSubType", event.eventSubType()).elem("instanceId", event.instanceId())
                    .end("eventInformation").elem("eventType", event.eventType())
                    .elem("timestamp", time.apply(event.timestamp())).end("item");
        }
        return endResponse(xml.end("historyRecordSet").elem("fleetId", fleetId)
                .elem("lastEvaluatedTime", page.nextToken() == null ? time.apply(fleets.now()) : null)
                .elem("nextToken", page.nextToken()).elem("startTime", time.apply(start)), "DescribeFleetHistory");
    }

    Response modify(MultivaluedMap<String, String> p, String region) {
        String fleetId = Ec2QueryHandler.requiredParam(p, "FleetId");
        if (Ec2QueryProtocol.anyParamStartsWith(p, "LaunchTemplateConfig.")) {
            // What it would launch from then on is not what the fleet's creator was allowed to launch.
            throw new AwsException("UnsupportedOperation",
                    "ModifyFleet changes only the target capacity and the excess capacity termination policy.", 400);
        }
        fleets.modify(region, fleetId, p, Ec2QueryHandler.dryRun(p));
        return booleanResponse("ModifyFleet");
    }

    /**
     * Deletes fleets, each answered by itself. An instant fleet launches as its caller and ends its instances so: that
     * needs what TerminateInstances needs on each of them, asked for all of the request's before any fleet is deleted.
     * The instances of another are ended by the fleet's service-linked role, for which nobody is asked.
     */
    Response delete(MultivaluedMap<String, String> p, String region, String authorization) {
        List<String> fleetIds = getList(p, "FleetId").stream().distinct().toList();
        if (fleetIds.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter FleetId", 400);
        }
        boolean terminates = Ec2QueryHandler.requiredParam(p, "TerminateInstances") != null
                && Ec2QueryHandler.flag(p, "TerminateInstances");
        Map<String, Ec2Fleet> found = new LinkedHashMap<>();
        fleetIds.forEach(id -> fleets.find(region, id).ifPresent(fleet -> found.put(id, fleet)));
        long instants = found.values().stream().filter(Ec2Fleet::instant).count();
        // AWS: "If you exceed the specified number of fleets to delete, no fleets are deleted."
        String[] tooMany = instants > MAX_INSTANT_DELETIONS
                ? new String[] {"ExceededInstantFleetNumForDeletion",
                        "Can't delete more than " + MAX_INSTANT_DELETIONS + " instant fleets in a single request."}
                : found.size() - instants > MAX_LASTING_DELETIONS
                ? new String[] {"unexpectedError", "Can't delete more than " + MAX_LASTING_DELETIONS
                        + " fleets of type maintain or request in a single request."} : null;
        if (terminates) {
            requireMayEnd(region, found.values().stream().filter(Ec2Fleet::instant)
                    .flatMap(fleet -> fleet.live().stream()).map(Member::instanceId).toList(),
                    () -> Caller.signer(authorization));
        }
        Ec2QueryHandler.checkDryRun(p);

        XmlBuilder deleted = new XmlBuilder().start("successfulFleetDeletionSet");
        XmlBuilder refused = new XmlBuilder().start("unsuccessfulFleetDeletionSet");
        for (String fleetId : fleetIds) {
            Ec2Fleet fleet = found.get(fleetId);
            String[] error = null;
            if (!Ec2IdTypes.of(fleetId).filter(fleets.resourceIdPrefix()::equals).isPresent()) {
                error = new String[] {"fleetIdMalformed", "The fleet ID '" + fleetId + "' is not valid"};
            } else if (fleet == null) {
                error = new String[] {"fleetIdDoesNotExist", "The fleet ID '" + fleetId + "' does not exist"};
            } else if (tooMany != null) {
                error = tooMany;
            } else if (fleet.instant() && !terminates) {
                error = new String[] {"NoTerminateInstancesNotSupported",
                        "NoTerminateInstances option is not supported for instant fleet"};
            } else {
                Optional<Ec2Fleet> after = fleets.delete(region, fleetId, terminates);
                if (after.isPresent()) {
                    String now = after.get().state().fleetState();
                    deleted.start("item").elem("currentFleetState", Ec2Fleet.DELETED.equals(now)
                                    ? terminates ? Ec2Fleet.DELETED_TERMINATING : Ec2Fleet.DELETED_RUNNING : now)
                            .elem("previousFleetState", fleet.state().fleetState()).elem("fleetId", fleetId).end("item");
                } else {
                    error = new String[] {"fleetNotInDeletableState", "The fleet '" + fleetId + "' is deleted already"};
                }
            }
            if (error != null) {
                refused.start("item").start("error").elem("code", error[0]).elem("message", error[1]).end("error")
                        .elem("fleetId", fleetId).end("item");
            }
        }
        return endResponse(startResponse("DeleteFleets").raw(deleted.end("successfulFleetDeletionSet").build())
                .raw(refused.end("unsuccessfulFleetDeletionSet").build()), "DeleteFleets");
    }

    private void requireMayEnd(String region, List<String> instanceIds, Supplier<Caller> caller) {
        if (instanceIds.isEmpty()) {
            return;
        }
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        for (int position = 0; position < instanceIds.size(); position++) {
            request.putSingle("InstanceId." + (position + 1), instanceIds.get(position));
        }
        access.requestRefusal(caller.get(), "ec2:TerminateInstances", SentRequest.form(request),
                regions.partitionForRegion(region), region, regions.getAccountId()).ifPresent(refusal -> {
                    throw new AwsException("UnauthorizedOperation", refusal, 403);
                });
    }

    private static <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursor, Integer maxResults,
                                               MultivaluedMap<String, String> p) {
        return Pagination.paginate(all.stream().sorted(Comparator.comparing(cursor)).toList(), cursor,
                maxResults, p.getFirst("NextToken"), PAGE, "InvalidParameterValue");
    }

    private void fleet(XmlBuilder xml, Ec2Fleet fleet) {
        Ec2FleetRequest request = fleet.request();
        Ec2Fleet.State state = fleet.state();
        xml.start("item").elem("activityStatus", fleet.activityStatus())
                .elem("clientToken", request.clientToken())
                .elem("context", request.context())
                .elem("createTime", time.apply(fleet.createTime()));
        if (fleet.instant()) {
            xml.start("errorSet").end("errorSet");
        }
        xml.elem("excessCapacityTerminationPolicy", state.excessCapacityTerminationPolicy())
                .elem("fleetId", fleet.fleetId());
        if (fleet.instant()) {
            fleetInstances(xml, fleet);
        }
        xml.elem("fleetState", state.fleetState())
                .elem("fulfilledCapacity", String.valueOf(fleet.fulfilled(false)))
                .elem("fulfilledOnDemandCapacity", String.valueOf(fleet.fulfilled(true)))
                .start("launchTemplateConfigs");
        for (FleetConfig config : request.configs()) {
            xml.start("item").start("launchTemplateSpecification")
                    .elem("launchTemplateId", config.launchTemplateId())
                    .elem("launchTemplateName", config.launchTemplateName())
                    .elem("version", config.version()).end("launchTemplateSpecification").start("overrides");
            config.overrides().forEach(override -> override(xml, override));
            xml.end("overrides").end("item");
        }
        xml.end("launchTemplateConfigs");
        Map<String, String> onDemand = new LinkedHashMap<>(request.onDemandOptions());
        onDemand.putIfAbsent("AllocationStrategy", "lowestPrice");
        options(xml, "onDemandOptions", onDemand);
        xml.elem("replaceUnhealthyInstances", String.valueOf(request.replaceUnhealthyInstances()));
        Map<String, String> spot = new LinkedHashMap<>(request.spotOptions());
        spot.putIfAbsent("AllocationStrategy", "lowestPrice");
        spot.putIfAbsent("InstanceInterruptionBehavior", "terminate");
        options(xml, "spotOptions", spot);
        xml.raw(tagSetXml(ec2.resourceTags(fleet.region(), fleet.fleetId())))
                .start("targetCapacitySpecification")
                .elem("defaultTargetCapacityType", state.capacity().defaultType())
                .elem("onDemandTargetCapacity", String.valueOf(state.capacity().onDemand()))
                .elem("spotTargetCapacity", String.valueOf(state.capacity().spot()))
                .elem("totalTargetCapacity", String.valueOf(state.capacity().total()))
                .end("targetCapacitySpecification")
                .elem("terminateInstancesWithExpiration", String.valueOf(request.terminateInstancesWithExpiration()))
                .elem("type", request.type())
                .elem("validFrom", request.validFrom() == null ? null : time.apply(request.validFrom()))
                .elem("validUntil", request.validUntil() == null ? null : time.apply(request.validUntil()))
                .end("item");
    }

    private static void override(XmlBuilder xml, FleetOverride override) {
        xml.start("item").elem("availabilityZone", override.availabilityZone());
        Ec2QueryHandler.blockDeviceMappings(xml, override.blockDeviceMappings());
        xml.elem("imageId", override.imageId()).elem("instanceType", override.instanceType())
                .elem("maxPrice", override.maxPrice())
                .elem("priority", override.priority() == null ? null : String.valueOf(override.priority()))
                .elem("subnetId", override.subnetId())
                .elem("weightedCapacity", override.weightedCapacity() == null ? null
                        : String.valueOf(override.weightedCapacity())).end("item");
    }

    /** Writes {@code options}, by the path of each below the structure, as the nested elements the response has. */
    private static void options(XmlBuilder xml, String element, Map<String, String> options) {
        xml.start(element);
        Map<String, Map<String, String>> nested = new LinkedHashMap<>();
        options.forEach((path, value) -> {
            int dot = path.indexOf('.');
            if (dot < 0) {
                xml.elem(wireName(path), value);
            } else {
                nested.computeIfAbsent(path.substring(0, dot), ignored -> new LinkedHashMap<>())
                        .put(path.substring(dot + 1), value);
            }
        });
        nested.forEach((structure, members) -> options(xml, wireName(structure), members));
        xml.end(element);
    }

    private static String wireName(String member) {
        return Character.toLowerCase(member.charAt(0)) + member.substring(1);
    }

    /** The instances of an instant fleet, those sharing a launch template and overrides in one entry, as AWS has them. */
    private static void fleetInstances(XmlBuilder xml, Ec2Fleet fleet) {
        Map<List<Object>, List<Member>> grouped = new LinkedHashMap<>();
        for (Member member : fleet.state().members()) {
            grouped.computeIfAbsent(List.of(member.from(), member.spot()), ignored -> new ArrayList<>()).add(member);
        }
        xml.start("fleetInstanceSet");
        for (List<Member> group : grouped.values()) {
            Member first = group.getFirst();
            LaunchedFrom from = first.from();
            xml.start("item").start("instanceIds");
            group.forEach(member -> xml.elem("item", member.instanceId()));
            xml.end("instanceIds")
                    .elem("instanceType", first.instanceType())
                    .elem("availabilityZone", first.availabilityZone())
                    .elem("subnetId", first.subnetId())
                    .elem("lifecycle", first.spot() ? "spot" : "on-demand")
                    .start("launchTemplateAndOverrides")
                    .start("launchTemplateSpecification")
                    .elem("launchTemplateId", from.launchTemplateId())
                    .elem("launchTemplateName", from.launchTemplateName())
                    .elem("version", from.launchTemplateVersion())
                    .end("launchTemplateSpecification")
                    .start("overrides")
                    .elem("instanceType", from.instanceType())
                    .elem("imageId", from.imageId())
                    .elem("subnetId", from.subnetId())
                    .elem("availabilityZone", from.availabilityZone())
                    .end("overrides")
                    .end("launchTemplateAndOverrides")
                    .end("item");
        }
        xml.end("fleetInstanceSet");
    }
}
