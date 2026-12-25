package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** On-Demand Capacity Reservations, whose physical ID is their ID. */
@ApplicationScoped
public class Ec2CapacityReservationCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String RESERVATION = "AWS::EC2::CapacityReservation";

    private final Ec2Service ec2;

    @Inject
    public Ec2CapacityReservationCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(RESERVATION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(RESERVATION, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = Ec2Tags.specified(props.get("TagSpecifications"),
                Ec2ResourceType.CAPACITY_RESERVATION.typeName(), ctx);
        // What an update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = creates ? values : ctx.written(RESERVATION, props, values);
        boolean leavesEnd = !creates && ctx.leaves(RESERVATION, props, "EndDate", "EndDateType");
        Integer count = number(written, "InstanceCount");
        Instant endDate = leavesEnd ? null : instant(text(values, "EndDate"));
        String endDateType = leavesEnd ? null : text(values, "EndDateType");
        String criteria = text(written, "InstanceMatchCriteria");
        if (creates) {
            List<Tag> newTags = Ec2Tags.validatedTags(tags);
            r.setPhysicalId(ec2.createCapacityReservation(ctx.region(), text(values, "InstanceType"),
                    text(values, "InstancePlatform"), text(values, "AvailabilityZone"),
                    text(values, "AvailabilityZoneId"), count, text(values, "Tenancy"), flag(values, "EbsOptimized"),
                    flag(values, "EphemeralStorage"), endDateType, endDate, criteria, text(values, "OutPostArn"),
                    text(values, "PlacementGroupArn"), null, newTags).getCapacityReservationId());
        } else {
            // "Default: open", so that is what a template that drops the criteria goes back to.
            change(r, r.getPhysicalId(), tags, ctx, () -> ec2.modifyCapacityReservation(ctx.region(),
                    r.getPhysicalId(), count, endDate, endDateType,
                    criteria == null && !ctx.leaves(RESERVATION, props, "InstanceMatchCriteria") ? "open" : criteria));
        }
        publish(r, find(ctx.region(), r.getPhysicalId()));
        settle(r, tags, digest);
    }

    private static Instant instant(String value) {
        try {
            return value == null ? null : Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new AwsException("InvalidParameterValue", "The specified value for EndDate is not valid.", 400);
        }
    }

    private static void publish(StackResource r, CapacityReservation made) {
        r.getAttributes().put("Id", made.getCapacityReservationId());
        r.getAttributes().put("CapacityReservationArn", made.getCapacityReservationArn());
        r.getAttributes().put("OwnerId", made.getOwnerId());
        r.getAttributes().put("InstanceType", made.getInstanceType());
        if (made.getAvailabilityZone() != null) {
            r.getAttributes().put("AvailabilityZone", made.getAvailabilityZone());
        }
        r.getAttributes().put("TotalInstanceCount", String.valueOf(made.getTotalInstanceCount()));
        r.getAttributes().put("AvailableInstanceCount", String.valueOf(made.getAvailableInstanceCount()));
        r.getAttributes().put("State", made.getState());
        r.getAttributes().put("StartDate", made.getStartDate().toString());
        r.getAttributes().put("CreateDate", made.getCreateDate().toString());
        r.getAttributes().put("ReservationType", "default");
    }

    private CapacityReservation find(String region, String id) {
        return ec2.describeCapacityReservations(region, List.of(id), Map.of()).getFirst();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return find(region, physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        CapacityReservation before = MAPPER.convertValue(held, CapacityReservation.class);
        ec2.modifyCapacityReservation(region, physicalId, before.getTotalInstanceCount(), before.getEndDate(),
                before.getEndDateType(), before.getInstanceMatchCriteria());
    }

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
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> ec2.cancelCapacityReservation(region, physicalId),
                "InvalidCapacityReservationId.NotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
