package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.EbsKeyUser;
import io.floci.aws.services.ec2.Ec2Fleet;
import io.floci.aws.services.ec2.Ec2FleetRequest;
import io.floci.aws.services.ec2.Ec2FleetService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Provisions {@code AWS::EC2::EC2Fleet} with the requests EC2 has for it, so what a template gives is read, launched
 * and authorized as the same CreateFleet is. Its delete ends the instances and waits for them, as a subnet or security
 * group of the stack is still in use before that.
 */
@ApplicationScoped
public class Ec2FleetCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::EC2::EC2Fleet";
    private static final Duration SETTLED_WITHIN = Duration.ofMinutes(10);
    private static final long POLL_MILLIS = 200;
    /** What a request calls each entry of a list whose own name it does not take. */
    private static final Map<String, String> ENTRIES = Map.of("BlockDeviceMappings", "BlockDeviceMapping",
            "NetworkInterfaces", "NetworkInterface");

    private final Ec2FleetService fleets;
    private final Ec2Service ec2;
    private final CfnResourceAccess access;

    @Inject
    public Ec2FleetCfnProvisioner(Ec2FleetService fleets, Ec2Service ec2, CfnResourceAccess access) {
        this.fleets = fleets;
        this.ec2 = ec2;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        String region = ctx.region();
        if (creates) {
            r.setPhysicalId(create(values, Ec2Tags.specified(props.get("TagSpecifications"), "fleet", ctx),
                    Ec2Tags.specified(props.get("TagSpecifications"), "instance", ctx), region));
        } else {
            MultivaluedMap<String, String> request = form(take(values, "TargetCapacitySpecification",
                    "ExcessCapacityTerminationPolicy", "Context"));
            requireModify(r.getPhysicalId(), request, region);
            // A fleet that has not come to its last change yet takes no other.
            awaitModified(r.getPhysicalId(), region);
            change(r, null, Map.of(), ctx, () -> fleets.modify(region, r.getPhysicalId(), request, false));
            awaitModified(r.getPhysicalId(), region);
        }
        r.getAttributes().put("FleetId", r.getPhysicalId());
        settle(r, Map.of(), digest);
    }

    private String create(JsonNode values, Map<String, String> fleetTags, Map<String, String> instanceTags,
                          String region) {
        MultivaluedMap<String, String> request = form(take(values, "Type", "TargetCapacitySpecification",
                "LaunchTemplateConfigs", "SpotOptions", "OnDemandOptions", "ExcessCapacityTerminationPolicy",
                "TerminateInstancesWithExpiration", "ReplaceUnhealthyInstances", "ValidFrom", "ValidUntil",
                "Context"));
        Ec2FleetRequest fleet = Ec2FleetRequest.of(request);
        if (!"instant".equals(fleet.type()) && !instanceTags.isEmpty()) {
            // AWS: "If the fleet type is maintain or request, specify a resource type of fleet to tag the fleet".
            throw new AwsException("InvalidParameterValue", "The TagSpecifications of a fleet of type " + fleet.type()
                    + " may tag only the fleet.", 400);
        }
        List<Tag> newFleetTags = tags("TagSpecification.1", "fleet", fleetTags, request);
        List<Tag> newInstanceTags = tags("TagSpecification." + (fleetTags.isEmpty() ? 1 : 2), "instance",
                instanceTags, request);
        access.requireForm("ec2:CreateFleet", SentRequest.form(request).form(), region);
        try (EbsKeyUser.Scope keys = Ec2VolumeCfnProvisioner.keyUser(access, region).enter()) {
            return fleets.create(region, fleet, newFleetTags, newInstanceTags, false).fleetId();
        }
    }

    /** {@code tags} checked as a new resource's, which {@code request} gives as its {@code specification}. */
    private static List<Tag> tags(String specification, String resourceType, Map<String, String> tags,
                                  MultivaluedMap<String, String> request) {
        List<Tag> valid = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(valid);
        if (!valid.isEmpty()) {
            request.putSingle(specification + ".ResourceType", resourceType);
        }
        for (int position = 1; position <= valid.size(); position++) {
            request.putSingle(specification + ".Tag." + position + ".Key", valid.get(position - 1).getKey());
            request.putSingle(specification + ".Tag." + position + ".Value", valid.get(position - 1).getValue());
        }
        return valid;
    }

    /** The parameters of a Query request that gives EC2 {@code values}. */
    private static MultivaluedMap<String, String> form(JsonNode values) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        values.properties().forEach(member -> put(request, "", member.getKey(), member.getValue()));
        return request;
    }

    private static void put(MultivaluedMap<String, String> request, String prefix, String name, JsonNode value) {
        if (value.isObject()) {
            value.properties().forEach(member ->
                    put(request, prefix + name + ".", member.getKey(), member.getValue()));
        } else if (value.isArray()) {
            int position = 0;
            for (JsonNode entry : value) {
                // An entry that gives nothing would leave a gap, at which EC2 stops reading.
                if (!entry.isNull() && !(entry.isContainer() && entry.isEmpty())) {
                    put(request, prefix + ENTRIES.getOrDefault(name, name) + ".", String.valueOf(++position), entry);
                }
            }
        } else if (!value.isNull()) {
            request.putSingle(prefix + name, JsonNodes.asText(value));
        }
    }

    private void requireModify(String fleetId, MultivaluedMap<String, String> request, String region) {
        request.putSingle("FleetId", fleetId);
        access.requireForm("ec2:ModifyFleet", SentRequest.form(request).form(), region);
    }

    /** What an update changes of a fleet in place. */
    @RegisterForReflection
    private record Held(Ec2FleetRequest.Capacity capacity, String policy, String context) {
    }

    @Override
    Object held(String resourceType, String fleetId, String region) {
        return fleets.find(region, fleetId).map(fleet -> new Held(fleet.state().capacity(),
                fleet.state().excessCapacityTerminationPolicy(), fleet.request().context())).orElse(null);
    }

    @Override
    void restore(String resourceType, String fleetId, JsonNode held, String region) {
        if (!held.isObject()) {
            return;
        }
        Held before = MAPPER.convertValue(held, Held.class);
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.putSingle("TargetCapacitySpecification.TotalTargetCapacity",
                String.valueOf(before.capacity().total()));
        requireModify(fleetId, request, region);
        fleets.restore(region, fleetId, before.capacity(), before.policy(), before.context());
    }

    /** The tags are given to a new fleet and don't change in place. */
    @Override
    Map<String, String> heldTags(String id, String region) {
        return Ec2Tags.current(ec2, region, id);
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        ec2.createTags(region, List.of(id), Ec2Tags.validatedTags(tags));
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        ec2.deleteTags(region, List.of(id), keys.stream().map(key -> new Tag(key, null)).toList());
    }

    @Override
    public void delete(String resourceType, String fleetId, String region) {
        Ec2Fleet fleet = fleets.find(region, fleetId).orElse(null);
        if (fleet == null || fleet.over()) {
            return;
        }
        access.requireForm("ec2:DeleteFleets", Map.of("FleetId.1", fleetId, "TerminateInstances", "true"), region);
        List<String> instances = fleet.live().stream().map(Ec2Fleet.Member::instanceId).toList();
        if (!instances.isEmpty()) {
            MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
            for (int position = 1; position <= instances.size(); position++) {
                request.putSingle("InstanceId." + position, instances.get(position - 1));
            }
            if (fleet.instant()) {
                access.requireForm("ec2:TerminateInstances", SentRequest.form(request).form(), region);
            }
            ec2.requireTerminationAllowed(region, instances);
        }
        fleets.delete(region, fleetId, true);
        await(fleetId, "end its instances", () -> fleets.find(region, fleetId).map(Ec2Fleet::over).orElse(true));
    }

    private void awaitModified(String fleetId, String region) {
        await(fleetId, "come to its last change", () -> fleets.find(region, fleetId)
                .filter(fleet -> fleet.modifying() && !fleet.fails()).isEmpty());
    }

    private static void await(String fleetId, String what, BooleanSupplier done) {
        long started = System.nanoTime();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() - started >= SETTLED_WITHIN.toNanos()) {
                throw new AwsException("ValidationError", "The fleet " + fleetId + " did not " + what + " within "
                        + SETTLED_WITHIN.toMinutes() + " minutes.", 400);
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AwsException("ValidationError", "Interrupted while waiting for the fleet " + fleetId + ".",
                        400);
            }
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
