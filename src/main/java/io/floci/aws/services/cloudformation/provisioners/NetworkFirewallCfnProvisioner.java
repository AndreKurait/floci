package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.networkfirewall.NetworkFirewallService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Provisions Network Firewall's firewalls, their logging configuration, and the policies and rule groups they use.
 * {@code Ref} is the ARN of each, and that of its firewall for a logging configuration.
 */
@ApplicationScoped
public class NetworkFirewallCfnProvisioner extends InPlaceCfnLifecycle {

    /** The properties of a firewall that an update can change. */
    private static final List<String> SETTINGS = List.of("AvailabilityZoneChangeProtection",
            "AvailabilityZoneMappings", "DeleteProtection", "Description", "EnabledAnalysisTypes",
            "FirewallPolicyArn", "FirewallPolicyChangeProtection", "SubnetChangeProtection", "SubnetMappings");
    private static final String FIREWALL = "AWS::NetworkFirewall::Firewall";
    private static final String LOGGING = "AWS::NetworkFirewall::LoggingConfiguration";
    private static final String POLICY = "AWS::NetworkFirewall::FirewallPolicy";
    private static final String RULES = "AWS::NetworkFirewall::RuleGroup";

    /** The operation that sets each protection. */
    private static final Map<String, String> PROTECTIONS = Map.of(
            "DeleteProtection", "UpdateFirewallDeleteProtection",
            "SubnetChangeProtection", "UpdateSubnetChangeProtection",
            "FirewallPolicyChangeProtection", "UpdateFirewallPolicyChangeProtection",
            "AvailabilityZoneChangeProtection", "UpdateAvailabilityZoneChangeProtection");

    private final NetworkFirewallService firewalls;

    @Inject
    public NetworkFirewallCfnProvisioner(NetworkFirewallService firewalls) {
        this.firewalls = firewalls;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(FIREWALL, LOGGING, POLICY, RULES);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(FIREWALL, Set.of("EndpointIds"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = LOGGING.equals(type) ? Map.of() : ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case FIREWALL -> firewall(r, values, tags, creates, left(r, props, creates, ctx), ctx);
            case LOGGING -> logging(r, values, creates, ctx);
            case POLICY -> policy(r, values, tags, creates, ctx);
            case RULES -> ruleGroup(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void firewall(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          Predicate<String> left, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "FirewallName", "FirewallPolicyArn", "VpcId", "SubnetMappings",
                "TransitGatewayId", "AvailabilityZoneMappings", "Description", "EnabledAnalysisTypes",
                "DeleteProtection", "SubnetChangeProtection", "FirewallPolicyChangeProtection",
                "AvailabilityZoneChangeProtection");
        if (creates) {
            JsonNode made = firewalls.createFirewall(tagged(request, tags), region, ctx.accountId());
            r.setPhysicalId(text(made.path("Firewall"), "FirewallArn"));
        } else {
            requireNetworks(r, request, "SubnetMappings", "Subnets", left, ctx);
            requireNetworks(r, request, "AvailabilityZoneMappings", "AvailabilityZones", left, ctx);
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> update(r.getPhysicalId(), request, left, region, ctx.accountId()));
        }
        JsonNode firewall = firewalls.describeFirewall(r.getPhysicalId(), null, region, ctx.accountId());
        r.getAttributes().put("FirewallArn", r.getPhysicalId());
        r.getAttributes().put("FirewallId", text(firewall.path("Firewall"), "FirewallId"));
        r.getAttributes().put("EndpointIds", String.join(",", firewall.path("FirewallStatus").path("SyncStates")
                .propertyStream().map(zone -> zone.getKey() + ":"
                        + text(zone.getValue().path("Attachment"), "EndpointId")).toList()));
        r.getAttributes().put("NumberOfAssociations", "0");
    }

    /**
     * Writes what the template says. A protection that it takes away goes first and one that it adds comes last, so
     * the change of the policy, the subnets or the zones passes; one that stays refuses it.
     */
    private void update(String arn, ObjectNode wanted, Predicate<String> left, String region, String account) {
        JsonNode firewall = held(FIREWALL, arn, region);
        // Each of these has an action of its own, so what the update does not change is what the firewall has.
        SETTINGS.stream().filter(left).forEach(setting -> keep(wanted, setting, firewall));
        if (wanted.hasNonNull("TransitGatewayId")
                && !text(wanted, "TransitGatewayId").equals(text(firewall, "TransitGatewayId"))) {
            throw new AwsException("ValidationError", "Updates are not supported for property TransitGatewayId of "
                    + FIREWALL + ".", 400);
        }
        protect(arn, firewall, wanted, false, region, account);
        if (!text(wanted, "FirewallPolicyArn").equals(text(firewall, "FirewallPolicyArn"))) {
            firewalls.associateFirewallPolicy(of(arn, wanted, "FirewallPolicyArn"), region, account);
        }
        attach(arn, firewall, wanted, "SubnetMappings", "SubnetId", region);
        attach(arn, firewall, wanted, "AvailabilityZoneMappings", "AvailabilityZone", region);
        if (!left.test("Description")) {
            firewalls.updateFirewall("UpdateFirewallDescription", of(arn, wanted, "Description"), region, account);
        }
        if (wanted.hasNonNull("EnabledAnalysisTypes") && !left.test("EnabledAnalysisTypes")) {
            firewalls.updateFirewall("UpdateFirewallAnalysisSettings", of(arn, wanted, "EnabledAnalysisTypes"),
                    region, account);
        }
        protect(arn, firewall, wanted, true, region, account);
    }

    /** Sets each protection that the template turns {@code on}, or off. */
    private void protect(String arn, JsonNode firewall, JsonNode wanted, boolean on, String region, String account) {
        PROTECTIONS.forEach((protection, operation) -> {
            if (wanted.hasNonNull(protection) && wanted.get(protection).asBoolean() == on
                    && firewall.path(protection).asBoolean() != on) {
                firewalls.updateFirewall(operation, of(arn, wanted, protection), region, account);
            }
        });
    }

    /** Requires the requests that give the firewall the {@code networks} of a list it lacks, and take its others. */
    private void requireNetworks(StackResource r, JsonNode wanted, String name, String networks,
                                 Predicate<String> left, ProvisionContext ctx) {
        if (wanted.hasNonNull(name) && !left.test(name)) {
            JsonNode firewall = held(FIREWALL, r.getPhysicalId(), ctx.region());
            ctx.requireMoves(r, firewall.path(name).valueStream().toList(), wanted.get(name).valueStream().toList(),
                    "network-firewall:Associate" + networks, "network-firewall:Disassociate" + networks,
                    of(r.getPhysicalId(), wanted));
        }
    }

    /** Attaches the new subnets or zones of the list {@code name} before it detaches those that left it. */
    private void attach(String arn, JsonNode firewall, JsonNode wanted, String name, String key, String region) {
        if (!wanted.hasNonNull(name)) {
            return;
        }
        List<JsonNode> mappings = wanted.get(name).valueStream().toList();
        List<JsonNode> held = firewall.path(name).valueStream().toList();
        List<JsonNode> gone = held.stream().filter(mapping -> !mappings.contains(mapping)).toList();
        Set<String> attached = Set.copyOf(held.stream().map(mapping -> text(mapping, key)).toList());
        if (mappings.stream().anyMatch(mapping -> !attached.contains(text(mapping, key)))) {
            associate(arn, wanted, name, region);
        }
        if (gone.isEmpty()) {
            return;
        }
        ObjectNode request = of(arn, wanted);
        if ("SubnetMappings".equals(name)) {
            gone.forEach(mapping -> request.withArray("SubnetIds").add(text(mapping, key)));
            firewalls.disassociateSubnets(request, region);
        } else {
            gone.forEach(request.withArray(name)::add);
            firewalls.disassociateAvailabilityZones(request, region);
        }
        // A mapping whose address type changed was detached with the others.
        if (gone.stream().anyMatch(mapping -> mappings.stream()
                .anyMatch(next -> text(next, key).equals(text(mapping, key))))) {
            associate(arn, wanted, name, region);
        }
    }

    private void associate(String arn, JsonNode wanted, String name, String region) {
        if ("SubnetMappings".equals(name)) {
            firewalls.associateSubnets(of(arn, wanted, name), region);
        } else {
            firewalls.associateAvailabilityZones(of(arn, wanted, name), region);
        }
    }

    private static ObjectNode of(String arn, JsonNode wanted, String... names) {
        return take(wanted, names).put("FirewallArn", arn);
    }

    private void logging(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String arn = text(values, "FirewallArn");
        ObjectNode request = take(values, "FirewallArn", "FirewallName", "LoggingConfiguration",
                "EnableMonitoringDashboard");
        // One whose FirewallName comes or goes is replaced, by the same configuration of the same firewall.
        if (creates && !arn.equals(ctx.priorPhysicalId())) {
            if (!logs(firewalls.describeLoggingConfiguration(arn, null, ctx.region())).isEmpty()) {
                throw CfnExceptions.alreadyExists(LOGGING, arn);
            }
            firewalls.putLoggingConfiguration(request, ctx.region());
            r.setPhysicalId(arn);
        } else {
            change(r, null, Map.of(), ctx, () -> firewalls.putLoggingConfiguration(request, ctx.region()));
        }
    }

    private static JsonNode logs(JsonNode configuration) {
        return configuration.path("LoggingConfiguration").path("LogDestinationConfigs");
    }

    private void policy(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        ObjectNode request = take(values, "FirewallPolicyName", "FirewallPolicy", "Description");
        if (creates) {
            JsonNode made = firewalls.createFirewallPolicy(tagged(request, tags), ctx.region(), ctx.accountId());
            r.setPhysicalId(text(made.path("FirewallPolicyResponse"), "FirewallPolicyArn"));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> firewalls.updateFirewallPolicy(
                    current(request, held(POLICY, r.getPhysicalId(), ctx.region())), ctx.region()));
        }
        JsonNode policy = held(POLICY, r.getPhysicalId(), ctx.region()).path("FirewallPolicyResponse");
        r.getAttributes().put("FirewallPolicyArn", r.getPhysicalId());
        r.getAttributes().put("FirewallPolicyId", text(policy, "FirewallPolicyId"));
    }

    private void ruleGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                           ProvisionContext ctx) {
        ObjectNode request = take(values, "RuleGroupName", "Type", "Capacity", "RuleGroup", "Description",
                "SummaryConfiguration");
        if (creates) {
            JsonNode made = firewalls.createRuleGroup(tagged(request, tags), ctx.region(), ctx.accountId());
            r.setPhysicalId(text(made.path("RuleGroupResponse"), "RuleGroupArn"));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> firewalls.updateRuleGroup(
                    current(request, held(RULES, r.getPhysicalId(), ctx.region())), ctx.region()));
        }
        JsonNode group = held(RULES, r.getPhysicalId(), ctx.region()).path("RuleGroupResponse");
        r.getAttributes().put("RuleGroupArn", r.getPhysicalId());
        r.getAttributes().put("RuleGroupId", text(group, "RuleGroupId"));
    }

    private static ObjectNode current(ObjectNode request, JsonNode stored) {
        return request.put("UpdateToken", JsonNodes.asText(stored.path("UpdateToken")));
    }

    private static ObjectNode tagged(ObjectNode request, Map<String, String> tags) {
        if (!tags.isEmpty()) {
            request.set("Tags", list(tags));
        }
        return request;
    }

    private static ArrayNode list(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    /** A firewall with its delete protection on stays, and the stack's delete fails. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case FIREWALL -> firewalls.deleteFirewall(physicalId, null, region);
                case LOGGING -> firewalls.deleteLoggingConfiguration(physicalId, null, region);
                case POLICY -> firewalls.deleteFirewallPolicy(physicalId, null, region);
                default -> firewalls.deleteRuleGroup(physicalId, null, region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    ObjectNode held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case FIREWALL -> structure(firewalls.describeFirewall(physicalId, null, region, null), "Firewall");
            case LOGGING -> firewalls.describeLoggingConfiguration(physicalId, null, region);
            case POLICY -> firewalls.describeFirewallPolicy(physicalId, null, region);
            default -> firewalls.describeRuleGroup(physicalId, null, region);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (!LOGGING.equals(resourceType)) {
            firewalls.restore(physicalId, held);
        } else if (logs(held).isEmpty()) {
            firewalls.deleteLoggingConfiguration(physicalId, null, region);
        } else {
            firewalls.putLoggingConfiguration(held, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return firewalls.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        firewalls.tagResource(arn, list(tags), region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        firewalls.untagResource(arn, MAPPER.valueToTree(keys), region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
