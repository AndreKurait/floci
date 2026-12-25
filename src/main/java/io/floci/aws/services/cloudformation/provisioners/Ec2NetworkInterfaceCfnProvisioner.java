package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Service.NetworkInterfaceAttributeChange;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Provisions {@code AWS::EC2::NetworkInterface} and {@code AWS::EC2::NetworkInterfaceAttachment}. */
@ApplicationScoped
public class Ec2NetworkInterfaceCfnProvisioner implements CfnResourceProvisioner {

    private static final String INTERFACE = "AWS::EC2::NetworkInterface";
    private static final String ATTACHMENT = "AWS::EC2::NetworkInterfaceAttachment";
    private static final String SNAPSHOT_ATTR = "__FlociEc2NetworkInterfaceUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2NetworkInterfaceTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    public Ec2NetworkInterfaceCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INTERFACE, ATTACHMENT);
    }

    @Override
    public Map<String, Set<String>> listAttributes() {
        return Map.of(INTERFACE, Set.of("SecondaryPrivateIpAddresses"));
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
            case INTERFACE -> {
                if (update) {
                    updateInterface(r, props, ctx);
                } else {
                    createInterface(r, props, ctx);
                }
            }
            case ATTACHMENT -> {
                if (update) {
                    updateAttachment(r, props, ctx);
                } else {
                    attach(r, props, ctx);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
        SettledValues.record(r, digest);
    }

    private void createInterface(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String primary = ctx.resolveOptional(props, "PrivateIpAddress");
        PrivateAddresses named = privateAddresses(props, ctx);
        if (primary != null && named.primary() != null) {
            throw new AwsException("InvalidParameterCombination",
                    "PrivateIpAddress cannot be combined with a PrivateIpAddresses entry marked Primary", 400);
        }
        List<String> ipv6Addresses = ipv6Addresses(props, ctx);
        Integer ipv6Count = ctx.resolveOptionalInt(props, "Ipv6AddressCount");
        Ec2Service.requireIpv6Source(ipv6Addresses.isEmpty() ? null : "Ipv6Addresses", ipv6Count);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<Tag> interfaceTags = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(interfaceTags);
        boolean unchecked = Boolean.FALSE.equals(ctx.resolveOptionalBoolean(props, "SourceDestCheck"));
        String hostnameType = ctx.resolveOptionalWritten(props, "PublicIpDnsHostnameTypeSpecification");

        NetworkInterface made = ec2.createNetworkInterface(region, ctx.resolveOptional(props, "SubnetId"),
                ctx.resolveOptional(props, "Description"), primary != null ? primary : named.primary(),
                named.secondaries(), ipv6Addresses, ipv6Count, ctx.resolveStringList(props, "GroupSet"),
                interfaceTags, ctx.resolveOptionalInt(props, "SecondaryPrivateIpAddressCount"));
        String id = made.getNetworkInterfaceId();
        r.setPhysicalId(id);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        publish(r, made);
        // CreateNetworkInterface has a member for neither, so each takes a request of its own.
        CfnRollback.guarded(r, ctx, true, () -> ec2.deleteNetworkInterface(region, id), () -> { }, () -> {
            if (hostnameType != null) {
                ctx.requireCall(r, "ec2:ModifyPublicIpDnsNameOptions", JsonNodeFactory.instance.objectNode()
                        .put("NetworkInterfaceId", id).put("HostnameType", hostnameType));
            }
            if (unchecked) {
                ctx.requireCall(r, "ec2:ModifyNetworkInterfaceAttribute", JsonNodeFactory.instance.objectNode()
                        .put("NetworkInterfaceId", id)
                        .set("SourceDestCheck", JsonNodeFactory.instance.objectNode().put("Value", false)));
                modify(region, id, List.of(), null, false);
            }
        });
    }

    private void updateInterface(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        NetworkInterface held = networkInterface(region, id);
        requireSamePrivateAddresses(props, held, ctx);
        List<String> ipv6 = ipv6Addresses(props, ctx);
        Integer ipv6Count = ctx.resolveOptionalInt(props, "Ipv6AddressCount");
        Ec2Service.requireIpv6Source(ipv6.isEmpty() ? null : "Ipv6Addresses", ipv6Count);
        List<String> groups = ctx.resolveStringList(props, "GroupSet");
        String description = ctx.resolveOptional(props, "Description");
        Boolean declaredCheck = ctx.resolveOptionalBoolean(props, "SourceDestCheck");
        // "The default value is true".
        boolean check = declaredCheck != null ? declaredCheck
                : ctx.previouslyDeclared("SourceDestCheck") || held.isSourceDestCheck();
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> currentTags = Ec2Tags.current(ec2, region, id);

        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", id)
                .put("description", held.getDescription()).put("sourceDestCheck", held.isSourceDestCheck());
        groupIds(held).forEach(snapshot.putArray("groups")::add);
        held.getIpv6Addresses().forEach(snapshot.putArray("ipv6Addresses")::add);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, currentTags, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            Ec2Tags.reconcileOwned(ec2, region, id, owned, tags, currentTags);
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            settle(region, id, groups, description, check, ipv6, ipv6Count);
            publish(r, networkInterface(region, id));
        });
    }

    /** Floci has no AssignPrivateIpAddresses, so an update that needs it says so instead of leaving the addresses. */
    private static void requireSamePrivateAddresses(JsonNode props, NetworkInterface held, ProvisionContext ctx) {
        PrivateAddresses named = privateAddresses(props, ctx);
        Integer count = ctx.resolveOptionalInt(props, "SecondaryPrivateIpAddressCount");
        List<String> secondaries = secondaries(held);
        boolean moves = named.primary() != null && !named.primary().equals(held.getPrivateIpAddress())
                || !named.secondaries().isEmpty()
                        && !new HashSet<>(named.secondaries()).equals(new HashSet<>(secondaries))
                || count != null && count != secondaries.size();
        if (moves) {
            throw new AwsException("UnsupportedOperation", "Floci cannot change the private IPv4 addresses of an "
                    + INTERFACE + " (PrivateIpAddresses, SecondaryPrivateIpAddressCount).", 400);
        }
    }

    /**
     * What the interface loses goes first and an address it gets comes last, so that no address is reachable through
     * groups it has neither before nor after. Null and an empty list leave what the interface has.
     */
    private void settle(String region, String id, List<String> groups, String description, boolean check,
                        List<String> ipv6, Integer ipv6Count) {
        NetworkInterface held = networkInterface(region, id);
        List<String> current = held.getIpv6Addresses();
        Set<InetAddress> kept = new HashSet<>();
        ipv6.forEach(address -> kept.add(literal(address)));
        List<String> stale = !ipv6.isEmpty()
                ? current.stream().filter(address -> !kept.contains(literal(address))).toList()
                : ipv6Count != null && ipv6Count < current.size()
                        ? new ArrayList<>(current.subList(ipv6Count, current.size())) : List.of();
        int more = ipv6Count == null ? 0 : ipv6Count - current.size();

        if (!stale.isEmpty()) {
            ec2.unassignIpv6Addresses(region, id, stale);
        }
        boolean otherGroups = !groups.isEmpty() && !new HashSet<>(groups).equals(new HashSet<>(groupIds(held)));
        boolean otherDescription = description != null && !description.equals(held.getDescription());
        boolean otherCheck = check != held.isSourceDestCheck();
        if (otherGroups || otherDescription || otherCheck) {
            modify(region, id, otherGroups ? groups : List.of(), otherDescription ? description : null,
                    otherCheck ? check : null);
        }
        if (!ipv6.isEmpty()) {
            ec2.assignIpv6Addresses(region, id, ipv6, null);
        } else if (more > 0) {
            ec2.assignIpv6Addresses(region, id, List.of(), more);
        }
    }

    private static InetAddress literal(String address) {
        try {
            return InetAddress.ofLiteral(address);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue", "Invalid IPv6 address: " + address, 400);
        }
    }

    private void modify(String region, String id, List<String> groups, String description, Boolean check) {
        ec2.modifyNetworkInterfaceAttribute(region, id,
                new NetworkInterfaceAttributeChange(groups, description, check, null, null), false);
    }

    private void undoInPlace(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        String id = CfnRollback.snapshotText(before, "id");
        if (before.has("deleteOnTermination")) {
            deleteOnTermination(region, id, r.getPhysicalId(), before.path("deleteOnTermination").booleanValue());
        } else {
            List<String> ipv6 = texts(before.path("ipv6Addresses"));
            String description = CfnRollback.snapshotText(before, "description");
            settle(region, id, texts(before.path("groups")), description == null ? "" : description,
                    before.path("sourceDestCheck").booleanValue(), ipv6, ipv6.isEmpty() ? 0 : null);
            Ec2Tags.restoreOwned(ec2, region, id, r, TAG_KEYS_ATTR, before);
            publish(r, networkInterface(region, id));
        }
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNodes::asText).toList();
    }

    /** An interface still attached can't be attached again, on AWS too. */
    private void attach(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String interfaceId = ctx.resolveOptional(props, "NetworkInterfaceId");
        Integer deviceIndex = ctx.resolveOptionalInt(props, "DeviceIndex");
        if (deviceIndex == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter DeviceIndex", 400);
        }
        boolean deletes = deletesOnTermination(props, ctx);
        NetworkInterfaceAttachment made = ec2.attachNetworkInterface(region, interfaceId,
                ctx.resolveOptional(props, "InstanceId"), deviceIndex);
        String attachmentId = made.getAttachmentId();
        r.setPhysicalId(attachmentId);
        r.getAttributes().put("AttachmentId", attachmentId);
        CfnRollback.guarded(r, ctx, true, () -> ec2.detachNetworkInterface(region, attachmentId, true), () -> { },
                () -> deleteOnTermination(region, interfaceId, attachmentId, deletes));
    }

    private void updateAttachment(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String interfaceId = ctx.resolveOptional(props, "NetworkInterfaceId");
        NetworkInterfaceAttachment held = networkInterface(region, interfaceId).getAttachment();
        if (held == null || !Objects.equals(held.getAttachmentId(), ctx.priorPhysicalId())) {
            throw new AwsException("InvalidAttachmentID.NotFound",
                    "The attachment ID '" + ctx.priorPhysicalId() + "' does not exist", 400);
        }
        boolean before = held.isDeleteOnTermination();
        deleteOnTermination(region, interfaceId, ctx.priorPhysicalId(), deletesOnTermination(props, ctx));
        r.getAttributes().put(SNAPSHOT_ATTR, MAPPER.createObjectNode().put("region", region).put("id", interfaceId)
                .put("deleteOnTermination", before).toString());
    }

    /** "By default, this value is set to true". */
    private static boolean deletesOnTermination(JsonNode props, ProvisionContext ctx) {
        return !Boolean.FALSE.equals(ctx.resolveOptionalBoolean(props, "DeleteOnTermination"));
    }

    private void deleteOnTermination(String region, String interfaceId, String attachmentId, boolean value) {
        ec2.modifyNetworkInterfaceAttribute(region, interfaceId,
                new NetworkInterfaceAttributeChange(List.of(), null, null, attachmentId, value), false);
    }

    private NetworkInterface networkInterface(String region, String id) {
        return ec2.describeNetworkInterfaces(region, List.of(id), Map.of()).networkInterfaces().getFirst();
    }

    private static void publish(StackResource r, NetworkInterface held) {
        r.getAttributes().put("Id", held.getNetworkInterfaceId());
        r.getAttributes().put("VpcId", held.getVpcId());
        r.getAttributes().put("PrimaryPrivateIpAddress", held.getPrivateIpAddress());
        r.getAttributes().put("SecondaryPrivateIpAddresses", String.join(",", secondaries(held)));
    }

    private static List<String> secondaries(NetworkInterface held) {
        return held.getPrivateIpAddresses().stream().filter(address -> !address.isPrimary())
                .map(NetworkInterfacePrivateIpAddress::getPrivateIpAddress).toList();
    }

    private static List<String> groupIds(NetworkInterface held) {
        return held.getGroups().stream().map(GroupIdentifier::getGroupId).toList();
    }

    private record PrivateAddresses(String primary, List<String> secondaries) { }

    private static PrivateAddresses privateAddresses(JsonNode props, ProvisionContext ctx) {
        String primary = null;
        List<String> secondaries = new ArrayList<>();
        for (JsonNode entry : ctx.engine().resolveNodeOmittingNoValue(props.path("PrivateIpAddresses"))) {
            String address = JsonNodes.asText(entry.path("PrivateIpAddress"));
            if (!Boolean.parseBoolean(JsonNodes.asText(entry.path("Primary")))) {
                secondaries.add(address);
            } else if (primary == null) {
                primary = address;
            } else {
                throw new AwsException("InvalidParameterValue",
                        "Only one private IP address can be designated as primary", 400);
            }
        }
        return new PrivateAddresses(primary, secondaries);
    }

    private static List<String> ipv6Addresses(JsonNode props, ProvisionContext ctx) {
        List<String> addresses = new ArrayList<>();
        for (JsonNode entry : ctx.engine().resolveNodeOmittingNoValue(props.path("Ipv6Addresses"))) {
            addresses.add(JsonNodes.asText(entry.path("Ipv6Address")));
        }
        return addresses;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (INTERFACE.equals(resourceType)) {
            CfnDeletes.safeDelete("network interface", physicalId, () -> ec2.deleteNetworkInterface(region, physicalId),
                    "InvalidNetworkInterfaceID.NotFound");
            return;
        }
        CfnDeletes.safeDelete("network interface attachment", physicalId,
                () -> ec2.detachNetworkInterface(region, physicalId, true), "InvalidAttachmentID.NotFound");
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
