package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53resolver.DnsFirewallService;
import io.floci.aws.services.route53resolver.Route53ResolverResourceType;
import io.floci.aws.services.route53resolver.Route53ResolverService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Provisions the DNS Firewall's domain lists, rule groups with their rules, their associations with VPCs and a VPC's
 * fail-open setting. Every request is asked for when it is made, as only then its list, rule or association is known.
 */
@ApplicationScoped
public class DnsFirewallCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String LIST = "AWS::Route53Resolver::FirewallDomainList";
    private static final String GROUP = "AWS::Route53Resolver::FirewallRuleGroup";
    private static final String ASSOCIATION = "AWS::Route53Resolver::FirewallRuleGroupAssociation";
    private static final String CONFIG = "AWS::Route53Resolver::FirewallConfig";
    private static final String GONE = "ResourceNotFoundException";
    /** UpdateFirewallDomains: "There is a limit of 1000 domains per request." */
    private static final int DOMAINS_PER_REQUEST = 1000;

    private final Route53ResolverService resolver;
    private final DnsFirewallService firewall;
    private final CfnS3Documents documents;
    private final CfnResourceAccess access;
    private final RegionResolver regionResolver;

    @Inject
    public DnsFirewallCfnProvisioner(Route53ResolverService resolver, DnsFirewallService firewall,
                                     CfnS3Documents documents, CfnResourceAccess access,
                                     RegionResolver regionResolver) {
        this.resolver = resolver;
        this.firewall = firewall;
        this.documents = documents;
        this.access = access;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(LIST, GROUP, ASSOCIATION, CONFIG);
    }

    @Override
    public boolean writesOverExisting(String resourceType) {
        return CONFIG.equals(resourceType);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(LIST, Set.of("DomainCount"), GROUP, Set.of("RuleCount"));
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
            case LIST -> list(r, values, tags, creates, ctx);
            case GROUP -> group(r, values, tags, creates, ctx);
            case ASSOCIATION -> association(r, values, tags, creates, ctx);
            case CONFIG -> config(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    /** A request to make the resource, with a name of its own when the template gives none. */
    private static ObjectNode made(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("CreatorRequestId", UUID.randomUUID().toString());
        request.put("Name", values.hasNonNull("Name") ? text(values, "Name")
                : ctx.generatePhysicalName(r.getLogicalId(), 64, false));
        if (!tags.isEmpty()) {
            request.set("Tags", tagList(tags));
        }
        return request;
    }

    private void list(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        String region = ctx.region();
        String url = text(values, "DomainFileUrl");
        List<String> domains = texts(values, "Domains");
        if (creates) {
            ObjectNode request = made(r, values, tags, ctx);
            access.require("route53resolver:CreateFirewallDomainList", request, region);
            r.setPhysicalId(text(resolver.createFirewallDomainList(request, region, ctx.accountId()), "Id"));
            fill(r.getPhysicalId(), url, domains, region);
        } else {
            change(r, text(domainList(r.getPhysicalId(), region), "Arn"), tags, ctx,
                    () -> fill(r.getPhysicalId(), url, domains, region));
        }
        ObjectNode list = domainList(r.getPhysicalId(), region);
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("Arn", text(list, "Arn"));
        r.getAttributes().put("DomainCount", text(list, "DomainCount"));
        r.getAttributes().put("Status", text(list, "Status"));
        r.getAttributes().put("StatusMessage", text(list, "StatusMessage"));
        r.getAttributes().put("CreatorRequestId", text(list, "CreatorRequestId"));
        r.getAttributes().put("CreationTime", text(list, "CreationTime"));
        r.getAttributes().put("ModificationTime", text(list, "ModificationTime"));
    }

    /**
     * "Each update that includes DomainFileUrl imports the file again, which replaces the list's domains with the
     * file's domains; once the import completes, inline Domains are sent as an ADD." and "Without DomainFileUrl, an
     * empty or absent Domains leaves the list's current domains unchanged." (the type's registry schema).
     */
    private void fill(String id, String url, List<String> domains, String region) {
        if (url != null) {
            access.require("route53resolver:ImportFirewallDomains",
                    named("FirewallDomainListId", id).put("DomainFileUrl", url), region);
            CfnS3Documents.Location file = CfnS3Documents.Location.of(MAPPER.valueToTree(url)).orElseThrow(
                    () -> new AwsException("ValidationException", "DomainFileUrl must be an s3://bucket/key URI: "
                            + url, 400));
            firewall.setDomains(id, documents.read(file, region).lines().filter(line -> !line.isBlank()).toList(),
                    region);
        }
        if (domains == null || domains.isEmpty()) {
            return;
        }
        TreeSet<String> wanted = new TreeSet<>();
        domains.forEach(domain -> wanted.add(DnsFirewallService.normalized(domain)));
        if (url == null && wanted.equals(firewall.domainsOf(id))) {
            return;
        }
        access.require("route53resolver:UpdateFirewallDomains", named("FirewallDomainListId", id), region);
        if (url == null) {
            firewall.setDomains(id, wanted, region);
            return;
        }
        List<String> added = List.copyOf(wanted);
        for (int from = 0; from < added.size(); from += DOMAINS_PER_REQUEST) {
            ObjectNode request = named("FirewallDomainListId", id).put("Operation", "ADD");
            ArrayNode batch = request.putArray("Domains");
            added.subList(from, Math.min(added.size(), from + DOMAINS_PER_REQUEST)).forEach(batch::add);
            firewall.updateDomains(request, region);
        }
    }

    private ObjectNode domainList(String id, String region) {
        return resolver.getCustomFirewallDomainList(id, region).orElseThrow(
                () -> new AwsException(GONE, "Unknown firewall domain list: " + id, 400));
    }

    private void group(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx) {
        String region = ctx.region();
        List<ObjectNode> rules = rules(values);
        if (creates) {
            ObjectNode request = made(r, values, tags, ctx);
            access.require("route53resolver:CreateFirewallRuleGroup", request, region);
            r.setPhysicalId(text(firewall.createRuleGroup(request, region, ctx.accountId()), "Id"));
            setRules(r.getPhysicalId(), rules, region);
        } else {
            change(r, text(firewall.getRuleGroup(r.getPhysicalId(), region), "Arn"), tags, ctx,
                    () -> setRules(r.getPhysicalId(), rules, region));
        }
        ObjectNode group = firewall.getRuleGroup(r.getPhysicalId(), region);
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("Arn", text(group, "Arn"));
        r.getAttributes().put("RuleCount", text(group, "RuleCount"));
        r.getAttributes().put("Status", text(group, "Status"));
        r.getAttributes().put("StatusMessage", text(group, "StatusMessage"));
        r.getAttributes().put("OwnerId", text(group, "OwnerId"));
        r.getAttributes().put("ShareStatus", text(group, "ShareStatus"));
        r.getAttributes().put("CreatorRequestId", text(group, "CreatorRequestId"));
        r.getAttributes().put("CreationTime", text(group, "CreationTime"));
        r.getAttributes().put("ModificationTime", text(group, "ModificationTime"));
    }

    /** The template's rules as requests, null when it names none. */
    private static List<ObjectNode> rules(JsonNode values) {
        if (!values.hasNonNull("FirewallRules")) {
            return null;
        }
        List<ObjectNode> rules = new ArrayList<>();
        values.get("FirewallRules").forEach(rule -> rules.add(take(rule, "FirewallDomainListId", "Priority", "Action",
                "BlockResponse", "BlockOverrideDomain", "BlockOverrideDnsType", "BlockOverrideTtl", "Qtype",
                "DnsThreatProtection", "ConfidenceThreshold", "FirewallDomainRedirectionAction", "FirewallRuleType")
                .put("Name", ruleName(rule))
                .put("CreatorRequestId", UUID.randomUUID().toString())));
        return rules;
    }

    /** A name for a rule, which a template gives none: the ID or the kind of what it matches. */
    private static String ruleName(JsonNode rule) {
        String name = rule.hasNonNull("FirewallDomainListId") ? text(rule, "FirewallDomainListId")
                : rule.hasNonNull("DnsThreatProtection") ? text(rule, "DnsThreatProtection") : "advanced";
        return rule.hasNonNull("Qtype") ? name + "-" + text(rule, "Qtype") : name;
    }

    private void setRules(String groupId, List<ObjectNode> rules, String region) {
        if (rules != null) {
            apply(groupId, firewall.plannedRules(groupId, rules, region), region);
        }
    }

    /** Gives the group the rules {@code after}, once every request that takes is allowed. */
    private void apply(String groupId, List<ObjectNode> after, String region) {
        Map<String, ObjectNode> held = byKey(firewall.rulesOf(groupId));
        Map<String, ObjectNode> wanted = byKey(after);
        wanted.forEach((key, rule) -> {
            if (!held.containsKey(key)) {
                requireRule("CreateFirewallRule", rule, region);
            } else if (!held.get(key).equals(rule)) {
                requireRule("UpdateFirewallRule", rule, region);
            }
        });
        held.forEach((key, rule) -> {
            if (!wanted.containsKey(key)) {
                requireRule("DeleteFirewallRule", rule, region);
            }
        });
        if (!held.equals(wanted)) {
            firewall.setRules(groupId, after, region);
        }
    }

    private void requireRule(String operation, ObjectNode rule, String region) {
        access.require("route53resolver:" + operation, take(rule, "FirewallRuleGroupId", "FirewallDomainListId",
                "FirewallThreatProtectionId", "Qtype"), region);
    }

    private Map<String, ObjectNode> byKey(List<ObjectNode> rules) {
        Map<String, ObjectNode> byKey = new LinkedHashMap<>();
        rules.forEach(rule -> byKey.put(firewall.key(rule), rule));
        return byKey;
    }

    private void association(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        String region = ctx.region();
        if (creates) {
            ObjectNode request = made(r, values, tags, ctx);
            request.setAll(take(values, "FirewallRuleGroupId", "VpcId", "Priority", "MutationProtection"));
            access.require("route53resolver:AssociateFirewallRuleGroup", request, region);
            r.setPhysicalId(text(firewall.associate(request, region, ctx.accountId()), "Id"));
        } else {
            ObjectNode now = firewall.getAssociation(r.getPhysicalId(), region);
            ObjectNode request = take(values, "Name", "Priority", "MutationProtection");
            now.properties().forEach(held -> {
                if (held.getValue().equals(request.get(held.getKey()))) {
                    request.remove(held.getKey());
                }
            });
            boolean changes = !request.isEmpty();
            request.put("FirewallRuleGroupAssociationId", r.getPhysicalId());
            if (changes) {
                access.require("route53resolver:UpdateFirewallRuleGroupAssociation", request, region);
            }
            change(r, text(now, "Arn"), tags, ctx, () -> {
                if (changes) {
                    firewall.updateAssociation(request, region);
                }
            });
        }
        ObjectNode association = firewall.getAssociation(r.getPhysicalId(), region);
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("Arn", text(association, "Arn"));
        r.getAttributes().put("Status", text(association, "Status"));
        r.getAttributes().put("StatusMessage", text(association, "StatusMessage"));
        r.getAttributes().put("CreatorRequestId", text(association, "CreatorRequestId"));
        r.getAttributes().put("CreationTime", text(association, "CreationTime"));
        r.getAttributes().put("ModificationTime", text(association, "ModificationTime"));
    }

    /** A VPC always has the setting, so the resource changes what it finds, and its delete puts the default back. */
    private void config(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String vpc = text(values, "ResourceId");
        String failOpen = text(values, "FirewallFailOpen");
        ObjectNode found = firewall.getConfig(vpc, region, ctx.accountId());
        String arn = AwsArnUtils.Arn.of("route53resolver", region, ctx.accountId(),
                Route53ResolverResourceType.FIREWALL_CONFIG.prefix() + text(found, "Id")).toString();
        if (creates) {
            r.setPhysicalId(arn);
            takeOver(r, null, Map.of(), ctx, () -> failOpen(vpc, failOpen, region));
        } else {
            change(r, null, Map.of(), ctx, () -> failOpen(vpc, failOpen, region));
        }
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("Id", text(found, "Id"));
        r.getAttributes().put("OwnerId", text(found, "OwnerId"));
    }

    private void failOpen(String vpc, String failOpen, String region) {
        ObjectNode now = firewall.getConfig(vpc, region, account());
        if (!failOpen.equals(text(now, "FirewallFailOpen"))
                || firewall.configuredVpc(text(now, "Id"), region).isEmpty()) {
            ObjectNode request = named("ResourceId", vpc).put("FirewallFailOpen", failOpen);
            access.require("route53resolver:UpdateFirewallConfig", request, region);
            firewall.updateConfig(request, region, account());
        }
    }

    private static String configId(String arn) {
        return AwsArnUtils.afterLastSlash(AwsArnUtils.parse(arn).resource());
    }

    private String account() {
        return regionResolver.getAccountId();
    }

    private static ObjectNode named(String member, String id) {
        return MAPPER.createObjectNode().put(member, id);
    }

    private static ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case LIST -> Map.of("Domains", firewall.domainsOf(physicalId));
            case GROUP -> Map.of("Rules", firewall.rulesOf(physicalId));
            case ASSOCIATION -> firewall.getAssociation(physicalId, region);
            default -> firewall.configuredVpc(configId(physicalId), region)
                    .map(vpc -> firewall.getConfig(vpc, region, account())).orElseGet(MAPPER::createObjectNode);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case LIST -> {
                TreeSet<String> domains = new TreeSet<>(texts(held, "Domains"));
                if (!domains.equals(firewall.domainsOf(physicalId))) {
                    access.require("route53resolver:UpdateFirewallDomains",
                            named("FirewallDomainListId", physicalId), region);
                    firewall.setDomains(physicalId, domains, region);
                }
            }
            case GROUP -> {
                List<ObjectNode> rules = new ArrayList<>();
                held.path("Rules").forEach(rule -> rules.add((ObjectNode) rule));
                apply(physicalId, rules, region);
            }
            case ASSOCIATION -> {
                if (!held.equals(firewall.getAssociation(physicalId, region))) {
                    access.require("route53resolver:UpdateFirewallRuleGroupAssociation",
                            named("FirewallRuleGroupAssociationId", physicalId), region);
                    firewall.restoreAssociation((ObjectNode) held, region);
                }
            }
            // A VPC nobody had configured has nothing held: it had the default.
            default -> firewall.configuredVpc(configId(physicalId), region).ifPresent(vpc -> failOpen(vpc,
                    held.hasNonNull("FirewallFailOpen") ? text(held, "FirewallFailOpen") : "DISABLED", region));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return resolver.storedTags(arn, account());
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = named("ResourceArn", arn);
        request.set("Tags", tagList(tags));
        access.require("route53resolver:TagResource", request, region);
        resolver.tagResource(arn, request.get("Tags"), region, account());
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = named("ResourceArn", arn);
        keys.forEach(request.putArray("TagKeys")::add);
        access.require("route53resolver:UntagResource", request, region);
        resolver.untagResource(arn, request.get("TagKeys"), region, account());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case LIST -> {
                    domainList(physicalId, region);
                    access.require("route53resolver:DeleteFirewallDomainList",
                            named("FirewallDomainListId", physicalId), region);
                    firewall.deleteDomainList(physicalId, region);
                }
                case GROUP -> {
                    firewall.getRuleGroup(physicalId, region);
                    firewall.rulesOf(physicalId).forEach(rule -> requireRule("DeleteFirewallRule", rule, region));
                    access.require("route53resolver:DeleteFirewallRuleGroup",
                            named("FirewallRuleGroupId", physicalId), region);
                    firewall.deleteRuleGroup(physicalId, region);
                }
                case ASSOCIATION -> {
                    firewall.getAssociation(physicalId, region);
                    access.require("route53resolver:DisassociateFirewallRuleGroup",
                            named("FirewallRuleGroupAssociationId", physicalId), region);
                    firewall.disassociate(physicalId, region);
                }
                default -> firewall.configuredVpc(configId(physicalId), region)
                        .ifPresent(vpc -> failOpen(vpc, "DISABLED", region));
            }
        }, GONE);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
