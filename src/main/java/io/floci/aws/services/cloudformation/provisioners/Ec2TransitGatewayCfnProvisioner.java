package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachmentOptions;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EC2::TransitGateway}, its route tables and its VPC attachments, which CloudFormation has two
 * types for: {@code TransitGatewayAttachment} names all its subnets, {@code TransitGatewayVpcAttachment} those it adds
 * and removes.
 */
@ApplicationScoped
public class Ec2TransitGatewayCfnProvisioner implements CfnResourceProvisioner {

    private static final String GATEWAY = "AWS::EC2::TransitGateway";
    private static final String ATTACHMENT = "AWS::EC2::TransitGatewayAttachment";
    private static final String VPC_ATTACHMENT = "AWS::EC2::TransitGatewayVpcAttachment";
    private static final String ROUTE_TABLE = "AWS::EC2::TransitGatewayRouteTable";
    private static final String SNAPSHOT_ATTR = "__FlociEc2TransitGatewayUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2TransitGatewayTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    public Ec2TransitGatewayCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(GATEWAY, ATTACHMENT, VPC_ATTACHMENT, ROUTE_TABLE);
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
        switch (r.getResourceType()) {
            case GATEWAY -> {
                if (update) {
                    updateGateway(r, props, ctx);
                } else {
                    createGateway(r, props, ctx);
                }
            }
            case ATTACHMENT -> {
                List<String> subnets = ctx.resolveStringList(props, "SubnetIds");
                if (update) {
                    List<String> held = attachment(ctx.region(), ctx.priorPhysicalId()).getSubnetIds();
                    updateAttachment(r, props, ctx, without(subnets, held), without(held, subnets));
                } else {
                    attach(r, props, ctx, subnets, List.of(), List.of());
                }
            }
            case VPC_ATTACHMENT -> {
                List<String> added = ctx.resolveStringList(props, "AddSubnetIds");
                List<String> removed = ctx.resolveStringList(props, "RemoveSubnetIds");
                if (update) {
                    updateAttachment(r, props, ctx, added, removed);
                } else {
                    attach(r, props, ctx, ctx.resolveStringList(props, "SubnetIds"), added, removed);
                }
            }
            case ROUTE_TABLE -> {
                if (update) {
                    updateRouteTable(r, props, ctx);
                } else {
                    createRouteTable(r, props, ctx);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
        SettledValues.record(r, digest);
    }

    private void createGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        TransitGatewayOptions options = options(props, ctx.changes(GATEWAY, props).dropped(), ctx);
        BigInteger asn = ctx.resolveOptionalBigInteger(props, "AmazonSideAsn");
        options.setAmazonSideAsn(asn == null ? null : asn.longValueExact());
        options.setMulticastSupport(ctx.resolveOptional(props, "MulticastSupport"));
        options.setTransitGatewayCidrBlocks(ctx.resolveStringList(props, "TransitGatewayCidrBlocks"));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        TransitGateway made = ec2.createTransitGateway(region, ctx.resolveOptional(props, "Description"), options,
                newTags(tags));
        String id = made.getTransitGatewayId();
        r.setPhysicalId(id);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        r.getAttributes().put("Id", id);
        r.getAttributes().put("TransitGatewayArn", made.getTransitGatewayArn());
        r.getAttributes().put("EncryptionSupportState", "disabled");
        if (options.getAssociationDefaultRouteTableId() != null
                || options.getPropagationDefaultRouteTableId() != null) {
            TransitGatewayOptions tables = new TransitGatewayOptions();
            tables.setAssociationDefaultRouteTableId(options.getAssociationDefaultRouteTableId());
            tables.setPropagationDefaultRouteTableId(options.getPropagationDefaultRouteTableId());
            CfnRollback.guarded(r, ctx, true, () -> ec2.deleteTransitGateway(region, id), () -> { },
                    () -> ec2.modifyTransitGateway(region, id, null, tables, List.of(), List.of()));
        }
    }

    private void updateGateway(StackResource r, JsonNode props, ProvisionContext ctx) {
        TransitGateway held = gateway(ctx.region(), ctx.priorPhysicalId());
        ObjectNode snapshot = MAPPER.createObjectNode().put("description", held.getDescription());
        snapshot.set("options", MAPPER.valueToTree(held.getOptions()));
        // What the update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = ctx.written(GATEWAY, props);
        TransitGatewayOptions options = options(written, ctx.changes(GATEWAY, props).dropped(), ctx);
        List<String> cidrs = ctx.resolveStringList(written, "TransitGatewayCidrBlocks");
        String description = ctx.resolveOptional(written, "Description");
        changeInPlace(r, props, ctx, snapshot, () -> settleGateway(ctx.region(), ctx.priorPhysicalId(), description,
                options, cidrs.isEmpty() ? held.getOptions().getTransitGatewayCidrBlocks() : cidrs));
    }

    /** What an update may change; AWS's page of the type names the default an option goes back to once it is dropped. */
    private static TransitGatewayOptions options(JsonNode props, Set<String> dropped, ProvisionContext ctx) {
        TransitGatewayOptions options = new TransitGatewayOptions();
        options.setAutoAcceptSharedAttachments(orDefault(ctx.resolveOptional(props, "AutoAcceptSharedAttachments"),
                "disable", dropped.contains("AutoAcceptSharedAttachments")));
        options.setDnsSupport(orDefault(ctx.resolveOptional(props, "DnsSupport"), "enable",
                dropped.contains("DnsSupport")));
        options.setVpnEcmpSupport(orDefault(ctx.resolveOptional(props, "VpnEcmpSupport"), "enable",
                dropped.contains("VpnEcmpSupport")));
        options.setSecurityGroupReferencingSupport(orDefault(
                ctx.resolveOptional(props, "SecurityGroupReferencingSupport"), "disable",
                dropped.contains("SecurityGroupReferencingSupport")));
        options.setDefaultRouteTableAssociation(ctx.resolveOptional(props, "DefaultRouteTableAssociation"));
        options.setAssociationDefaultRouteTableId(ctx.resolveOptional(props, "AssociationDefaultRouteTableId"));
        options.setDefaultRouteTablePropagation(ctx.resolveOptional(props, "DefaultRouteTablePropagation"));
        options.setPropagationDefaultRouteTableId(ctx.resolveOptional(props, "PropagationDefaultRouteTableId"));
        return options;
    }

    private static String orDefault(String declared, String byDefault, boolean dropped) {
        return declared == null && dropped ? byDefault : declared;
    }

    private void settleGateway(String region, String id, String description, TransitGatewayOptions options,
                               List<String> cidrs) {
        List<String> held = gateway(region, id).getOptions().getTransitGatewayCidrBlocks();
        ec2.modifyTransitGateway(region, id, description, options, without(cidrs, held), without(held, cidrs));
    }

    private void attach(StackResource r, JsonNode props, ProvisionContext ctx, List<String> subnets,
                        List<String> added, List<String> removed) {
        String region = ctx.region();
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String id = ec2.createTransitGatewayVpcAttachment(region, ctx.resolveOptional(props, "TransitGatewayId"),
                ctx.resolveOptional(props, "VpcId"), subnets, attachmentOptions(props, ctx), newTags(tags))
                .getTransitGatewayAttachmentId();
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        if (!added.isEmpty() || !removed.isEmpty()) {
            TransitGatewayVpcAttachmentOptions unchanged = new TransitGatewayVpcAttachmentOptions();
            CfnRollback.guarded(r, ctx, true, () -> ec2.deleteTransitGatewayVpcAttachment(region, id), () -> { },
                    () -> {
                        requireSettle(r, ctx, id, added, removed, unchanged);
                        settleAttachment(region, id, added, removed, unchanged);
                    });
        }
    }

    private void updateAttachment(StackResource r, JsonNode props, ProvisionContext ctx, List<String> added,
                                  List<String> removed) {
        TransitGatewayVpcAttachment held = attachment(ctx.region(), ctx.priorPhysicalId());
        ObjectNode snapshot = MAPPER.createObjectNode();
        held.getSubnetIds().forEach(snapshot.putArray("subnets")::add);
        snapshot.set("options", MAPPER.valueToTree(held.getOptions()));
        // What the update leaves is not written again: it may have been changed outside the stack since.
        TransitGatewayVpcAttachmentOptions options =
                attachmentOptions(ctx.written(r.getResourceType(), props), ctx);
        requireSettle(r, ctx, ctx.priorPhysicalId(), added, removed, options);
        changeInPlace(r, props, ctx, snapshot,
                () -> settleAttachment(ctx.region(), ctx.priorPhysicalId(), added, removed, options));
    }

    private static TransitGatewayVpcAttachmentOptions attachmentOptions(JsonNode props, ProvisionContext ctx) {
        JsonNode declared = ctx.engine().resolveNodeOmittingNoValue(props.path("Options"));
        TransitGatewayVpcAttachmentOptions options = new TransitGatewayVpcAttachmentOptions();
        options.setDnsSupport(JsonNodes.asText(declared.path("DnsSupport"), null));
        options.setIpv6Support(JsonNodes.asText(declared.path("Ipv6Support"), null));
        options.setApplianceModeSupport(JsonNodes.asText(declared.path("ApplianceModeSupport"), null));
        options.setSecurityGroupReferencingSupport(
                JsonNodes.asText(declared.path("SecurityGroupReferencingSupport"), null));
        return options;
    }

    /** Requires the request {@link #settleAttachment} makes, where it makes one. */
    private void requireSettle(StackResource r, ProvisionContext ctx, String id, List<String> added,
                               List<String> removed, TransitGatewayVpcAttachmentOptions options) {
        AttachmentChange change = change(ctx.region(), id, added, removed, options);
        if (change.differs()) {
            ObjectNode request = MAPPER.createObjectNode().put("TransitGatewayAttachmentId", id);
            change.more().forEach(request.putArray("AddSubnetIds")::add);
            change.fewer().forEach(request.putArray("RemoveSubnetIds")::add);
            ctx.requireCall(r, "ec2:ModifyTransitGatewayVpcAttachment", request);
        }
    }

    /** Asks for nothing when nothing differs, since only an available attachment can be modified. */
    private void settleAttachment(String region, String id, List<String> added, List<String> removed,
                                  TransitGatewayVpcAttachmentOptions options) {
        AttachmentChange change = change(region, id, added, removed, options);
        if (change.differs()) {
            ec2.modifyTransitGatewayVpcAttachment(region, id, change.more(), change.fewer(), options);
        }
    }

    /** The subnets that the attachment gets and loses, and whether these or its options differ from what it has. */
    private record AttachmentChange(List<String> more, List<String> fewer, boolean differs) { }

    private AttachmentChange change(String region, String id, List<String> added, List<String> removed,
                                    TransitGatewayVpcAttachmentOptions options) {
        TransitGatewayVpcAttachment held = attachment(region, id);
        List<String> more = without(added, held.getSubnetIds());
        List<String> fewer = removed.stream().filter(held.getSubnetIds()::contains).toList();
        JsonNode heldOptions = MAPPER.valueToTree(held.getOptions());
        boolean otherOptions = MAPPER.<JsonNode>valueToTree(options).properties().stream()
                .anyMatch(option -> !option.getValue().isNull()
                        && !option.getValue().equals(heldOptions.path(option.getKey())));
        return new AttachmentChange(more, fewer, !more.isEmpty() || !fewer.isEmpty() || otherOptions);
    }

    private void createRouteTable(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String id = ec2.createTransitGatewayRouteTable(ctx.region(), ctx.resolveOptional(props, "TransitGatewayId"),
                newTags(tags)).getTransitGatewayRouteTableId();
        r.setPhysicalId(id);
        r.getAttributes().put("TransitGatewayRouteTableId", id);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void updateRouteTable(StackResource r, JsonNode props, ProvisionContext ctx) {
        ec2.describeTransitGatewayRouteTables(ctx.region(), List.of(ctx.priorPhysicalId()), Map.of());
        changeInPlace(r, props, ctx, MAPPER.createObjectNode(), () -> { });
    }

    /** Changes the tags, then what {@code settle} does in one call, which refuses before it writes anything. */
    private void changeInPlace(StackResource r, JsonNode props, ProvisionContext ctx, ObjectNode snapshot,
                               Runnable settle) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> current = Ec2Tags.current(ec2, region, id);
        snapshot.put("region", region).put("id", id);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            if (!ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2, region, id, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags), current);
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            settle.run();
        });
    }

    private void undoInPlace(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        String id = CfnRollback.snapshotText(before, "id");
        if (!CfnRollback.takeTagsAlone(before)) {
            restoreSettings(r.getResourceType(), region, id, before);
        }
        Ec2Tags.restoreOwned(ec2, region, id, r, TAG_KEYS_ATTR, before);
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void restoreSettings(String type, String region, String id, JsonNode before) {
        if (GATEWAY.equals(type)) {
            TransitGatewayOptions options = MAPPER.treeToValue(before.path("options"), TransitGatewayOptions.class);
            String description = CfnRollback.snapshotText(before, "description");
            settleGateway(region, id, description == null ? "" : description, options,
                    options.getTransitGatewayCidrBlocks());
        } else if (before.has("subnets")) {
            List<String> subnets = before.path("subnets").valueStream().map(JsonNodes::asText).toList();
            settleAttachment(region, id, subnets, without(attachment(region, id).getSubnetIds(), subnets),
                    MAPPER.treeToValue(before.path("options"), TransitGatewayVpcAttachmentOptions.class));
        }
    }

    private static List<Tag> newTags(Map<String, String> tags) {
        List<Tag> validated = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(validated);
        return validated;
    }

    private static List<String> without(List<String> values, List<String> others) {
        return values.stream().filter(value -> !others.contains(value)).toList();
    }

    private TransitGateway gateway(String region, String id) {
        TransitGateway gateway = ec2.describeTransitGateways(region, List.of(id), Map.of()).getFirst();
        // One deleted outside the stack is still described by its id.
        if ("deleted".equals(gateway.getState())) {
            throw Ec2Service.transitGatewayNotFound(id);
        }
        return gateway;
    }

    private TransitGatewayVpcAttachment attachment(String region, String id) {
        return ec2.describeTransitGatewayVpcAttachments(region, List.of(id), Map.of()).getFirst();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case GATEWAY -> CfnDeletes.safeDelete("transit gateway", physicalId,
                    () -> ec2.deleteTransitGateway(region, physicalId), "InvalidTransitGatewayID.NotFound");
            case ROUTE_TABLE -> CfnDeletes.safeDelete("transit gateway route table", physicalId,
                    () -> ec2.deleteTransitGatewayRouteTable(region, physicalId), "InvalidRouteTableID.NotFound");
            default -> CfnDeletes.safeDelete("transit gateway attachment", physicalId,
                    () -> deleteAttachment(region, physicalId), "InvalidTransitGatewayAttachmentID.NotFound");
        }
    }

    /** One the gateway's owner rejected holds nothing and can't be deleted: it ages out. */
    private void deleteAttachment(String region, String id) {
        if (!"rejected".equals(attachment(region, id).getState())) {
            ec2.deleteTransitGatewayVpcAttachment(region, id);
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
