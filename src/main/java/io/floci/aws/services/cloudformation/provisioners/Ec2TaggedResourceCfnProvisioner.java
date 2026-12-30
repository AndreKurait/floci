package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2CustomerGatewayService;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2SubnetCidrReservations;
import io.floci.aws.services.ec2.Ec2VpnGatewayService;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.InstanceConnectEndpoint;
import io.floci.aws.services.ec2.model.SubnetCidrReservation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGatewayPeeringAttachment;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the EC2 types of which an update changes nothing but {@code Tags} in place:
 * {@code AWS::EC2::CustomerGateway}, {@code AWS::EC2::VPNGateway}, {@code AWS::EC2::InstanceConnectEndpoint},
 * {@code AWS::EC2::SubnetCidrReservation} and {@code AWS::EC2::TransitGatewayPeeringAttachment}.
 */
@ApplicationScoped
public class Ec2TaggedResourceCfnProvisioner implements CfnResourceProvisioner {

    private static final String CUSTOMER_GATEWAY = "AWS::EC2::CustomerGateway";
    private static final String VPN_GATEWAY = "AWS::EC2::VPNGateway";
    private static final String CONNECT_ENDPOINT = "AWS::EC2::InstanceConnectEndpoint";
    private static final String GATEWAY_PEERING = "AWS::EC2::TransitGatewayPeeringAttachment";
    private static final String CIDR_RESERVATION = "AWS::EC2::SubnetCidrReservation";
    private static final String SNAPSHOT_ATTR = "__FlociEc2TaggedResourceUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2TaggedResourceTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;
    private final Ec2CustomerGatewayService customerGateways;
    private final Ec2VpnGatewayService vpnGateways;
    private final Ec2SubnetCidrReservations cidrReservations;

    public Ec2TaggedResourceCfnProvisioner(Ec2Service ec2, Ec2CustomerGatewayService customerGateways,
                                           Ec2VpnGatewayService vpnGateways) {
        this.ec2 = ec2;
        this.customerGateways = customerGateways;
        this.vpnGateways = vpnGateways;
        this.cidrReservations = new Ec2SubnetCidrReservations(ec2);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CUSTOMER_GATEWAY, VPN_GATEWAY, CONNECT_ENDPOINT, GATEWAY_PEERING, CIDR_RESERVATION);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(CONNECT_ENDPOINT, Set.of("NetworkInterfaceIds"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(r.getResourceType(), props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (update) {
            retag(r, tags, ctx);
        } else {
            List<Tag> newTags = Ec2Tags.validatedTags(tags);
            Ec2Service.validateNewResourceTags(newTags);
            switch (r.getResourceType()) {
                case CUSTOMER_GATEWAY -> createCustomerGateway(r, props, ctx, newTags);
                case VPN_GATEWAY -> createVpnGateway(r, props, ctx, newTags);
                case CONNECT_ENDPOINT -> createConnectEndpoint(r, props, ctx, newTags);
                case GATEWAY_PEERING -> createGatewayPeering(r, props, ctx, newTags);
                case CIDR_RESERVATION -> createCidrReservation(r, props, ctx, newTags);
                default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
            }
            if (ctx.isUpdate() && r.getPhysicalId().equals(ctx.priorPhysicalId())) {
                // The new properties ask EC2 for what the resource names already, so its tags alone may differ.
                retag(r, tags, ctx);
            } else {
                Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            }
        }
        SettledValues.record(r, digest);
    }

    private void createCustomerGateway(StackResource r, JsonNode props, ProvisionContext ctx, List<Tag> tags) {
        BigInteger extended = ctx.resolveOptionalBigInteger(props, "BgpAsnExtended");
        List<String> standing = customerGateways.describe(ctx.region(), List.of()).stream()
                .map(CustomerGateway::customerGatewayId).toList();
        String id = customerGateways.create(ctx.region(), new Ec2CustomerGatewayService.CreateRequest(
                ctx.resolveOptional(props, "Type"), ctx.resolveOptional(props, "IpAddress"),
                ctx.resolveOptionalInt(props, "BgpAsn"), extended == null ? null : extended.longValueExact(),
                ctx.resolveOptional(props, "CertificateArn"), ctx.resolveOptional(props, "DeviceName")), tags)
                .customerGatewayId();
        requireOwn(r, id, standing, tags, ctx);
        r.setPhysicalId(id);
        r.getAttributes().put("CustomerGatewayId", id);
    }

    private void createVpnGateway(StackResource r, JsonNode props, ProvisionContext ctx, List<Tag> tags) {
        BigInteger asn = ctx.resolveOptionalBigInteger(props, "AmazonSideAsn");
        String id = vpnGateways.create(ctx.region(), ctx.resolveOptional(props, "Type"),
                asn == null ? null : asn.longValueExact(), null, tags).vpnGatewayId();
        r.setPhysicalId(id);
        r.getAttributes().put("VPNGatewayId", id);
    }

    private void createConnectEndpoint(StackResource r, JsonNode props, ProvisionContext ctx, List<Tag> tags) {
        List<String> standing = ec2.describeInstanceConnectEndpoints(ctx.region(), List.of(), Map.of()).stream()
                .map(InstanceConnectEndpoint::getInstanceConnectEndpointId).toList();
        InstanceConnectEndpoint made = ec2.createInstanceConnectEndpoint(ctx.region(),
                ctx.resolveOptional(props, "SubnetId"), ctx.resolveStringList(props, "SecurityGroupIds"),
                ctx.resolveOptionalBoolean(props, "PreserveClientIp"), null, tags,
                ctx.resolveOptional(props, "ClientToken"));
        requireOwn(r, made.getInstanceConnectEndpointId(), standing, tags, ctx);
        r.setPhysicalId(made.getInstanceConnectEndpointId());
        r.getAttributes().put("Id", made.getInstanceConnectEndpointId());
        r.getAttributes().put("InstanceConnectEndpointArn", made.getInstanceConnectEndpointArn());
        r.getAttributes().put("AvailabilityZone", made.getAvailabilityZone());
        r.getAttributes().put("AvailabilityZoneId", made.getAvailabilityZoneId());
        r.getAttributes().put("CreatedAt", made.getCreatedAt().toString());
        r.getAttributes().put("NetworkInterfaceIds", String.join(",", made.getNetworkInterfaceIds()));
        r.getAttributes().put("OwnerId", made.getOwnerId());
        r.getAttributes().put("State", made.getState());
        r.getAttributes().put("VpcId", made.getVpcId());
    }

    /**
     * Fails a create that EC2 answers with what stands already, as it does one that repeats another: that is somebody
     * else's, and the stack would delete it. What Floci made for this resource and stopped before the stack had its
     * ID is told by the tags CloudFormation gives it, which nobody else can. Cloud Control gives none.
     */
    private void requireOwn(StackResource r, String id, List<String> standing, List<Tag> tags, ProvisionContext ctx) {
        List<Tag> marks = tags.stream().filter(tag -> Ec2Service.isAwsTagKey(tag.getKey())).toList();
        List<Map<String, String>> held = ec2.describeTags(ctx.region(), Map.of("resource-id", List.of(id)));
        boolean own = marks.isEmpty() ? !standing.contains(id) : marks.stream().allMatch(mark -> held.stream()
                .anyMatch(tag -> mark.getKey().equals(tag.get("key")) && mark.getValue().equals(tag.get("value"))));
        if (!own && !id.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.alreadyExists(r.getResourceType(), id);
        }
    }

    /** Waits for the peer gateway's owner to accept it, whoever that is: accepting is no property of the type. */
    private void createGatewayPeering(StackResource r, JsonNode props, ProvisionContext ctx, List<Tag> tags) {
        TransitGatewayPeeringAttachment made = ec2.createTransitGatewayPeeringAttachment(ctx.region(),
                ctx.resolveOptional(props, "TransitGatewayId"), ctx.resolveOptional(props, "PeerTransitGatewayId"),
                ctx.resolveOptional(props, "PeerAccountId"), ctx.resolveOptional(props, "PeerRegion"), null, tags);
        r.setPhysicalId(made.getTransitGatewayAttachmentId());
        r.getAttributes().put("TransitGatewayAttachmentId", made.getTransitGatewayAttachmentId());
        r.getAttributes().put("CreationTime", made.getCreationTime());
        r.getAttributes().put("State", made.getState());
    }

    /**
     * CloudFormation deletes the reservation that a change replaces before it makes the new one, the type's
     * {@code replacementStrategy}. Here it is deleted after it, so the new one may have the range of the old one.
     */
    private void createCidrReservation(StackResource r, JsonNode props, ProvisionContext ctx, List<Tag> tags) {
        SubnetCidrReservation made = cidrReservations.create(ctx.region(), ctx.resolveOptional(props, "SubnetId"),
                ctx.resolveOptional(props, "Cidr"), ctx.resolveOptional(props, "ReservationType"),
                ctx.resolveOptionalWritten(props, "Description"), tags, false, ctx.priorPhysicalId());
        String id = made.subnetCidrReservationId();
        r.setPhysicalId(id);
        r.getAttributes().put("SubnetCidrReservationId", id);
        r.getAttributes().put("OwnerId", made.ownerId());
        r.getAttributes().put("Arn", AwsArnUtils.Arn.of("ec2", ctx.region(), made.ownerId(),
                Ec2ResourceType.SUBNET_CIDR_RESERVATION.prefix() + id).toString());
    }

    private void retag(StackResource r, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> current = Ec2Tags.current(ec2, region, id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", id);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            Ec2Tags.reconcileOwned(ec2, region, id, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags), current);
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        });
    }

    private void undoInPlace(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before != null) {
            Ec2Tags.restoreOwned(ec2, CfnRollback.snapshotText(before, "region"),
                    CfnRollback.snapshotText(before, "id"), r, TAG_KEYS_ATTR, before);
            r.getAttributes().remove(SNAPSHOT_ATTR);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case CUSTOMER_GATEWAY -> CfnDeletes.safeDelete("customer gateway", physicalId,
                    () -> customerGateways.delete(region, physicalId), "InvalidCustomerGatewayID.NotFound");
            case VPN_GATEWAY -> CfnDeletes.safeDelete("VPN gateway", physicalId,
                    () -> vpnGateways.delete(region, physicalId), "InvalidVpnGatewayID.NotFound");
            case GATEWAY_PEERING -> CfnDeletes.safeDelete("transit gateway peering attachment", physicalId,
                    () -> ec2.deleteTransitGatewayPeeringAttachment(region, physicalId),
                    "InvalidTransitGatewayAttachmentID.NotFound");
            case CIDR_RESERVATION -> CfnDeletes.safeDelete("subnet CIDR reservation", physicalId,
                    () -> cidrReservations.delete(region, physicalId, false),
                    "InvalidSubnetCidrReservationID.NotFound");
            default -> CfnDeletes.safeDelete("instance connect endpoint", physicalId,
                    () -> ec2.deleteInstanceConnectEndpoint(region, physicalId),
                    "InvalidInstanceConnectEndpointId.NotFound");
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            undoInPlace(resource);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
