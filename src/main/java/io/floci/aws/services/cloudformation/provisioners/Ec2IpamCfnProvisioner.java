package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2IpamService.AllocationRules;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolCidr;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * {@code AWS::EC2::IPAM}, {@code AWS::EC2::IPAMPool}, {@code AWS::EC2::IPAMPoolCidr} and
 * {@code AWS::EC2::IPAMAllocation}. An update writes the tags and settings of the first two in place; every property of
 * the last two is create-only. A pool's CIDR is {@code <pool ID>|<CIDR ID>}, an allocation
 * {@code <pool ID>|<allocation ID>|<CIDR>}.
 */
@ApplicationScoped
public class Ec2IpamCfnProvisioner implements CfnSnapshotUndo {

    private static final String IPAM = "AWS::EC2::IPAM";
    private static final String POOL = "AWS::EC2::IPAMPool";
    private static final String POOL_CIDR = "AWS::EC2::IPAMPoolCidr";
    private static final String ALLOCATION = "AWS::EC2::IPAMAllocation";
    private static final List<String> UNSUPPORTED = List.of("DefaultResourceDiscoveryOrganizationalUnitExclusions",
            "PubliclyAdvertisable", "PublicIpSource", "AwsService", "SourceResource");
    /**
     * What an update writes for a setting that the template no longer has. ModifyIpamPool clears the default netmask
     * length alone: a minimum, a maximum, a tier and the operating Regions stay.
     */
    private static final Map<String, Object> DEFAULTS = Map.of("Description", "", "EnablePrivateGua", false,
            "MeteredAccount", "ipam-owner", "AutoImport", false);
    /** The states of a CIDR that gives its pool space. */
    private static final List<String> HELD = List.of("provisioned", "failed-deprovision");
    private static final String SNAPSHOT = "__FlociEc2IpamUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2IpamTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2IpamService ipams;
    private final Ec2Service ec2;

    @Inject
    public Ec2IpamCfnProvisioner(Ec2IpamService ipams, Ec2Service ec2) {
        this.ipams = ipams;
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(IPAM, POOL, POOL_CIDR, ALLOCATION);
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
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean update = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        PropertyChanges changes = ctx.changes(type, props);
        boolean creates = !update || changes.requiresReplacement();
        switch (type) {
            case POOL_CIDR -> {
                if (creates) {
                    provisionPoolCidr(r, given, ctx);
                }
            }
            case ALLOCATION -> {
                if (creates) {
                    allocate(r, given, ctx.region());
                }
            }
            default -> {
                Map<String, String> tags = ctx.resolveTags(props, "Tags");
                if (creates) {
                    create(r, given, Ec2Tags.validatedTags(tags), ctx);
                } else {
                    update(r, UpdatedProperties.of(type, given, changes, ctx), tags, ctx);
                }
                publish(r, ctx.region());
                Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            }
        }
    }

    private void create(StackResource r, JsonNode given, List<Tag> tags, ProvisionContext ctx) {
        String region = ctx.region();
        if (IPAM.equals(r.getResourceType())) {
            List<String> regions = given.has("OperatingRegions") ? regionNames(given) : List.of(region);
            r.setPhysicalId(ipams.createIpam(region, text(given, "Description"), regions, null,
                    given.path("EnablePrivateGua").booleanValue(false), text(given, "MeteredAccount"),
                    text(given, "Tier"), null, tags).getIpamId());
            return;
        }
        Ec2Service.validateNewResourceTags(tags);
        String id = ipams.createIpamPool(region, text(given, "IpamScopeId"), text(given, "Locale"),
                text(given, "SourceIpamPoolId"), text(given, "AddressFamily"), text(given, "Description"), null,
                rules(given, tags(given)), null, tags).getIpamPoolId();
        r.setPhysicalId(id);
        CfnRollback.guarded(r, ctx, true, () -> deletePool(region, id), () -> { },
                () -> cidrs(given).forEach(cidr -> provisionCidr(region, id, cidr, null)));
    }

    /**
     * A CIDR that the pool has already is not the stack's, unless the resource has it itself: EC2 deprovisions a CIDR
     * by its block, so a delete of the one would take the other.
     */
    private void provisionPoolCidr(StackResource r, JsonNode given, ProvisionContext ctx) {
        String pool = text(given, "IpamPoolId");
        String wanted = text(given, "Cidr");
        for (IpamPoolCidr standing : heldCidrs(ctx.region(), pool)) {
            String id = pool + "|" + standing.getIpamPoolCidrId();
            if (standing.getCidr().equals(wanted)) {
                if (!id.equals(ctx.priorPhysicalId())) {
                    throw CfnExceptions.alreadyExists(POOL_CIDR, id);
                }
                return;
            }
        }
        IpamPoolCidr cidr = provisionCidr(ctx.region(), pool, wanted, number(given, "NetmaskLength"));
        r.setPhysicalId(pool + "|" + cidr.getIpamPoolCidrId());
        r.getAttributes().put("IpamPoolCidrId", cidr.getIpamPoolCidrId());
        r.getAttributes().put("State", cidr.getState());
    }

    private void allocate(StackResource r, JsonNode given, String region) {
        String pool = text(given, "IpamPoolId");
        IpamPoolAllocation made = ipams.allocateIpamPoolCidr(region, pool, number(given, "NetmaskLength"),
                text(given, "Cidr"), text(given, "Description"));
        r.setPhysicalId(String.join("|", pool, made.getIpamPoolAllocationId(), made.getCidr()));
        r.getAttributes().put("IpamPoolAllocationId", made.getIpamPoolAllocationId());
    }

    private void update(StackResource r, UpdatedProperties updated, Map<String, String> tags, ProvisionContext ctx) {
        String type = r.getResourceType();
        String region = ctx.region();
        String id = r.getPhysicalId();
        ObjectNode former = settings(type, region, id);
        ObjectNode wanted = wanted(former, updated);
        List<String> dropped = List.of();
        List<String> added = List.of();
        if (POOL.equals(type)) {
            // The pool may also have CIDRs of AWS::EC2::IPAMPoolCidr resources, or of nobody's stack.
            List<String> held = heldCidrs(region, id).stream().map(IpamPoolCidr::getCidr).toList();
            List<String> before = cidrs(updated.before());
            List<String> after = cidrs(updated.given());
            dropped = before.stream().filter(cidr -> held.contains(cidr) && !after.contains(cidr)).toList();
            added = after.stream().filter(cidr -> !held.contains(cidr) && !before.contains(cidr)).toList();
        }
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> current = Ec2Tags.current(ec2, region, id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("settings", former);
        snapshot.set("dropped", MAPPER.valueToTree(dropped));
        snapshot.set("added", MAPPER.valueToTree(added));
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        List<String> taken = dropped;
        List<String> brought = added;
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            modify(type, region, id, former, wanted);
            taken.forEach(cidr -> deprovisionCidr(region, id, cidr));
            brought.forEach(cidr -> provisionCidr(region, id, cidr, null));
            Ec2Tags.reconcileOwned(ec2, region, id, owned, tags, current);
        });
    }

    /** What the resource has of the properties that an update writes in place, but for a pool's CIDRs. */
    private ObjectNode settings(String type, String region, String id) {
        ObjectNode settings = MAPPER.createObjectNode();
        if (IPAM.equals(type)) {
            Ipam ipam = ipam(region, id);
            settings.put("Description", ipam.getDescription()).put("EnablePrivateGua", ipam.getEnablePrivateGua())
                    .put("MeteredAccount", ipam.getMeteredAccount()).put("Tier", ipam.getTier());
            settings.set("OperatingRegions", MAPPER.valueToTree(ipam.getOperatingRegions()));
        } else {
            IpamPool pool = pool(region, id);
            settings.put("Description", pool.getDescription()).put("AutoImport", pool.isAutoImport())
                    .put("AllocationMinNetmaskLength", pool.getAllocationMinNetmaskLength())
                    .put("AllocationMaxNetmaskLength", pool.getAllocationMaxNetmaskLength())
                    .put("AllocationDefaultNetmaskLength", pool.getAllocationDefaultNetmaskLength());
            ObjectNode resourceTags = settings.putObject("AllocationResourceTags");
            pool.getAllocationResourceTags().forEach(tag -> resourceTags.put(tag.getKey(), tag.getValue()));
        }
        return settings;
    }

    private static ObjectNode wanted(ObjectNode former, UpdatedProperties updated) {
        ObjectNode wanted = former.deepCopy();
        JsonNode given = updated.given();
        for (String setting : former.propertyNames()) {
            if (!updated.writes(setting)) {
                continue;
            }
            if ("AllocationResourceTags".equals(setting)) {
                ObjectNode resourceTags = (ObjectNode) wanted.get(setting);
                tags(updated.before()).forEach(tag -> resourceTags.remove(tag.getKey()));
                tags(given).forEach(tag -> resourceTags.put(tag.getKey(), tag.getValue()));
            } else if ("OperatingRegions".equals(setting) && given.has(setting)) {
                wanted.set(setting, MAPPER.valueToTree(regionNames(given)));
            } else if (given.has(setting)) {
                wanted.set(setting, given.get(setting));
            } else if (DEFAULTS.containsKey(setting)) {
                wanted.set(setting, MAPPER.valueToTree(DEFAULTS.get(setting)));
            } else if ("AllocationDefaultNetmaskLength".equals(setting)) {
                wanted.putNull(setting);
            }
        }
        return wanted;
    }

    private void modify(String type, String region, String id, JsonNode held, JsonNode wanted) {
        if (wanted.equals(held)) {
            return;
        }
        if (IPAM.equals(type)) {
            List<String> before = texts(held.path("OperatingRegions"));
            List<String> after = texts(wanted.path("OperatingRegions"));
            boolean described = wanted.path("Description").equals(held.path("Description"));
            // ModifyIpam empties a description and never takes it away.
            ipams.modifyIpam(region, id, described ? null : Objects.requireNonNullElse(text(wanted, "Description"), ""),
                    after.stream().filter(name -> !before.contains(name)).toList(),
                    before.stream().filter(name -> !after.contains(name)).toList(),
                    wanted.path("EnablePrivateGua").booleanValue(false), text(wanted, "MeteredAccount"),
                    text(wanted, "Tier"));
        } else {
            List<Tag> resourceTags = wanted.path("AllocationResourceTags").properties().stream()
                    .map(tag -> new Tag(tag.getKey(), JsonNodes.asText(tag.getValue(), null))).toList();
            ipams.replaceIpamPoolSettings(region, id, text(wanted, "Description"), rules(wanted, resourceTags));
        }
    }

    private static AllocationRules rules(JsonNode settings, List<Tag> resourceTags) {
        return new AllocationRules(settings.path("AutoImport").booleanValue(false),
                number(settings, "AllocationMinNetmaskLength"), number(settings, "AllocationMaxNetmaskLength"),
                number(settings, "AllocationDefaultNetmaskLength"), resourceTags);
    }

    private void publish(StackResource r, String region) {
        String id = r.getPhysicalId();
        if (IPAM.equals(r.getResourceType())) {
            Ipam ipam = ipam(region, id);
            r.getAttributes().put("IpamId", id);
            r.getAttributes().put("Arn", ipam.getIpamArn());
            r.getAttributes().put("PublicDefaultScopeId", ipam.getPublicDefaultScopeId());
            r.getAttributes().put("PrivateDefaultScopeId", ipam.getPrivateDefaultScopeId());
            r.getAttributes().put("ScopeCount", String.valueOf(ipam.getScopes().size()));
            return;
        }
        IpamPool pool = pool(region, id);
        r.getAttributes().put("IpamPoolId", id);
        r.getAttributes().put("Arn", pool.getIpamPoolArn());
        r.getAttributes().put("PoolDepth", String.valueOf(ipams.poolDepth(pool)));
        r.getAttributes().put("State", pool.getState());
        ipams.findScope(pool.getIpamScopeId()).ifPresent(found -> {
            r.getAttributes().put("IpamScopeArn", found.scope().getIpamScopeArn());
            r.getAttributes().put("IpamScopeType", found.scope().getScopeType());
            r.getAttributes().put("IpamArn", found.ipam().getIpamArn());
        });
    }

    private Ipam ipam(String region, String id) {
        return ipams.describeIpams(region, List.of(id)).stream().findFirst()
                .orElseThrow(() -> CfnExceptions.notFound(IPAM, id));
    }

    private IpamPool pool(String region, String id) {
        return ipams.describeIpamPools(region, List.of(id), List.of()).getFirst();
    }

    private List<IpamPoolCidr> heldCidrs(String region, String pool) {
        return ipams.getIpamPoolCidrs(region, pool, List.of(Map.entry("state", HELD)));
    }

    /** EC2 takes both requests and says in the CIDR's state whether it did what they ask. */
    private IpamPoolCidr provisionCidr(String region, String pool, String cidr, Integer netmaskLength) {
        return settled(ipams.provisionIpamPoolCidr(region, pool, cidr, netmaskLength, null), "provisioned");
    }

    private void deprovisionCidr(String region, String pool, String cidr) {
        settled(ipams.deprovisionIpamPoolCidr(region, pool, cidr), "deprovisioned");
    }

    private static IpamPoolCidr settled(IpamPoolCidr cidr, String state) {
        if (!state.equals(cidr.getState())) {
            throw new AwsException("NotStabilized", cidr.getFailureReason(), 400);
        }
        return cidr;
    }

    /** An IPAM with pools stays, and so does a pool that allocations or other pools use: the delete fails then. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] parts = physicalId.split("\\|");
        String id = parts[0];
        String part = parts.length > 1 ? parts[1] : null;
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case IPAM -> ipams.deleteIpam(region, id, false);
                case POOL -> deletePool(region, id);
                case POOL_CIDR -> heldCidrs(region, id).stream()
                        .filter(cidr -> cidr.getIpamPoolCidrId().equals(part))
                        .forEach(cidr -> deprovisionCidr(region, id, cidr.getCidr()));
                default -> ipams.releaseIpamPoolAllocation(region, id, part, null);
            }
        }, "InvalidIpamId.NotFound", "InvalidIpamPoolId.NotFound", "InvalidIpamPoolAllocationId.NotFound");
    }

    /** EC2 refuses to delete a pool that is the source of others. Its CIDRs go only where it is none. */
    private void deletePool(String region, String id) {
        if (ipams.describeIpamPools(region, null, List.of(Map.entry("source-ipam-pool-id", List.of(id)))).isEmpty()) {
            heldCidrs(region, id).forEach(cidr -> deprovisionCidr(region, id, cidr.getCidr()));
        }
        ipams.deleteIpamPool(region, id, false);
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
        String type = resource.getResourceType();
        String region = CfnRollback.snapshotText(snapshot, "region");
        String id = resource.getPhysicalId();
        modify(type, region, id, settings(type, region, id), snapshot.path("settings"));
        List<String> added = texts(snapshot.path("added"));
        List<String> dropped = new ArrayList<>(texts(snapshot.path("dropped")));
        if (!added.isEmpty() || !dropped.isEmpty()) {
            for (IpamPoolCidr held : heldCidrs(region, id)) {
                if (added.contains(held.getCidr())) {
                    deprovisionCidr(region, id, held.getCidr());
                }
                dropped.remove(held.getCidr());
            }
            dropped.forEach(cidr -> provisionCidr(region, id, cidr, null));
        }
        Ec2Tags.restoreOwned(ec2, region, id, resource, TAG_KEYS_ATTR, snapshot);
        publish(resource, region);
    }

    private static List<String> cidrs(JsonNode properties) {
        return properties.path("ProvisionedCidrs").valueStream().map(cidr -> text(cidr, "Cidr")).distinct().toList();
    }

    private static List<String> regionNames(JsonNode properties) {
        return properties.path("OperatingRegions").valueStream().map(name -> text(name, "RegionName")).toList();
    }

    private static List<Tag> tags(JsonNode properties) {
        return properties.path("AllocationResourceTags").valueStream()
                .map(tag -> new Tag(text(tag, "Key"), text(tag, "Value"))).toList();
    }

    private static List<String> texts(JsonNode values) {
        return values.valueStream().map(JsonNode::stringValue).toList();
    }

    private static Integer number(JsonNode given, String name) {
        return given.hasNonNull(name) ? Integer.valueOf(given.get(name).intValue()) : null;
    }

    private static String text(JsonNode given, String name) {
        return JsonNodes.asText(given.path(name), null);
    }
}
