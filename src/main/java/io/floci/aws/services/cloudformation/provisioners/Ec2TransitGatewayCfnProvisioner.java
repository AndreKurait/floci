package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions {@code AWS::EC2::TransitGateway} and {@code AWS::EC2::TransitGatewayRouteTable}. */
@ApplicationScoped
public class Ec2TransitGatewayCfnProvisioner implements CfnSnapshotUndo {

    private static final String GATEWAY = "AWS::EC2::TransitGateway";
    private static final String ROUTE_TABLE = "AWS::EC2::TransitGatewayRouteTable";
    /** What an update changes in place besides the tags. */
    private static final List<String> GATEWAY_SETTINGS = List.of("AutoAcceptSharedAttachments", "DnsSupport",
            "SecurityGroupReferencingSupport", "VpnEcmpSupport", "DefaultRouteTableAssociation",
            "AssociationDefaultRouteTableId", "DefaultRouteTablePropagation", "PropagationDefaultRouteTableId",
            "Description", "TransitGatewayCidrBlocks");
    private static final String SNAPSHOT = "__FlociTransitGatewayUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociTransitGatewayTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    @Inject
    public Ec2TransitGatewayCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(GATEWAY, ROUTE_TABLE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        String type = r.getResourceType();
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(type).readOnly());
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean exists = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        PropertyChanges changes = ctx.changes(type, props);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (exists && !changes.requiresReplacement()) {
            update(r, UpdatedProperties.of(type, given, changes, ctx), tags, ctx);
        } else {
            create(r, given, tags, ctx);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void create(StackResource r, JsonNode given, Map<String, String> tags, ProvisionContext ctx) {
        List<Tag> newTags = Ec2Tags.validatedTags(tags);
        if (GATEWAY.equals(r.getResourceType())) {
            createGateway(r, given, newTags, ctx);
            return;
        }
        r.setPhysicalId(ec2.createTransitGatewayRouteTable(ctx.region(), text(given, "TransitGatewayId"), newTags)
                .getTransitGatewayRouteTableId());
        r.getAttributes().put("TransitGatewayRouteTableId", r.getPhysicalId());
    }

    private void createGateway(StackResource r, JsonNode given, List<Tag> tags, ProvisionContext ctx) {
        String region = ctx.region();
        TransitGatewayOptions options = new TransitGatewayOptions();
        options.setAmazonSideAsn(given.has("AmazonSideAsn") ? given.path("AmazonSideAsn").longValue() : null);
        options.setMulticastSupport(text(given, "MulticastSupport"));
        options.setAutoAcceptSharedAttachments(text(given, "AutoAcceptSharedAttachments"));
        options.setDefaultRouteTableAssociation(text(given, "DefaultRouteTableAssociation"));
        options.setDefaultRouteTablePropagation(text(given, "DefaultRouteTablePropagation"));
        options.setDnsSupport(text(given, "DnsSupport"));
        options.setSecurityGroupReferencingSupport(text(given, "SecurityGroupReferencingSupport"));
        options.setVpnEcmpSupport(text(given, "VpnEcmpSupport"));
        options.setTransitGatewayCidrBlocks(texts(given.path("TransitGatewayCidrBlocks")));
        TransitGateway made = ec2.createTransitGateway(region, text(given, "Description"), options, tags);
        String id = made.getTransitGatewayId();
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
        r.getAttributes().put("TransitGatewayArn", made.getTransitGatewayArn());
        r.getAttributes().put("EncryptionSupportState", "disabled");
        // CreateTransitGateway has no member for the default route tables, which belong to a gateway that exists.
        TransitGatewayOptions tables = new TransitGatewayOptions();
        tables.setAssociationDefaultRouteTableId(text(given, "AssociationDefaultRouteTableId"));
        tables.setPropagationDefaultRouteTableId(text(given, "PropagationDefaultRouteTableId"));
        CfnRollback.guarded(r, ctx, true, () -> ec2.deleteTransitGateway(region, id), () -> { },
                () -> ec2.modifyTransitGateway(region, id, null, tables, List.of(), List.of()));
    }

    private void update(StackResource r, UpdatedProperties update, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        Runnable settle = GATEWAY.equals(r.getResourceType()) ? gatewayUpdate(region, id, update, snapshot) : () -> { };
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> current = Ec2Tags.current(ec2, region, id);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            settle.run();
            Ec2Tags.reconcileOwned(ec2, region, id, owned, tags, current);
        });
    }

    /** Notes in {@code snapshot} what the gateway has and returns the call that writes what the update changes. */
    private Runnable gatewayUpdate(String region, String id, UpdatedProperties update, ObjectNode snapshot) {
        TransitGatewayOptions options = new TransitGatewayOptions();
        options.setAutoAcceptSharedAttachments(written(update, "AutoAcceptSharedAttachments", "disable"));
        options.setDnsSupport(written(update, "DnsSupport", "enable"));
        options.setSecurityGroupReferencingSupport(written(update, "SecurityGroupReferencingSupport", "disable"));
        options.setVpnEcmpSupport(written(update, "VpnEcmpSupport", "enable"));
        // Going back to a default route table would route attachments anew, so these stay once the template drops them.
        options.setDefaultRouteTableAssociation(written(update, "DefaultRouteTableAssociation", null));
        options.setAssociationDefaultRouteTableId(written(update, "AssociationDefaultRouteTableId", null));
        options.setDefaultRouteTablePropagation(written(update, "DefaultRouteTablePropagation", null));
        options.setPropagationDefaultRouteTableId(written(update, "PropagationDefaultRouteTableId", null));
        String description = written(update, "Description", null);
        TransitGateway held = gateway(region, id);
        JsonNode blocks = update.given().path("TransitGatewayCidrBlocks");
        options.setTransitGatewayCidrBlocks(update.writes("TransitGatewayCidrBlocks") && blocks.isArray()
                ? texts(blocks) : List.copyOf(held.getOptions().getTransitGatewayCidrBlocks()));
        if (GATEWAY_SETTINGS.stream().noneMatch(update::writes)) {
            return () -> { };
        }
        snapshot.put("description", held.getDescription() == null ? "" : held.getDescription());
        snapshot.set("options", MAPPER.valueToTree(held.getOptions()));
        return () -> settleGateway(region, id, description, options);
    }

    /** The value of a property that the update changes, {@code byDefault} once it is dropped, else null. */
    private static String written(UpdatedProperties update, String name, String byDefault) {
        return update.writes(name) ? update.given().path(name).stringValue(byDefault) : null;
    }

    private void settleGateway(String region, String id, String description, TransitGatewayOptions options) {
        List<String> wanted = options.getTransitGatewayCidrBlocks();
        List<String> held = gateway(region, id).getOptions().getTransitGatewayCidrBlocks();
        ec2.modifyTransitGateway(region, id, description, options, without(wanted, held), without(held, wanted));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        // The malformed ones are stubs from before these types had a provisioner.
        if (GATEWAY.equals(resourceType)) {
            CfnDeletes.safeDelete("transit gateway", physicalId, () -> ec2.deleteTransitGateway(region, physicalId),
                    "InvalidTransitGatewayID.NotFound", "InvalidTransitGatewayID.Malformed");
        } else {
            CfnDeletes.safeDelete("transit gateway route table", physicalId,
                    () -> ec2.deleteTransitGatewayRouteTable(region, physicalId), "InvalidRouteTableID.NotFound",
                    "InvalidRouteTableId.Malformed");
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
        JsonNode options = snapshot.path("options");
        if (options.isObject()) {
            settleGateway(region, id, CfnRollback.snapshotText(snapshot, "description"),
                    MAPPER.treeToValue(options, TransitGatewayOptions.class));
        }
        Ec2Tags.restoreOwned(ec2, region, id, resource, TAG_KEYS_ATTR, snapshot);
    }

    private TransitGateway gateway(String region, String id) {
        return ec2.describeTransitGateways(region, List.of(id), Map.of()).getFirst();
    }

    private static String text(JsonNode given, String name) {
        return given.path(name).stringValue(null);
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNodes::asText).toList();
    }

    private static List<String> without(List<String> values, List<String> others) {
        return values.stream().filter(value -> !others.contains(value)).toList();
    }
}
