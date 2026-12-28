package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53resolver.Route53ResolverService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions Resolver endpoints, rules, the VPCs of a rule and a VPC's DNSSEC validation. */
@ApplicationScoped
public class Route53ResolverCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String ENDPOINT = "AWS::Route53Resolver::ResolverEndpoint";
    private static final String RULE = "AWS::Route53Resolver::ResolverRule";
    private static final String ASSOCIATION = "AWS::Route53Resolver::ResolverRuleAssociation";
    private static final String DNSSEC = "AWS::Route53Resolver::ResolverDNSSECConfig";

    private final Route53ResolverService resolver;
    private final RegionResolver regionResolver;

    @Inject
    public Route53ResolverCfnProvisioner(Route53ResolverService resolver, RegionResolver regionResolver) {
        this.resolver = resolver;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ENDPOINT, RULE, ASSOCIATION, DNSSEC);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case ENDPOINT -> endpoint(r, props, values, tags, creates, ctx);
            case RULE -> rule(r, values, tags, creates, ctx);
            case ASSOCIATION -> association(r, values, creates, ctx);
            case DNSSEC -> dnssec(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void endpoint(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                          boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "Name", "ResolverEndpointType", "Protocols", "RniEnhancedMetricsEnabled",
                "TargetNameServerMetricsEnabled", "Dns64Enabled", "Ipv6InternetAccessEnabled");
        if (creates) {
            request.setAll(take(values, "Direction", "IpAddresses", "SecurityGroupIds", "OutpostArn",
                    "PreferredInstanceType"));
            request.set("Tags", list(tags));
            r.setPhysicalId(text(resolver.createResolverEndpoint(request, region, account()), "Id"));
        } else {
            String id = r.getPhysicalId();
            if (!ctx.leaves(ENDPOINT, props, "IpAddresses")) {
                ctx.requireMoves(r, numbered(resolver.requestedIpAddresses(id, region)),
                        numbered(values.path("IpAddresses")),
                        "route53resolver:AssociateResolverEndpointIpAddress",
                        "route53resolver:DisassociateResolverEndpointIpAddress",
                        MAPPER.createObjectNode().put("ResolverEndpointId", id));
            }
            change(r, arnOf(ENDPOINT, id, region), tags, ctx, () -> {
                if (!ctx.leaves(ENDPOINT, props, "IpAddresses")) {
                    resolver.setResolverEndpointIpAddresses(id, values.path("IpAddresses"), region);
                }
                if (!ctx.leavesAllBut(ENDPOINT, props, "IpAddresses", "Tags")) {
                    resolver.updateResolverEndpoint(id, request, region);
                }
            });
        }
        ObjectNode endpoint = resolver.getResolverEndpoint(r.getPhysicalId(), region);
        r.getAttributes().put("ResolverEndpointId", r.getPhysicalId());
        r.getAttributes().put("Arn", text(endpoint, "Arn"));
        r.getAttributes().put("HostVPCId", text(endpoint, "HostVPCId"));
        r.getAttributes().put("IpAddressCount", text(endpoint, "IpAddressCount"));
        record(r, endpoint, "Direction", "Name");
    }

    /** Tells the equal ones of {@code addresses} apart, as an endpoint may have more than one in a subnet. */
    private static List<Map.Entry<Integer, JsonNode>> numbered(JsonNode addresses) {
        Map<JsonNode, Integer> seen = new HashMap<>();
        return addresses.valueStream().map(address -> Map.entry(seen.merge(address, 1, Integer::sum), address))
                .toList();
    }

    private void rule(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "Name", "ResolverEndpointId", "TargetIps", "DelegationRecord");
        request.path("TargetIps").forEach(target -> {
            if (target.hasNonNull("Port")) {
                ((ObjectNode) target).put("Port", number(target, "Port"));
            }
        });
        if (creates) {
            request.setAll(take(values, "RuleType", "DomainName"));
            request.set("Tags", list(tags));
            r.setPhysicalId(text(resolver.createResolverRule(request, region, account()), "Id"));
        } else {
            change(r, arnOf(RULE, r.getPhysicalId(), region), tags, ctx,
                    () -> resolver.updateResolverRule(r.getPhysicalId(), request, region));
        }
        ObjectNode rule = resolver.getResolverRule(r.getPhysicalId(), region);
        r.getAttributes().put("ResolverRuleId", r.getPhysicalId());
        r.getAttributes().put("Arn", text(rule, "Arn"));
        record(r, rule, "DomainName", "Name", "ResolverEndpointId");
    }

    /** Every property of an association is create-only, so an update that keeps it has nothing to change. */
    private void association(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (creates) {
            r.setPhysicalId(text(resolver.associateResolverRule(take(values, "ResolverRuleId", "VPCId", "Name"),
                    ctx.region()), "Id"));
        }
        r.getAttributes().put("ResolverRuleAssociationId", r.getPhysicalId());
        record(r, resolver.getResolverRuleAssociation(r.getPhysicalId(), ctx.region()), "ResolverRuleId", "VPCId",
                "Name");
    }

    /** The resource turns the validation on; a VPC that has it on already belongs to someone else. */
    private void dnssec(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String vpc = text(values, "ResourceId");
        if (creates && "ENABLED".equals(text(resolver.getResolverDnssecConfig(vpc, region), "ValidationStatus"))) {
            throw CfnExceptions.alreadyExists(DNSSEC, vpc);
        }
        ObjectNode config = validate(vpc, "ENABLE", region);
        r.setPhysicalId(text(config, "Id"));
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("OwnerId", text(config, "OwnerId"));
        r.getAttributes().put("ValidationStatus", text(config, "ValidationStatus"));
    }

    private ObjectNode validate(String vpc, String validation, String region) {
        return resolver.updateResolverDnssecConfig(MAPPER.createObjectNode().put("ResourceId", vpc)
                .put("Validation", validation), region, account());
    }

    private static void record(StackResource r, ObjectNode stored, String... attributes) {
        for (String attribute : attributes) {
            if (stored.hasNonNull(attribute)) {
                r.getAttributes().put(attribute, text(stored, attribute));
            }
        }
    }

    private String account() {
        return regionResolver.getAccountId();
    }

    private String arnOf(String resourceType, String id, String region) {
        return text(ENDPOINT.equals(resourceType) ? resolver.getResolverEndpoint(id, region)
                : resolver.getResolverRule(id, region), "Arn");
    }

    private static ArrayNode list(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        if (ENDPOINT.equals(resourceType)) {
            held.set("IpAddresses", resolver.requestedIpAddresses(physicalId, region));
            return held.set("Settings", resolver.getResolverEndpoint(physicalId, region));
        }
        return held.set("Settings", resolver.getResolverRule(physicalId, region));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (ENDPOINT.equals(resourceType)) {
            resolver.setResolverEndpointIpAddresses(physicalId, held.path("IpAddresses"), region);
        }
        resolver.restoreSettings(structure(held, "Settings"), region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return resolver.storedTags(arn, account());
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        resolver.tagResource(arn, list(tags), region, account());
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ArrayNode names = MAPPER.createArrayNode();
        keys.forEach(names::add);
        resolver.untagResource(arn, names, region, account());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case ENDPOINT -> resolver.deleteResolverEndpoint(physicalId, region);
                case RULE -> resolver.deleteResolverRule(physicalId, region);
                case ASSOCIATION -> resolver.disassociateResolverRule(
                        resolver.getResolverRuleAssociation(physicalId, region), region);
                default -> resolver.findResolverDnssecConfig(physicalId, region)
                        .ifPresent(config -> validate(text(config, "ResourceId"), "DISABLE", region));
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
