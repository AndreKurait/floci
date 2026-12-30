package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VpcEncryptionControlService;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for {@code AWS::EC2::VPC}.
 *
 * <p>Property and attribute contract follows
 * https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/aws-resource-ec2-vpc.html:
 * {@code CidrBlock}, {@code Ipv4IpamPoolId}, {@code Ipv4NetmaskLength} and {@code VpcEncryptionControl} are
 * create-only and a change replaces the VPC, one that has its block from a pool as well; {@code InstanceTenancy} is
 * applied in place only for the {@code dedicated} to {@code default} direction AWS allows, any
 * other change replaces; {@code EnableDnsSupport}, {@code EnableDnsHostnames} and {@code Tags} are
 * applied in place on every provision. {@code Ref} is the VPC id; {@code Fn::GetAtt} exposes
 * VpcId, CidrBlock, CidrBlockAssociations, DefaultNetworkAcl, DefaultSecurityGroup and
 * Ipv6CidrBlocks.
 *
 * <p>Tags are reconciled to the template's {@code Tags} the way {@link Ec2Tags} does for the
 * instance and security-group provisioners: a key the last deployment wrote that the template
 * dropped is deleted, and a tag added outside the stack is kept, as on AWS.
 *
 * <p>A replacement leaves the displaced VPC to the {@link ReplacementCleanup} record: it is deleted
 * once the update commits, or the resource is pointed back at it when a later resource fails the
 * update and it rolls back. An in-place change to a reused VPC is snapshotted before it is written
 * (tenancy, the DNS attributes and the tag keys it touches), so the same rollback puts them back; a
 * provision that fails mid-way restores its own snapshot before the failure propagates. The stack
 * delete removes the VPC; it tolerates only {@code InvalidVpcID.NotFound}, so a VPC that still has
 * dependents outside the stack fails the delete with {@code DependencyViolation}, as on AWS.
 */
@ApplicationScoped
public class Ec2VpcCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::VPC";
    private static final String DEFAULT_TENANCY = "default";
    private static final String DEDICATED_TENANCY = "dedicated";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /**
     * What an in-place update changed on a reused VPC, recorded before the change so a stack
     * rollback can put it back, or, for a replacement, the tag-key record it replaced. Internal,
     * like the other {@code __Floci} attributes.
     */
    static final String IN_PLACE_PRIOR_ATTR = "__FlociEc2VpcPrior";
    /** The tag keys the last deployment wrote, as {@link Ec2Tags#recordKeys} records them. */
    static final String TAG_KEYS_ATTR = "__FlociEc2VpcTagKeys";
    private static final Ec2IpamService.WantedBlock NO_IPV6_BLOCK = new Ec2IpamService.WantedBlock(null, null, null);

    private final Ec2Service ec2Service;
    private final Ec2IpamService ipams;
    private final Ec2VpcEncryptionControlService encryptionControls;

    @Inject
    public Ec2VpcCfnProvisioner(Ec2Service ec2Service, Ec2IpamService ipams,
                                Ec2VpcEncryptionControlService encryptionControls) {
        this.ec2Service = ec2Service;
        this.ipams = ipams;
        this.encryptionControls = encryptionControls;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of("AWS::EC2::VPC", Set.of("CidrBlockAssociations", "Ipv6CidrBlocks"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String cidr = ctx.resolveOptional(props, "CidrBlock");
        Ec2IpamService.WantedBlock ofPool = new Ec2IpamService.WantedBlock(cidr,
                ctx.resolveOptionalWritten(props, "Ipv4IpamPoolId"), ctx.resolveOptionalInt(props, "Ipv4NetmaskLength"));
        if (!ofPool.ofPool() && (cidr == null || cidr.isBlank())) {
            throw new AwsException("ValidationError", TYPE + " requires CidrBlock or Ipv4IpamPoolId", 400);
        }
        String tenancy = ctx.resolveOptional(props, "InstanceTenancy");
        String desiredTenancy = tenancy == null || tenancy.isBlank() ? DEFAULT_TENANCY : tenancy;
        // AWS defaults for a non-default VPC: DnsSupport on, DnsHostnames off. A template that
        // omits the property (or resolves it to AWS::NoValue, which the engine renders blank) gets
        // the default, as CloudFormation applies it on every update too. Every property resolves
        // before the VPC exists, so a resolution failure cannot leave a VPC outside the guard.
        boolean declaredDnsSupport = Boolean.parseBoolean(ctx.resolveOrDefault(props, "EnableDnsSupport", "true"));
        boolean declaredDnsHostnames = Boolean.parseBoolean(
                ctx.resolveOrDefault(props, "EnableDnsHostnames", "false"));
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        JsonNode encryptionControl = props == null ? null
                : ctx.engine().resolveNode(props.get("VpcEncryptionControl"));
        Vpc reconciled = needsAnotherVpc(ofPool, props, ctx) ? null
                : existingVpcToReconcile(ctx.isUpdate() ? ctx.priorPhysicalId() : null, cidr, desiredTenancy, region);
        boolean reused = reconciled != null;
        // An attribute the update leaves keeps the value the VPC has: it may have been changed outside the stack since.
        boolean dnsSupport = reused && ctx.leaves(r.getResourceType(), props, "EnableDnsSupport")
                ? reconciled.isEnableDnsSupport() : declaredDnsSupport;
        boolean dnsHostnames = reused && ctx.leaves(r.getResourceType(), props, "EnableDnsHostnames")
                ? reconciled.isEnableDnsHostnames() : declaredDnsHostnames;
        // Only the keys the last deployment wrote are the stack's to remove; a new VPC has no tags.
        String priorTagKeys = r.getAttributes().get(TAG_KEYS_ATTR);
        Set<String> ownedTags = reused ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        Ec2VpcEncryptionControlService.Settings encryption = reused || encryptionControl == null
                || encryptionControl.isNull() ? null
                : Ec2VpcEncryptionControlCfnProvisioner.settings(encryptionControl, "");
        if (encryption != null) {
            Ec2VpcEncryptionControlService.requireValidForNewVpc(encryption);
        }
        if (!reused) {
            ctx.requireCreate(r, props, ctx.isUpdate()
                    && !ec2Service.describeVpcs(region, List.of(ctx.priorPhysicalId()), Map.of()).isEmpty());
        }
        Vpc vpc = reused ? reconciled : ofPool.ofPool() ? ipams.createVpc(region, ofPool, NO_IPV6_BLOCK, false,
                desiredTenancy, desiredTags.entrySet().stream().map(tag -> new Tag(tag.getKey(), tag.getValue())).toList())
                : ec2Service.createVpc(region, cidr, false, false, desiredTenancy);
        String vpcId = vpc.getVpcId();
        r.setPhysicalId(vpcId);
        r.getAttributes().put("VpcId", vpcId);

        CfnRollback.guarded(r, ctx, !reused, () -> ec2Service.deleteVpc(region, vpcId), () -> undoInPlace(r), () -> {
            if (reused) {
                snapshotInPlace(r, ctx, vpc, desiredTenancy, dnsSupport, dnsHostnames, ownedTags, desiredTags,
                        priorTagKeys);
            }
            if (reused && isDedicatedToDefault(vpc, desiredTenancy)) {
                ec2Service.modifyVpcTenancy(region, vpcId, desiredTenancy);
            }
            // CreateVpc takes the tags, so on AWS the request that sets an attribute after it finds them and a policy
            // on aws:ResourceTag decides that request by them: the tags go on before it is asked for.
            if (!reused || !ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2Service, region, vpcId, MovedTags.dropped(ownedTags, desiredTags),
                        reused ? ctx.givenTags(r, desiredTags) : desiredTags);
            }
            if (!reused) {
                requireDnsAttributes(r, vpc, dnsSupport, dnsHostnames, ctx);
                if (encryption != null) {
                    ctx.requireCall(r, "ec2:CreateVpcEncryptionControl",
                            MAPPER.createObjectNode().put("VpcId", vpcId));
                }
                encryptionControls.startVpc(region, vpcId, encryption, Ec2Tags.validatedTags(desiredTags));
            }
            ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsSupport", String.valueOf(dnsSupport));
            ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsHostnames", String.valueOf(dnsHostnames));
        });
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
        if (!reused && ctx.isUpdate()) {
            // A replacement's rollback names the prior VPC again with its public attributes; the
            // tag-key record it owns goes back from here.
            ObjectNode replaced = MAPPER.createObjectNode();
            replaced.put("replaced", true);
            replaced.put("tagKeys", priorTagKeys);
            r.getAttributes().put(IN_PLACE_PRIOR_ATTR, replaced.toString());
        }

        if (vpc.getCidrBlock() != null) {
            r.getAttributes().put("CidrBlock", vpc.getCidrBlock());
        }
        r.getAttributes().put("CidrBlockAssociations", vpc.getCidrBlockAssociationSet().stream()
                .map(VpcCidrBlockAssociation::getAssociationId)
                .collect(Collectors.joining(",")));
        r.getAttributes().put("Ipv6CidrBlocks", vpc.getIpv6CidrBlockAssociationSet().stream()
                .map(VpcIpv6CidrBlockAssociation::getIpv6CidrBlock)
                .collect(Collectors.joining(",")));
        // Fn::GetAtt DefaultSecurityGroup: CDK's Custom::VpcRestrictDefaultSG handler
        // depends on it resolving to the VPC's default security group id.
        ec2Service.describeSecurityGroups(region, List.of(), List.of("default"), Map.of()).stream()
                .filter(sg -> vpcId.equals(sg.getVpcId()))
                .findFirst()
                .ifPresent(sg -> r.getAttributes().put("DefaultSecurityGroup", sg.getGroupId()));
        ec2Service.describeNetworkAcls(region, List.of(),
                        Map.of("vpc-id", List.of(vpcId), "default", List.of("true"))).stream()
                .map(NetworkAcl::getNetworkAclId)
                .findFirst()
                .ifPresent(aclId -> r.getAttributes().put("DefaultNetworkAcl", aclId));
    }

    /**
     * Whether the update gives the VPC its block in another way, which is another VPC even if the block is the same, or
     * another encryption control, which only a new VPC takes.
     */
    private static boolean needsAnotherVpc(Ec2IpamService.WantedBlock ofPool, JsonNode props, ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes(TYPE, props);
        return Stream.of("Ipv4IpamPoolId", "Ipv4NetmaskLength", "VpcEncryptionControl", "CidrBlock")
                .filter(property -> ofPool.ofPool() || !property.equals("CidrBlock"))
                .map(changes::kindOf)
                .anyMatch(kind -> kind != null && kind != PropertyChanges.Kind.UNCHANGED);
    }

    /** Requires the requests that give a new VPC what CreateVpc has no member for, each one attribute. */
    private static void requireDnsAttributes(StackResource r, Vpc vpc, boolean dnsSupport, boolean dnsHostnames,
                                             ProvisionContext ctx) {
        if (dnsSupport != vpc.isEnableDnsSupport()) {
            requireAttribute(r, vpc, "EnableDnsSupport", dnsSupport, ctx);
        }
        if (dnsHostnames != vpc.isEnableDnsHostnames()) {
            requireAttribute(r, vpc, "EnableDnsHostnames", dnsHostnames, ctx);
        }
    }

    private static void requireAttribute(StackResource r, Vpc vpc, String attribute, boolean value,
                                         ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode().put("VpcId", vpc.getVpcId());
        request.putObject(attribute).put("Value", value);
        ctx.requireCall(r, "ec2:ModifyVpcAttribute", request);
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

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record: the displaced VPC was never touched. A
     * reused VPC that an update changed in place is put back from the snapshot taken before the
     * change; the snapshot is removed only after the restore succeeds, so a restore that throws
     * keeps it for a ContinueUpdateRollback retry. Without either, the update changed nothing
     * about the VPC.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode prior = CfnRollback.updateSnapshot(resource, IN_PLACE_PRIOR_ATTR);
        if (prior != null && JsonNodes.asBoolean(prior.path("replaced"), false)) {
            // Put back before the replacement's delete, which can throw after the prior VPC is named
            // again.
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, prior);
        }
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            resource.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
            return true;
        }
        undoInPlace(resource);
        return true;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        CfnDeletes.safeDelete("VPC", physicalId, () -> ec2Service.deleteVpc(region, physicalId), "InvalidVpcID.NotFound");
    }

    /**
     * Records what the update is about to change on a reused VPC, only when something differs: an
     * unchanged reuse leaves no snapshot and rolls back as complete. The tags come from
     * DescribeTags, the same source {@link Ec2Tags#reconcileOwned} compares against.
     */
    private void snapshotInPlace(StackResource r, ProvisionContext ctx, Vpc vpc, String desiredTenancy,
                                 boolean dnsSupport, boolean dnsHostnames, Set<String> ownedTags,
                                 Map<String, String> desiredTags, String priorTagKeys) {
        String region = ctx.region();
        Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, vpc.getVpcId());
        boolean tenancyChanges = isDedicatedToDefault(vpc, desiredTenancy);
        boolean changed = tenancyChanges
                || vpc.isEnableDnsSupport() != dnsSupport
                || vpc.isEnableDnsHostnames() != dnsHostnames
                || Ec2Tags.changesOwned(ownedTags, desiredTags, currentTags);
        if (!changed) {
            return;
        }
        ObjectNode prior = MAPPER.createObjectNode();
        prior.put("region", region);
        prior.put("vpcId", vpc.getVpcId());
        if (tenancyChanges) {
            prior.put("instanceTenancy", vpc.getInstanceTenancy());
        }
        prior.put("enableDnsSupport", vpc.isEnableDnsSupport());
        prior.put("enableDnsHostnames", vpc.isEnableDnsHostnames());
        Ec2Tags.snapshotOwned(prior, ownedTags, desiredTags, currentTags, priorTagKeys);
        CfnRollback.noteTagsAlone(prior, r, ctx);
        r.getAttributes().put(IN_PLACE_PRIOR_ATTR, prior.toString());
    }

    /**
     * Puts the DNS attributes, the touched tag keys and their record back, then the tenancy last.
     * The only tenancy change applied in place is {@code dedicated} to {@code default}, and EC2
     * refuses the reverse, so a rollback of that change fails on the ModifyVpcTenancy call after
     * everything else is restored and the stack reports UPDATE_ROLLBACK_FAILED for the VPC rather
     * than claiming it is back.
     */
    private void restoreInPlace(StackResource resource, String snapshot) {
        ObjectNode prior;
        try {
            prior = (ObjectNode) MAPPER.readTree(snapshot);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable in-place snapshot on " + resource.getLogicalId(), e);
        }
        if (JsonNodes.asBoolean(prior.path("replaced"), false)) {
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, prior);
            return;
        }
        String region = JsonNodes.asText(prior.path("region"));
        String vpcId = JsonNodes.asText(prior.path("vpcId"));
        if (!CfnRollback.takeTagsAlone(prior)) {
            ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsSupport",
                    JsonNodes.asText(prior.path("enableDnsSupport")));
            ec2Service.modifyVpcAttribute(region, vpcId, "enableDnsHostnames",
                    JsonNodes.asText(prior.path("enableDnsHostnames")));
        }
        Ec2Tags.restoreOwned(ec2Service, region, vpcId, resource, TAG_KEYS_ATTR, prior);
        if (prior.hasNonNull("instanceTenancy")) {
            ec2Service.modifyVpcTenancy(region, vpcId, JsonNodes.asText(prior.get("instanceTenancy")));
        }
    }

    /**
     * The in-place undo handed to {@link CfnRollback#guarded}: puts a reused VPC back from its
     * snapshot. The snapshot is removed only after a successful restore, so a failed one keeps it
     * for the rollback walker's retry.
     */
    private void undoInPlace(StackResource r) {
        String snapshot = r.getAttributes().get(IN_PLACE_PRIOR_ATTR);
        if (snapshot != null) {
            restoreInPlace(r, snapshot);
            r.getAttributes().remove(IN_PLACE_PRIOR_ATTR);
        }
    }

    /**
     * The VPC this stack resource already points at, when an UpdateStack re-invocation left it
     * unchanged. {@code provision()} re-runs for every resource on every update, so creating
     * unconditionally would mint a fresh VPC id and silently orphan every subnet, route table and
     * security group that referenced the old one.
     *
     * <p>Returns {@code null} for a fresh create, for a CidrBlock change or an InstanceTenancy
     * change other than {@code dedicated} to {@code default} (which AWS treats as a replacement),
     * or when the VPC is gone from the backend - the caller then creates.
     *
     * <p>The prior id is the one the context captured, not the one on the {@link StackResource}:
     * {@code provision} assigns the new id onto that resource as it runs, so a resource-derived
     * check flips from create to update mid-method.
     */
    private Vpc existingVpcToReconcile(String priorPhysicalId, String cidr, String tenancy, String region) {
        if (priorPhysicalId == null || priorPhysicalId.isBlank()) {
            return null;
        }
        Vpc existing = ec2Service.describeVpcs(region, List.of(priorPhysicalId), Map.of())
                .stream().findFirst().orElse(null);
        if (existing == null) {
            return null;
        }
        // A changed CidrBlock is a replacement on AWS, so let the caller create a new VPC. Compare both
        // sides canonically (10.0.0.5/16 is 10.0.0.0/16): a VPC saved before canonicalization may
        // still hold host bits.
        if (cidr != null && !cidr.isBlank()
                && !CidrCanonicalizer.sameBlock(cidr, existing.getCidrBlock())) {
            return null;
        }
        // ModifyVpcTenancy only goes dedicated -> default; every other tenancy change replaces.
        if (!tenancy.equals(existing.getInstanceTenancy()) && !isDedicatedToDefault(existing, tenancy)) {
            return null;
        }
        return existing;
    }

    private static boolean isDedicatedToDefault(Vpc existing, String desiredTenancy) {
        return DEDICATED_TENANCY.equals(existing.getInstanceTenancy()) && DEFAULT_TENANCY.equals(desiredTenancy);
    }
}
