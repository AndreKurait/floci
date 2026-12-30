package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkAclAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for the EC2 network ACL family: {@code AWS::EC2::NetworkAcl},
 * {@code AWS::EC2::NetworkAclEntry} and {@code AWS::EC2::SubnetNetworkAclAssociation}.
 * All scalar entry properties (including {@code RuleNumber}, {@code Egress} and the
 * {@code PortRange} bounds) resolve through the template engine, so intrinsics like
 * {@code Ref}/{@code Fn::Sub} in any of them work.
 *
 * <p>The {@code Tags} of a network ACL live in the EC2 tag store, as a {@code CreateNetworkAcl}
 * TagSpecification's do. An update reconciles the keys the template owns on the reused ACL and keeps
 * a tag added outside the stack, as AWS does. What an update changes is recorded in
 * {@link CfnRollback#NETWORK_ACL_UPDATE_SNAPSHOT_ATTR}, so a stack update that fails on a later
 * resource puts the touched keys back. Another {@code VpcId} makes another ACL, as does one that is gone, and
 * the old one is deleted once the stack update is done.
 *
 * <p>An entry is keyed by its ACL, rule number and direction, so a changed {@code NetworkAclId},
 * {@code RuleNumber} or {@code Egress} writes a new entry, and the engine deletes the old one once the update
 * commits, or the new one when a later resource fails the update. A key another entry holds is refused
 * with {@code NetworkAclEntryAlreadyExists}, as AWS does, unless it is the key this resource already holds: so
 * renumbering rules onto each other's numbers, or a new entry on the number one of them leaves, fails the
 * update instead of overwriting an entry.
 *
 * <p>An update of a subnet association moves the subnet onto the new ACL and records the ACL the
 * subnet was on in {@link CfnRollback#NETWORK_ACL_ASSOCIATION_UPDATE_SNAPSHOT_ATTR}. A rollback puts
 * the subnet back on that ACL rather than on the VPC's default one, which allows all traffic.
 */
@ApplicationScoped
public class Ec2NetworkAclCfnProvisioner implements CfnResourceProvisioner {

    private static final String NETWORK_ACL = "AWS::EC2::NetworkAcl";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SUBNET_ASSOCIATION = "AWS::EC2::SubnetNetworkAclAssociation";
    private static final String REPLACE_ASSOCIATION = "ec2:ReplaceNetworkAclAssociation";
    private static final String SNAPSHOT_ATTR = CfnRollback.NETWORK_ACL_UPDATE_SNAPSHOT_ATTR;
    private static final String ASSOCIATION_SNAPSHOT_ATTR = CfnRollback.NETWORK_ACL_ASSOCIATION_UPDATE_SNAPSHOT_ATTR;

    /** The tag keys the last deployment wrote, as {@link Ec2Tags#recordKeys} records them. */
    static final String TAG_KEYS_ATTR = "__FlociEc2NetworkAclTagKeys";

    private final Ec2Service ec2Service;

    @Inject
    public Ec2NetworkAclCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::EC2::NetworkAcl", "AWS::EC2::NetworkAclEntry",
                "AWS::EC2::SubnetNetworkAclAssociation");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        switch (r.getResourceType()) {
            case NETWORK_ACL -> provisionNetworkAcl(r, props, ctx);
            case "AWS::EC2::NetworkAclEntry" -> provisionNetworkAclEntry(r, props, ctx);
            case "AWS::EC2::SubnetNetworkAclAssociation" -> provisionSubnetNetworkAclAssociation(r, props, ctx);
            default -> throw new IllegalStateException(
                    "Ec2NetworkAclCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        try {
            switch (resourceType) {
                case NETWORK_ACL -> ec2Service.deleteNetworkAcl(region, physicalId);
                case "AWS::EC2::NetworkAclEntry" -> deleteNetworkAclEntry(physicalId, region);
                case "AWS::EC2::SubnetNetworkAclAssociation" -> deleteSubnetNetworkAclAssociation(physicalId, region);
                default -> { }
            }
        } catch (AwsException e) {
            // Already gone (or already moved back): deleting a deleted resource is not an error.
            if (!e.getErrorCode().contains("NotFound")) {
                throw e;
            }
        }
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(ASSOCIATION_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(ASSOCIATION_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Undoes what the failed update recorded: for a network ACL, deletes the one it made or puts
     * back the tag keys it touched on the reused one; for a subnet association, puts the subnet back
     * on the ACL it was on. Without a snapshot the update changed nothing. A network ACL entry whose key
     * changed has the entry it wrote under the new key deleted, and the one it had stays; one whose key
     * did not change keeps the default, and the engine replays its previous properties.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (SUBNET_ASSOCIATION.equals(resource.getResourceType())) {
            return rollbackSubnetAssociation(resource);
        }
        boolean replaced = ReplacementCleanup.rollback(resource, this::delete);
        if (replaced || !NETWORK_ACL.equals(resource.getResourceType())) {
            return replaced;
        }
        undoInPlace(resource);
        return true;
    }

    private void provisionNetworkAcl(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String vpcId = ctx.resolveOptional(props, "VpcId");
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        // Every tag rule CreateTags applies (reserved keys, lengths, the count limit) is checked
        // before anything is created, so a bad tag fails the resource before an ACL exists.
        Ec2Service.validateNewResourceTags(Ec2Tags.validatedTags(desiredTags));
        // The ownership record this deployment replaces, kept in the rollback snapshot, since the
        // rollback walker keeps the attempted resource's attributes.
        String priorTagKeys = r.getAttributes().get(TAG_KEYS_ATTR);
        // An update re-invokes provision with the prior physical id. Creating unconditionally
        // would mint a second ACL and orphan the first permanently, so reuse the one this stack
        // already made; only create when it is absent, meaning a first execution or one removed
        // out of band, or when it is in another VPC than the template's, which an ACL never leaves.
        String existingId = r.getPhysicalId();
        NetworkAcl existing = existingId == null || existingId.isBlank() ? null
                : ec2Service.describeNetworkAcls(region, List.of(existingId), Map.of())
                        .stream().findFirst().orElse(null);
        if (existing != null && (vpcId == null || vpcId.equals(existing.getVpcId()))) {
            r.getAttributes().put("Id", existingId);
            // Only the keys the last deployment wrote are the stack's to remove.
            Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                snapshotTags(r, region, existingId, owned, desiredTags, priorTagKeys);
                Ec2Tags.reconcileOwned(ec2Service, region, existingId, MovedTags.dropped(owned, desiredTags),
                        ctx.givenTags(r, desiredTags));
            });
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
            return;
        }
        ctx.requireCreate(r, props, existing != null);
        NetworkAcl acl = ec2Service.createNetworkAcl(region, vpcId);
        String aclId = acl.getNetworkAclId();
        r.setPhysicalId(aclId);
        r.getAttributes().put("Id", aclId);
        // A tag write that still fails deletes the new ACL rather than leaving it outside the stack.
        CfnRollback.guarded(r, ctx, true, () -> ec2Service.deleteNetworkAcl(region, aclId), () -> { },
                () -> Ec2Tags.reconcileOwned(ec2Service, region, aclId, Set.of(), desiredTags));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
    }

    /**
     * Records what the update is about to change on a reused ACL, only when a value or the owned key
     * set changes, so an unchanged reuse leaves no snapshot.
     */
    private void snapshotTags(StackResource r, String region, String aclId, Set<String> owned,
                              Map<String, String> desiredTags, String priorTagKeys) {
        Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, aclId);
        if (!Ec2Tags.changesOwned(owned, desiredTags, currentTags)) {
            return;
        }
        ObjectNode prior = MAPPER.createObjectNode();
        prior.put("region", region);
        prior.put("networkAclId", aclId);
        Ec2Tags.snapshotOwned(prior, owned, desiredTags, currentTags, priorTagKeys);
        r.getAttributes().put(SNAPSHOT_ATTR, prior.toString());
    }

    /**
     * Puts the touched keys of a reused ACL and its ownership record back from the snapshot. The
     * snapshot is removed only after the restore succeeds, so a failed one keeps it for the rollback
     * walker's retry.
     */
    private void undoInPlace(StackResource r) {
        JsonNode prior = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (prior == null) {
            return;
        }
        Ec2Tags.restoreOwned(ec2Service, JsonNodes.asText(prior.path("region")),
                JsonNodes.asText(prior.path("networkAclId")), r, TAG_KEYS_ATTR, prior);
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void provisionNetworkAclEntry(StackResource r, JsonNode props, ProvisionContext ctx) {
        String aclId = ctx.resolveOptional(props, "NetworkAclId");
        Integer ruleNumberValue = ctx.resolveOptionalInt(props, "RuleNumber");
        int ruleNumber = ruleNumberValue != null ? ruleNumberValue : 100;
        boolean egress = Boolean.parseBoolean(ctx.resolveOptional(props, "Egress"));
        JsonNode portRange = props != null && props.hasNonNull("PortRange") ? props.get("PortRange") : null;
        Integer from = ctx.resolveOptionalInt(portRange, "From");
        Integer to = ctx.resolveOptionalInt(portRange, "To");
        JsonNode icmp = props != null && props.hasNonNull("Icmp") ? props.get("Icmp") : null;
        String givenProtocol = ctx.resolveOptional(props, "Protocol");
        String protocol = givenProtocol != null ? givenProtocol : "-1";
        String ruleAction = ctx.resolveOptional(props, "RuleAction");
        String cidrBlock = ctx.resolveOptional(props, "CidrBlock");
        String ipv6CidrBlock = ctx.resolveOptional(props, "Ipv6CidrBlock");
        Integer icmpType = ctx.resolveOptionalInt(icmp, "Type");
        Integer icmpCode = ctx.resolveOptionalInt(icmp, "Code");
        String entryId = aclId + "|" + ruleNumber + "|" + (egress ? "egress" : "ingress");
        // Only an entry that already holds this key rewrites it. Any other write, a create or an update that
        // changes the key, makes a new entry beside the old one, which goes only once the update commits, so a key
        // that is taken is refused as CreateNetworkAclEntry refuses it: replacing the entry there would overwrite
        // one the stack still has, and the cleanup of the old key would then delete the new one.
        boolean holdsKey = ctx.isUpdate() && entryId.equals(ctx.priorPhysicalId());
        if (holdsKey && ctx.restoresPrevious()) {
            ec2Service.restoreNetworkAclEntry(ctx.region(), aclId, ruleNumber, protocol, ruleAction, egress, cidrBlock,
                    ipv6CidrBlock, icmpType, icmpCode, from, to);
        } else {
            // RuleNumber, Egress and NetworkAclId are the createOnly key, so re-provisioning the same key is an
            // update. replace=false would raise NetworkAclEntryAlreadyExists on every stack update.
            ec2Service.createNetworkAclEntry(ctx.region(), aclId, ruleNumber, protocol, ruleAction, egress, cidrBlock,
                    ipv6CidrBlock, icmpType, icmpCode, from, to, holdsKey);
        }
        r.setPhysicalId(entryId);
        // Id is the type's primaryIdentifier and its only readOnlyProperty, so Fn::GetAtt Id must
        // agree with what Ref returns. Without it the reference resolves to the literal
        // "LogicalId.Id", which reads as a successful lookup.
        r.getAttributes().put("Id", entryId);
    }

    private void provisionSubnetNetworkAclAssociation(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String subnetId = ctx.resolveOptional(props, "SubnetId");
        String aclId = ctx.resolveOptional(props, "NetworkAclId");
        r.getAttributes().remove(ASSOCIATION_SNAPSHOT_ATTR);
        Map<String, String> before = new HashMap<>(r.getAttributes());
        // CFN semantics: move the subnet from its current (default) ACL onto the
        // given one. Find the subnet's live association, then replace it.
        NetworkAclAssociation live = liveAssociation(region, subnetId);
        if (live == null) {
            throw new IllegalStateException(
                    "No network ACL association found for subnet " + subnetId);
        }
        ObjectNode snapshot = ctx.isUpdate() ? associationSnapshot(region, ctx.priorPhysicalId(), live) : null;
        String standing = live.getNetworkAclAssociationId();
        String formerAclId = live.getNetworkAclId();
        // The template names the subnet, and the request the association it has now, which only EC2 knows.
        ctx.requireUpdateCall(r, REPLACE_ASSOCIATION, replaceAssociation(standing, aclId));
        NetworkAclAssociation assoc = ec2Service.replaceNetworkAclAssociation(region, standing, aclId);
        if (!formerAclId.equals(aclId)) {
            ctx.undoneBy(r, REPLACE_ASSOCIATION, replaceAssociation(assoc.getNetworkAclAssociationId(), formerAclId));
        }
        r.setPhysicalId(assoc.getNetworkAclAssociationId());
        r.getAttributes().put("AssociationId", assoc.getNetworkAclAssociationId());
        if (snapshot != null) {
            r.getAttributes().put(ASSOCIATION_SNAPSHOT_ATTR, snapshot.toString());
        }
        // An association never changes its subnet. The one of the former subnet stays until the cleanup, which
        // puts that subnet back on its VPC's default ACL.
        String priorSubnetId = snapshot == null ? null : CfnRollback.snapshotText(snapshot, "priorSubnetId");
        ReplacementCleanup.record(r, ctx, before, priorSubnetId != null && !priorSubnetId.equals(subnetId));
    }

    private static ObjectNode replaceAssociation(String associationId, String aclId) {
        return MAPPER.createObjectNode().put("AssociationId", associationId).put("NetworkAclId", aclId);
    }

    /** The subnet's live association, in whichever ACL holds it, or null when the subnet has none. */
    private NetworkAclAssociation liveAssociation(String region, String subnetId) {
        if (subnetId == null) {
            return null;
        }
        return ec2Service.describeNetworkAcls(region, List.of(), Map.of()).stream()
                .flatMap(acl -> acl.getAssociations().stream())
                .filter(a -> subnetId.equals(a.getSubnetId()))
                .findFirst()
                .orElse(null);
    }

    /**
     * What an update is about to change: the subnet it moves and the ACL that subnet is on, and the
     * association the stack named before with the subnet it belonged to. The two subnets differ when
     * the update points the association at another subnet, which leaves the first one where it was.
     */
    private ObjectNode associationSnapshot(String region, String priorAssociationId, NetworkAclAssociation live) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("subnetId", live.getSubnetId());
        snapshot.put("networkAclId", live.getNetworkAclId());
        if (priorAssociationId != null) {
            snapshot.put("priorAssociationId", priorAssociationId);
            String priorSubnetId = priorAssociationId.equals(live.getNetworkAclAssociationId())
                    ? live.getSubnetId() : subnetOf(region, priorAssociationId);
            if (priorSubnetId != null) {
                snapshot.put("priorSubnetId", priorSubnetId);
            }
        }
        return snapshot;
    }

    private String subnetOf(String region, String associationId) {
        return ec2Service.describeNetworkAcls(region, List.of(),
                        Map.of("association.network-acl-association-id", List.of(associationId))).stream()
                .flatMap(acl -> acl.getAssociations().stream())
                .filter(a -> associationId.equals(a.getNetworkAclAssociationId()))
                .map(NetworkAclAssociation::getSubnetId)
                .findFirst()
                .orElse(null);
    }

    /**
     * Puts the subnet the update moved back on the ACL it was on, and names the association the stack
     * had. Moving a subnet mints a new association id, so when the update kept the subnet the stack's
     * old id is gone and the resource names the one the move back creates. A move back that fails
     * keeps the snapshot for the rollback walker's retry, which finds the subnet on the right ACL
     * once an earlier attempt got through.
     */
    private boolean rollbackSubnetAssociation(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, ASSOCIATION_SNAPSHOT_ATTR);
        if (snapshot == null) {
            ReplacementCleanup.rollback(resource, this::delete);
            return true;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        String subnetId = CfnRollback.snapshotText(snapshot, "subnetId");
        String aclId = CfnRollback.snapshotText(snapshot, "networkAclId");
        String priorSubnetId = CfnRollback.snapshotText(snapshot, "priorSubnetId");
        String named = CfnRollback.snapshotText(snapshot, "priorAssociationId");
        NetworkAclAssociation live = liveAssociation(region, subnetId);
        if (live != null) {
            String current = live.getNetworkAclAssociationId();
            if (!aclId.equals(live.getNetworkAclId())) {
                current = ec2Service.replaceNetworkAclAssociation(region, current, aclId)
                        .getNetworkAclAssociationId();
            }
            if (subnetId.equals(priorSubnetId)) {
                named = current;
            }
        }
        resource.getAttributes().remove(ASSOCIATION_SNAPSHOT_ATTR);
        if (!ReplacementCleanup.rollback(resource, this::delete) && named != null) {
            resource.setPhysicalId(named);
            resource.getAttributes().put("AssociationId", named);
        }
        return true;
    }

    /** Physical id format: {@code <aclId>|<ruleNumber>|<egress|ingress>} (set in provision). */
    private void deleteNetworkAclEntry(String physicalId, String region) {
        String[] parts = physicalId != null ? physicalId.split("\\|") : new String[0];
        if (parts.length != 3) {
            return;
        }
        ec2Service.deleteNetworkAclEntry(region, parts[0], Integer.parseInt(parts[1]),
                "egress".equals(parts[2]));
    }

    /**
     * CFN semantics for deleting a SubnetNetworkAclAssociation: the subnet reverts to its
     * VPC's default network ACL. Locate the ACL currently holding the association, then
     * replace the association with the default ACL of the same VPC.
     */
    private void deleteSubnetNetworkAclAssociation(String physicalId, String region) {
        NetworkAcl holder = ec2Service.describeNetworkAcls(region, List.of(),
                        Map.of("association.network-acl-association-id", List.of(physicalId)))
                .stream().findFirst().orElse(null);
        if (holder == null) {
            return; // association already gone
        }
        if (holder.isDefault()) {
            return; // already on the default ACL, nothing to revert
        }
        NetworkAcl defaultAcl = ec2Service.describeNetworkAcls(region, List.of(),
                        Map.of("vpc-id", List.of(holder.getVpcId()), "default", List.of("true")))
                .stream().findFirst().orElse(null);
        if (defaultAcl == null) {
            return;
        }
        ec2Service.replaceNetworkAclAssociation(region, physicalId, defaultAcl.getNetworkAclId());
    }
}
