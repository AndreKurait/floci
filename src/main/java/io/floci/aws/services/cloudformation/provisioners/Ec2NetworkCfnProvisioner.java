package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2AddressTransferService;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2IpamService.WantedBlock;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.ManagedPrefixList;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.NatGatewayZoneAddress;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for the EC2 networking types: {@code AWS::EC2::Subnet},
 * {@code InternetGateway}, {@code EgressOnlyInternetGateway}, {@code RouteTable}, {@code Route}, {@code NatGateway}, {@code EIP}, {@code PrefixList} and
 * {@code SubnetRouteTableAssociation}. Extracted from the former CloudFormation monolith as
 * part of the per-service decomposition. The physical id is the EC2 id the service assigns, except
 * for a Route, whose id is the registry primary identifier {@code <RouteTableId>|<destination>} (what
 * Ref returns on AWS and what a delete needs), and an EIP, whose Ref is its public IP.
 *
 * <p>{@code provision} runs again on every {@code UpdateStack}. A resource whose create-only
 * properties (the schema's {@code createOnlyProperties} that Floci emulates) are unchanged is kept:
 * its prior entity is described and reused, and the mutable properties are applied in place. A
 * changed create-only property creates the replacement. The engine writes the {@link ReplacementCleanup}
 * record so the displaced entity is deleted once the update commits or restored on rollback, as
 * CloudFormation does. A prior entity that is gone out of band is created anew.
 *
 * <p>Deletes tolerate only the service's own not-found code for each type; a
 * {@code DependencyViolation} still fails the stack delete, as on AWS.
 */
@ApplicationScoped
public class Ec2NetworkCfnProvisioner implements CfnResourceProvisioner {

    private static final String SUBNET = "AWS::EC2::Subnet";
    private static final String INTERNET_GATEWAY = "AWS::EC2::InternetGateway";
    private static final String EGRESS_ONLY_INTERNET_GATEWAY = "AWS::EC2::EgressOnlyInternetGateway";
    private static final String ROUTE_TABLE = "AWS::EC2::RouteTable";
    private static final String ROUTE = "AWS::EC2::Route";
    private static final String NAT_GATEWAY = "AWS::EC2::NatGateway";
    private static final String GIVE_NAT_ADDRESS = "ec2:AssociateNatGatewayAddress";
    private static final String TAKE_NAT_ADDRESS = "ec2:DisassociateNatGatewayAddress";
    /** The attributes for the Elastic IPs that a regional NAT gateway holds; an EIP's physical ID is its public IP. */
    private static final String ZONE_EIPS = CfnRollback.USES_ATTR_PREFIX + "ZonePublicIp.";
    private static final String NAT_VPC = CfnRollback.USES_ATTR_PREFIX + "VpcId";
    private static final String EIP = "AWS::EC2::EIP";
    private static final String PREFIX_LIST = "AWS::EC2::PrefixList";
    private static final String SUBNET_ROUTE_TABLE_ASSOCIATION = "AWS::EC2::SubnetRouteTableAssociation";
    private static final String ROUTE_ID_SEPARATOR = "|";
    private static final String GIVE_IPV6_BLOCK = "ec2:AssociateSubnetCidrBlock";
    private static final String TAKE_IPV6_BLOCK = "ec2:DisassociateSubnetCidrBlock";
    /** The route targets beyond the ones CreateRoute takes as arguments of their own. */
    private static final List<String> ROUTE_OTHER_TARGETS = List.of(
            "CarrierGatewayId", "CoreNetworkArn", "LocalGatewayId", "OdbNetworkArn", "VpcEndpointId");
    /**
     * What an in-place update changed on a reused entity, recorded before the change so a stack
     * rollback can put it back: the prior tags (and the keys the update wrote), a subnet's prior
     * MapPublicIpOnLaunch, a route's prior target, a prefix list's prior name, capacity and entries.
     * Internal, like the other {@code __Floci} attributes.
     */
    static final String IN_PLACE_PRIOR_ATTR = "__FlociEc2NetworkPrior";
    /** The tag keys the last deployment wrote: the ones an update may remove. */
    static final String TAG_KEYS_ATTR = "__FlociEc2NetworkTagKeys";
    /**
     * Set once the stack manages an Elastic IP's association with an instance, so releasing the
     * address first disassociates it: EC2 refuses to release an associated address outside the
     * default VPC.
     */
    static final String EIP_ASSOCIATED_ATTR = "__FlociEc2EipAssociated";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2Service;
    private final Ec2IpamService ipams;
    private final Ec2AddressTransferService addressTransfers;

    @Inject
    public Ec2NetworkCfnProvisioner(Ec2Service ec2Service, Ec2IpamService ipams,
                                    Ec2AddressTransferService addressTransfers) {
        this.ec2Service = ec2Service;
        this.ipams = ipams;
        this.addressTransfers = addressTransfers;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SUBNET, INTERNET_GATEWAY, EGRESS_ONLY_INTERNET_GATEWAY, ROUTE_TABLE, ROUTE, NAT_GATEWAY, EIP,
                PREFIX_LIST, SUBNET_ROUTE_TABLE_ASSOCIATION);
    }

    @Override
    public Map<String, String> recoverMissingAttributes(StackResource resource, String region, String accountId) {
        if (!SUBNET.equals(resource.getResourceType())
                || resource.getAttributes().containsKey("AvailabilityZoneId")) {
            return Map.of();
        }
        Subnet subnet = findSubnet(resource.getPhysicalId(), region);
        if (subnet == null || !Objects.equals(resource.getPhysicalId(), subnet.getSubnetId())
                || !region.equals(subnet.getRegion()) || !accountId.equals(subnet.getOwnerId())) {
            throw new AwsException("ValidationError", "Cannot recover subnet attributes for "
                    + resource.getLogicalId() + " from its physical resource", 400);
        }
        String zoneId = subnet.getAvailabilityZoneId();
        if (zoneId == null || zoneId.isBlank()) {
            throw new AwsException("ValidationError", "Subnet " + resource.getLogicalId()
                    + " has no availability zone ID", 400);
        }
        return Map.of("AvailabilityZoneId", zoneId);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(PREFIX_LIST, Set.of("Version"));
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(SUBNET, Set.of("Ipv6CidrBlocks"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case SUBNET -> provisionSubnet(r, props, ctx);
            case INTERNET_GATEWAY -> provisionInternetGateway(r, props, ctx);
            case EGRESS_ONLY_INTERNET_GATEWAY -> provisionEgressOnlyInternetGateway(r, props, ctx);
            case ROUTE_TABLE -> provisionRouteTable(r, props, ctx);
            case ROUTE -> provisionRoute(r, props, ctx);
            case NAT_GATEWAY -> provisionNatGateway(r, props, ctx);
            case EIP -> provisionEip(r, props, ctx);
            case PREFIX_LIST -> provisionPrefixList(r, props, ctx);
            case SUBNET_ROUTE_TABLE_ASSOCIATION -> provisionSubnetRouteTableAssociation(r, props, ctx);
            default -> throw new IllegalStateException("Ec2NetworkCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    /** The route table association that a replacement left stays while another resource of the stack names it. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        return ReplacementCleanup.complete(resource, (type, physicalId, region) -> {
            if (!CfnWrittenPolicy.isClaimed(CfnWrittenPolicy.attributesOf(peers), physicalId)) {
                delete(type, physicalId, region);
            }
        });
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource, Collection<StackResource> peers) {
        return completeUpdate(resource, peers);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return PREFIX_LIST.equals(resource.getResourceType())
                ? ChangedMembers.now(resource, IN_PLACE_PRIOR_ATTR, before -> !before.has("prefixList") ? before
                        : before.set("prefixList", settings(ec2Service.describeManagedPrefixLists(
                                CfnRollback.snapshotText(before, "region"),
                                List.of(CfnRollback.snapshotText(before, "entityId")), Map.of()).getFirst())))
                : Map.of();
    }

    private static ObjectNode settings(ManagedPrefixList list) {
        ObjectNode settings = MAPPER.createObjectNode().put("name", list.getPrefixListName())
                .put("maxEntries", list.getMaxEntries());
        ArrayNode entries = settings.putArray("entries");
        for (PrefixListEntry entry : list.currentEntries()) {
            ObjectNode row = entries.addObject().put("cidr", entry.getCidr());
            if (entry.getDescription() != null) {
                row.put("description", entry.getDescription());
            }
        }
        return settings;
    }

    /**
     * A replacement is undone through the cleanup record: the displaced entity was never touched,
     * but for an Elastic IP whose instance the replacement took, which goes back from its snapshot, and
     * for the subnet of a route table association, which goes back from there too.
     * A reused entity that an update changed in place (tags, a subnet's MapPublicIpOnLaunch, a
     * route's target, a prefix list's name, capacity or entries) is put back from the snapshot
     * taken before the change; the snapshot is removed only after the restore succeeds, so a
     * restore that throws keeps it for a ContinueUpdateRollback retry. Without either, the update
     * changed nothing about the entity.
     * A provision that fails mid-way restores its own snapshot before the failure propagates (see
     * {@link #guarded}), so the previous metadata the engine restores for that resource matches
     * the entity again.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (SUBNET_ROUTE_TABLE_ASSOCIATION.equals(resource.getResourceType())) {
            // The replacement goes last: it is gone already where its subnet has moved back.
            JsonNode prior = CfnRollback.updateSnapshot(resource, IN_PLACE_PRIOR_ATTR);
            String found = prior == null ? null : undoAssociation(prior);
            ReplacementCleanup.rollback(resource, (type, associationId, region) -> {
                if (!associationId.equals(found)) {
                    delete(type, associationId, region);
                }
            });
            resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
            return true;
        }
        if (ReplacementCleanup.rollback(resource, this::delete) && !EIP.equals(resource.getResourceType())) {
            resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
            return true;
        }
        undoInPlace(resource);
        return true;
    }

    /** The subnet of a route table association has the one again that the rolled back create of the resource found. */
    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        JsonNode prior = CfnRollback.updateSnapshot(resource, CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR);
        if (prior == null) {
            return false;
        }
        undoAssociation(prior);
        return true;
    }

    private void restoreInPlace(StackResource resource, String snapshot) {
        ObjectNode prior;
        try {
            prior = (ObjectNode) MAPPER.readTree(snapshot);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable in-place snapshot on " + resource.getLogicalId(), e);
        }
        String region = JsonNodes.asText(prior.path("region"));
        String entityId = JsonNodes.asText(prior.path("entityId"));
        if (prior.has("tags")) {
            if (!prior.has("touched")) {
                // A snapshot written before the shared helper took over names the touched keys in two fields.
                ArrayNode touched = prior.putArray("touched");
                prior.get("tags").propertyNames().forEach(touched::add);
                prior.path("appliedKeys").forEach(touched::add);
            }
            Ec2Tags.restoreOwned(ec2Service, region, entityId, resource, TAG_KEYS_ATTR, prior);
        }
        if (prior.has("natSecondaries")) {
            JsonNode before = prior.get("natSecondaries");
            List<String> eips = new ArrayList<>();
            List<String> ips = new ArrayList<>();
            before.path("allocationIds").forEach(id -> eips.add(JsonNodes.asText(id)));
            before.path("privateIps").forEach(ip -> ips.add(JsonNodes.asText(ip)));
            ec2Service.updateNatGatewaySecondaryAddresses(region, entityId, eips, ips, null);
        }
        if (prior.has("natZones")) {
            List<NatGatewayZoneAddress> before = new ArrayList<>();
            prior.get("natZones").forEach(zone -> before.add(new NatGatewayZoneAddress(
                    JsonNodes.asText(zone.path("zone")), null,
                    zone.path("allocationIds").valueStream().map(JsonNodes::asText).toList())));
            ec2Service.updateNatGatewayZones(region, entityId, before);
        }
        if (prior.has("eipAssociation")) {
            ObjectNode before = (ObjectNode) prior.get("eipAssociation");
            String priorInstanceId = text(before, "instanceId");
            if (priorInstanceId != null) {
                ec2Service.associateAddress(region, entityId, priorInstanceId, text(before, "privateIpAddress"));
            } else {
                disassociateFromInstance(region, entityId);
            }
        }
        if (prior.has("ipv6Block")) {
            ObjectNode before = (ObjectNode) prior.get("ipv6Block");
            ec2Service.restoreSubnetCidrBlock(region, entityId, text(before, "associationId"),
                    text(before, "cidrBlock"));
        }
        if (prior.has("subnetAttributes")) {
            prior.get("subnetAttributes").properties().forEach(attribute ->
                    ec2Service.modifySubnetAttribute(region, entityId, attribute.getKey(),
                            JsonNodes.asText(attribute.getValue())));
        }
        if (prior.has("mapPublicIpOnLaunch")) {
            ec2Service.modifySubnetAttribute(region, entityId, "mapPublicIpOnLaunch", JsonNodes.asText(prior.get("mapPublicIpOnLaunch")));
        }
        if (prior.has("prefixList")) {
            // Putting the entries back is a modification like any other, so the list moves on to a
            // new version rather than returning to the old one, and Fn::GetAtt Version follows it.
            JsonNode before = prior.get("prefixList");
            List<PrefixListEntry> entries = new ArrayList<>();
            before.path("entries").forEach(entry -> entries.add(
                    new PrefixListEntry(JsonNodes.asText(entry.path("cidr")), JsonNodes.asText(entry.path("description"), null))));
            ManagedPrefixList current = ec2Service.describeManagedPrefixLists(region, List.of(entityId), Map.of())
                    .getFirst();
            ManagedPrefixList restored = modifyPrefixList(region, current, JsonNodes.asText(before.path("name")),
                    JsonNodes.asInt(before.path("maxEntries"), 0), EntryChanges.between(current.currentEntries(), entries));
            resource.getAttributes().put("Version", Long.toString(restored.getVersion()));
        }
        if (prior.has("route")) {
            ObjectNode target = (ObjectNode) prior.get("route");
            String routeTableId = JsonNodes.asText(target.path("routeTableId"));
            String cidr = text(target, "destinationCidrBlock");
            String ipv6 = text(target, "destinationIpv6CidrBlock");
            String prefixList = text(target, "destinationPrefixListId");
            String egressOnly = text(target, "egressOnlyInternetGatewayId");
            if (egressOnly != null) {
                CfnDeletes.safeDelete("route", routeTableId, () -> ec2Service.deleteRoute(region, routeTableId, cidr,
                        ipv6, prefixList), "InvalidRoute.NotFound");
                ec2Service.createRoute(region, routeTableId, cidr, ipv6, prefixList, null, null, egressOnly, null,
                        null, null, null);
            } else {
                Map<String, String> otherTargets = new LinkedHashMap<>();
                putIfSet(otherTargets, "CarrierGatewayId", text(target, "carrierGatewayId"));
                putIfSet(otherTargets, "CoreNetworkArn", text(target, "coreNetworkArn"));
                putIfSet(otherTargets, "LocalGatewayId", text(target, "localGatewayId"));
                putIfSet(otherTargets, "OdbNetworkArn", text(target, "odbNetworkArn"));
                if (otherTargets.isEmpty()) {
                    ec2Service.replaceRoute(region, routeTableId, cidr, ipv6, prefixList,
                            text(target, "gatewayId"), text(target, "natGatewayId"),
                            text(target, "vpcPeeringConnectionId"), text(target, "instanceId"),
                            text(target, "networkInterfaceId"), text(target, "transitGatewayId"), false);
                } else {
                    ec2Service.replaceRoute(region, routeTableId, cidr, ipv6, prefixList,
                            text(target, "gatewayId"), text(target, "natGatewayId"),
                            text(target, "vpcPeeringConnectionId"), text(target, "instanceId"),
                            text(target, "networkInterfaceId"), text(target, "transitGatewayId"), otherTargets, false,
                            false);
                }
            }
        }
    }

    private static String text(ObjectNode node, String field) {
        return node.hasNonNull(field) ? JsonNodes.asText(node.get(field)) : null;
    }

    private static void putIfSet(Map<String, String> targets, String member, String id) {
        if (id != null) {
            targets.put(member, id);
        }
    }

    /** The snapshot for this update, created on first use so the fields of several changes accumulate. */
    private static ObjectNode inPlacePrior(StackResource r, String entityId, ProvisionContext ctx) {
        String existing = ctx.recorded(r, IN_PLACE_PRIOR_ATTR);
        try {
            ObjectNode node = existing == null ? MAPPER.createObjectNode() : (ObjectNode) MAPPER.readTree(existing);
            node.put("region", ctx.region());
            node.put("entityId", entityId);
            return node;
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable in-place snapshot on " + r.getLogicalId(), e);
        }
    }

    private static void writeInPlacePrior(StackResource r, ObjectNode node) {
        r.getAttributes().put(IN_PLACE_PRIOR_ATTR, node.toString());
    }

    /** A route table association stays while another resource of the stack names it. */
    @Override
    public boolean isDeclaredElsewhere(StackResource resource, String region,
                                       Supplier<Collection<StackResource>> stackResources) {
        return SUBNET_ROUTE_TABLE_ASSOCIATION.equals(resource.getResourceType()) && stackResources.get().stream()
                .anyMatch(other -> resource.getPhysicalId().equals(other.getPhysicalId())
                        && !resource.getLogicalId().equals(other.getLogicalId())
                        && !"DELETE_COMPLETE".equals(other.getStatus()));
    }

    /** An EIP's Ref is its public IP, so its release needs the AllocationId recorded at create time. */
    @Override
    public void delete(StackResource resource, String region) {
        if (EIP.equals(resource.getResourceType()) && resource.getAttributes() != null
                && resource.getAttributes().get("AllocationId") != null) {
            String allocationId = resource.getAttributes().get("AllocationId");
            boolean associated = resource.getAttributes().containsKey(EIP_ASSOCIATED_ATTR);
            CfnDeletes.safeDelete("elastic IP", allocationId,
                    () -> releaseAddress(region, allocationId, associated), "InvalidAllocationID.NotFound");
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case SUBNET -> CfnDeletes.safeDelete("subnet", physicalId,
                    () -> ec2Service.deleteSubnet(region, physicalId), "InvalidSubnetID.NotFound");
            case INTERNET_GATEWAY -> CfnDeletes.safeDelete("internet gateway", physicalId,
                    () -> ec2Service.deleteInternetGateway(region, physicalId), "InvalidInternetGatewayID.NotFound");
            case EGRESS_ONLY_INTERNET_GATEWAY -> CfnDeletes.safeDelete("egress-only internet gateway", physicalId,
                    () -> ec2Service.deleteEgressOnlyInternetGateway(region, physicalId), "InvalidGatewayID.NotFound");
            case ROUTE_TABLE -> CfnDeletes.safeDelete("route table", physicalId,
                    () -> ec2Service.deleteRouteTable(region, physicalId), "InvalidRouteTableID.NotFound");
            case ROUTE -> deleteRoute(physicalId, region);
            case NAT_GATEWAY -> CfnDeletes.safeDelete("NAT gateway", physicalId,
                    () -> ec2Service.deleteNatGateway(region, physicalId), "NatGatewayNotFound");
            case EIP -> releaseByPublicIp(physicalId, region);
            case PREFIX_LIST -> CfnDeletes.safeDelete("prefix list", physicalId,
                    () -> ec2Service.deleteManagedPrefixList(region, physicalId), "InvalidPrefixListID.NotFound");
            case SUBNET_ROUTE_TABLE_ASSOCIATION -> CfnDeletes.safeDelete("route table association", physicalId,
                    () -> ec2Service.disassociateRouteTable(region, physicalId), "InvalidAssociationID.NotFound");
            default -> { }
        }
    }

    /**
     * The route's id names its table and destination; a route created by the switch before this
     * provisioner existed carries a generated id with no separator and cannot be located, so it is
     * left alone rather than guessed at. A table that is already gone took its routes with it.
     */
    private void deleteRoute(String physicalId, String region) {
        int separator = physicalId.indexOf(ROUTE_ID_SEPARATOR);
        if (separator <= 0 || separator == physicalId.length() - 1) {
            return;
        }
        String routeTableId = physicalId.substring(0, separator);
        String destination = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("route", physicalId, () -> ec2Service.deleteRoute(region, routeTableId,
                        isIpv4Cidr(destination) ? destination : null,
                        isIpv6Cidr(destination) ? destination : null,
                        isPrefixList(destination) ? destination : null),
                "InvalidRoute.NotFound", "InvalidRouteTableID.NotFound");
    }

    /** Without the recorded AllocationId (a rollback of a failed create, for instance), the address is looked up by IP. */
    private void releaseByPublicIp(String publicIp, String region) {
        ec2Service.describeAddresses(region, List.of(), Map.of("public-ip", List.of(publicIp))).stream()
                .findFirst()
                .ifPresent(address -> CfnDeletes.safeDelete("elastic IP", address.getAllocationId(),
                        () -> {
                            dropInstanceAssociation(region, address);
                            ec2Service.releaseAddress(region, address.getAllocationId());
                        }, "InvalidAllocationID.NotFound"));
    }

    /** Releases an address, first dropping the association with an instance that the stack made. */
    private void releaseAddress(String region, String allocationId, boolean associated) {
        if (associated) {
            disassociateFromInstance(region, allocationId);
        }
        ec2Service.releaseAddress(region, allocationId);
    }

    /** Clears an association with an instance and leaves one with anything else (a NAT gateway) alone. */
    private void disassociateFromInstance(String region, String allocationId) {
        dropInstanceAssociation(region, allocationId == null ? null : findAddress(allocationId, null, region));
    }

    private void dropInstanceAssociation(String region, Address address) {
        if (onInstance(address)) {
            ec2Service.disassociateAddress(region, address.getAssociationId());
        }
    }

    private static boolean onInstance(Address address) {
        return address != null && address.getInstanceId() != null && address.getAssociationId() != null;
    }

    /**
     * An address on an instance is taken off it before it is released. EC2 names a disassociation by the association,
     * whose ID the template does not hold, so it is asked for here. So is the association that {@link #undoTakeover}
     * gives back: a delete that is no undo has no record of it.
     */
    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        Map<String, String> attributes = resource.getAttributes() == null ? Map.of() : resource.getAttributes();
        if (SUBNET_ROUTE_TABLE_ASSOCIATION.equals(resource.getResourceType())
                && attributes.containsKey(CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR)) {
            JsonNode prior = CfnRollback.updateSnapshot(resource, CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR);
            return prior.has("made") ? Map.of("ec2:AssociateRouteTable", prior.path("found")) : Map.of();
        }
        String allocationId = attributes.get("AllocationId");
        String named = allocationId != null ? allocationId : resource.getPhysicalId();
        if (!EIP.equals(resource.getResourceType()) || named == null
                || (allocationId != null && !attributes.containsKey(EIP_ASSOCIATED_ATTR))) {
            return Map.of();
        }
        // By filter, so an address that is gone is no error: its delete has nothing to do.
        return ec2Service.describeAddresses(region, List.of(),
                        Map.of(allocationId != null ? "allocation-id" : "public-ip", List.of(named))).stream()
                .filter(Ec2NetworkCfnProvisioner::onInstance).findFirst()
                .<Map<String, JsonNode>>map(address -> Map.of("ec2:DisassociateAddress",
                        MAPPER.createObjectNode().put("AssociationId", address.getAssociationId())))
                .orElse(Map.of());
    }

    /**
     * Reconciles the template's {@code Tags} onto an entity: the keys the stack wrote and the
     * template no longer declares are removed, the declared ones written. A tag added outside the
     * stack stays, as AWS keeps it. A template without a Tags property clears the stack's keys when
     * the previous template declared Tags, and leaves whatever the entity carries when no template
     * ever did.
     */
    private void applyTags(StackResource r, boolean reused, String resourceId, JsonNode props, ProvisionContext ctx) {
        if (reused && ctx.leavesTags(r)) {
            return;
        }
        boolean declared = props != null && props.has("Tags");
        if (!declared && !ctx.changes(r.getResourceType(), props).dropped().contains("Tags")) {
            return;
        }
        Map<String, String> desired = ctx.resolveTags(props, "Tags");
        Set<String> owned = reused && ctx.isUpdate() ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        // An entity this provision created carries no user tag yet, so only a reused one is read.
        Map<String, String> current = reused ? Ec2Tags.current(ec2Service, ctx.region(), resourceId) : Map.of();
        if (reused && ctx.isUpdate() && Ec2Tags.changesOwned(owned, desired, current)) {
            ObjectNode prior = inPlacePrior(r, resourceId, ctx);
            Ec2Tags.snapshotOwned(prior, owned, desired, current, r.getAttributes().get(TAG_KEYS_ATTR));
            writeInPlacePrior(r, prior);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desired);
        Ec2Tags.reconcileOwned(ec2Service, ctx.region(), resourceId, MovedTags.dropped(owned, desired),
                reused ? ctx.givenTags(r, desired) : desired, current);
    }

    private static List<Tag> tagList(JsonNode props, ProvisionContext ctx) {
        return toTagList(ctx.resolveTags(props, "Tags"));
    }

    private static List<Tag> toTagList(Map<String, String> tags) {
        List<Tag> out = new ArrayList<>();
        tags.forEach((key, value) -> out.add(new Tag(key, value)));
        return out;
    }

    private Subnet findSubnet(String subnetId, String region) {
        return CfnLookups.findOrNull("subnet", subnetId,
                () -> ec2Service.describeSubnets(region, List.of(subnetId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidSubnetID.NotFound");
    }

    private InternetGateway findInternetGateway(String igwId, String region) {
        return CfnLookups.findOrNull("internet gateway", igwId,
                () -> ec2Service.describeInternetGateways(region, List.of(igwId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidInternetGatewayID.NotFound");
    }

    /** EC2 answers an unknown egress-only gateway id with an empty set, not an error. */
    private EgressOnlyInternetGateway findEgressOnlyInternetGateway(String eigwId, String region) {
        return ec2Service.describeEgressOnlyInternetGateways(region, List.of(eigwId), Map.of()).stream()
                .findFirst().orElse(null);
    }

    private RouteTable findRouteTable(String routeTableId, String region) {
        return CfnLookups.findOrNull("route table", routeTableId,
                () -> ec2Service.describeRouteTables(region, List.of(routeTableId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidRouteTableID.NotFound");
    }

    private RouteTableAssociation findAssociation(String associationId, String region) {
        return ec2Service.describeRouteTables(region, List.of(),
                        Map.of("association.route-table-association-id", List.of(associationId))).stream()
                .flatMap(rt -> rt.getAssociations().stream())
                .filter(a -> associationId.equals(a.getRouteTableAssociationId()))
                .findFirst().orElse(null);
    }

    private NatGateway findNatGateway(String natGatewayId, String region) {
        return CfnLookups.findOrNull("NAT gateway", natGatewayId,
                () -> ec2Service.describeNatGateways(region, List.of(natGatewayId), Map.of()).stream()
                        .filter(nat -> !"deleted".equals(nat.getState()))
                        .findFirst().orElse(null),
                "NatGatewayNotFound");
    }

    /** Whether the gateway's primary address is {@code privateIpAddress}, both in canonical form. */
    private static boolean holdsPrivateIp(NatGateway nat, String privateIpAddress) {
        return nat.getNatGatewayAddresses().stream()
                .filter(NatGatewayAddress::isPrimary)
                .map(NatGatewayAddress::getPrivateIp)
                .filter(Objects::nonNull)
                .anyMatch(ip -> CidrCanonicalizer.sameBlock(ip + "/32", privateIpAddress + "/32"));
    }

    /**
     * Whether the gateway's secondary addresses are the ones the template asks for: the same
     * Elastic IPs in order, each listed private address at its position, and as many in all.
     */
    private static boolean holdsSecondaries(NatGateway nat, List<String> allocationIds, List<String> privateIps,
                                            int count) {
        List<NatGatewayAddress> secondaries = nat.getNatGatewayAddresses().stream()
                .filter(a -> !a.isPrimary())
                .toList();
        if (secondaries.size() != Math.max(allocationIds.size(), privateIps.size()) + count
                || !secondaries.stream().map(NatGatewayAddress::getAllocationId).filter(Objects::nonNull).toList()
                        .equals(allocationIds)) {
            return false;
        }
        for (int i = 0; i < privateIps.size(); i++) {
            String held = secondaries.get(i).getPrivateIp();
            if (held == null || !CidrCanonicalizer.sameBlock(held + "/32", privateIps.get(i) + "/32")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Requires the requests that take secondary addresses from the gateway and give it others, and has the rollback ask
     * for those that undo them. An address the gateway holds already is in none of them, as
     * {@link Ec2Service#updateNatGatewaySecondaryAddresses} keeps it.
     */
    private static void requireSecondaries(StackResource r, NatGateway nat, List<String> allocationIds,
                                           List<String> privateIps, int count, ProvisionContext ctx) {
        List<NatGatewayAddress> taken = new ArrayList<>(nat.getNatGatewayAddresses().stream()
                .filter(a -> !a.isPrimary()).toList());
        List<String> givenEips = new ArrayList<>();
        int given = 0;
        for (int i = 0; i < Math.max(allocationIds.size(), privateIps.size()); i++) {
            String eip = i < allocationIds.size() ? allocationIds.get(i) : null;
            String ip = i < privateIps.size() ? privateIps.get(i) : null;
            Optional<NatGatewayAddress> kept = taken.stream()
                    .filter(a -> Objects.equals(eip, a.getAllocationId()) && (ip == null || a.getPrivateIp() != null
                            && CidrCanonicalizer.sameBlock(ip + "/32", a.getPrivateIp() + "/32")))
                    .findFirst();
            if (kept.isPresent()) {
                taken.remove(kept.get());
            } else {
                given++;
                if (eip != null) {
                    givenEips.add(eip);
                }
            }
        }
        int counted = Math.min(count, taken.size());
        boolean privateGateway = "private".equalsIgnoreCase(nat.getConnectivityType());
        String give = privateGateway ? "ec2:AssignPrivateNatGatewayAddress" : GIVE_NAT_ADDRESS;
        String take = privateGateway ? "ec2:UnassignPrivateNatGatewayAddress" : TAKE_NAT_ADDRESS;
        if (taken.size() > counted) {
            ctx.requireUpdateCall(r, take, natAddresses(nat, List.of()));
            ctx.undoneBy(r, give, natAddresses(nat, taken.stream().map(NatGatewayAddress::getAllocationId)
                    .filter(Objects::nonNull).toList()));
        }
        if (given + count > counted) {
            ctx.requireUpdateCall(r, give, natAddresses(nat, givenEips));
            ctx.undoneBy(r, take, natAddresses(nat, List.of()));
        }
    }

    /** A request on the gateway's addresses, with the Elastic IPs that it names. */
    private static ObjectNode natAddresses(NatGateway nat, List<String> allocationIds) {
        ObjectNode request = MAPPER.createObjectNode().put("NatGatewayId", nat.getNatGatewayId());
        if (!allocationIds.isEmpty()) {
            allocationIds.forEach(request.putArray("AllocationIds")::add);
        }
        return request;
    }

    /**
     * The gateway's secondary addresses as the request that sets them back: the Elastic IPs in
     * order (they come first, see {@link Ec2Service#createNatGateway}) and every private address.
     */
    private static ObjectNode natSecondaries(NatGateway nat) {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode eips = node.putArray("allocationIds");
        ArrayNode ips = node.putArray("privateIps");
        nat.getNatGatewayAddresses().stream().filter(a -> !a.isPrimary()).forEach(a -> {
            if (a.getAllocationId() != null) {
                eips.add(a.getAllocationId());
            }
            ips.add(a.getPrivateIp());
        });
        return node;
    }

    /** The template's {@code AvailabilityZoneAddresses}, each zone by its name. */
    private static List<NatGatewayZoneAddress> natGatewayZones(JsonNode props, ProvisionContext ctx) {
        List<NatGatewayZoneAddress> zones = new ArrayList<>();
        if (props != null && props.hasNonNull("AvailabilityZoneAddresses")) {
            for (JsonNode zone : ctx.engine().resolveNode(props.get("AvailabilityZoneAddresses"))) {
                zones.add(new NatGatewayZoneAddress(ctx.resolveOptional(zone, "AvailabilityZone"),
                        ctx.resolveOptional(zone, "AvailabilityZoneId"), ctx.resolveStringList(zone, "AllocationIds")));
            }
        }
        return zones;
    }

    /** The Elastic IPs that the account gave a regional gateway, by zone; none for one that follows its VPC. */
    private static Map<String, List<String>> givenEipsByZone(NatGateway nat) {
        Map<String, List<String>> eips = new LinkedHashMap<>();
        if (!nat.followsItsVpc()) {
            nat.getNatGatewayAddresses().forEach(address -> eips.computeIfAbsent(address.getAvailabilityZone(),
                    ignored -> new ArrayList<>()).add(address.getAllocationId()));
        }
        return eips;
    }

    /** The Elastic IPs of {@code eips} that {@code others} does not have in the same zone. */
    private static List<String> eipsBeside(Map<String, List<String>> eips, Map<String, List<String>> others) {
        return eips.entrySet().stream().flatMap(zone -> zone.getValue().stream()
                .filter(eip -> !others.getOrDefault(zone.getKey(), List.of()).contains(eip))).toList();
    }

    private ManagedPrefixList findPrefixList(String prefixListId, String region) {
        return CfnLookups.findOrNull("prefix list", prefixListId,
                () -> ec2Service.describeManagedPrefixLists(region, List.of(prefixListId), Map.of()).stream()
                        .findFirst().orElse(null),
                "InvalidPrefixListID.NotFound");
    }

    private Address findAddress(String allocationId, String publicIp, String region) {
        List<Address> matches = allocationId != null
                ? ec2Service.describeAddresses(region, List.of(allocationId), Map.of())
                : ec2Service.describeAddresses(region, List.of(), Map.of("public-ip", List.of(publicIp)));
        return matches.stream().findFirst().orElse(null);
    }

    private Route findRoute(String routeTableId, String destination, String region) {
        RouteTable table = findRouteTable(routeTableId, region);
        return table == null ? null : table.getRoutes().stream()
                .filter(route -> destination.equals(routeDestination(route)))
                .findFirst().orElse(null);
    }

    private static String routeDestination(Route route) {
        if (route.getDestinationCidrBlock() != null) {
            return route.getDestinationCidrBlock();
        }
        if (route.getDestinationIpv6CidrBlock() != null) {
            return route.getDestinationIpv6CidrBlock();
        }
        return route.getDestinationPrefixListId();
    }

    /** The schema's required properties fail the resource with the repo's ValidationError wording, not a null into the service. */
    private static void require(String type, String property, String value) {
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", type + " requires " + property, 400);
        }
    }

    private static boolean isPrefixList(String destination) {
        return destination.startsWith("pl-");
    }

    private static boolean isIpv6Cidr(String destination) {
        return destination.contains(":");
    }

    private static boolean isIpv4Cidr(String destination) {
        return !isPrefixList(destination) && !isIpv6Cidr(destination);
    }

    private void provisionSubnet(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String cidr = ctx.resolveOptional(props, "CidrBlock");
        String az = ctx.resolveOptional(props, "AvailabilityZone");
        String azId = ctx.resolveOptional(props, "AvailabilityZoneId");
        String mapPublicIpOnLaunch = ctx.resolveOptional(props, "MapPublicIpOnLaunch");
        String ipv6Cidr = ctx.resolveOptionalWritten(props, "Ipv6CidrBlock");
        String assignIpv6 = ctx.resolveOptionalWritten(props, "AssignIpv6AddressOnCreation");
        Boolean enableDns64 = ctx.resolveOptionalBoolean(props, "EnableDns64");
        JsonNode dnsNames = props != null && props.hasNonNull("PrivateDnsNameOptionsOnLaunch")
                ? ctx.engine().resolveNode(props.get("PrivateDnsNameOptionsOnLaunch")) : null;
        // Read before the subnet is created, so a value that is not a boolean is refused with nothing created.
        boolean dnsOptions = dnsNames != null && dnsNames.isObject();
        String hostnameType = dnsOptions ? ctx.resolveOptionalWritten(dnsNames, "HostnameType") : null;
        Boolean aRecord = dnsOptions ? ctx.resolveOptionalBoolean(dnsNames, "EnableResourceNameDnsARecord") : null;
        Boolean aaaaRecord = dnsOptions ? ctx.resolveOptionalBoolean(dnsNames, "EnableResourceNameDnsAAAARecord") : null;
        Integer lniIndex = ctx.resolveOptionalInt(props, "EnableLniAtDeviceIndex");
        boolean ipv6Native = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "Ipv6Native"));
        String outpostArn = nonBlank(ctx.resolveOptionalWritten(props, "OutpostArn"));
        WantedBlock ipv4 = new WantedBlock(cidr, ctx.resolveOptionalWritten(props, "Ipv4IpamPoolId"),
                ctx.resolveOptionalInt(props, "Ipv4NetmaskLength"));
        WantedBlock ipv6 = new WantedBlock(ipv6Cidr, ctx.resolveOptionalWritten(props, "Ipv6IpamPoolId"),
                ctx.resolveOptionalInt(props, "Ipv6NetmaskLength"));
        require(SUBNET, "VpcId", vpcId);
        // VpcId, CidrBlock, pools, zone selectors, Ipv6Native and OutpostArn are createOnly: unchanged, the subnet is
        // kept and only its in-place settings are applied; changed, a new subnet replaces it.
        Subnet existing = ctx.isUpdate() ? findSubnet(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && Objects.equals(vpcId, existing.getVpcId())
                && !anotherPool(ipv4, props, ctx)
                // Both sides canonical: a subnet saved before canonicalization may still hold host bits.
                && (ipv4.ofPool() || CidrCanonicalizer.sameBlock(cidr, existing.getCidrBlock()))
                && (az == null || az.equals(existing.getAvailabilityZone()))
                && matchesSubnetZoneId(azId, existing.getAvailabilityZoneId())
                && ipv6Native == existing.isIpv6Native()
                && Objects.equals(outpostArn, existing.getOutpostArn());
        // What the update leaves is not written again: it may have been changed outside the stack since.
        Predicate<String> leaves = property -> reuse && ctx.leaves(SUBNET, props, property);
        VpcIpv6CidrBlockAssociation heldIpv6 = reuse ? ipv6Block(existing) : null;
        boolean ipv6Changes = reuse && !leaves.test("Ipv6CidrBlock") && (ipv6Cidr == null
                ? heldIpv6 != null && ctx.droppedProperties(props).contains("Ipv6CidrBlock")
                : heldIpv6 == null || !CidrCanonicalizer.sameBlock(ipv6Cidr, heldIpv6.getIpv6CidrBlock()));
        if (!reuse) {
            ctx.requireCreate(r, props, existing != null);
        } else if (ipv6Changes) {
            requireIpv6Change(r, existing.getSubnetId(), heldIpv6, ipv6, ctx);
        }
        Subnet subnet = reuse ? existing
                : ipv4.ofPool() || ipv6.ofPool()
                ? ipams.createSubnet(ctx.region(), vpcId, ipv4, ipv6, az, azId, ipv6Native, outpostArn,
                        Ec2Tags.validatedTags(ctx.resolveTags(props, "Tags")))
                : ipv6Native || outpostArn != null
                ? ec2Service.createSubnet(ctx.region(), vpcId, cidr, az, azId, ipv6Cidr, ipv6Native, outpostArn, false)
                : ipv6Cidr == null ? ec2Service.createSubnet(ctx.region(), vpcId, cidr, az, azId)
                : ec2Service.createSubnet(ctx.region(), vpcId, cidr, az, azId, ipv6Cidr);
        r.setPhysicalId(subnet.getSubnetId());
        r.getAttributes().put("SubnetId", subnet.getSubnetId());
        r.getAttributes().put("VpcId", subnet.getVpcId());
        r.getAttributes().put("AvailabilityZone", subnet.getAvailabilityZone());
        r.getAttributes().put("AvailabilityZoneId", subnet.getAvailabilityZoneId());
        CfnRollback.guarded(r, ctx, !reuse, () -> ec2Service.deleteSubnet(ctx.region(), subnet.getSubnetId()),
                () -> undoInPlace(r), () -> {
            String ipv6Blocks = ipv6Blocks(subnet);
            if (ipv6Changes) {
                ObjectNode prior = inPlacePrior(r, subnet.getSubnetId(), ctx);
                ObjectNode block = MAPPER.createObjectNode();
                if (heldIpv6 != null) {
                    block.put("associationId", heldIpv6.getAssociationId())
                            .put("cidrBlock", heldIpv6.getIpv6CidrBlock());
                }
                prior.set("ipv6Block", block);
                VpcIpv6CidrBlockAssociation given = ipv6.ofPool()
                        ? ipams.replaceSubnetCidrBlock(ctx.region(), subnet.getSubnetId(), ipv6)
                        : ec2Service.replaceSubnetCidrBlock(ctx.region(), subnet.getSubnetId(), ipv6Cidr);
                ipv6Blocks = given == null ? "" : given.getIpv6CidrBlock();
                // Recorded once it is done: a refused change leaves nothing to undo.
                writeInPlacePrior(r, prior);
                if (given != null) {
                    ctx.undoneBy(r, TAKE_IPV6_BLOCK, association(given));
                }
            }
            r.getAttributes().put("Ipv6CidrBlocks", ipv6Blocks);
            applyTags(r, reuse, subnet.getSubnetId(), props, ctx);
            // A flag the previous template declared and this one drops goes back to false, the launch default.
            String desiredMapPublicIp = mapPublicIpOnLaunch == null && reuse && ctx.changes(SUBNET, props).dropped().contains("MapPublicIpOnLaunch")
                    ? "false" : mapPublicIpOnLaunch;
            if (desiredMapPublicIp != null && !leaves.test("MapPublicIpOnLaunch")) {
                if (reuse && ctx.isUpdate() && existing.isMapPublicIpOnLaunch() != Boolean.parseBoolean(desiredMapPublicIp)) {
                    ObjectNode prior = inPlacePrior(r, subnet.getSubnetId(), ctx);
                    prior.put("mapPublicIpOnLaunch", String.valueOf(existing.isMapPublicIpOnLaunch()));
                    writeInPlacePrior(r, prior);
                }
                ec2Service.modifySubnetAttribute(ctx.region(), subnet.getSubnetId(), "mapPublicIpOnLaunch", desiredMapPublicIp);
            }
            String desiredAssignIpv6 = assignIpv6 == null && reuse && ctx.droppedProperties(props)
                    .contains("AssignIpv6AddressOnCreation") ? "false" : assignIpv6;
            setSubnetAttribute(r, subnet, reuse, ctx, "assignIpv6AddressOnCreation",
                    leaves.test("AssignIpv6AddressOnCreation") ? null : desiredAssignIpv6,
                    String.valueOf(subnet.isAssignIpv6AddressOnCreation()));
            // Dropping these leaves the subnet as it is: no AWS page gives a value a drop returns to.
            setSubnetAttribute(r, subnet, reuse, ctx, "enableDns64",
                    enableDns64 == null || leaves.test("EnableDns64") ? null : enableDns64.toString(),
                    String.valueOf(subnet.isEnableDns64()));
            setSubnetAttribute(r, subnet, reuse, ctx, "enableLniAtDeviceIndex",
                    lniIndex == null || leaves.test("EnableLniAtDeviceIndex") ? null : lniIndex.toString(),
                    Objects.toString(subnet.getEnableLniAtDeviceIndex(), ""));
            if (!leaves.test("PrivateDnsNameOptionsOnLaunch")) {
                setSubnetAttribute(r, subnet, reuse, ctx, "privateDnsHostnameTypeOnLaunch", hostnameType,
                        subnet.getPrivateDnsHostnameTypeOnLaunch());
                setSubnetAttribute(r, subnet, reuse, ctx, "enableResourceNameDnsARecordOnLaunch",
                        aRecord == null ? null : aRecord.toString(),
                        String.valueOf(subnet.isEnableResourceNameDnsARecordOnLaunch()));
                setSubnetAttribute(r, subnet, reuse, ctx, "enableResourceNameDnsAAAARecordOnLaunch",
                        aaaaRecord == null ? null : aaaaRecord.toString(),
                        String.valueOf(subnet.isEnableResourceNameDnsAAAARecordOnLaunch()));
            }
        }, () -> !r.getAttributes().containsKey(IN_PLACE_PRIOR_ATTR));
    }

    /** What a pool gives depends on what it has free, so only the properties say whether another block is asked for. */
    private static boolean anotherPool(WantedBlock ipv4, JsonNode props, ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes(SUBNET, props);
        return Stream.of("Ipv4IpamPoolId", "Ipv4NetmaskLength", "Ipv6IpamPoolId", "Ipv6NetmaskLength", "CidrBlock")
                .filter(property -> ipv4.ofPool() || !property.equals("CidrBlock"))
                .map(changes::kindOf)
                .anyMatch(kind -> kind != null && kind != PropertyChanges.Kind.UNCHANGED);
    }

    private static VpcIpv6CidrBlockAssociation ipv6Block(Subnet subnet) {
        return subnet.getIpv6CidrBlockAssociationSet().stream().findFirst().orElse(null);
    }

    static String ipv6Blocks(Subnet subnet) {
        return subnet.getIpv6CidrBlockAssociationSet().stream().map(VpcIpv6CidrBlockAssociation::getIpv6CidrBlock)
                .collect(Collectors.joining(","));
    }

    /**
     * Requires the requests that take the block {@code held} from the subnet and give it {@code wanted}. The generated
     * needs hold no subnet for DisassociateSubnetCidrBlock, which names it by an association whose ID no template has.
     */
    private static void requireIpv6Change(StackResource r, String subnetId, VpcIpv6CidrBlockAssociation held,
                                          WantedBlock wanted, ProvisionContext ctx) {
        if (held != null) {
            ctx.requireUpdateCall(r, TAKE_IPV6_BLOCK, association(held));
            ctx.undoneBy(r, GIVE_IPV6_BLOCK, subnetAndBlock(subnetId, held.getIpv6CidrBlock()));
        }
        if (wanted.ofPool()) {
            ObjectNode request = wanted.cidr() == null ? MAPPER.createObjectNode().put("SubnetId", subnetId)
                    : subnetAndBlock(subnetId, wanted.cidr());
            ctx.requireUpdateCall(r, GIVE_IPV6_BLOCK, request.put("Ipv6IpamPoolId", wanted.ipamPoolId()));
        } else if (wanted.cidr() != null) {
            ctx.requireUpdateCall(r, GIVE_IPV6_BLOCK, subnetAndBlock(subnetId, wanted.cidr()));
        }
    }

    private static ObjectNode association(VpcIpv6CidrBlockAssociation block) {
        return MAPPER.createObjectNode().put("AssociationId", block.getAssociationId());
    }

    private static ObjectNode subnetAndBlock(String subnetId, String ipv6CidrBlock) {
        return MAPPER.createObjectNode().put("SubnetId", subnetId).put("Ipv6CidrBlock", ipv6CidrBlock);
    }

    /**
     * Applies one ModifySubnetAttribute setting. A reused subnet that has the value already is left alone; when its
     * value changes, the one it has now is recorded first, so a rollback puts it back. A new subnet is given another
     * value than it has by a request of its own, as CreateSubnet has no member for any of them.
     */
    private void setSubnetAttribute(StackResource r, Subnet subnet, boolean reuse, ProvisionContext ctx,
                                    String attribute, String desired, String current) {
        if (desired == null || reuse && desired.equals(current)) {
            return;
        }
        if (reuse && ctx.isUpdate()) {
            ObjectNode prior = inPlacePrior(r, subnet.getSubnetId(), ctx);
            ObjectNode attributes = prior.has("subnetAttributes")
                    ? (ObjectNode) prior.get("subnetAttributes") : prior.putObject("subnetAttributes");
            if (!attributes.has(attribute)) {
                attributes.put(attribute, current);
            }
            writeInPlacePrior(r, prior);
        }
        if (!reuse && !desired.equalsIgnoreCase(current)) {
            requireSubnetAttribute(r, subnet, attribute, desired, ctx);
        }
        ec2Service.modifySubnetAttribute(ctx.region(), subnet.getSubnetId(), attribute, desired);
    }

    private static void requireSubnetAttribute(StackResource r, Subnet subnet, String attribute, String desired,
                                               ProvisionContext ctx) {
        String member = Character.toUpperCase(attribute.charAt(0)) + attribute.substring(1);
        ObjectNode request = MAPPER.createObjectNode().put("SubnetId", subnet.getSubnetId());
        switch (attribute) {
            case "privateDnsHostnameTypeOnLaunch" -> request.put(member, desired);
            case "enableLniAtDeviceIndex" -> request.put(member, Integer.parseInt(desired));
            default -> request.putObject(member).put("Value", Boolean.parseBoolean(desired));
        }
        ctx.requireCall(r, "ec2:ModifySubnetAttribute", request);
    }

    /** A blank zone id is no preference, as CreateSubnet reads it; any other must be the subnet's own. */
    private static boolean matchesSubnetZoneId(String requested, String current) {
        return requested == null || requested.isBlank() || requested.equals(current);
    }

    /**
     * The in-place undo handed to {@link CfnRollback#guarded}: puts a reused entity back from its
     * snapshot and spends it, leaving it in place when the restore fails so the next rollback can
     * retry.
     */
    private void undoInPlace(StackResource r) {
        String snapshot = r.getAttributes().get(IN_PLACE_PRIOR_ATTR);
        if (snapshot != null) {
            restoreInPlace(r, snapshot);
            r.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        }
    }

    private void provisionInternetGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        InternetGateway existing = ctx.isUpdate() ? findInternetGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        if (existing == null) {
            ctx.requireCreate(r, props);
        }
        InternetGateway igw = existing != null ? existing : ec2Service.createInternetGateway(ctx.region());
        r.setPhysicalId(igw.getInternetGatewayId());
        r.getAttributes().put("InternetGatewayId", igw.getInternetGatewayId());
        CfnRollback.guarded(r, ctx, existing == null,
                () -> ec2Service.deleteInternetGateway(ctx.region(), igw.getInternetGatewayId()), () -> undoInPlace(r),
                () -> applyTags(r, existing != null, igw.getInternetGatewayId(), props, ctx));
    }

    private void provisionEgressOnlyInternetGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        require(EGRESS_ONLY_INTERNET_GATEWAY, "VpcId", vpcId);
        // VpcId is createOnly, and the gateway is created attached: one in the same VPC is kept, one in another
        // VPC is replaced.
        EgressOnlyInternetGateway existing = ctx.isUpdate()
                ? findEgressOnlyInternetGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && existing.getAttachments().stream()
                .anyMatch(attachment -> vpcId.equals(attachment.getVpcId()));
        if (!reuse) {
            ctx.requireCreate(r, props, existing != null);
        }
        EgressOnlyInternetGateway eigw = reuse ? existing
                : ec2Service.createEgressOnlyInternetGateway(ctx.region(), vpcId, null, List.of());
        String eigwId = eigw.getEgressOnlyInternetGatewayId();
        r.setPhysicalId(eigwId);
        r.getAttributes().put("Id", eigwId);
        CfnRollback.guarded(r, ctx, !reuse, () -> ec2Service.deleteEgressOnlyInternetGateway(ctx.region(), eigwId),
                () -> undoInPlace(r),
                () -> applyTags(r, reuse, eigwId, props, ctx));
    }

    private void provisionRouteTable(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        require(ROUTE_TABLE, "VpcId", vpcId);
        // VpcId is createOnly: a table in the same VPC is kept, one in another VPC is replaced.
        RouteTable existing = ctx.isUpdate() ? findRouteTable(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && Objects.equals(vpcId, existing.getVpcId());
        if (!reuse) {
            ctx.requireCreate(r, props, existing != null);
        }
        RouteTable rt = reuse ? existing : ec2Service.createRouteTable(ctx.region(), vpcId);
        r.setPhysicalId(rt.getRouteTableId());
        r.getAttributes().put("RouteTableId", rt.getRouteTableId());
        CfnRollback.guarded(r, ctx, !reuse, () -> ec2Service.deleteRouteTable(ctx.region(), rt.getRouteTableId()),
                () -> undoInPlace(r),
                () -> applyTags(r, reuse, rt.getRouteTableId(), props, ctx));
    }

    private void provisionSubnetRouteTableAssociation(StackResource r, JsonNode props, ProvisionContext ctx) {
        String routeTableId = ctx.resolveOptional(props, "RouteTableId");
        String subnetId = ctx.resolveOptional(props, "SubnetId");
        require(SUBNET_ROUTE_TABLE_ASSOCIATION, "RouteTableId", routeTableId);
        require(SUBNET_ROUTE_TABLE_ASSOCIATION, "SubnetId", subnetId);
        // Both properties are createOnly: the same pair keeps the association, anything else is a
        // new association and the prior one is removed once the update commits.
        RouteTableAssociation existing = ctx.isUpdate() ? findAssociation(ctx.priorPhysicalId(), ctx.region()) : null;
        if (existing != null && Objects.equals(routeTableId, existing.getRouteTableId())
                && Objects.equals(subnetId, existing.getSubnetId())) {
            name(r, existing);
            return;
        }
        ctx.requireCreate(r, props, existing != null);
        // A subnet has one table of its own. The resource shares the association that gives it this one already, and
        // takes the subnet over from one with another table, whoever made that. CloudFormation deletes the resource's
        // own first, the type's replacementStrategy. Moved at once, the subnet never has the main table in between.
        RouteTableAssociation held = ec2Service.associationOfSubnet(ctx.region(), subnetId).orElse(null);
        boolean own = held != null && held.getRouteTableAssociationId().equals(ctx.priorPhysicalId());
        boolean moves = held != null && !routeTableId.equals(held.getRouteTableId());
        if (own) {
            ctx.requireDelete(r);
        } else if (moves) {
            ctx.requireUpdateCall(r, "ec2:ReplaceRouteTableAssociation", MAPPER.createObjectNode()
                    .put("AssociationId", held.getRouteTableAssociationId()).put("RouteTableId", routeTableId));
        }
        // Known before it is made, for the undo to find it where the call fails once it is stored.
        String made = Ec2Service.newRouteTableAssociationId();
        ObjectNode prior = inPlacePrior(r, ctx.priorPhysicalId(), ctx);
        if (held != null) {
            prior.putObject("found").put("AssociationId", held.getRouteTableAssociationId())
                    .put("SubnetId", held.getSubnetId()).put("RouteTableId", held.getRouteTableId());
        }
        if (held == null || moves) {
            prior.put("made", made);
        }
        if (ctx.isUpdate() || held != null) {
            r.getAttributes().put(ctx.isUpdate() ? IN_PLACE_PRIOR_ATTR : CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR,
                    prior.toString());
        }
        if (moves) {
            ctx.undoneBy(r, "ec2:AssociateRouteTable", prior.path("found"));
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoAssociation(prior), () -> name(r, moves
                ? ec2Service.replaceRouteTableAssociation(ctx.region(), held.getRouteTableAssociationId(),
                        routeTableId, made)
                : ec2Service.associateRouteTable(ctx.region(), routeTableId, subnetId, made)));
    }

    /** The resource also claims the association, which another resource of the stack may name too. */
    private static void name(StackResource r, RouteTableAssociation association) {
        String associationId = association.getRouteTableAssociationId();
        r.setPhysicalId(associationId);
        r.getAttributes().put("Id", associationId);
        CfnWrittenPolicy.claim(r.getAttributes(), List.of(associationId), null);
    }

    /**
     * Takes back the association that a create or an update made. The subnet has the one again that it had, under its
     * former id. Where the subnet has lost what was made, or has another one since, that is not the resource's to
     * change. Gives the id of the one the subnet had, or null for none.
     */
    private String undoAssociation(JsonNode prior) {
        String region = CfnRollback.snapshotText(prior, "region");
        String made = CfnRollback.snapshotText(prior, "made");
        JsonNode found = prior.path("found");
        String foundId = CfnRollback.snapshotText(found, "AssociationId");
        if (made != null && foundId == null) {
            delete(SUBNET_ROUTE_TABLE_ASSOCIATION, made, region);
        } else if (made != null) {
            CfnDeletes.safeDelete("route table association", made, () -> ec2Service.replaceRouteTableAssociation(region,
                    made, CfnRollback.snapshotText(found, "RouteTableId"), foundId), "InvalidAssociationID.NotFound");
        }
        return foundId;
    }

    /**
     * EC2 compares an IPv6 destination as it is written, and {@code Fn::Cidr} writes blocks unlike EC2. So a route is
     * made with the block in EC2's form, and an update that names the same block keeps the text the route has.
     */
    private static String ipv6Destination(String routeTableId, String written, ProvisionContext ctx) {
        String table = routeTableId + ROUTE_ID_SEPARATOR;
        String prior = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        String held = prior != null && prior.startsWith(table) ? prior.substring(table.length()) : null;
        return held != null && CidrCanonicalizer.sameBlock(held, written) ? held
                : CidrCanonicalizer.canonicalOrSelf(written);
    }

    private void provisionRoute(StackResource r, JsonNode props, ProvisionContext ctx) {
        String routeTableId = ctx.resolveOptional(props, "RouteTableId");
        String destinationCidr = ctx.resolveOptional(props, "DestinationCidrBlock");
        String destinationIpv6Cidr = ipv6Destination(routeTableId,
                ctx.resolveOptional(props, "DestinationIpv6CidrBlock"), ctx);
        String destinationPrefixListId = ctx.resolveOptional(props, "DestinationPrefixListId");
        String gatewayId = ctx.resolveOptional(props, "GatewayId");
        String natGatewayId = ctx.resolveOptional(props, "NatGatewayId");
        String egressOnlyInternetGatewayId = ctx.resolveOptional(props, "EgressOnlyInternetGatewayId");
        String vpcPeeringConnectionId = ctx.resolveOptional(props, "VpcPeeringConnectionId");
        String instanceId = ctx.resolveOptional(props, "InstanceId");
        String networkInterfaceId = ctx.resolveOptional(props, "NetworkInterfaceId");
        String transitGatewayId = ctx.resolveOptional(props, "TransitGatewayId");
        Map<String, String> otherTargets = new LinkedHashMap<>();
        for (String member : ROUTE_OTHER_TARGETS) {
            putIfSet(otherTargets, member, ctx.resolveOptional(props, member));
        }
        require(ROUTE, "RouteTableId", routeTableId);
        long destinations = Stream.of(destinationCidr, destinationIpv6Cidr, destinationPrefixListId)
                .filter(value -> value != null && !value.isBlank()).count();
        if (destinations != 1) {
            throw new AwsException("ValidationError", ROUTE + " requires exactly one of DestinationCidrBlock,"
                    + " DestinationIpv6CidrBlock or DestinationPrefixListId", 400);
        }
        // The registry primary identifier is RouteTableId|CidrBlock, which is also what Ref returns
        // on AWS, and the only id a later delete can act on. CidrBlock is the schema's read-only
        // attribute: the destination the route was created with, whichever property carried it.
        // Ec2Service stores an IPv4 destination in canonical form (10.0.0.18/24 is 10.0.0.0/24), so
        // the id, the attribute and the reuse check use that form too, or an unchanged update
        // would miss its own route and try to create it again.
        String canonicalCidr = destinationCidr == null ? null
                : CidrCanonicalizer.canonicalize(destinationCidr).orElse(destinationCidr);
        String destination = canonicalCidr != null ? canonicalCidr
                : destinationIpv6Cidr != null ? destinationIpv6Cidr : destinationPrefixListId;
        String physicalId = routeTableId + ROUTE_ID_SEPARATOR + destination;
        Supplier<Void> create = () -> {
            if (otherTargets.isEmpty()) {
                ec2Service.createRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr,
                        destinationPrefixListId, gatewayId, natGatewayId, egressOnlyInternetGatewayId,
                        vpcPeeringConnectionId, instanceId, networkInterfaceId, transitGatewayId);
            } else {
                ec2Service.createRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr,
                        destinationPrefixListId, gatewayId, natGatewayId, egressOnlyInternetGatewayId,
                        vpcPeeringConnectionId, instanceId, networkInterfaceId, transitGatewayId, otherTargets);
            }
            return null;
        };
        // The table and destination are createOnly: the same pair changes the target in place,
        // another pair is a new route and the prior one goes once the update commits.
        Route current = ctx.isUpdate() && physicalId.equals(ctx.priorPhysicalId())
                ? findRoute(routeTableId, destination, ctx.region()) : null;
        if (current != null) {
            ObjectNode prior = inPlacePrior(r, physicalId, ctx);
            ObjectNode target = prior.putObject("route");
            target.put("routeTableId", routeTableId);
            target.put("destinationCidrBlock", current.getDestinationCidrBlock());
            target.put("destinationIpv6CidrBlock", current.getDestinationIpv6CidrBlock());
            target.put("destinationPrefixListId", current.getDestinationPrefixListId());
            target.put("gatewayId", current.getGatewayId());
            target.put("natGatewayId", current.getNatGatewayId());
            target.put("egressOnlyInternetGatewayId", current.getEgressOnlyInternetGatewayId());
            target.put("vpcPeeringConnectionId", current.getVpcPeeringConnectionId());
            target.put("instanceId", current.getInstanceId());
            target.put("networkInterfaceId", current.getNetworkInterfaceId());
            target.put("transitGatewayId", current.getTransitGatewayId());
            target.put("carrierGatewayId", current.getCarrierGatewayId());
            target.put("coreNetworkArn", current.getCoreNetworkArn());
            target.put("localGatewayId", current.getLocalGatewayId());
            target.put("odbNetworkArn", current.getOdbNetworkArn());
            writeInPlacePrior(r, prior);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                if (egressOnlyInternetGatewayId != null) {
                    // ReplaceRoute has no egress-only target; re-creating the route is the same outcome. The targets
                    // are checked first, as CreateRoute checks them, so a refused combination leaves the route.
                    Ec2Service.requireOneTarget(otherTargets.size(), gatewayId, natGatewayId,
                            egressOnlyInternetGatewayId, vpcPeeringConnectionId, instanceId, networkInterfaceId,
                            transitGatewayId);
                    ec2Service.deleteRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr, destinationPrefixListId);
                    create.get();
                } else if (otherTargets.isEmpty()) {
                    ec2Service.replaceRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr,
                            destinationPrefixListId, gatewayId, natGatewayId, vpcPeeringConnectionId, instanceId,
                            networkInterfaceId, transitGatewayId, false);
                } else {
                    ec2Service.replaceRoute(ctx.region(), routeTableId, destinationCidr, destinationIpv6Cidr,
                            destinationPrefixListId, gatewayId, natGatewayId, vpcPeeringConnectionId, instanceId,
                            networkInterfaceId, transitGatewayId, otherTargets, false, false);
                }
            });
        } else {
            ctx.requireCreate(r, props);
            create.get();
        }
        r.setPhysicalId(physicalId);
        if (destination != null) {
            r.getAttributes().put("CidrBlock", destination);
        }
    }

    /**
     * A gateway of the VPC. VpcId, AvailabilityMode and ConnectivityType are createOnly; the zones and their Elastic
     * IPs change in place. The template's zones are the gateway's: without any it follows the VPC.
     */
    private void provisionRegionalNatGateway(StackResource r, JsonNode props, List<NatGatewayZoneAddress> zones,
                                             ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        require(NAT_GATEWAY, "VpcId", vpcId);
        NatGateway existing = ctx.isUpdate() ? findNatGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && existing.regional() && vpcId.equals(existing.getVpcId());
        NatGateway[] nat = {existing};
        if (reuse) {
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                if (!ctx.leaves(NAT_GATEWAY, props, "AvailabilityZoneAddresses")) {
                    nat[0] = updateZones(r, existing, zones, ctx);
                }
                applyTags(r, true, existing.getNatGatewayId(), props, ctx);
            });
        } else {
            ctx.requireCreate(r, props, existing != null);
            nat[0] = ec2Service.createRegionalNatGateway(ctx.region(), vpcId, zones, tagList(props, ctx), null,
                    false);
            if ("failed".equals(nat[0].getState())) {
                ec2Service.deleteNatGateway(ctx.region(), nat[0].getNatGatewayId());
                throw new AwsException(nat[0].getFailureCode(), nat[0].getFailureMessage(), 400);
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, ctx.resolveTags(props, "Tags"));
        }
        r.setPhysicalId(nat[0].getNatGatewayId());
        Map<String, String> attributes = r.getAttributes();
        // Those of the zonal gateway that this one may replace.
        attributes.remove("EniId");
        attributes.keySet().removeIf(k -> k.startsWith(CfnRollback.USES_ATTR_PREFIX));
        attributes.put("NatGatewayId", nat[0].getNatGatewayId());
        r.getAttributes().put("AutoProvisionZones", nat[0].getAutoProvisionZones());
        r.getAttributes().put("AutoScalingIps", nat[0].getAutoScalingIps());
        r.getAttributes().put("RouteTableId", nat[0].getRouteTableId());
        attributes.put(NAT_VPC, vpcId);
        if (!nat[0].followsItsVpc()) {
            List<String> publicIps = nat[0].getNatGatewayAddresses().stream().map(NatGatewayAddress::getPublicIp)
                    .toList();
            for (int i = 0; i < publicIps.size(); i++) {
                attributes.put(ZONE_EIPS + i, publicIps.get(i));
            }
        }
    }

    /** Gives the gateway the template's zones, with the requests on its Elastic IPs that this and its undo take. */
    private NatGateway updateZones(StackResource r, NatGateway nat, List<NatGatewayZoneAddress> zones,
                                   ProvisionContext ctx) {
        Map<String, List<String>> held = givenEipsByZone(nat);
        Map<String, List<String>> wanted = Ec2Service.natGatewayZones(ctx.region(), zones);
        if (wanted.equals(held) && wanted.isEmpty() == nat.followsItsVpc()) {
            return nat;
        }
        List<String> taken = eipsBeside(held, wanted);
        List<String> given = eipsBeside(wanted, held);
        if (!taken.isEmpty()) {
            ctx.requireUpdateCall(r, TAKE_NAT_ADDRESS, natAddresses(nat, List.of()));
            ctx.undoneBy(r, GIVE_NAT_ADDRESS, natAddresses(nat, taken));
        }
        if (!given.isEmpty()) {
            ctx.requireUpdateCall(r, GIVE_NAT_ADDRESS, natAddresses(nat, given));
            ctx.undoneBy(r, TAKE_NAT_ADDRESS, natAddresses(nat, List.of()));
        }
        ObjectNode prior = inPlacePrior(r, nat.getNatGatewayId(), ctx);
        if (!prior.has("natZones")) {
            ArrayNode before = prior.putArray("natZones");
            held.forEach((zone, eips) -> eips.forEach(before.addObject().put("zone", zone)
                    .putArray("allocationIds")::add));
            writeInPlacePrior(r, prior);
        }
        return ec2Service.updateNatGatewayZones(ctx.region(), nat.getNatGatewayId(), zones);
    }

    private void provisionNatGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        List<String> secondaryAllocationIds = ctx.resolveStringList(props, "SecondaryAllocationIds");
        List<String> secondaryPrivateIps = ctx.resolveStringList(props, "SecondaryPrivateIpAddresses");
        List<NatGatewayZoneAddress> zones = natGatewayZones(props, ctx);
        if (Ec2Service.isRegionalNatGateway(ctx.resolveOptional(props, "AvailabilityMode"),
                ctx.resolveOptional(props, "ConnectivityType"), name -> switch (name) {
                    case "AvailabilityZoneAddresses" -> !zones.isEmpty();
                    case "SecondaryAllocationIds" -> !secondaryAllocationIds.isEmpty();
                    case "SecondaryPrivateIpAddresses" -> !secondaryPrivateIps.isEmpty();
                    default -> nonBlank(ctx.resolveOptional(props, name)) != null;
                })) {
            provisionRegionalNatGateway(r, props, zones, ctx);
            return;
        }
        String secondaryCount = ctx.resolveOptional(props, "SecondaryPrivateIpAddressCount");
        String subnetId = ctx.resolveOptional(props, "SubnetId");
        String allocationId = ctx.resolveOptional(props, "AllocationId");
        String privateIpAddress = ctx.resolveOrDefault(props, "PrivateIpAddress", null);
        require(NAT_GATEWAY, "SubnetId", subnetId);
        ec2Service.requireVpcOfSubnet(ctx.region(), ctx.resolveOptional(props, "VpcId"), subnetId);
        // ConnectivityType defaults to public in the schema; a public gateway needs an EIP, a
        // private one must not have one, as AWS validates.
        String connectivityType = ctx.resolveOptional(props, "ConnectivityType");
        connectivityType = connectivityType == null || connectivityType.isBlank() ? "public" : connectivityType.toLowerCase();
        if ("public".equals(connectivityType) && (allocationId == null || allocationId.isBlank())) {
            throw new AwsException("ValidationError", "AWS::EC2::NatGateway requires AllocationId for a public gateway", 400);
        }
        if ("private".equals(connectivityType) && allocationId != null && !allocationId.isBlank()) {
            throw new AwsException("ValidationError", "AWS::EC2::NatGateway with ConnectivityType private cannot have an AllocationId", 400);
        }
        // SubnetId, AllocationId, ConnectivityType and PrivateIpAddress are createOnly: the same
        // values keep the gateway, a change replaces it. With no PrivateIpAddress the gateway keeps
        // the address it was given. The Secondary* properties are not createOnly: the gateway is
        // kept and its secondary addresses are changed in place, when the stack manages them.
        NatGateway existing = ctx.isUpdate() ? findNatGateway(ctx.priorPhysicalId(), ctx.region()) : null;
        boolean reuse = existing != null && Objects.equals(subnetId, existing.getSubnetId())
                && Objects.equals(allocationId, existing.getAllocationId())
                && connectivityType.equalsIgnoreCase(existing.getConnectivityType() == null ? "public" : existing.getConnectivityType())
                && (privateIpAddress == null || holdsPrivateIp(existing, privateIpAddress));
        if (!reuse) {
            ctx.requireCreate(r, props, existing != null);
        }
        NatGateway nat = reuse ? existing
                : ec2Service.createNatGateway(ctx.region(), subnetId, allocationId, connectivityType, privateIpAddress,
                        secondaryAllocationIds, secondaryPrivateIps, secondaryCount, tagList(props, ctx));
        if ("failed".equals(nat.getState())) {
            // The resource fails and its failed gateway is not left behind.
            ec2Service.deleteNatGateway(ctx.region(), nat.getNatGatewayId());
            throw new AwsException(nat.getFailureCode(), nat.getFailureMessage(), 400);
        }
        if (!reuse) {
            // A new gateway takes its tags at creation, so its record starts here; a replacement
            // must not inherit the keys recorded for the gateway it displaces.
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, ctx.resolveTags(props, "Tags"));
        }
        List.of("AutoProvisionZones", "AutoScalingIps", "RouteTableId", NAT_VPC).forEach(r.getAttributes()::remove);
        r.getAttributes().keySet().removeIf(k -> k.startsWith(ZONE_EIPS));
        NatGateway[] current = {nat};
        int secondaryCountValue = Ec2Service.secondaryPrivateIpCount(secondaryCount, "private".equals(connectivityType));
        // The three properties are one address set: declaring any of them, now or before,
        // puts all three under the stack.
        boolean managesSecondaries = Stream.of("SecondaryAllocationIds", "SecondaryPrivateIpAddresses",
                        "SecondaryPrivateIpAddressCount")
                .anyMatch(name -> (props != null && props.hasNonNull(name)) || ctx.previouslyDeclared(name));
        if (reuse) {
            boolean leavesSecondaries = ctx.leaves(NAT_GATEWAY, props, "SecondaryAllocationIds",
                    "SecondaryPrivateIpAddresses", "SecondaryPrivateIpAddressCount");
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                if (managesSecondaries && !leavesSecondaries && !holdsSecondaries(existing, secondaryAllocationIds,
                        secondaryPrivateIps, secondaryCountValue)) {
                    requireSecondaries(r, existing, secondaryAllocationIds, secondaryPrivateIps, secondaryCountValue,
                            ctx);
                    ObjectNode prior = inPlacePrior(r, existing.getNatGatewayId(), ctx);
                    if (!prior.has("natSecondaries")) {
                        prior.set("natSecondaries", natSecondaries(existing));
                        writeInPlacePrior(r, prior);
                    }
                    current[0] = ec2Service.updateNatGatewaySecondaryAddresses(ctx.region(), existing.getNatGatewayId(),
                            secondaryAllocationIds, secondaryPrivateIps, secondaryCount);
                }
                applyTags(r, true, nat.getNatGatewayId(), props, ctx);
            });
        }
        r.setPhysicalId(nat.getNatGatewayId());
        r.getAttributes().put("NatGatewayId", nat.getNatGatewayId());
        nat.getNatGatewayAddresses().stream()
                .filter(NatGatewayAddress::isPrimary)
                .map(NatGatewayAddress::getNetworkInterfaceId)
                .filter(Objects::nonNull)
                .findFirst()
                .ifPresent(eniId -> r.getAttributes().put("EniId", eniId));
        // The gateway holds its subnet and Elastic IP until it is deleted; an EIP's physical id is
        // its public IP.
        if (nat.getSubnetId() != null) {
            r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "SubnetId", nat.getSubnetId());
        }
        // Each secondary Elastic IP is held as the primary one is.
        r.getAttributes().keySet().removeIf(k -> k.startsWith(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp."));
        List<String> secondaryPublicIps = current[0].getNatGatewayAddresses().stream()
                .filter(a -> !a.isPrimary() && a.getPublicIp() != null)
                .map(NatGatewayAddress::getPublicIp)
                .toList();
        for (int i = 0; i < secondaryPublicIps.size(); i++) {
            r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "SecondaryPublicIp." + i, secondaryPublicIps.get(i));
        }
        Address eip = allocationId == null || allocationId.isBlank() ? null : findAddress(allocationId, null, ctx.region());
        if (eip != null && eip.getPublicIp() != null) {
            r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "PublicIp", eip.getPublicIp());
        } else {
            r.getAttributes().remove(CfnRollback.USES_ATTR_PREFIX + "PublicIp");
        }
    }

    /**
     * An Elastic IP. What names the address, its IPAM pool or its border group is create-only, so
     * another address replaces this one when that changes. {@code PublicIpv4Pool} is read when the
     * address is allocated; an update keeps the allocated address, as it does for a dropped pool.
     * {@code InstanceId} is associated after the address exists; an update that names another
     * instance moves the association, and one that drops the property leaves the association as it
     * is. Only the keys the stack wrote are removed from the tags. {@code TransferAddress} takes over an address that
     * another account offers instead of allocating one; it is the stack's from then on, and released with it.
     */
    private void provisionEip(StackResource r, JsonNode props, ProvisionContext ctx) {
        Address held = !ctx.isUpdate() ? null
                : findAddress(r.getAttributes().get("AllocationId"), ctx.priorPhysicalId(), ctx.region());
        Address existing = ctx.changes(EIP, props).requiresReplacement() ? null : held;
        String instanceId = nonBlank(ctx.resolveOptional(props, "InstanceId"));
        if (existing == null) {
            ctx.requireCreate(r, props);
            r.getAttributes().remove(EIP_ASSOCIATED_ATTR);
        }
        Address addr = existing != null ? existing : allocateEip(props, ctx);
        // Ref on AWS::EC2::EIP returns the public IP; AllocationId is exposed via Fn::GetAtt.
        r.setPhysicalId(addr.getPublicIp());
        r.getAttributes().put("AllocationId", addr.getAllocationId());
        r.getAttributes().put("PublicIp", addr.getPublicIp());
        CfnRollback.guarded(r, ctx, existing == null,
                () -> {
                    releaseAddress(ctx.region(), addr.getAllocationId(),
                            r.getAttributes().containsKey(EIP_ASSOCIATED_ATTR));
                    undoInPlace(r);
                }, () -> undoInPlace(r), () -> {
                    applyTags(r, existing != null, addr.getAllocationId(), props, ctx);
                    if (existing == null || !ctx.leaves(EIP, props, "InstanceId")) {
                        associateWithInstance(r, held, addr, instanceId, ctx);
                    }
                });
    }

    private Address allocateEip(JsonNode props, ProvisionContext ctx) {
        String transferred = nonBlank(ctx.resolveOptional(props, "TransferAddress"));
        if (transferred != null) {
            String allocationId = addressTransfers.accept(ctx.region(), transferred).allocationId();
            return findAddress(allocationId, transferred, ctx.region());
        }
        String publicIpv4Pool = nonBlank(ctx.resolveOptional(props, "PublicIpv4Pool"));
        String networkBorderGroup = nonBlank(ctx.resolveOptional(props, "NetworkBorderGroup"));
        String ipamPoolId = nonBlank(ctx.resolveOptional(props, "IpamPoolId"));
        String address = nonBlank(ctx.resolveOptional(props, "Address"));
        Ec2Service.requireOneAddressPool(publicIpv4Pool, ipamPoolId);
        if (ipamPoolId != null) {
            return ipams.allocateAddress(ctx.region(), ipamPoolId, address, networkBorderGroup,
                    Ec2Tags.validatedTags(ctx.resolveTags(props, "Tags")));
        }
        if (address != null) {
            return ec2Service.allocateAddress(ctx.region(), publicIpv4Pool, networkBorderGroup, address);
        }
        return publicIpv4Pool == null && networkBorderGroup == null ? ec2Service.allocateAddress(ctx.region())
                : ec2Service.allocateAddress(ctx.region(), publicIpv4Pool, networkBorderGroup);
    }

    /**
     * Associates the address with the declared instance. Nothing changes when the property is absent
     * or the address already sits on that instance. The association the {@code held} address of the
     * resource had is recorded first, so a rollback puts it back: a reused address loses it to the
     * declared instance, a replaced one to the address that takes its place on the same instance.
     */
    private void associateWithInstance(StackResource r, Address held, Address addr, String instanceId,
                                       ProvisionContext ctx) {
        if (instanceId == null) {
            return;
        }
        r.getAttributes().put(EIP_ASSOCIATED_ATTR, "true");
        if (instanceId.equals(addr.getInstanceId())) {
            return;
        }
        boolean reused = held != null && Objects.equals(held.getAllocationId(), addr.getAllocationId());
        boolean displaced = held != null && !reused && instanceId.equals(held.getInstanceId());
        if (reused || displaced) {
            ObjectNode prior = inPlacePrior(r, held.getAllocationId(), ctx);
            if (!prior.has("eipAssociation")) {
                ObjectNode before = prior.putObject("eipAssociation");
                before.put("instanceId", held.getInstanceId());
                before.put("privateIpAddress", held.getPrivateIpAddress());
                writeInPlacePrior(r, prior);
            }
        }
        if (displaced) {
            ctx.undoneBy(r, "ec2:AssociateAddress", MAPPER.createObjectNode()
                    .put("AllocationId", held.getAllocationId()).put("InstanceId", instanceId));
        }
        ec2Service.associateAddress(ctx.region(), addr.getAllocationId(), instanceId);
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * A customer-managed prefix list. Its schema has no create-only property, so an update changes
     * the list it already has in place, and only a list gone out of band is created anew. MaxEntries
     * is required to create a list; an update that leaves it out keeps the list's capacity.
     */
    private void provisionPrefixList(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "PrefixListName");
        String family = ctx.resolveOptional(props, "AddressFamily");
        require(PREFIX_LIST, "PrefixListName", name);
        require(PREFIX_LIST, "AddressFamily", family);
        Integer maxEntries = ctx.resolveOptionalInt(props, "MaxEntries");
        List<PrefixListEntry> entries = prefixListEntries(props, ctx);
        ManagedPrefixList existing = ctx.isUpdate() ? findPrefixList(ctx.priorPhysicalId(), ctx.region()) : null;
        if (existing == null) {
            if (maxEntries == null) {
                throw new AwsException("ValidationError", PREFIX_LIST + " requires MaxEntries", 400);
            }
            ctx.requireCreate(r, props);
            ManagedPrefixList created = ec2Service.createManagedPrefixList(ctx.region(), name, family, maxEntries,
                    entries == null ? List.of() : entries, List.of());
            setPrefixListAttributes(r, created);
            // Tags go through CreateTags, as on the other types here, so EC2 checks them all; a tag it
            // refuses removes the new list again.
            CfnRollback.guarded(r, ctx, true,
                    () -> ec2Service.deleteManagedPrefixList(ctx.region(), created.getPrefixListId()),
                    () -> undoInPlace(r), () -> applyTags(r, false, created.getPrefixListId(), props, ctx));
        } else {
            // What the update leaves keeps the value the list has: it may have been changed outside the stack since.
            updatePrefixList(r, existing,
                    ctx.leaves(PREFIX_LIST, props, "PrefixListName") ? existing.getPrefixListName() : name, family,
                    maxEntries == null || ctx.leaves(PREFIX_LIST, props, "MaxEntries")
                            ? existing.getMaxEntries() : maxEntries,
                    ctx.leaves(PREFIX_LIST, props, "Entries") ? existing.currentEntries() : entries, props, ctx);
            setPrefixListAttributes(r, ec2Service.describeManagedPrefixLists(ctx.region(),
                    List.of(existing.getPrefixListId()), Map.of()).getFirst());
        }
    }

    private static void setPrefixListAttributes(StackResource r, ManagedPrefixList list) {
        r.setPhysicalId(list.getPrefixListId());
        r.getAttributes().put("PrefixListId", list.getPrefixListId());
        r.getAttributes().put("Arn", list.getPrefixListArn());
        r.getAttributes().put("OwnerId", list.getOwnerId());
        r.getAttributes().put("Version", Long.toString(list.getVersion()));
    }

    /**
     * Applies an update to a kept prefix list. Two changes fail it before anything is touched: another
     * AddressFamily, which EC2 has no way to change on an existing list, and a new MaxEntries together
     * with changed Entries, which CloudFormation does not apply in one update. The tags go first and
     * the ModifyManagedPrefixList calls last, so a failure undoes at most the tags and leaves the
     * list on the version it had.
     *
     * <p>Entries and Tags are each brought to the template only when it declares them, or the
     * previous template did: a template that drops them clears them, and entries or tags no template
     * ever declared are left alone.
     */
    private void updatePrefixList(StackResource r, ManagedPrefixList existing, String name, String family,
                                  int maxEntries, List<PrefixListEntry> entries, JsonNode props, ProvisionContext ctx) {
        if (!family.equals(existing.getAddressFamily())) {
            throw new AwsException("ValidationError", PREFIX_LIST + " cannot change the AddressFamily of prefix list "
                    + existing.getPrefixListId() + " from " + existing.getAddressFamily() + " to " + family, 400);
        }
        if (entries != null) {
            entries.forEach(entry -> ec2Service.validatePrefixListEntry(entry, family));
        }
        List<PrefixListEntry> desired = entries != null ? entries
                : ctx.previouslyDeclared("Entries") ? List.of() : existing.currentEntries();
        EntryChanges changes = EntryChanges.between(existing.currentEntries(), desired);
        boolean resized = !Objects.equals(maxEntries, existing.getMaxEntries());
        if (!changes.isEmpty() && resized) {
            throw new AwsException("ValidationError", PREFIX_LIST + " cannot change MaxEntries (from "
                    + existing.getMaxEntries() + " to " + maxEntries + ") and Entries ("
                    + (changes.add().size() + changes.readd().size()) + " to add, "
                    + (changes.remove().size() + changes.redescribe().size()) + " to remove) in the same update", 400);
        }
        String prefixListId = existing.getPrefixListId();
        if (!changes.isEmpty() || resized || !name.equals(existing.getPrefixListName())) {
            ObjectNode prior = inPlacePrior(r, prefixListId, ctx);
            prior.set("prefixList", settings(existing));
            writeInPlacePrior(r, prior);
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            applyTags(r, true, prefixListId, props, ctx);
            modifyPrefixList(ctx.region(), existing, name, maxEntries, changes);
        });
    }

    /**
     * Gives a prefix list {@code name} and {@code maxEntries} and applies {@code changes}, or does
     * nothing when none of them changes it. EC2 refuses a request that removes and adds the same CIDR,
     * which is how an entry's description changes, so such an entry is added back by a second call.
     * The first call carries everything EC2 could refuse, and the capacity the second needs is checked
     * before the first, so a change EC2 refuses leaves the list as it was; only another change to the
     * list landing between the two calls can still fail the second. Each call that changes entries
     * makes a version. The packet routes follow the last call alone, so they never lack the entry.
     */
    private ManagedPrefixList modifyPrefixList(String region, ManagedPrefixList list, String name, int maxEntries,
                                               EntryChanges changes) {
        boolean resized = !Objects.equals(maxEntries, list.getMaxEntries());
        if (changes.isEmpty() && !resized && name.equals(list.getPrefixListName())) {
            return list;
        }
        if (!changes.readd().isEmpty()) {
            int capacity = resized ? maxEntries : list.getMaxEntries();
            int after = list.currentEntries().size() - changes.remove().size() - changes.redescribe().size()
                    + changes.add().size() + changes.readd().size();
            if (after > capacity) {
                throw new AwsException("InvalidParameterValue",
                        "The number of entries exceeds the maximum of " + capacity + ".", 400);
            }
        }
        List<String> removals = new ArrayList<>(changes.remove());
        removals.addAll(changes.redescribe());
        ManagedPrefixList current = ec2Service.modifyManagedPrefixList(region, list.getPrefixListId(),
                list.getVersion(), name, resized ? maxEntries : null, changes.add(), removals,
                changes.readd().isEmpty());
        if (!changes.readd().isEmpty()) {
            current = ec2Service.modifyManagedPrefixList(region, current.getPrefixListId(), current.getVersion(),
                    null, null, changes.readd(), List.of(), true);
        }
        return current;
    }

    /**
     * The template's Entries, with what {@code AWS::NoValue} stands for left out, or null when it does
     * not declare them. A CIDR is passed on as written, as Floci's CreateManagedPrefixList takes it.
     */
    private static List<PrefixListEntry> prefixListEntries(JsonNode props, ProvisionContext ctx) {
        JsonNode rows = props.has("Entries") ? ctx.engine().resolveNodeOmittingNoValue(props.get("Entries")) : null;
        if (rows == null || rows.isNull() || rows.isMissingNode()) {
            return null;
        }
        if (!rows.isArray()) {
            throw new AwsException("ValidationError", PREFIX_LIST + " Entries must be a list", 400);
        }
        List<PrefixListEntry> entries = new ArrayList<>();
        for (JsonNode row : rows) {
            String cidr = JsonNodes.asText(row.path("Cidr"), null);
            require(PREFIX_LIST, "Entries.Cidr", cidr);
            entries.add(new PrefixListEntry(cidr, JsonNodes.asText(row.path("Description"), null)));
        }
        return entries;
    }

    /**
     * What takes a prefix list from its current entries to the desired ones: the entries to add and the
     * CIDRs to remove, with an entry whose block is both removed and added back (a changed description)
     * kept apart as a CIDR to {@code redescribe} and an entry to {@code readd}. Validated entries match
     * when their CIDRs identify the same block and their descriptions are the same.
     */
    private record EntryChanges(List<PrefixListEntry> add, List<String> remove, List<String> redescribe,
                                List<PrefixListEntry> readd) {

        static EntryChanges between(List<PrefixListEntry> current, List<PrefixListEntry> desired) {
            Set<List<String>> held = current.stream().map(EntryChanges::key).collect(Collectors.toSet());
            Set<List<String>> wanted = desired.stream().map(EntryChanges::key).collect(Collectors.toSet());
            List<PrefixListEntry> leaving = current.stream().filter(entry -> !wanted.contains(key(entry))).toList();
            List<PrefixListEntry> arriving = desired.stream().filter(entry -> !held.contains(key(entry))).toList();
            Set<String> leavingBlocks = leaving.stream().map(entry -> block(entry.getCidr())).collect(Collectors.toSet());
            Set<String> arrivingBlocks = arriving.stream().map(entry -> block(entry.getCidr())).collect(Collectors.toSet());
            List<PrefixListEntry> add = new ArrayList<>();
            List<PrefixListEntry> readd = new ArrayList<>();
            for (PrefixListEntry entry : arriving) {
                if (leavingBlocks.contains(block(entry.getCidr()))) {
                    readd.add(entry);
                } else {
                    add.add(entry);
                }
            }
            List<String> remove = new ArrayList<>();
            List<String> redescribe = new ArrayList<>();
            for (PrefixListEntry entry : leaving) {
                if (arrivingBlocks.contains(block(entry.getCidr()))) {
                    redescribe.add(entry.getCidr());
                } else {
                    remove.add(entry.getCidr());
                }
            }
            return new EntryChanges(add, remove, redescribe, readd);
        }

        boolean isEmpty() {
            return add.isEmpty() && remove.isEmpty() && redescribe.isEmpty() && readd.isEmpty();
        }

        /** An entry's block and description; a list, which unlike {@code List.of} holds a null description. */
        private static List<String> key(PrefixListEntry entry) {
            return Arrays.asList(block(entry.getCidr()), entry.getDescription());
        }

        private static String block(String cidr) {
            return CidrCanonicalizer.canonicalize(cidr).orElse(cidr);
        }
    }
}
