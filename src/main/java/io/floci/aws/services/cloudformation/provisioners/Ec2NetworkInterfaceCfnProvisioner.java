package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Service.NetworkInterfaceAttributeChange;
import io.floci.aws.services.ec2.PrefixRequest;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.NetworkInterfacePrivateIpAddress;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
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
    public Map<String, Set<String>> commaListAttributes() {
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
                NetworkInterface held = update ? networkInterface(ctx.region(), ctx.priorPhysicalId()) : null;
                if (held != null && !needsAnother(held, props, ctx)) {
                    updateInterface(r, held, props, ctx);
                } else {
                    if (held != null) {
                        ctx.requireCreate(r, props, true);
                    }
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

    /**
     * Whether the update asks for what EC2 changes on no interface: another primary private address, or an end of the
     * primary IPv6 address. PrivateIpAddresses and EnablePrimaryIpv6 are conditional create-only properties in the
     * registry, and "the resource will be replaced if it cannot be updated"
     * (https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-schema.html).
     */
    private static boolean needsAnother(NetworkInterface held, JsonNode props, ProvisionContext ctx) {
        String primary = privateAddresses(props, ctx).primary();
        return primary != null && !primary.equals(held.getPrivateIpAddress())
                || held.isPrimaryIpv6() && !ctx.leaves(INTERFACE, props, "EnablePrimaryIpv6")
                && Boolean.FALSE.equals(ctx.resolveOptionalBoolean(props, "EnablePrimaryIpv6"));
    }

    /** So a change set says of an interface that {@link #needsAnother} that it is made anew. */
    @Override
    public Map<String, CfnReplacement> conditionalReplacements(String resourceType, JsonNode priorProperties,
                                                               JsonNode properties) {
        Map<String, CfnReplacement> replacements = new HashMap<>();
        if (INTERFACE.equals(resourceType)) {
            JsonNode before = declaredPrimary(priorProperties);
            JsonNode after = declaredPrimary(properties);
            if (!after.isMissingNode() && !after.equals(before)) {
                replacements.put("PrivateIpAddresses", before.isString() && after.isString()
                        ? CfnReplacement.ALWAYS : CfnReplacement.CONDITIONAL);
            }
            if (JsonNodes.asBoolean(priorProperties.path("EnablePrimaryIpv6"), false)
                    && !JsonNodes.asBoolean(properties.path("EnablePrimaryIpv6"), true)) {
                replacements.put("EnablePrimaryIpv6", CfnReplacement.ALWAYS);
            }
        }
        return replacements;
    }

    private static JsonNode declaredPrimary(JsonNode properties) {
        for (JsonNode entry : properties.path("PrivateIpAddresses")) {
            if (JsonNodes.asBoolean(entry.path("Primary"), false)) {
                return entry.path("PrivateIpAddress");
            }
        }
        return MissingNode.getInstance();
    }

    private void createInterface(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String primary = ctx.resolveOptional(props, "PrivateIpAddress");
        PrivateAddresses named = privateAddresses(props, ctx);
        if (primary != null && named.primary() != null) {
            throw new AwsException("InvalidParameterCombination",
                    "PrivateIpAddress cannot be combined with a PrivateIpAddresses entry marked Primary", 400);
        }
        Integer secondaryCount = ctx.resolveOptionalInt(props, "SecondaryPrivateIpAddressCount");
        List<String> ipv6Addresses = entries(props, "Ipv6Addresses", "Ipv6Address", ctx);
        Integer ipv6Count = ctx.resolveOptionalInt(props, "Ipv6AddressCount");
        Ec2Service.requireIpv6Source(ipv6Addresses.isEmpty() ? null : "Ipv6Addresses", ipv6Count);
        PrefixRequest ipv4Prefixes = ipv4Prefixes(props, ctx);
        PrefixRequest ipv6Prefixes = ipv6Prefixes(props, ctx);
        Ec2Service.requirePrefixesAlone(
                named.primary() != null || !named.secondaries().isEmpty() || secondaryCount != null, ipv4Prefixes,
                !ipv6Addresses.isEmpty() || ipv6Count != null, ipv6Prefixes);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<Tag> interfaceTags = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(interfaceTags);
        boolean unchecked = Boolean.FALSE.equals(ctx.resolveOptionalBoolean(props, "SourceDestCheck"));
        String hostnameType = ctx.resolveOptionalWritten(props, "PublicIpDnsHostnameTypeSpecification");
        boolean primaryIpv6 = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "EnablePrimaryIpv6"));

        NetworkInterface made = ec2.createNetworkInterface(region, ctx.resolveOptional(props, "SubnetId"),
                ctx.resolveOptional(props, "Description"), primary != null ? primary : named.primary(),
                named.secondaries(), ipv6Addresses, ipv6Count, ctx.resolveStringList(props, "GroupSet"),
                interfaceTags, secondaryCount, ipv4Prefixes, ipv6Prefixes);
        String id = made.getNetworkInterfaceId();
        r.setPhysicalId(id);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        publish(r, made);
        // CreateNetworkInterface has a member for neither, so each takes a request of its own.
        CfnRollback.guarded(r, ctx, true, () -> ec2.deleteNetworkInterface(region, id), () -> { }, () -> {
            if (primaryIpv6) {
                publish(r, ec2.enablePrimaryIpv6(region, id));
            }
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

    private void updateInterface(StackResource r, NetworkInterface held, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        PrivateAddresses named = privateAddresses(props, ctx);
        Wanted ipv4 = new Wanted(named.secondaries(), ctx.resolveOptionalInt(props, "SecondaryPrivateIpAddressCount"));
        Ec2Service.requireSecondarySource(!ipv4.named().isEmpty(), ipv4.count());
        Wanted ipv6 = new Wanted(entries(props, "Ipv6Addresses", "Ipv6Address", ctx),
                ctx.resolveOptionalInt(props, "Ipv6AddressCount"));
        Ec2Service.requireIpv6Source(ipv6.named().isEmpty() ? null : "Ipv6Addresses", ipv6.count());
        PrefixRequest ipv4Prefixes = ipv4Prefixes(props, ctx);
        PrefixRequest ipv6Prefixes = ipv6Prefixes(props, ctx);
        Ec2Service.requirePrefixesAlone(false, ipv4Prefixes, false, ipv6Prefixes);
        // What the update leaves is not written again: it may have been changed outside the stack since.
        AddressMoves moves = new WantedAddresses(
                ctx.leaves(INTERFACE, props, "PrivateIpAddresses", "SecondaryPrivateIpAddressCount")
                        ? Wanted.AS_IT_IS : ipv4,
                ctx.leaves(INTERFACE, props, "Ipv4Prefixes", "Ipv4PrefixCount")
                        ? Wanted.AS_IT_IS : Wanted.of(ipv4Prefixes),
                ctx.leaves(INTERFACE, props, "Ipv6Addresses", "Ipv6AddressCount") ? Wanted.AS_IT_IS : ipv6,
                ctx.leaves(INTERFACE, props, "Ipv6Prefixes", "Ipv6PrefixCount")
                        ? Wanted.AS_IT_IS : Wanted.of(ipv6Prefixes)).moves(held);
        JsonNode written = ctx.written(INTERFACE, props);
        List<String> groups = ctx.resolveStringList(written, "GroupSet");
        String description = ctx.resolveOptional(written, "Description");
        Boolean declaredCheck = ctx.resolveOptionalBoolean(written, "SourceDestCheck");
        // "The default value is true".
        boolean check = declaredCheck != null ? declaredCheck
                : ctx.changes(INTERFACE, props).dropped().contains("SourceDestCheck") || held.isSourceDestCheck();
        // Left alone where the template does not change it: a detach has ended it.
        Boolean primaryIpv6 = ctx.leaves(INTERFACE, props, "EnablePrimaryIpv6") ? null
                : ctx.resolveOptionalBoolean(props, "EnablePrimaryIpv6");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> currentTags = Ec2Tags.current(ec2, region, id);
        requireMove(r, id, moves.ipv4(), "PrivateIpAddresses", ctx);
        requireMove(r, id, moves.ipv6(), "Ipv6Addresses", ctx);

        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", id);
        putSettings(snapshot, held);
        moves.ipv4().note(snapshot, "ipv4", "privateIpAddresses", secondaries(held), held.getIpv4Prefixes());
        moves.ipv6().note(snapshot, "ipv6", "ipv6Addresses", held.getIpv6Addresses(), held.getIpv6Prefixes());
        Ec2Tags.snapshotOwned(snapshot, owned, tags, currentTags, r.getAttributes().get(TAG_KEYS_ATTR));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            if (!ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2, region, id, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags), currentTags);
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            settle(region, held, groups, description, check, moves);
            if (primaryIpv6 != null) {
                ec2.modifyNetworkInterfaceAttribute(region, id,
                        new NetworkInterfaceAttributeChange(List.of(), null, null, null, null, primaryIpv6), false);
            }
            publish(r, networkInterface(region, id));
        });
    }

    /**
     * Requires the requests that take addresses from the interface and give it others, and has the rollback ask for
     * those that undo them. A lower number or another address in a template says only that the property is written.
     */
    private static void requireMove(StackResource r, String id, Move move, String addresses, ProvisionContext ctx) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("NetworkInterfaceId", id);
        if (move.takes()) {
            ctx.requireUpdateCall(r, "ec2:Unassign" + addresses, request);
            ctx.undoneBy(r, "ec2:Assign" + addresses, request);
        }
        if (move.gives()) {
            ctx.requireUpdateCall(r, "ec2:Assign" + addresses, request);
            ctx.undoneBy(r, "ec2:Unassign" + addresses, request);
        }
    }

    /**
     * Addresses or prefixes an interface is to have: the named ones, or a number of any. With neither it keeps what it
     * has.
     */
    private record Wanted(List<String> named, Integer count) {
        static final Wanted AS_IT_IS = new Wanted(List.of(), null);

        static Wanted of(PrefixRequest prefixes) {
            return new Wanted(prefixes.named(), prefixes.count());
        }

        /** Those of a snapshot, which lacks what its update left alone. */
        static Wanted before(JsonNode snapshot, String field) {
            List<String> held = texts(snapshot.path(field));
            return new Wanted(held, held.isEmpty() && snapshot.has(field) ? 0 : null);
        }

        List<String> leaving(List<String> current) {
            if (named.isEmpty()) {
                return count == null || count >= current.size() ? List.of()
                        : new ArrayList<>(current.subList(count, current.size()));
            }
            return without(current, named);
        }

        /** What to ask for next to {@code current}. */
        PrefixRequest missing(List<String> current) {
            return new PrefixRequest(without(named, current),
                    named.isEmpty() && count != null && count > current.size() ? count - current.size() : null);
        }

        private static List<String> without(List<String> all, List<String> some) {
            Set<Object> left = new HashSet<>();
            some.forEach(address -> left.add(literal(address)));
            return all.stream().filter(address -> !left.contains(literal(address))).toList();
        }
    }

    private record WantedAddresses(Wanted ipv4, Wanted ipv4Prefixes, Wanted ipv6, Wanted ipv6Prefixes) {
        AddressMoves moves(NetworkInterface held) {
            return new AddressMoves(
                    Move.of(ipv4, secondaries(held), ipv4Prefixes, held.getIpv4Prefixes()),
                    Move.of(ipv6, held.getIpv6Addresses(), ipv6Prefixes, held.getIpv6Prefixes()));
        }
    }

    private record AddressMoves(Move ipv4, Move ipv6) { }

    /** The addresses and prefixes of one family that an interface loses, and those it is given. */
    private record Move(List<String> stale, List<String> stalePrefixes, PrefixRequest given,
                        PrefixRequest givenPrefixes) {
        static Move of(Wanted addresses, List<String> held, Wanted prefixes, List<String> heldPrefixes) {
            return new Move(addresses.leaving(held), prefixes.leaving(heldPrefixes), addresses.missing(held),
                    prefixes.missing(heldPrefixes));
        }

        boolean takes() {
            return !stale.isEmpty() || !stalePrefixes.isEmpty();
        }

        boolean gives() {
            return !given.isEmpty() || !givenPrefixes.isEmpty();
        }

        /** Notes what the interface had, if this changes it, and which ways it went. */
        void note(ObjectNode snapshot, String family, String addresses, List<String> held,
                  List<String> heldPrefixes) {
            if (takes() || gives()) {
                held.forEach(snapshot.putArray(addresses)::add);
                heldPrefixes.forEach(snapshot.putArray(family + "Prefixes")::add);
                snapshot.putObject(family).put("takes", takes()).put("gives", gives());
            }
        }

        /**
         * This move as the undo of the one {@code noted}: it takes only if that one gave and gives only if that one
         * took, as the rollback asks for no more. What came or went outside the stack since stays so.
         */
        Move undoing(JsonNode noted) {
            boolean gave = JsonNodes.asBoolean(noted.path("gives"), true);
            boolean took = JsonNodes.asBoolean(noted.path("takes"), true);
            return new Move(gave ? stale : List.of(), gave ? stalePrefixes : List.of(),
                    took ? given : PrefixRequest.NONE, took ? givenPrefixes : PrefixRequest.NONE);
        }
    }

    /**
     * What the interface loses goes first and an address it gets comes last, so that no address is reachable through
     * groups it has neither before nor after. Null and an empty list leave what the interface has.
     */
    private void settle(String region, NetworkInterface held, List<String> groups, String description, boolean check,
                        AddressMoves moves) {
        String id = held.getNetworkInterfaceId();
        Move ipv4 = moves.ipv4();
        Move ipv6 = moves.ipv6();
        if (ipv4.takes()) {
            ec2.unassignPrivateIpAddresses(region, id, ipv4.stale(), ipv4.stalePrefixes());
        }
        if (ipv6.takes()) {
            ec2.unassignIpv6Addresses(region, id, ipv6.stale(), ipv6.stalePrefixes());
        }
        boolean otherGroups = !groups.isEmpty() && !new HashSet<>(groups).equals(new HashSet<>(groupIds(held)));
        boolean otherDescription = description != null && !description.equals(held.getDescription());
        boolean otherCheck = check != held.isSourceDestCheck();
        if (otherGroups || otherDescription || otherCheck) {
            modify(region, id, otherGroups ? groups : List.of(), otherDescription ? description : null,
                    otherCheck ? check : null);
        }
        if (ipv4.gives()) {
            ec2.assignPrivateIpAddresses(region, id, ipv4.given().named(), ipv4.given().count(), false,
                    ipv4.givenPrefixes());
        }
        if (ipv6.gives()) {
            ec2.assignIpv6Addresses(region, id, ipv6.given().named(), ipv6.given().count(), ipv6.givenPrefixes());
        }
    }

    /** An address or prefix in a form in which two spellings of it are equal. */
    private static Object literal(String address) {
        if (address.contains("/")) {
            return CidrCanonicalizer.canonicalize(address).orElseThrow(() ->
                    new AwsException("InvalidParameterValue", "Invalid prefix: " + address, 400));
        }
        try {
            return InetAddress.ofLiteral(address);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue", "Invalid IP address: " + address, 400);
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
            if (!CfnRollback.takeTagsAlone(before)) {
                restoreSettings(region, id, before);
            }
            Ec2Tags.restoreOwned(ec2, region, id, r, TAG_KEYS_ATTR, before);
            publish(r, networkInterface(region, id));
        }
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void restoreSettings(String region, String id, JsonNode before) {
        if (before.has("primaryIpv6") && !before.path("primaryIpv6").booleanValue()) {
            ec2.undoPrimaryIpv6(region, id);
        }
        String description = CfnRollback.snapshotText(before, "description");
        NetworkInterface held = networkInterface(region, id);
        AddressMoves back = new WantedAddresses(Wanted.before(before, "privateIpAddresses"),
                Wanted.before(before, "ipv4Prefixes"), Wanted.before(before, "ipv6Addresses"),
                Wanted.before(before, "ipv6Prefixes")).moves(held);
        settle(region, held, texts(before.path("groups")), description == null ? "" : description,
                before.path("sourceDestCheck").booleanValue(),
                new AddressMoves(back.ipv4().undoing(before.path("ipv4")),
                        back.ipv6().undoing(before.path("ipv6"))));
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
        if (held.isPrimaryIpv6() && !held.getIpv6Addresses().isEmpty()) {
            r.getAttributes().put("PrimaryIpv6Address", held.getIpv6Addresses().getFirst());
        } else {
            r.getAttributes().remove("PrimaryIpv6Address");
        }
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

    private static PrefixRequest ipv4Prefixes(JsonNode props, ProvisionContext ctx) {
        return new PrefixRequest(entries(props, "Ipv4Prefixes", "Ipv4Prefix", ctx),
                ctx.resolveOptionalInt(props, "Ipv4PrefixCount"));
    }

    private static PrefixRequest ipv6Prefixes(JsonNode props, ProvisionContext ctx) {
        return new PrefixRequest(entries(props, "Ipv6Prefixes", "Ipv6Prefix", ctx),
                ctx.resolveOptionalInt(props, "Ipv6PrefixCount"));
    }

    private static List<String> entries(JsonNode props, String list, String member, ProvisionContext ctx) {
        return ctx.engine().resolveNodeOmittingNoValue(props.path(list)).valueStream()
                .map(entry -> JsonNodes.asText(entry.path(member))).toList();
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
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> {
            if (before.has("groups")) {
                putSettings(before, networkInterface(CfnRollback.snapshotText(before, "region"),
                        CfnRollback.snapshotText(before, "id")));
            }
            return before;
        });
    }

    private static void putSettings(ObjectNode snapshot, NetworkInterface held) {
        snapshot.put("description", held.getDescription()).put("sourceDestCheck", held.isSourceDestCheck())
                .put("primaryIpv6", held.isPrimaryIpv6());
        groupIds(held).forEach(snapshot.putArray("groups")::add);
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
