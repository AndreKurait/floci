package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2CustomerGatewayService;
import io.floci.aws.services.ec2.Ec2CustomerGatewayService.CreateRequest;
import io.floci.aws.services.ec2.Ec2CustomerGatewayService.CreateResult;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code AWS::EC2::CustomerGateway}, {@code AWS::EC2::Host} and {@code AWS::EC2::CapacityReservation}. An update writes
 * their tags and the settings of the last two in place.
 */
@ApplicationScoped
public class Ec2TaggedResourceCfnProvisioner implements CfnSnapshotUndo {

    private static final String CUSTOMER_GATEWAY = "AWS::EC2::CustomerGateway";
    private static final String HOST = "AWS::EC2::Host";
    private static final String RESERVATION = "AWS::EC2::CapacityReservation";
    private static final List<String> UNSUPPORTED = List.of("UnusedReservationBillingOwnerId");
    private static final String SNAPSHOT = "__FlociEc2TaggedResourceUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2TaggedResourceTagKeys";
    /** What a setting has on a resource that was created without it. An end date has no such value. */
    private static final Map<String, String> DEFAULTS = Map.of("AutoPlacement", "off", "HostRecovery", "off",
            "HostMaintenance", "on", "EndDateType", "unlimited", "InstanceMatchCriteria", "open");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;
    private final Ec2CustomerGatewayService customerGateways;

    @Inject
    public Ec2TaggedResourceCfnProvisioner(Ec2Service ec2, Ec2CustomerGatewayService customerGateways) {
        this.ec2 = ec2;
        this.customerGateways = customerGateways;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CUSTOMER_GATEWAY, HOST, RESERVATION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        String type = r.getResourceType();
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(type).readOnly());
        for (String name : UNSUPPORTED) {
            if (given.has(name)) {
                throw new AwsException("ValidationError", type + " property " + name + " is not supported by Floci",
                        400);
            }
        }
        Map<String, String> tags = RESERVATION.equals(type) ? reservationTags(given) : ctx.resolveTags(props, "Tags");
        List<Tag> newTags = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(newTags);
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean update = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        PropertyChanges changes = ctx.changes(type, props);
        if (!update || changes.requiresReplacement()) {
            create(r, props, given, newTags, ctx);
        }
        if (update && r.getPhysicalId().equals(ctx.priorPhysicalId())) {
            // Also where EC2 answered the create with the gateway that the resource has already.
            update(r, UpdatedProperties.of(type, given, changes, ctx), tags, ctx);
        }
        publish(r, ctx.region());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private static Map<String, String> reservationTags(JsonNode given) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode specification : given.path("TagSpecifications")) {
            if ("capacity-reservation".equals(text(specification, "ResourceType"))) {
                specification.path("Tags").forEach(tag -> tags.put(text(tag, "Key"), text(tag, "Value")));
            }
        }
        return tags;
    }

    private void create(StackResource r, JsonNode props, JsonNode given, List<Tag> tags, ProvisionContext ctx) {
        String region = ctx.region();
        switch (r.getResourceType()) {
            case CUSTOMER_GATEWAY -> r.setPhysicalId(createCustomerGateway(props, given, tags, ctx));
            case HOST -> {
                String id = ec2.allocateHosts(region, text(given, "AvailabilityZone"), text(given, "InstanceType"),
                        text(given, "InstanceFamily"), 1, text(given, "AutoPlacement"), text(given, "HostRecovery"),
                        text(given, "HostMaintenance"), text(given, "OutpostArn"), text(given, "AssetId"))
                        .getFirst().getHostId();
                r.setPhysicalId(id);
                CfnRollback.guarded(r, ctx, true, () -> ec2.releaseHost(region, id), () -> { },
                        () -> ec2.createTags(region, List.of(id), tags));
            }
            default -> r.setPhysicalId(ec2.createCapacityReservation(region, text(given, "InstanceType"),
                    text(given, "InstancePlatform"), text(given, "AvailabilityZone"),
                    text(given, "AvailabilityZoneId"), given.path("InstanceCount").intValue(), text(given, "Tenancy"),
                    given.path("EbsOptimized").booleanValue(false), given.path("EphemeralStorage").booleanValue(false),
                    text(given, "EndDateType"), instant(text(given, "EndDate")), text(given, "InstanceMatchCriteria"),
                    text(given, "OutPostArn"), text(given, "PlacementGroupArn"), null, null, null, null, tags)
                    .getCapacityReservationId());
        }
    }

    /**
     * EC2 answers a create that repeats another one with the gateway that one made. Unless the resource has it already,
     * it is not the stack's, which would delete it later.
     */
    private String createCustomerGateway(JsonNode props, JsonNode given, List<Tag> tags, ProvisionContext ctx) {
        BigInteger extendedAsn = ctx.resolveOptionalBigInteger(props, "BgpAsnExtended");
        CreateResult answer = customerGateways.createOrFind(ctx.region(), new CreateRequest(
                text(given, "Type"), text(given, "IpAddress"),
                given.has("BgpAsn") ? given.path("BgpAsn").intValue() : null,
                extendedAsn == null ? null : extendedAsn.longValueExact(),
                text(given, "CertificateArn"), text(given, "DeviceName")), tags);
        String id = answer.gateway().customerGatewayId();
        if (!answer.made() && !id.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.alreadyExists(CUSTOMER_GATEWAY, id);
        }
        return id;
    }

    private void update(StackResource r, UpdatedProperties updated, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String id = r.getPhysicalId();
        ObjectNode former = settings(r.getResourceType(), region, id);
        ObjectNode wanted = former.deepCopy();
        for (String setting : former.propertyNames()) {
            if (updated.writes(setting)) {
                wanted.set(setting, updated.given().has(setting) ? updated.given().get(setting)
                        : MAPPER.valueToTree(DEFAULTS.get(setting)));
            }
        }
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> current = Ec2Tags.current(ec2, region, id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("settings", former);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            modify(r.getResourceType(), region, id, former, wanted);
            Ec2Tags.reconcileOwned(ec2, region, id, owned, tags, current);
        });
    }

    /** What the resource has of the properties that an update writes in place. */
    private ObjectNode settings(String type, String region, String id) {
        ObjectNode settings = MAPPER.createObjectNode();
        if (HOST.equals(type)) {
            Host host = ec2.describeHosts(region, List.of(id), Map.of()).getFirst();
            settings.put("AutoPlacement", host.getAutoPlacement()).put("HostRecovery", host.getHostRecovery())
                    .put("HostMaintenance", host.getHostMaintenance());
        } else if (RESERVATION.equals(type)) {
            CapacityReservation held = reservation(region, id);
            settings.put("InstanceCount", held.getTotalInstanceCount()).put("EndDateType", held.getEndDateType())
                    .put("EndDate", held.getEndDate() == null ? null : held.getEndDate().toString())
                    .put("InstanceMatchCriteria", held.getInstanceMatchCriteria());
        }
        return settings;
    }

    private void modify(String type, String region, String id, JsonNode held, JsonNode wanted) {
        if (wanted.equals(held)) {
            return;
        }
        if (HOST.equals(type)) {
            ec2.modifyHost(region, id, text(wanted, "AutoPlacement"), text(wanted, "HostRecovery"),
                    text(wanted, "HostMaintenance"), null, null);
        } else {
            ec2.modifyCapacityReservation(region, id, wanted.path("InstanceCount").intValue(),
                    instant(text(wanted, "EndDate")), text(wanted, "EndDateType"),
                    text(wanted, "InstanceMatchCriteria"));
        }
    }

    private static Instant instant(String value) {
        try {
            return value == null ? null : Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new AwsException("InvalidParameterValue",
                    "Value (" + value + ") for parameter EndDate is invalid.", 400);
        }
    }

    private CapacityReservation reservation(String region, String id) {
        return ec2.describeCapacityReservations(region, List.of(id), Map.of()).getFirst();
    }

    private void publish(StackResource r, String region) {
        String id = r.getPhysicalId();
        switch (r.getResourceType()) {
            case CUSTOMER_GATEWAY -> r.getAttributes().put("CustomerGatewayId", id);
            case HOST -> r.getAttributes().put("HostId", id);
            default -> {
                CapacityReservation held = reservation(region, id);
                r.getAttributes().put("Id", id);
                r.getAttributes().put("CapacityReservationArn", held.getCapacityReservationArn());
                r.getAttributes().put("OwnerId", held.getOwnerId());
                r.getAttributes().put("InstanceType", held.getInstanceType());
                r.getAttributes().put("Tenancy", held.getTenancy());
                if (held.getAvailabilityZone() != null) {
                    r.getAttributes().put("AvailabilityZone", held.getAvailabilityZone());
                }
                r.getAttributes().put("ReservationType", "default");
                r.getAttributes().put("State", held.getState());
                r.getAttributes().put("TotalInstanceCount", String.valueOf(held.getTotalInstanceCount()));
                r.getAttributes().put("AvailableInstanceCount", String.valueOf(held.getAvailableInstanceCount()));
                r.getAttributes().put("StartDate", held.getStartDate().toString());
                r.getAttributes().put("CreateDate", held.getCreateDate().toString());
            }
        }
    }

    /** A host that instances run on is not released, and the delete fails. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case CUSTOMER_GATEWAY -> CfnDeletes.safeDelete("customer gateway", physicalId,
                    () -> customerGateways.delete(region, physicalId), "InvalidCustomerGatewayID.NotFound");
            case HOST -> CfnDeletes.safeDelete("dedicated host", physicalId,
                    () -> ec2.releaseHost(region, physicalId), "InvalidHostID.NotFound");
            default -> CfnDeletes.safeDelete("capacity reservation", physicalId,
                    () -> ec2.cancelCapacityReservation(region, physicalId),
                    "InvalidCapacityReservationId.NotFound");
        }
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = CfnRollback.snapshotText(snapshot, "region");
        String id = resource.getPhysicalId();
        modify(resource.getResourceType(), region, id, settings(resource.getResourceType(), region, id),
                snapshot.path("settings"));
        Ec2Tags.restoreOwned(ec2, region, id, resource, TAG_KEYS_ATTR, snapshot);
        publish(resource, region);
    }

    private static String text(JsonNode given, String name) {
        return JsonNodes.asText(given.path(name), null);
    }
}
