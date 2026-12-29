package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2IpamService.PoolSettings;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolCidr;
import io.floci.aws.services.ec2.model.IpamPoolSourceResource;
import io.floci.aws.services.ec2.model.IpamScope;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * IPAMs, their pools, and what is provisioned to and allocated from a pool. A pool's CIDR is
 * {@code <pool ID>|<CIDR ID>}, an allocation {@code <pool ID>|<allocation ID>|<CIDR>}.
 */
@ApplicationScoped
public class Ec2IpamCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String IPAM = "AWS::EC2::IPAM";
    private static final String POOL = "AWS::EC2::IPAMPool";
    private static final String POOL_CIDR = "AWS::EC2::IPAMPoolCidr";
    private static final String ALLOCATION = "AWS::EC2::IPAMAllocation";
    private static final String SEPARATOR = "|";
    private static final String CHANGED_CIDRS = "changedCidrs";
    private static final String PROVISION = "ec2:ProvisionIpamPoolCidr";
    private static final String DEPROVISION = "ec2:DeprovisionIpamPoolCidr";
    private static final String[] NOT_FOUND = {"InvalidIpamId.NotFound", "InvalidIpamPoolId.NotFound"};

    private final Ec2IpamService ipams;
    private final Ec2Service ec2;
    private final CfnResourceAccess access;

    @Inject
    public Ec2IpamCfnProvisioner(Ec2IpamService ipams, Ec2Service ec2, CfnResourceAccess access) {
        this.ipams = ipams;
        this.ec2 = ec2;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(IPAM, POOL, POOL_CIDR, ALLOCATION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case IPAM -> ipam(r, props, values, tags, creates, ctx);
            case POOL -> pool(r, props, values, tags, creates, ctx);
            case POOL_CIDR -> poolCidr(r, values, creates, ctx.region());
            case ALLOCATION -> allocation(r, values, creates, ctx.region());
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void ipam(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        String region = ctx.region();
        // What an update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = creates ? values : ctx.written(IPAM, props, values);
        String description = text(written, "Description");
        String tier = text(written, "Tier");
        String meteredAccount = text(written, "MeteredAccount");
        Boolean privateGua = flag(written, "EnablePrivateGua");
        List<String> regions = written.hasNonNull("OperatingRegions") ? written.get("OperatingRegions").valueStream()
                .map(operating -> text(operating, "RegionName")).toList() : null;
        if (creates) {
            r.setPhysicalId(ipams.createIpam(region, description, regions == null ? List.of(region) : regions, null,
                    privateGua, meteredAccount, tier, null, Ec2Tags.validatedTags(tags)).getIpamId());
        } else {
            List<String> removed = regions == null ? List.of() : ipams.requireIpam(region, r.getPhysicalId())
                    .getOperatingRegions().stream().filter(operating -> !regions.contains(operating)).toList();
            // "This option is disabled by default" and "ipam-owner (default)": what a template that drops them goes
            // back to.
            change(r, r.getPhysicalId(), tags, ctx, () -> ipams.modifyIpam(region, r.getPhysicalId(), description,
                    regions, removed,
                    ctx.leaves(IPAM, props, "EnablePrivateGua") ? null
                            : Boolean.valueOf(Boolean.TRUE.equals(privateGua)),
                    meteredAccount == null && !ctx.leaves(IPAM, props, "MeteredAccount")
                            ? "ipam-owner" : meteredAccount, tier));
        }
        Ipam ipam = ipams.requireIpam(region, r.getPhysicalId());
        r.getAttributes().put("IpamId", ipam.getIpamId());
        r.getAttributes().put("Arn", ipam.getIpamArn());
        r.getAttributes().put("PrivateDefaultScopeId", ipam.getPrivateDefaultScopeId());
        r.getAttributes().put("PublicDefaultScopeId", ipam.getPublicDefaultScopeId());
        r.getAttributes().put("ScopeCount", String.valueOf(ipam.getScopes().size()));
    }

    private void pool(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        String region = ctx.region();
        JsonNode written = creates ? values : ctx.written(POOL, props, values);
        String description = text(written, "Description");
        Boolean autoImport = flag(written, "AutoImport");
        Integer min = number(written, "AllocationMinNetmaskLength");
        Integer max = number(written, "AllocationMaxNetmaskLength");
        Integer standard = number(written, "AllocationDefaultNetmaskLength");
        List<Tag> resourceTags = written.path("AllocationResourceTags").valueStream()
                .map(tag -> new Tag(text(tag, "Key"), text(tag, "Value"))).toList();
        List<String> cidrs = cidrs(values);
        if (creates) {
            JsonNode vpc = values.path("SourceResource");
            r.setPhysicalId(ipams.createIpamPool(region, text(values, "IpamScopeId"), text(values, "Locale"),
                    text(values, "SourceIpamPoolId"), text(values, "AddressFamily"), description, null,
                    new PoolSettings(autoImport, min, max, standard, resourceTags,
                            flag(values, "PubliclyAdvertisable"), text(values, "PublicIpSource"),
                            text(values, "AwsService"), !vpc.isObject() ? null : new IpamPoolSourceResource(
                                    text(vpc, "ResourceId"), text(vpc, "ResourceType"), text(vpc, "ResourceRegion"),
                                    text(vpc, "ResourceOwner"))), null, Ec2Tags.validatedTags(tags)).getIpamPoolId());
            cidrs.forEach(cidr -> ctx.requireCall(r, PROVISION, poolAndCidr(r.getPhysicalId(), cidr)));
            cidrs.forEach(cidr -> ipams.provisionIpamPoolCidr(region, r.getPhysicalId(), cidr));
        } else {
            // Only what this property named goes: the pool may have CIDRs of AWS::EC2::IPAMPoolCidr resources too.
            List<String> before = cidrs(CfnPropertyTypes.readValidated(POOL, ctx.priorProperties(), ctx.priorEngine()));
            List<String> dropped = ipams.getIpamPoolCidrs(region, r.getPhysicalId()).stream()
                    .map(IpamPoolCidr::getCidr).filter(cidr -> before.contains(cidr) && !cidrs.contains(cidr)).toList();
            List<String> added = cidrs.stream().filter(cidr -> !before.contains(cidr)).toList();
            List<Tag> droppedTags = written.hasNonNull("AllocationResourceTags")
                    ? ipams.requirePool(region, r.getPhysicalId()).getAllocationResourceTags() : List.of();
            dropped.forEach(cidr -> {
                ctx.requireUpdateCall(r, DEPROVISION, poolAndCidr(r.getPhysicalId(), cidr));
                ctx.undoneBy(r, PROVISION, poolAndCidr(r.getPhysicalId(), cidr));
            });
            added.forEach(cidr -> {
                ctx.requireUpdateCall(r, PROVISION, poolAndCidr(r.getPhysicalId(), cidr));
                ctx.undoneBy(r, DEPROVISION, poolAndCidr(r.getPhysicalId(), cidr));
            });
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                rememberForUndo(r, CHANGED_CIDRS, MAPPER.valueToTree(List.of(dropped, added)));
                ipams.modifyIpamPool(region, r.getPhysicalId(), description, autoImport, min, max, standard, false,
                        resourceTags, List.copyOf(droppedTags));
                dropped.forEach(cidr -> ipams.deprovisionIpamPoolCidr(region, r.getPhysicalId(), cidr));
                added.forEach(cidr -> ipams.provisionIpamPoolCidr(region, r.getPhysicalId(), cidr));
            });
        }
        publish(r, ipams.requirePool(region, r.getPhysicalId()));
    }

    private static ObjectNode poolAndCidr(String pool, String cidr) {
        return MAPPER.createObjectNode().put("IpamPoolId", pool).put("Cidr", cidr);
    }

    private static List<String> cidrs(JsonNode values) {
        return values.path("ProvisionedCidrs").valueStream().map(cidr -> text(cidr, "Cidr")).distinct().toList();
    }

    private void publish(StackResource r, IpamPool pool) {
        r.getAttributes().put("IpamPoolId", pool.getIpamPoolId());
        r.getAttributes().put("Arn", pool.getIpamPoolArn());
        r.getAttributes().put("PoolDepth", String.valueOf(ipams.poolDepth(pool)));
        r.getAttributes().put("State", pool.getState());
        ipams.findScope(pool.getIpamScopeId()).ifPresent(found -> {
            IpamScope scope = found.scope();
            r.getAttributes().put("IpamScopeArn", scope.getIpamScopeArn());
            r.getAttributes().put("IpamScopeType", scope.getScopeType());
            r.getAttributes().put("IpamArn", found.ipam().getIpamArn());
        });
    }

    private void poolCidr(StackResource r, JsonNode values, boolean creates, String region) {
        if (creates) {
            String pool = text(values, "IpamPoolId");
            IpamPoolCidr cidr = ipams.provisionIpamPoolCidr(region, pool, text(values, "Cidr"),
                    number(values, "NetmaskLength"), null);
            r.setPhysicalId(pool + SEPARATOR + cidr.getIpamPoolCidrId());
            r.getAttributes().put("IpamPoolCidrId", cidr.getIpamPoolCidrId());
            r.getAttributes().put("State", cidr.getState());
        }
    }

    private void allocation(StackResource r, JsonNode values, boolean creates, String region) {
        if (creates) {
            String pool = text(values, "IpamPoolId");
            IpamPoolAllocation allocation = ipams.allocateIpamPoolCidr(region, pool, number(values, "NetmaskLength"),
                    text(values, "Cidr"), text(values, "Description"));
            r.setPhysicalId(String.join(SEPARATOR, pool, allocation.getIpamPoolAllocationId(), allocation.getCidr()));
            r.getAttributes().put("IpamPoolAllocationId", allocation.getIpamPoolAllocationId());
        }
    }

    /** What is provisioned to or allocated from a pool is replaced by every change. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case IPAM -> ipams.requireIpam(region, physicalId);
            case POOL -> ipams.requirePool(region, physicalId);
            default -> null;
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (IPAM.equals(resourceType)) {
            ipams.restoreSettings(region, MAPPER.convertValue(held, Ipam.class));
        } else if (POOL.equals(resourceType)) {
            ipams.restoreSettings(region, MAPPER.convertValue(held, IpamPool.class), held.path(CHANGED_CIDRS)
                    .valueStream().flatMap(JsonNode::valueStream).map(JsonNode::asString).toList());
        }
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

    /**
     * An IPAM or a pool goes only once nothing else uses it: its pools, or the allocations and pools in it, may be of
     * another stack or of none.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] parts = physicalId.split("\\|", 3);
        String id = parts[0];
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case IPAM -> ipams.deleteIpam(region, id, false);
                case POOL -> {
                    // Before its CIDRs go: a pool that stays keeps them.
                    ipams.requireUnused(ipams.requirePool(region, id));
                    for (IpamPoolCidr cidr : List.copyOf(ipams.getIpamPoolCidrs(region, id))) {
                        access.require(DEPROVISION, poolAndCidr(id, cidr.getCidr()), region);
                        ipams.deprovisionIpamPoolCidr(region, id, cidr.getCidr());
                    }
                    ipams.deleteIpamPool(region, id, false);
                }
                case POOL_CIDR -> ipams.getIpamPoolCidrs(region, id).stream()
                        .filter(cidr -> parts[1].equals(cidr.getIpamPoolCidrId())).findFirst()
                        .ifPresent(cidr -> ipams.deprovisionIpamPoolCidr(region, id, cidr.getCidr()));
                default -> ipams.getIpamPoolAllocations(region, id).stream()
                        .filter(allocation -> parts[1].equals(allocation.getIpamPoolAllocationId())).findFirst()
                        .ifPresent(allocation ->
                                ipams.releaseIpamPoolAllocation(region, id, parts[1], allocation.getCidr()));
            }
        }, NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
