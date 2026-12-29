package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.services.ec2.model.VpcPeeringConnectionVpcInfo;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Provisions {@code AWS::EC2::VPCPeeringConnection}: requests the connection and accepts it. "If the requester and
 * acceptor VPCs are in the same account, the peering request is accepted without a peering role"; in another account
 * what is done on the accepter's side is done as {@code PeerRoleArn}
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-vpcpeeringconnection.html).
 */
@ApplicationScoped
public class Ec2VpcPeeringConnectionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::VPCPeeringConnection";
    private static final String SNAPSHOT_ATTR = "__FlociEc2VpcPeeringConnectionUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2VpcPeeringConnectionTagKeys";
    private static final String DNS_OPTION = "AllowDnsResolutionFromRemoteVpc";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;
    private final CfnResourceAccess access;

    public Ec2VpcPeeringConnectionCfnProvisioner(Ec2Service ec2, CfnResourceAccess access) {
        this.ec2 = ec2;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String stsRegion = ctx.resolveOptional(props, "AssumeRoleRegion");
        PeerRole role = new PeerRole(ctx.resolveOptional(props, "PeerRoleArn"),
                stsRegion != null ? stsRegion : ctx.region());
        if (update) {
            update(r, props, role, ctx);
        } else {
            create(r, props, role, ctx);
        }
        SettledValues.record(r, digest);
    }

    private void create(StackResource r, JsonNode props, PeerRole role, ProvisionContext ctx) {
        String region = ctx.region();
        String peerVpcId = ctx.resolveOptional(props, "PeerVpcId");
        if (peerVpcId == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter PeerVpcId", 400);
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<Tag> connectionTags = Ec2Tags.validatedTags(tags);
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String peerOwnerId = ctx.resolveOptional(props, "PeerOwnerId");
        String peerRegion = ctx.resolveOptional(props, "PeerRegion");
        Map<String, Object> members = new HashMap<>();
        members.put("VpcId", vpcId);
        members.put("PeerVpcId", peerVpcId);
        members.put("PeerOwnerId", peerOwnerId);
        members.put("PeerRegion", peerRegion);
        Ec2QueryForm.requireCreate("ec2:CreateVpcPeeringConnection", "vpc-peering-connection", members, connectionTags,
                ctx);
        VpcPeeringConnection made = ec2.createVpcPeeringConnection(region, vpcId, peerVpcId, peerOwnerId, peerRegion,
                connectionTags);
        String id = made.getVpcPeeringConnectionId();
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
        // No side can allow it in Floci: "disabled when neither side allows it".
        r.getAttributes().put("MultipathResilienceStatus", "disabled");
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        CfnRollback.guarded(r, ctx, true, () -> ec2.deleteVpcPeeringConnection(region, id), () -> { }, () -> {
            String accept = "ec2:AcceptVpcPeeringConnection";
            if (withinOneAccount(made)) {
                access.require(accept, MAPPER.createObjectNode().put("VpcPeeringConnectionId", id),
                        made.getAccepterVpcInfo().getRegion());
            }
            asAccepter(made, role, accept, Map.of(), acceptIn -> ec2.acceptVpcPeeringConnection(acceptIn, id));
            Boolean accepterDns = dnsOption(props, "PeerVpcPeeringConnectionOptions", ctx);
            Boolean requesterDns = dnsOption(props, "VpcPeeringConnectionOptions", ctx);
            requireOwnOptions(r, connection(region, id), accepterDns, requesterDns, ctx);
            settleOptions(region, id, role, accepterDns, requesterDns);
        });
    }

    private void update(StackResource r, JsonNode props, PeerRole role, ProvisionContext ctx) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        VpcPeeringConnection held = connection(region, id);
        // What the update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = ctx.written(TYPE, props);
        Boolean accepterDns = dnsOption(written, "PeerVpcPeeringConnectionOptions", ctx);
        Boolean requesterDns = dnsOption(written, "VpcPeeringConnectionOptions", ctx);
        requireOwnOptions(r, held, accepterDns, requesterDns, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> currentTags = Ec2Tags.current(ec2, region, id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", id)
                .put("roleArn", role.arn()).put("stsRegion", role.stsRegion())
                .put("accepterDns", held.isAccepterAllowRemoteVpcDnsResolution())
                .put("requesterDns", held.isRequesterAllowRemoteVpcDnsResolution());
        Ec2Tags.snapshotOwned(snapshot, owned, tags, currentTags, r.getAttributes().get(TAG_KEYS_ATTR));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            settleOptions(region, id, role, accepterDns, requesterDns);
            if (!ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2, region, id, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags),
                        currentTags);
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        });
    }

    /** Asks for the changes {@link #settleOptions} makes in this account; the peer's role is asked for its own. */
    private static void requireOwnOptions(StackResource r, VpcPeeringConnection held, Boolean accepterDns,
                                          Boolean requesterDns, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        if (accepterDns != null && accepterDns != held.isAccepterAllowRemoteVpcDnsResolution()
                && withinOneAccount(held)) {
            request.putObject("AccepterPeeringConnectionOptions").put(DNS_OPTION, accepterDns);
        }
        if (requesterDns != null && requesterDns != held.isRequesterAllowRemoteVpcDnsResolution()) {
            request.putObject("RequesterPeeringConnectionOptions").put(DNS_OPTION, requesterDns);
        }
        if (!request.isEmpty()) {
            ctx.requireCall(r, "ec2:ModifyVpcPeeringConnectionOptions",
                    request.put("VpcPeeringConnectionId", held.getVpcPeeringConnectionId()));
        }
    }

    /**
     * Writes only what differs, so that an undo asks the accepter's account for nothing it had already refused. Null
     * leaves a side as it is.
     */
    private void settleOptions(String region, String id, PeerRole role, Boolean accepterDns, Boolean requesterDns) {
        VpcPeeringConnection held = connection(region, id);
        if (accepterDns != null && accepterDns != held.isAccepterAllowRemoteVpcDnsResolution()) {
            asAccepter(held, role, "ec2:ModifyVpcPeeringConnectionOptions",
                    Map.of("AccepterPeeringConnectionOptions." + DNS_OPTION, accepterDns.toString()),
                    peerRegion -> ec2.modifyVpcPeeringConnectionOptions(peerRegion, id, accepterDns, null));
        }
        if (requesterDns != null && requesterDns != held.isRequesterAllowRemoteVpcDnsResolution()) {
            ec2.modifyVpcPeeringConnectionOptions(region, id, null, requesterDns);
        }
    }

    /** Runs {@code call} with the accepter's Region, in its account, where the role has to be allowed the request. */
    private void asAccepter(VpcPeeringConnection connection, PeerRole role, String operation,
                            Map<String, String> parameters, Consumer<String> call) {
        VpcPeeringConnectionVpcInfo accepter = connection.getAccepterVpcInfo();
        if (withinOneAccount(connection)) {
            call.accept(accepter.getRegion());
            return;
        }
        if (role.arn() == null) {
            throw new AwsException("ValidationError", "PeerRoleArn is required: VPC " + accepter.getVpcId()
                    + " belongs to account " + accepter.getOwnerId() + ".", 400);
        }
        Map<String, String> form = new HashMap<>(parameters);
        form.put("VpcPeeringConnectionId", connection.getVpcPeeringConnectionId());
        String account = access.requireAs(role.arn(), role.stsRegion(), operation, form, accepter.getRegion());
        RequestScopes.callAsService(account, accepter.getRegion(), () -> {
            call.accept(accepter.getRegion());
            return null;
        });
    }

    private static boolean withinOneAccount(VpcPeeringConnection connection) {
        return connection.getAccepterVpcInfo().getOwnerId().equals(connection.getRequesterVpcInfo().getOwnerId());
    }

    private static Boolean dnsOption(JsonNode props, String name, ProvisionContext ctx) {
        return ctx.resolveOptionalBoolean(ctx.engine().resolveNodeOmittingNoValue(props.path(name)), DNS_OPTION);
    }

    private VpcPeeringConnection connection(String region, String id) {
        return ec2.describeVpcPeeringConnections(region, List.of(id), Map.of()).stream().findFirst()
                .orElseThrow(() -> new AwsException("InvalidVpcPeeringConnectionID.NotFound",
                        "The VPC peering connection ID '" + id + "' does not exist", 400));
    }

    private void undoInPlace(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        String id = CfnRollback.snapshotText(before, "id");
        if (!CfnRollback.takeTagsAlone(before)) {
            PeerRole role = new PeerRole(CfnRollback.snapshotText(before, "roleArn"),
                    CfnRollback.snapshotText(before, "stsRegion"));
            settleOptions(region, id, role, before.path("accepterDns").booleanValue(),
                    before.path("requesterDns").booleanValue());
        }
        Ec2Tags.restoreOwned(ec2, region, id, r, TAG_KEYS_ATTR, before);
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    /** The role that acts in the accepter's account, null within one account, and the Region it is assumed in. */
    private record PeerRole(String arn, String stsRegion) { }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("VPC peering connection", physicalId,
                () -> ec2.deleteVpcPeeringConnection(region, physicalId), "InvalidVpcPeeringConnectionID.NotFound");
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
