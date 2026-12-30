package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Service.NetworkInterfaceAttributeChange;
import io.floci.aws.services.ec2.PrivateAddresses;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Provisions {@code AWS::EC2::NetworkInterface} and {@code AWS::EC2::NetworkInterfaceAttachment}. An update writes
 * what it gives another value and leaves the rest, which may have been changed outside the stack since.
 */
@ApplicationScoped
public class Ec2NetworkInterfaceCfnProvisioner implements CfnSnapshotUndo {

    private static final String INTERFACE = "AWS::EC2::NetworkInterface";
    private static final String ATTACHMENT = "AWS::EC2::NetworkInterfaceAttachment";
    private static final String SNAPSHOT = "__FlociNetworkInterfaceUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociNetworkInterfaceTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    @Inject
    public Ec2NetworkInterfaceCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INTERFACE, ATTACHMENT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        String type = r.getResourceType();
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean exists = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        PropertyChanges changes = ctx.changes(type, props);
        boolean kept = exists && !changes.requiresReplacement();
        if (ATTACHMENT.equals(type)) {
            provisionAttachment(r, given, ctx, exists, kept);
            return;
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (kept) {
            updateInterface(r, new Update(CfnPropertyTypes.readValidated(type, ctx.priorProperties(),
                    ctx.priorEngine()), given, changes), tags, ctx);
        } else {
            createInterface(r, given, tags, ctx);
        }
    }

    private void createInterface(StackResource r, JsonNode given, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        List<NetworkInterfacePrivateIpAddress> listed = given.path("PrivateIpAddresses").valueStream().map(entry -> {
            NetworkInterfacePrivateIpAddress address = new NetworkInterfacePrivateIpAddress();
            address.setPrivateIpAddress(entry.path("PrivateIpAddress").stringValue());
            address.setPrimary(entry.path("Primary").booleanValue(false));
            return address;
        }).toList();
        PrivateAddresses addresses = PrivateAddresses.of(given.path("PrivateIpAddress").stringValue(null), listed);
        NetworkInterface made = ec2.createNetworkInterface(region, given.path("SubnetId").stringValue(),
                given.path("Description").stringValue(null), addresses.primary(), addresses.secondaries(),
                ipv6Addresses(given), count(given, "Ipv6AddressCount"), texts(given.path("GroupSet")),
                Ec2Tags.validatedTags(tags), count(given, "SecondaryPrivateIpAddressCount"));
        String id = made.getNetworkInterfaceId();
        r.setPhysicalId(id);
        // CreateNetworkInterface has no member for the check.
        CfnRollback.guarded(r, ctx, true, () -> ec2.deleteNetworkInterface(region, id), () -> { }, () -> {
            if (!given.path("SourceDestCheck").booleanValue(true)) {
                modify(region, id, List.of(), null, false);
            }
        });
        r.getAttributes().put("Id", id);
        r.getAttributes().put("VpcId", made.getVpcId());
        r.getAttributes().put("PrimaryPrivateIpAddress", made.getPrivateIpAddress());
        r.getAttributes().put("SecondaryPrivateIpAddresses", made.getPrivateIpAddresses().stream()
                .filter(address -> !address.isPrimary()).map(NetworkInterfacePrivateIpAddress::getPrivateIpAddress)
                .collect(Collectors.joining(",")));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** What an update gives another value than the stack gave it before, both as the schema types them. */
    private record Update(JsonNode before, JsonNode given, PropertyChanges changes) {

        boolean moves(String name) {
            return !before.path(name).equals(given.path(name));
        }

        /** Also what the change record says is to be written again. */
        boolean writes(String name) {
            PropertyChanges.Kind kind = changes.kindOf(name);
            return moves(name) || kind != null && kind != PropertyChanges.Kind.UNCHANGED;
        }
    }

    private void updateInterface(StackResource r, Update update, Map<String, String> tags, ProvisionContext ctx) {
        for (String name : List.of("PrivateIpAddresses", "SecondaryPrivateIpAddressCount")) {
            if (update.moves(name)) {
                throw new AwsException("UnsupportedOperation",
                        "Updating " + name + " of a network interface is not supported.", 400);
            }
        }
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        JsonNode given = update.given();
        NetworkInterface held = networkInterface(region, id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        List<String> groups = update.writes("GroupSet") ? texts(given.path("GroupSet")) : List.of();
        if (!groups.isEmpty()) {
            groupIds(held).forEach(snapshot.putArray("groups")::add);
        }
        String description = update.writes("Description") ? given.path("Description").stringValue(null) : null;
        if (description != null) {
            snapshot.put("description", held.getDescription() == null ? "" : held.getDescription());
        }
        // "The default value is true."
        Boolean check = update.writes("SourceDestCheck") ? given.path("SourceDestCheck").booleanValue(true) : null;
        if (check != null) {
            snapshot.put("sourceDestCheck", held.isSourceDestCheck());
        }
        Ipv6Move ipv6 = Ipv6Move.NONE;
        if (update.writes("Ipv6Addresses") || update.writes("Ipv6AddressCount")) {
            ipv6 = ipv6Move(held.getIpv6Addresses(), given);
            held.getIpv6Addresses().forEach(snapshot.putArray("ipv6Addresses")::add);
        }
        Settings settings = new Settings(groups, description, check, ipv6);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> currentTags = Ec2Tags.current(ec2, region, id);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, currentTags, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            settle(region, id, settings);
            Ec2Tags.reconcileOwned(ec2, region, id, owned, tags, currentTags);
        });
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** What {@link #settle} writes: no groups, a null and no move each leave what the interface has. */
    private record Settings(List<String> groups, String description, Boolean check, Ipv6Move ipv6) { }

    /** The IPv6 addresses an interface loses, and those it gets, by name or {@code more} of any. */
    private record Ipv6Move(List<String> stale, List<String> named, int more) {

        static final Ipv6Move NONE = new Ipv6Move(List.of(), List.of(), 0);

        static Ipv6Move to(List<String> held, List<String> wanted) {
            return new Ipv6Move(held.stream().filter(address -> !wanted.contains(address)).toList(),
                    wanted.stream().filter(address -> !held.contains(address)).toList(), 0);
        }
    }

    /** To the named addresses or to the number of them; with neither the interface keeps what it has. */
    private static Ipv6Move ipv6Move(List<String> held, JsonNode given) {
        List<String> named = ipv6Addresses(given);
        Integer count = count(given, "Ipv6AddressCount");
        Ec2Service.requireIpv6Source(named.isEmpty() ? null : "Ipv6Addresses", count);
        if (!named.isEmpty()) {
            return Ipv6Move.to(held, named);
        }
        if (count == null) {
            return Ipv6Move.NONE;
        }
        int kept = Math.min(count, held.size());
        return new Ipv6Move(List.copyOf(held.subList(kept, held.size())), List.of(), count - kept);
    }

    /**
     * What the interface loses goes first and an address it gets comes last, so that no address is reachable through
     * groups it has neither before nor after.
     */
    private void settle(String region, String id, Settings settings) {
        Ipv6Move ipv6 = settings.ipv6();
        if (!ipv6.stale().isEmpty()) {
            ec2.unassignIpv6Addresses(region, id, ipv6.stale());
        }
        if (!settings.groups().isEmpty() || settings.description() != null || settings.check() != null) {
            modify(region, id, settings.groups(), settings.description(), settings.check());
        }
        if (!ipv6.named().isEmpty() || ipv6.more() > 0) {
            ec2.assignIpv6Addresses(region, id, ipv6.named(), ipv6.named().isEmpty() ? ipv6.more() : null);
        }
    }

    private void modify(String region, String id, List<String> groups, String description, Boolean check) {
        ec2.modifyNetworkInterfaceAttribute(region, id,
                new NetworkInterfaceAttributeChange(groups, description, check, null, null), false);
    }

    /** One that replaces another takes its place, so the same interface or device index can be attached again. */
    private void provisionAttachment(StackResource r, JsonNode given, ProvisionContext ctx, boolean exists,
                                     boolean kept) {
        String region = ctx.region();
        String priorId = exists ? ctx.priorPhysicalId() : null;
        String interfaceId = given.path("NetworkInterfaceId").stringValue();
        // "By default, this value is set to true."
        boolean deletes = given.path("DeleteOnTermination").booleanValue(true);
        ObjectNode snapshot = attachmentSnapshot(region, ec2.interfaceAttachedAs(region, priorId), !kept);
        if (kept) {
            deleteOnTermination(region, interfaceId, priorId, deletes);
        } else {
            publish(r, ec2.attachNetworkInterface(region, interfaceId, given.path("InstanceId").stringValue(),
                    ctx.resolveOptionalInt(given, "DeviceIndex"), deletes, priorId));
        }
        if (snapshot != null) {
            r.getAttributes().put(SNAPSHOT, snapshot.toString());
        }
    }

    private static ObjectNode attachmentSnapshot(String region, NetworkInterface former, boolean replaced) {
        if (former == null) {
            return null;
        }
        NetworkInterfaceAttachment attachment = former.getAttachment();
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", former.getNetworkInterfaceId())
                .put("deleteOnTermination", attachment.isDeleteOnTermination());
        if (replaced) {
            snapshot.put("instanceId", attachment.getInstanceId()).put("deviceIndex", attachment.getDeviceIndex());
        }
        return snapshot;
    }

    private static void publish(StackResource r, NetworkInterfaceAttachment attachment) {
        r.setPhysicalId(attachment.getAttachmentId());
        r.getAttributes().put("AttachmentId", attachment.getAttachmentId());
    }

    private void deleteOnTermination(String region, String interfaceId, String attachmentId, boolean value) {
        ec2.modifyNetworkInterfaceAttribute(region, interfaceId,
                new NetworkInterfaceAttributeChange(List.of(), null, null, attachmentId, value), false);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (INTERFACE.equals(resourceType)) {
            CfnDeletes.safeDelete("network interface", physicalId,
                    () -> ec2.deleteNetworkInterface(region, physicalId), "InvalidNetworkInterfaceID.NotFound");
            return;
        }
        CfnDeletes.safeDelete("network interface attachment", physicalId,
                () -> ec2.detachNetworkInterface(region, physicalId, true), "InvalidAttachmentID.NotFound");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    /** Detaching the attachment that replaced one leaves its interface detached, so the first is made again. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoReplacementFromSnapshot(resource);
    }

    /** An attachment that was replaced comes back under the ID of a new one. */
    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = CfnRollback.snapshotText(snapshot, "region");
        if (INTERFACE.equals(resource.getResourceType())) {
            restoreInterface(resource, region, snapshot);
            return;
        }
        String interfaceId = CfnRollback.snapshotText(snapshot, "id");
        boolean deletes = snapshot.path("deleteOnTermination").booleanValue();
        if (snapshot.has("instanceId")) {
            publish(resource, ec2.attachNetworkInterface(region, interfaceId,
                    CfnRollback.snapshotText(snapshot, "instanceId"), snapshot.path("deviceIndex").intValue(), deletes,
                    null));
        } else {
            deleteOnTermination(region, interfaceId, resource.getPhysicalId(), deletes);
        }
    }

    private void restoreInterface(StackResource resource, String region, JsonNode snapshot) {
        String id = resource.getPhysicalId();
        Ipv6Move ipv6 = snapshot.has("ipv6Addresses")
                ? Ipv6Move.to(networkInterface(region, id).getIpv6Addresses(), texts(snapshot.path("ipv6Addresses")))
                : Ipv6Move.NONE;
        settle(region, id, new Settings(texts(snapshot.path("groups")),
                CfnRollback.snapshotText(snapshot, "description"),
                snapshot.has("sourceDestCheck") ? snapshot.path("sourceDestCheck").booleanValue() : null, ipv6));
        Ec2Tags.restoreOwned(ec2, region, id, resource, TAG_KEYS_ATTR, snapshot);
    }

    private NetworkInterface networkInterface(String region, String id) {
        return ec2.describeNetworkInterfaces(region, List.of(id), Map.of()).networkInterfaces().getFirst();
    }

    private static List<String> groupIds(NetworkInterface held) {
        return held.getGroups().stream().map(GroupIdentifier::getGroupId).toList();
    }

    /** As EC2 stores them, so that another spelling of an address is no other address. */
    private static List<String> ipv6Addresses(JsonNode given) {
        return given.path("Ipv6Addresses").valueStream().map(entry -> entry.path("Ipv6Address").stringValue())
                .map(address -> CidrCanonicalizer.canonicalOrSelf(address + "/128").replace("/128", "")).toList();
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNodes::asText).toList();
    }

    private static Integer count(JsonNode given, String name) {
        return given.has(name) ? given.path(name).intValue() : null;
    }
}
