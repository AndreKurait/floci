package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lightsail.LightsailResourceType;
import io.floci.aws.services.lightsail.LightsailService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Lightsail::Instance}, {@code AWS::Lightsail::Disk}, {@code AWS::Lightsail::StaticIp} and
 * {@code AWS::Lightsail::KeyPair}. The physical ID of each is its name.
 *
 * <p>What an update does with the disks, the ports and the instance a template no longer names is what AWS's handlers
 * for these types do (github.com/aws-cloudformation/aws-cloudformation-resource-providers-lightsail).
 */
@ApplicationScoped
public class LightsailCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String INSTANCE = "AWS::Lightsail::Instance";
    private static final String DISK = "AWS::Lightsail::Disk";
    private static final String STATIC_IP = "AWS::Lightsail::StaticIp";
    private static final String KEY_PAIR = "AWS::Lightsail::KeyPair";

    private final LightsailService lightsail;

    @Inject
    public LightsailCfnProvisioner(LightsailService lightsail) {
        this.lightsail = lightsail;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INSTANCE, DISK, STATIC_IP, KEY_PAIR);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(INSTANCE, Set.of("Hardware.CpuCount", "State.Code"), DISK, Set.of("Iops"));
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(INSTANCE, Set.of("Ipv6Addresses"));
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
        Map<String, String> tags = Map.of();
        switch (r.getResourceType()) {
            case INSTANCE -> {
                tags = ctx.resolveTags(props, "Tags");
                if (creates) {
                    createInstance(r, values, tags, ctx);
                } else {
                    updateInstance(r, values, tags, ctx);
                }
                recordInstance(r, ctx.region());
            }
            case DISK -> {
                tags = ctx.resolveTags(props, "Tags");
                if (creates) {
                    createDisk(r, values, tags, ctx);
                } else {
                    retag(r, tags, ctx);
                }
                recordDisk(r, ctx.region());
            }
            case STATIC_IP -> {
                if (creates) {
                    createStaticIp(r, values, ctx);
                } else {
                    updateStaticIp(r, values, ctx);
                }
                JsonNode ip = staticIp(r.getPhysicalId(), ctx.region());
                r.getAttributes().put("StaticIpArn", text(ip, "arn"));
                r.getAttributes().put("IpAddress", text(ip, "ipAddress"));
                r.getAttributes().put("IsAttached", text(ip, "isAttached"));
            }
            case KEY_PAIR -> {
                tags = ctx.resolveTags(props, "Tags");
                if (creates) {
                    createKeyPair(r, values, tags, ctx);
                } else {
                    retag(r, tags, ctx);
                }
                recordKeyPair(r, ctx.region());
            }
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void createInstance(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String name = text(values, "InstanceName");
        requireFree(r, name, ctx);
        Map<String, String> disks = disks(values);
        disks.forEach((disk, path) -> ctx.requireCall(r, "lightsail:AttachDisk", attachment(disk, name, path)));
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("instanceNames").add(name);
        request.put("availabilityZone", zone(values, region));
        request.put("blueprintId", text(values, "BlueprintId"));
        request.put("bundleId", text(values, "BundleId"));
        putText(request, "keyPairName", text(values, "KeyPairName"));
        putText(request, "userData", text(values, "UserData"));
        lightsail.createInstances(region, tagged(request, tags));
        r.setPhysicalId(name);
        ObjectNode ports = ports(values, name);
        if (ports != null) {
            ctx.requireCall(r, "lightsail:PutInstancePublicPorts", ports);
            lightsail.putInstancePorts(region, name, ports, false);
        }
        disks.forEach((disk, path) -> lightsail.attachDisk(region, attachment(disk, name, path)));
    }

    private void updateInstance(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String name = r.getPhysicalId();
        ObjectNode ports = ports(values, name);
        boolean opens = ports != null && !ports.path("portInfos").equals(openPorts(name, region));
        Map<String, String> wanted = disks(values);
        Map<String, String> attached = attachedDisks(name, region);
        List<String> dropped = attached.keySet().stream().filter(disk -> !wanted.containsKey(disk)).toList();
        Map<String, String> added = new LinkedHashMap<>(wanted);
        added.keySet().removeAll(attached.keySet());
        if (opens) {
            // The rollback makes it again on the same instance, with the former ports.
            ctx.requireCall(r, "lightsail:PutInstancePublicPorts", ports);
        }
        dropped.forEach(disk -> {
            ctx.requireUpdateCall(r, "lightsail:DetachDisk", detachment(disk));
            ctx.undoneBy(r, "lightsail:AttachDisk", attachment(disk, name, attached.get(disk)));
        });
        added.forEach((disk, path) -> {
            ctx.requireUpdateCall(r, "lightsail:AttachDisk", attachment(disk, name, path));
            ctx.undoneBy(r, "lightsail:DetachDisk", detachment(disk));
        });
        change(r, arn(r.getResourceType(), name, region), tags, ctx, () -> {
            if (opens) {
                lightsail.putInstancePorts(region, name, ports, false);
            }
            dropped.forEach(disk -> lightsail.detachDisk(region, disk));
            added.forEach((disk, path) -> lightsail.attachDisk(region, attachment(disk, name, path)));
        });
    }

    private void createDisk(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        String name = text(values, "DiskName");
        requireFree(r, name, ctx);
        ObjectNode request = MAPPER.createObjectNode().put("diskName", name)
                .put("availabilityZone", zone(values, ctx.region()))
                .put("sizeInGb", number(values, "SizeInGb"));
        lightsail.createDisk(ctx.region(), tagged(request, tags));
        r.setPhysicalId(name);
    }

    private void createStaticIp(StackResource r, JsonNode values, ProvisionContext ctx) {
        String name = text(values, "StaticIpName");
        requireFree(r, name, ctx);
        lightsail.allocateStaticIp(ctx.region(), name);
        r.setPhysicalId(name);
        String instance = text(values, "AttachedTo");
        if (instance != null) {
            ObjectNode request = ipAttachment(name, instance);
            ctx.requireCall(r, "lightsail:AttachStaticIp", request);
            lightsail.attachStaticIp(ctx.region(), request);
        }
    }

    private void updateStaticIp(StackResource r, JsonNode values, ProvisionContext ctx) {
        String region = ctx.region();
        String name = r.getPhysicalId();
        String wanted = text(values, "AttachedTo");
        String now = text(staticIp(name, region), "attachedTo");
        boolean detaches = now != null && !now.equals(wanted);
        boolean attaches = wanted != null && !wanted.equals(now);
        if (detaches) {
            ctx.requireUpdateCall(r, "lightsail:DetachStaticIp", ipDetachment(name));
            ctx.undoneBy(r, "lightsail:AttachStaticIp", ipAttachment(name, now));
        }
        if (attaches) {
            ctx.requireUpdateCall(r, "lightsail:AttachStaticIp", ipAttachment(name, wanted));
            ctx.undoneBy(r, "lightsail:DetachStaticIp", ipDetachment(name));
        }
        change(r, null, Map.of(), ctx, () -> attachIp(name, now, wanted, region));
    }

    /** Moves the static IP {@code name} from the instance {@code from} to {@code to}, null for none. */
    private void attachIp(String name, String from, String to, String region) {
        if (from != null && !from.equals(to)) {
            lightsail.detachStaticIp(region, name);
        }
        if (to != null && !to.equals(from)) {
            lightsail.attachStaticIp(region, ipAttachment(name, to));
        }
    }

    /** The private key, which the API answers this once, is no attribute of the type and is not kept. */
    private void createKeyPair(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        String name = text(values, "KeyPairName");
        requireFree(r, name, ctx);
        lightsail.createKeyPair(ctx.region(), tagged(MAPPER.createObjectNode().put("keyPairName", name), tags));
        r.setPhysicalId(name);
    }

    private void retag(StackResource r, Map<String, String> tags, ProvisionContext ctx) {
        change(r, arn(r.getResourceType(), r.getPhysicalId(), ctx.region()), tags, ctx, () -> { });
    }

    /** The service answers a name in use with the code it has for any invalid input. */
    private void requireFree(StackResource r, String name, ProvisionContext ctx) {
        if (lightsail.findArn(ctx.region(), kind(r.getResourceType()), name).isEmpty()) {
            return;
        }
        if (name.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        throw CfnExceptions.alreadyExists(r.getResourceType(), name);
    }

    private static String zone(JsonNode values, String region) {
        String zone = text(values, "AvailabilityZone");
        return zone == null ? AvailabilityZones.first(region) : zone;
    }

    /** The path of each disk the template attaches, by the disk's name. */
    private static Map<String, String> disks(JsonNode values) {
        Map<String, String> disks = new LinkedHashMap<>();
        for (JsonNode disk : values.path("Hardware").path("Disks")) {
            disks.put(text(disk, "DiskName"), text(disk, "Path"));
        }
        return disks;
    }

    /** The request that opens the template's ports, null for one that names none: the instance's own stay open then. */
    private static ObjectNode ports(JsonNode values, String instance) {
        JsonNode declared = values.path("Networking").path("Ports");
        if (declared.isEmpty()) {
            return null;
        }
        ObjectNode request = MAPPER.createObjectNode().put("instanceName", instance);
        ArrayNode infos = request.putArray("portInfos");
        for (JsonNode port : declared) {
            infos.add(BatchCfnKeys.camelCased(take(port, "FromPort", "ToPort", "Protocol", "Cidrs", "Ipv6Cidrs",
                    "CidrListAliases")));
        }
        return request;
    }

    private static ObjectNode attachment(String disk, String instance, String path) {
        return MAPPER.createObjectNode().put("diskName", disk).put("instanceName", instance).put("diskPath", path);
    }

    private static ObjectNode detachment(String disk) {
        return MAPPER.createObjectNode().put("diskName", disk);
    }

    private static ObjectNode ipAttachment(String ip, String instance) {
        return MAPPER.createObjectNode().put("staticIpName", ip).put("instanceName", instance);
    }

    private static ObjectNode ipDetachment(String ip) {
        return MAPPER.createObjectNode().put("staticIpName", ip);
    }

    private static void putText(ObjectNode request, String name, String value) {
        if (value != null) {
            request.put(name, value);
        }
    }

    private static ObjectNode tagged(ObjectNode request, Map<String, String> tags) {
        tags.forEach((key, value) -> request.withArray("tags").addObject().put("key", key).put("value", value));
        return request;
    }

    private JsonNode instance(String name, String region) {
        return lightsail.getInstance(region, name).path("instance");
    }

    private JsonNode disk(String name, String region) {
        return lightsail.getDisk(region, name).path("disk");
    }

    private JsonNode staticIp(String name, String region) {
        return lightsail.getStaticIp(region, name).path("staticIp");
    }

    private JsonNode openPorts(String name, String region) {
        return instance(name, region).path("networking").path("ports");
    }

    private Map<String, String> attachedDisks(String instance, String region) {
        Map<String, String> attached = new LinkedHashMap<>();
        for (JsonNode disk : lightsail.getDisks(region).path("disks")) {
            if (instance.equals(text(disk, "attachedTo"))) {
                attached.put(text(disk, "name"), text(disk, "path"));
            }
        }
        return attached;
    }

    private void recordInstance(StackResource r, String region) {
        JsonNode instance = instance(r.getPhysicalId(), region);
        r.getAttributes().put("InstanceArn", text(instance, "arn"));
        r.getAttributes().put("SupportCode", text(instance, "supportCode"));
        r.getAttributes().put("ResourceType", text(instance, "resourceType"));
        r.getAttributes().put("IsStaticIp", text(instance, "isStaticIp"));
        r.getAttributes().put("PrivateIpAddress", text(instance, "privateIpAddress"));
        r.getAttributes().put("PublicIpAddress", text(instance, "publicIpAddress"));
        r.getAttributes().put("Ipv6Addresses", String.join(",", texts(instance, "ipv6Addresses")));
        r.getAttributes().put("UserName", text(instance, "username"));
        String keyPair = text(instance, "sshKeyName");
        if (keyPair != null) {
            r.getAttributes().put("SshKeyName", keyPair);
        }
        JsonNode location = instance.path("location");
        r.getAttributes().put("Location.AvailabilityZone", text(location, "availabilityZone"));
        r.getAttributes().put("Location.RegionName", text(location, "regionName"));
        JsonNode hardware = instance.path("hardware");
        r.getAttributes().put("Hardware.CpuCount", text(hardware, "cpuCount"));
        r.getAttributes().put("Hardware.RamSizeInGb", text(hardware, "ramSizeInGb"));
        r.getAttributes().put("State.Code", text(instance.path("state"), "code"));
        r.getAttributes().put("State.Name", text(instance.path("state"), "name"));
        r.getAttributes().put("Networking.MonthlyTransfer.GbPerMonthAllocated",
                text(instance.path("networking").path("monthlyTransfer"), "gbPerMonthAllocated"));
    }

    private void recordDisk(StackResource r, String region) {
        JsonNode disk = disk(r.getPhysicalId(), region);
        r.getAttributes().put("DiskArn", text(disk, "arn"));
        r.getAttributes().put("SupportCode", text(disk, "supportCode"));
        r.getAttributes().put("ResourceType", text(disk, "resourceType"));
        r.getAttributes().put("State", text(disk, "state"));
        r.getAttributes().put("AttachmentState", text(disk, "attachmentState"));
        r.getAttributes().put("IsAttached", text(disk, "isAttached"));
        r.getAttributes().put("Iops", text(disk, "iops"));
        r.getAttributes().put("Path", JsonNodes.asText(disk.path("path"), ""));
        r.getAttributes().put("AttachedTo", JsonNodes.asText(disk.path("attachedTo"), ""));
        r.getAttributes().put("Location.AvailabilityZone", text(disk.path("location"), "availabilityZone"));
        r.getAttributes().put("Location.RegionName", text(disk.path("location"), "regionName"));
    }

    private void recordKeyPair(StackResource r, String region) {
        JsonNode pair = lightsail.getKeyPair(region, r.getPhysicalId()).path("keyPair");
        r.getAttributes().put("KeyPairArn", text(pair, "arn"));
        r.getAttributes().put("Fingerprint", text(pair, "fingerprint"));
        r.getAttributes().put("SupportCode", text(pair, "supportCode"));
        r.getAttributes().put("ResourceType", text(pair, "resourceType"));
        r.getAttributes().put("CreatedAt",
                BigDecimal.valueOf(JsonNodes.asDouble(pair.path("createdAt"), 0)).toPlainString());
    }

    private static String kind(String resourceType) {
        return switch (resourceType) {
            case INSTANCE -> LightsailResourceType.INSTANCE.typeName();
            case DISK -> LightsailResourceType.DISK.typeName();
            case STATIC_IP -> LightsailResourceType.STATIC_IP.typeName();
            case KEY_PAIR -> LightsailResourceType.KEY_PAIR.typeName();
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        };
    }

    private String arn(String resourceType, String name, String region) {
        return lightsail.findArn(region, kind(resourceType), name).orElseThrow(() -> new AwsException(
                "NotFoundException", kind(resourceType) + " " + name + " was not found", 400));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        if (INSTANCE.equals(resourceType)) {
            held.set("ports", openPorts(physicalId, region).deepCopy());
            attachedDisks(physicalId, region).forEach(held.putObject("disks")::put);
        } else if (STATIC_IP.equals(resourceType)) {
            held.put("attachedTo", text(staticIp(physicalId, region), "attachedTo"));
        }
        return held;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (STATIC_IP.equals(resourceType)) {
            attachIp(physicalId, text(staticIp(physicalId, region), "attachedTo"), text(held, "attachedTo"), region);
        } else if (INSTANCE.equals(resourceType)) {
            ObjectNode ports = MAPPER.createObjectNode();
            ports.set("portInfos", held.path("ports"));
            lightsail.putInstancePorts(region, physicalId, ports, false);
            JsonNode before = held.path("disks");
            Set<String> attached = attachedDisks(physicalId, region).keySet();
            attached.stream().filter(disk -> !before.has(disk)).forEach(disk -> lightsail.detachDisk(region, disk));
            before.properties().stream().filter(disk -> !attached.contains(disk.getKey()))
                    .forEach(disk -> lightsail.attachDisk(region,
                            attachment(disk.getKey(), physicalId, JsonNodes.asText(disk.getValue()))));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return lightsail.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        lightsail.tagResource(region, tagged(MAPPER.createObjectNode().put("resourceArn", arn), tags));
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("resourceArn", arn);
        keys.forEach(request.putArray("tagKeys")::add);
        lightsail.untagResource(region, request);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case INSTANCE -> lightsail.deleteInstance(region, physicalId);
                case DISK -> lightsail.deleteDisk(region, physicalId);
                case STATIC_IP -> lightsail.releaseStaticIp(region, physicalId);
                case KEY_PAIR -> lightsail.deleteKeyPair(region, physicalId);
                default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
            }
        }, "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
