package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointDnsOptions;
import io.floci.aws.services.ec2.model.VpcEndpointExtras;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * CloudFormation provisioning for {@code AWS::EC2::VPCEndpoint}.
 *
 * <p>An update changes the endpoint as {@code ModifyVpcEndpoint} does, and replaces it where the VPC, the service,
 * the type or one of the ARNs changes.
 */
@ApplicationScoped
public class Ec2VpcEndpointCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::VPCEndpoint";
    private static final String SNAPSHOT_ATTR = "__FlociEc2VpcEndpointUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2VpcEndpointTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** Same rendering DescribeVpcEndpoints uses, so the attribute reads as the API reports it. */
    private static final DateTimeFormatter ISO_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final Ec2Service ec2Service;

    @Inject
    public Ec2VpcEndpointCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of("AWS::EC2::VPCEndpoint", Set.of("DnsEntries"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        VpcEndpoint held = update && !ctx.changes(TYPE, props).requiresReplacement()
                ? held(ctx.region(), ctx.priorPhysicalId()) : null;
        if (held != null) {
            update(r, props, held, ctx);
        } else {
            create(r, props, ctx);
        }
        SettledValues.record(r, digest);
    }

    private VpcEndpoint held(String region, String id) {
        try {
            return ec2Service.describeVpcEndpoints(region, List.of(id), Map.of()).stream().findFirst().orElse(null);
        } catch (AwsException e) {
            if ("InvalidVpcEndpointId.NotFound".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private void create(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String serviceName = ctx.resolveOptional(props, "ServiceName");
        String endpointType = ctx.resolveOptional(props, "VpcEndpointType");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ctx.requireCreate(r, props);
        VpcEndpoint endpoint = ec2Service.createVpcEndpoint(ctx.region(), vpcId, serviceName,
                endpointType != null ? endpointType : "Gateway",
                resolveIdList(props, "RouteTableIds", ctx),
                resolveIdList(props, "SubnetIds", ctx),
                resolveIdList(props, "SecurityGroupIds", ctx),
                privateDnsEnabled(props, ctx),
                policyDocument(props, ctx),
                Ec2Tags.validatedTags(tags), List.of(), ipAddressType(props, ctx), false,
                new VpcEndpointExtras(ctx.resolveOptional(props, "ServiceRegion"),
                        ctx.resolveOptional(props, "ResourceConfigurationArn"),
                        ctx.resolveOptional(props, "ServiceNetworkArn"), dnsOptions(props, ctx)));
        publish(r, endpoint);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // The displaced endpoint is deleted once the update commits, and kept if a later resource fails it.
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /**
     * Leaves the DNS options as they are where the template says nothing of them, and the private DNS where it never
     * did. One that says no more has what a create gives it. What the update leaves is not written again: it may have
     * been changed outside the stack since.
     */
    private void update(StackResource r, JsonNode props, VpcEndpoint held, ProvisionContext ctx) {
        String region = ctx.region();
        String id = held.getVpcEndpointId();
        JsonNode written = ctx.written(TYPE, props);
        List<String> routeTables = ctx.leaves(TYPE, props, "RouteTableIds") ? held.getRouteTableIds()
                : resolveIdList(props, "RouteTableIds", ctx);
        List<String> subnets = ctx.leaves(TYPE, props, "SubnetIds") ? held.getSubnetIds()
                : resolveIdList(props, "SubnetIds", ctx);
        List<String> groups = ctx.leaves(TYPE, props, "SecurityGroupIds") ? held.getSecurityGroupIds()
                : resolveIdList(props, "SecurityGroupIds", ctx);
        String policy = policyDocument(written, ctx);
        boolean resetsPolicy = policy == null && !ctx.leaves(TYPE, props, "PolicyDocument");
        Boolean privateDns = ctx.changes(TYPE, props).dropped().contains("PrivateDnsEnabled")
                ? Boolean.valueOf(Ec2Service.endpointPrivateDnsName(held) != null) : privateDnsEnabled(written, ctx);
        String declaredAddressType = ipAddressType(written, ctx);
        String addressType = declaredAddressType == null && !ctx.leaves(TYPE, props, "IpAddressType")
                ? "ipv4" : declaredAddressType;
        VpcEndpointDnsOptions dns = dnsOptions(written, ctx);
        requireJoined(r, held, routeTables, subnets, groups, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("endpoint", MAPPER.valueToTree(held));
        Ec2Tags.snapshotOwned(snapshot, owned, tags, currentTags, r.getAttributes().get(TAG_KEYS_ATTR));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            publish(r, ec2Service.modifyVpcEndpoint(region, id,
                    without(routeTables, held.getRouteTableIds()), without(held.getRouteTableIds(), routeTables),
                    without(subnets, held.getSubnetIds()), without(held.getSubnetIds(), subnets),
                    without(groups, held.getSecurityGroupIds()), without(held.getSecurityGroupIds(), groups),
                    policy, resetsPolicy, privateDns, List.of(), addressType, false, dns));
            if (!ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2Service, region, id, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags),
                        currentTags);
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        });
    }

    /** Requires the change of what the endpoint is joined to, which is asked for on each of those too. */
    private static void requireJoined(StackResource r, VpcEndpoint held, List<String> routeTables, List<String> subnets,
                                      List<String> groups, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "RouteTableIds", held.getRouteTableIds(), routeTables);
        put(request, "SubnetIds", held.getSubnetIds(), subnets);
        put(request, "SecurityGroupIds", held.getSecurityGroupIds(), groups);
        if (!request.isEmpty()) {
            ctx.requireCall(r, "ec2:ModifyVpcEndpoint", request.put("VpcEndpointId", held.getVpcEndpointId()));
        }
    }

    private static void put(ObjectNode request, String ids, List<String> before, List<String> after) {
        if (!without(after, before).isEmpty()) {
            without(after, before).forEach(request.putArray("Add" + ids)::add);
        }
        if (!without(before, after).isEmpty()) {
            without(before, after).forEach(request.putArray("Remove" + ids)::add);
        }
    }

    private static List<String> without(List<String> values, List<String> others) {
        return values.stream().filter(value -> !others.contains(value)).toList();
    }

    private void undoInPlace(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        VpcEndpoint endpoint = MAPPER.treeToValue(before.path("endpoint"), VpcEndpoint.class);
        if (!CfnRollback.takeTagsAlone(before)) {
            ec2Service.restoreVpcEndpoint(region, endpoint);
        }
        Ec2Tags.restoreOwned(ec2Service, region, endpoint.getVpcEndpointId(), r, TAG_KEYS_ATTR, before);
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void publish(StackResource r, VpcEndpoint endpoint) {
        r.setPhysicalId(endpoint.getVpcEndpointId());
        r.getAttributes().put("Id", endpoint.getVpcEndpointId());
        // An unset attribute resolves to the literal "LogicalId.CreationTimestamp" rather than
        // failing, so leaving it out hands the template a wrong value quietly.
        if (endpoint.getCreationTimestamp() != null) {
            r.getAttributes().put("CreationTimestamp", ISO_FMT.format(endpoint.getCreationTimestamp()));
        }
        r.getAttributes().put("DnsEntries", ec2Service.endpointDnsEntries(endpoint).stream()
                .map(entry -> entry.hostedZoneId() + ":" + entry.dnsName())
                .collect(Collectors.joining(",")));
    }

    /** Null where the template says nothing, which leaves it to the service. */
    private static Boolean privateDnsEnabled(JsonNode props, ProvisionContext ctx) {
        String privateDns = ctx.resolveOptional(props, "PrivateDnsEnabled");
        return privateDns == null || privateDns.isBlank() ? null : Boolean.parseBoolean(privateDns);
    }

    private static String ipAddressType(JsonNode props, ProvisionContext ctx) {
        JsonNode type = ctx.engine().resolveNodeOmittingNoValue(props.get("IpAddressType"));
        String given = type == null || type.isNull() || type.isMissingNode() ? null : JsonNodes.asText(type);
        return "not-specified".equals(given) ? null : given;
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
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

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ec2Service.deleteVpcEndpoints(region, List.of(physicalId));
    }

    /**
     * {@code PolicyDocument} is declared as JSON in the template, so it arrives as an object node
     * whose fields may still carry intrinsics ({@code Ref}, {@code Fn::Sub}, {@code Fn::Join}).
     * Serialising the raw node would store literal template syntax and DescribeVpcEndpoints would
     * report it verbatim, so it goes through
     * {@link io.floci.aws.services.cloudformation.CloudFormationTemplateEngine#resolveJsonAttribute},
     * the engine helper for JSON-valued attributes (policy documents, RedrivePolicy,
     * FilterPolicy, Step Functions definitions). That helper also avoids the double-encoding
     * trap a naive {@code resolveNode(...).toString()} hits: resolveNode collapses an intrinsic
     * to a TextNode holding already-serialized JSON, which {@code toString()} then re-quotes.
     *
     * <p>It returns null for a null or missing node, so no {@code has}/{@code isNull} guard is
     * needed here beyond the null-props check.
     *
     * @see <a href="https://github.com/floci-io/floci/issues/2317">#2317</a>
     */
    private String policyDocument(JsonNode props, ProvisionContext ctx) {
        if (props == null) {
            return null;
        }
        return ctx.engine().resolveJsonAttribute(props.path("PolicyDocument"));
    }

    /**
     * {@code DnsOptions} as the endpoint stores it, or null when the template names none. A member left at its
     * not-specified value is left unset, as the service treats an absent one; the template's inbound-resolver setting,
     * a three-way string, becomes the boolean the EC2 API takes.
     */
    private VpcEndpointDnsOptions dnsOptions(JsonNode props, ProvisionContext ctx) {
        JsonNode node = ctx.engine().resolveNodeOmittingNoValue(props.get("DnsOptions"));
        if (node == null || !node.isObject()) {
            return null;
        }
        VpcEndpointDnsOptions options = new VpcEndpointDnsOptions();
        String recordIpType = member(node, "DnsRecordIpType");
        options.setDnsRecordIpType("not-specified".equals(recordIpType) ? null : recordIpType);
        options.setPrivateDnsOnlyForInboundResolverEndpoint(
                inboundResolverOnly(member(node, "PrivateDnsOnlyForInboundResolverEndpoint")));
        options.setPrivateDnsPreference(member(node, "PrivateDnsPreference"));
        JsonNode domains = node.path("PrivateDnsSpecifiedDomains");
        if (domains.isArray()) {
            for (JsonNode domain : domains) {
                String name = JsonNodes.asText(domain, null);
                if (name != null && !name.isBlank()) {
                    options.getPrivateDnsSpecifiedDomains().add(name);
                }
            }
        }
        return options.isEmpty() ? null : options;
    }

    private static String member(JsonNode node, String name) {
        String value = JsonNodes.asText(node.path(name), null);
        return value == null || value.isBlank() ? null : value;
    }

    private static Boolean inboundResolverOnly(String setting) {
        if (setting == null || "NotSpecified".equals(setting)) {
            return null;
        }
        return switch (setting) {
            case "OnlyInboundResolver" -> Boolean.TRUE;
            case "AllResolvers" -> Boolean.FALSE;
            default -> throw new AwsException("ValidationError",
                    "Value of property PrivateDnsOnlyForInboundResolverEndpoint must be one of: "
                            + "OnlyInboundResolver, AllResolvers, NotSpecified", 400);
        };
    }

    /** Resolve an array property of Ref/GetAtt entries into plain id strings. */
    private List<String> resolveIdList(JsonNode props, String field, ProvisionContext ctx) {
        List<String> ids = new ArrayList<>();
        if (props != null && props.has(field) && props.get(field).isArray()) {
            for (JsonNode entry : props.get(field)) {
                String id = ctx.engine().resolve(entry);
                if (id != null && !id.isBlank()) ids.add(id);
            }
        }
        return ids;
    }

}
