package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.dns.DnsRecord;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.floci.aws.services.route53resolver.Route53ResolverService.VALIDATION;

/**
 * Route 53 Resolver DNS Firewall: the domains of the caller's lists, rule groups with their rules, their associations
 * with VPCs and the VPCs' fail-open settings. The lists themselves, the tags and the lock are
 * {@link Route53ResolverService}'s. Every change is complete when its call returns, so a state such as {@code UPDATING}
 * is never read; only the answer of {@code UpdateFirewallDomains} names it, with the list's message from before.
 *
 * @see <a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/resolver-dns-firewall.html">DNS Firewall</a>
 */
@ApplicationScoped
public class DnsFirewallService {

    private static final Logger LOG = Logger.getLogger(DnsFirewallService.class);
    private static final Pattern NAME = Pattern.compile("(?!^[0-9]+$)([a-zA-Z0-9\\-_' ']{1,64})");
    /** "It can optionally start with * (asterisk)", then letters, digits, hyphens and the dots between the labels. */
    private static final Pattern DOMAIN = Pattern.compile("\\*?[a-z0-9.-]*");
    /** A domain a request may bring into a list: labels of 1 to 63 characters after the asterisk, or it alone. */
    private static final Pattern NEW_DOMAIN = Pattern.compile("\\*|(\\*\\.?)?[a-z0-9-]{1,63}(\\.[a-z0-9-]{1,63})*");
    private static final Pattern NUMBERED_TYPE = Pattern.compile("TYPE([1-9][0-9]{0,4})");
    /** The query types a rule names by name, each with its number in a DNS query. */
    private static final Map<String, Integer> QUERY_TYPES = Map.ofEntries(Map.entry("A", 1), Map.entry("NS", 2),
            Map.entry("CNAME", 5), Map.entry("SOA", 6), Map.entry("PTR", 12), Map.entry("MX", 15),
            Map.entry("TXT", 16), Map.entry("AAAA", 28), Map.entry("SRV", 33), Map.entry("NAPTR", 35),
            Map.entry("DS", 43), Map.entry("SPF", 99), Map.entry("CAA", 257));
    private static final List<String> THREATS = List.of("DGA", "DNS_TUNNELING", "DICTIONARY_DGA");
    private static final String[] OVERRIDE = {"BlockOverrideDomain", "BlockOverrideDnsType", "BlockOverrideTtl"};
    private static final int DOMAINS_PER_REQUEST = 1000;

    private final StorageBackend<String, ObjectNode> domainStore;
    /** All rules of a group in one record, so that a query never meets half of a change. */
    private final StorageBackend<String, ObjectNode> ruleStore;
    /** The settings UpdateFirewallConfig made, by Region and VPC; every other VPC has the default. */
    private final StorageBackend<String, ObjectNode> configStore;
    private final Route53ResolverService resolver;

    @Inject
    public DnsFirewallService(StorageFactory storage, Route53ResolverService resolver) {
        this(storage.create("route53resolver", "route53resolver-firewall-domains.json",
                        new TypeReference<Map<String, ObjectNode>>() { }),
                storage.create("route53resolver", "route53resolver-firewall-rules.json",
                        new TypeReference<Map<String, ObjectNode>>() { }),
                storage.create("route53resolver", "route53resolver-firewall-configs.json",
                        new TypeReference<Map<String, ObjectNode>>() { }), resolver);
    }

    /** With its own state in memory, for tests. */
    DnsFirewallService(Route53ResolverService resolver) {
        this(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), resolver);
    }

    private DnsFirewallService(StorageBackend<String, ObjectNode> domainStore,
                               StorageBackend<String, ObjectNode> ruleStore,
                               StorageBackend<String, ObjectNode> configStore, Route53ResolverService resolver) {
        this.domainStore = domainStore;
        this.ruleStore = ruleStore;
        this.configStore = configStore;
        this.resolver = resolver;
    }

    // ---------- Domains of a list ----------

    /** {@code operation} ADD, REMOVE or REPLACE applied to the list's domains. */
    public ObjectNode updateDomains(JsonNode request, String region) {
        String operation = resolver.requireText(request, "Operation", VALIDATION);
        Route53ResolverService.requireEnum(operation, "Operation", List.of("ADD", "REMOVE", "REPLACE", "DENY"),
                VALIDATION);
        if ("DENY".equals(operation)) {
            throw invalid("DENY is only for the managed domain list of an AutoAllowlist rule.");
        }
        JsonNode given = request.path("Domains");
        if (!given.isArray()) {
            throw invalid("Domains must be a list of domains.");
        }
        if (given.size() > DOMAINS_PER_REQUEST) {
            throw new AwsException("LimitExceededException", "Domains carries at most " + DOMAINS_PER_REQUEST
                    + " domains per request", 400, Route53ResolverService.DOMAIN_LIST_TYPE);
        }
        synchronized (resolver) {
            ObjectNode list = resolver.customDomainList(
                    resolver.requireText(request, "FirewallDomainListId", VALIDATION), region);
            TreeSet<String> held = domainsOf(idOf(list));
            TreeSet<String> named = new TreeSet<>();
            for (JsonNode domain : given) {
                String name = normalized(domain.isString() ? JsonNodes.asText(domain) : "");
                if (!held.contains(name) && !NEW_DOMAIN.matcher(name).matches()) {
                    throw invalid("Invalid domain name: " + JsonNodes.asText(domain));
                }
                named.add(name);
            }
            return written(list, switch (operation) {
                case "ADD" -> {
                    held.addAll(named);
                    yield held;
                }
                case "REMOVE" -> {
                    held.removeAll(named);
                    yield held;
                }
                default -> named;
            });
        }
    }

    /** Gives the list exactly {@code domains}, however many, as an import from Amazon S3 does. */
    public void setDomains(String listId, Collection<String> domains, String region) {
        TreeSet<String> named = new TreeSet<>();
        domains.forEach(domain -> named.add(normalized(domain)));
        synchronized (resolver) {
            written(resolver.customDomainList(listId, region), named);
        }
    }

    private ObjectNode written(ObjectNode list, TreeSet<String> domains) {
        String id = idOf(list);
        ObjectNode stored = resolver.mapper().createObjectNode();
        ArrayNode names = stored.putArray("Domains");
        domains.forEach(names::add);
        domainStore.put(id, stored);
        ObjectNode changed = list.deepCopy();
        changed.put("DomainCount", domains.size());
        changed.put("StatusMessage", "Finished domain list update");
        changed.put("ModificationTime", Instant.now().toString());
        resolver.firewallDomainLists().put(id, changed);
        ObjectNode answer = resolver.mapper().createObjectNode();
        resolver.copyIfPresent(list, answer, "Id", "Name", "StatusMessage");
        return answer.put("Status", "UPDATING");
    }

    /** A page of the domains of the caller's own list; those of an AWS-managed one are not the caller's to read. */
    public ObjectNode listDomains(JsonNode request, String region) {
        String id = resolver.requireText(request, "FirewallDomainListId", VALIDATION);
        if (isManaged(id, region)) {
            throw new AwsException("AccessDeniedException", "You don't have a permission to list the domains inside a "
                    + "Route 53 Resolver DNS Firewall managed list.", 400);
        }
        String nextToken = resolver.text(request, "NextToken");
        if (nextToken != null && nextToken.isEmpty()) {
            throw invalid("[RSLVR-00302] Invalid next token: \"\", invalid version.");
        }
        resolver.customDomainList(id, region);
        return resolver.page(List.copyOf(domainsOf(id)), domain -> domain,
                Route53ResolverService.pageSize(request.get("MaxResults"), 1, 5000, 100, VALIDATION),
                nextToken, "firewall-domains/" + id, "Domains",
                (page, domain) -> page.add("*".equals(domain) ? domain : domain + "."), VALIDATION);
    }

    /** The domains of the caller's list {@code listId}, each without its closing dot. */
    public TreeSet<String> domainsOf(String listId) {
        return domainStore.get(listId).map(DnsFirewallService::domainsIn).orElseGet(TreeSet::new);
    }

    static TreeSet<String> domainsIn(ObjectNode stored) {
        TreeSet<String> domains = new TreeSet<>();
        stored.path("Domains").forEach(domain -> domains.add(JsonNodes.asText(domain)));
        return domains;
    }

    private boolean isManaged(String id, String region) {
        return resolver.listFirewallDomainLists(region).stream().anyMatch(list -> list.id().equals(id));
    }

    /** {@code domain} as a list holds it: in lower case and without a closing dot. */
    public static String normalized(String domain) {
        String name = domain.strip().toLowerCase(Locale.ROOT);
        String bare = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        if (bare.isEmpty() || domain.length() > 255 || !DOMAIN.matcher(bare).matches() || bare.contains("..")) {
            throw invalid("Invalid domain name: " + domain);
        }
        return bare;
    }

    /** Deletes the caller's list, which no rule may still use. */
    public ObjectNode deleteDomainList(String listId, String region) {
        synchronized (resolver) {
            resolver.customDomainList(listId, region);
            if (rules(rule -> listId.equals(resolver.text(rule, "FirewallDomainListId"))).findAny().isPresent()) {
                throw conflict("The firewall domain list " + listId + " is used by a firewall rule.");
            }
            ObjectNode deleted = resolver.deleteFirewallDomainList(listId, region);
            domainStore.delete(listId);
            deleted.put("StatusMessage", "Deleting the Firewall Domain List");
            return deleted;
        }
    }

    // ---------- Rule groups ----------

    public ObjectNode createRuleGroup(JsonNode request, String region, String accountId) {
        String name = name(request);
        resolver.requireText(request, "CreatorRequestId", VALIDATION);
        JsonNode tags = resolver.validatedTags(request.get("Tags"), VALIDATION);
        synchronized (resolver) {
            Optional<ObjectNode> replay = resolver.replayOf(resolver.firewallRuleGroups(), request, region);
            if (replay.isPresent()) {
                return counted(replay.get());
            }
            String id = resolver.id("rslvr-frg");
            ObjectNode group = resource(id, Route53ResolverResourceType.FIREWALL_RULE_GROUP, region, accountId);
            group.put("Name", name);
            group.put("Status", "COMPLETE");
            group.put("StatusMessage", "Created Firewall Rule Group");
            group.put("OwnerId", accountId);
            group.put("CreatorRequestId", resolver.text(request, "CreatorRequestId"));
            group.put("ShareStatus", "NOT_SHARED");
            created(group);
            resolver.firewallRuleGroups().put(id, group);
            resolver.putTags(group, tags);
            return counted(group);
        }
    }

    public ObjectNode getRuleGroup(String id, String region) {
        return counted(ruleGroup(id, region));
    }

    public ObjectNode listRuleGroups(JsonNode request, String region) {
        return resolver.page(sorted(resolver.recordsIn(resolver.firewallRuleGroups(), region)), this::idOf,
                pageSize(request), resolver.text(request, "NextToken"), "firewall-rule-groups", "FirewallRuleGroups",
                (page, group) -> resolver.copyIfPresent(group, page.addObject(), "Id", "Arn", "Name", "OwnerId",
                        "CreatorRequestId", "ShareStatus"), VALIDATION);
    }

    /** Deletes the group with its rules once no VPC is associated with it any more. */
    public ObjectNode deleteRuleGroup(String id, String region) {
        synchronized (resolver) {
            ObjectNode group = counted(ruleGroup(id, region));
            if (associations(region, association -> id.equals(resolver.text(association, "FirewallRuleGroupId")))
                    .findAny().isPresent()) {
                throw conflict("The firewall rule group " + id + " is still associated with a VPC.");
            }
            ruleStore.delete(id);
            resolver.firewallRuleGroups().delete(id);
            resolver.deleteTags(group);
            group.put("Status", "DELETING");
            group.put("StatusMessage", "Deleting the Firewall Rule Group");
            return group;
        }
    }

    private ObjectNode ruleGroup(String id, String region) {
        return resolver.require(resolver.firewallRuleGroups(), id, "firewall rule group", region);
    }

    private ObjectNode counted(ObjectNode group) {
        ObjectNode answer = group.deepCopy();
        answer.put("RuleCount", rulesOf(resolver.text(group, "Id")).size());
        return answer;
    }

    // ---------- Rules ----------

    public ObjectNode createRule(JsonNode request, String region) {
        String token = resolver.requireText(request, "CreatorRequestId", VALIDATION);
        String groupId = resolver.requireText(request, "FirewallRuleGroupId", VALIDATION);
        ObjectNode rule = newRule(groupId, request);
        synchronized (resolver) {
            ObjectNode group = ruleGroup(groupId, region);
            List<ObjectNode> rules = new ArrayList<>(rulesOf(groupId));
            Optional<ObjectNode> replay = rules.stream()
                    .filter(existing -> token.equals(resolver.text(existing, "CreatorRequestId"))).findFirst();
            if (replay.isPresent()) {
                return replay.get();
            }
            requireDomainList(rule, region);
            requireFree(rule, rules);
            rules.add(rule);
            keep(group, rules);
            return rule.deepCopy();
        }
    }

    private ObjectNode newRule(String groupId, JsonNode request) {
        ObjectNode rule = resolver.mapper().createObjectNode();
        rule.put("FirewallRuleGroupId", groupId);
        matchSource(request, rule);
        rule.put("Name", name(request));
        rule.put("Priority", requirePriority(request));
        rule.put("Action", resolver.requireText(request, "Action", VALIDATION));
        settings(request, rule);
        resolver.copyIfPresent(request, rule, "CreatorRequestId");
        created(rule);
        return rule;
    }

    private void requireDomainList(ObjectNode rule, String region) {
        String listId = resolver.text(rule, "FirewallDomainListId");
        if (listId != null && !isManaged(listId, region)) {
            resolver.require(resolver.firewallDomainLists(), listId, "firewall domain list", region);
        }
    }

    /**
     * The rules the group has once it is given exactly {@code wanted}, each a request to create a rule: a rule that
     * matches the same as one the group has is that rule with its settings changed, and keeps its name.
     */
    public List<ObjectNode> plannedRules(String groupId, List<ObjectNode> wanted, String region) {
        List<ObjectNode> held = new ArrayList<>(rulesOf(groupId));
        List<ObjectNode> planned = new ArrayList<>();
        for (ObjectNode request : wanted) {
            ObjectNode rule = newRule(groupId, request);
            requireDomainList(rule, region);
            held.stream().filter(other -> matched(other).equals(matched(rule))).findFirst().ifPresent(before -> {
                held.remove(before);
                String changed = resolver.text(rule, "ModificationTime");
                resolver.copyIfPresent(before, rule, "FirewallThreatProtectionId", "Name", "CreatorRequestId",
                        "CreationTime", "ModificationTime");
                if (!rule.equals(before)) {
                    rule.put("ModificationTime", changed);
                }
            });
            requireFree(rule, planned);
            planned.add(rule);
        }
        return planned;
    }

    /** Gives the group exactly {@code rules}. */
    public void setRules(String groupId, List<ObjectNode> rules, String region) {
        synchronized (resolver) {
            keep(ruleGroup(groupId, region), rules);
        }
    }

    /** What the rule matches, without the ID a detector's rule got and without the threshold it can change. */
    private String matched(ObjectNode rule) {
        return resolver.text(rule, "FirewallDomainListId") + "|" + resolver.text(rule, "DnsThreatProtection") + "|"
                + rule.path("FirewallRuleType") + "|" + resolver.text(rule, "Qtype");
    }

    /** Changes the settings {@code request} names; what a rule matches stays, its query type apart. */
    public ObjectNode updateRule(JsonNode request, String region) {
        synchronized (resolver) {
            ObjectNode group = ruleGroup(resolver.requireText(request, "FirewallRuleGroupId", VALIDATION), region);
            ObjectNode held = findRule(request, true);
            ObjectNode rule = held.deepCopy();
            if (request.hasNonNull("Name")) {
                rule.put("Name", name(request));
            }
            if (request.hasNonNull("Priority")) {
                rule.put("Priority", requirePriority(request));
            }
            resolver.copyIfPresent(request, rule, "Action");
            settings(request, rule);
            rule.put("ModificationTime", Instant.now().toString());
            List<ObjectNode> others = without(group, held);
            requireFree(rule, others);
            others.add(rule);
            keep(group, others);
            return rule.deepCopy();
        }
    }

    public ObjectNode deleteRule(JsonNode request, String region) {
        synchronized (resolver) {
            ObjectNode group = ruleGroup(resolver.requireText(request, "FirewallRuleGroupId", VALIDATION), region);
            ObjectNode rule = findRule(request, false);
            keep(group, without(group, rule));
            return rule;
        }
    }

    public ObjectNode listRules(JsonNode request, String region) {
        String groupId = resolver.requireText(request, "FirewallRuleGroupId", VALIDATION);
        ruleGroup(groupId, region);
        String priority = resolver.text(request, "Priority");
        String action = resolver.text(request, "Action");
        List<ObjectNode> rules = rulesOf(groupId).stream()
                .filter(rule -> priority == null || priority.equals(resolver.text(rule, "Priority")))
                .filter(rule -> action == null || action.equals(resolver.text(rule, "Action"))).toList();
        return resolver.page(rules, DnsFirewallService::byPriority, pageSize(request),
                resolver.text(request, "NextToken"), "firewall-rules", "FirewallRules", ArrayNode::add, VALIDATION);
    }

    /** The group's rules in the order they are processed. */
    public List<ObjectNode> rulesOf(String groupId) {
        return ruleStore.get(groupId).map(DnsFirewallService::inOrder).orElse(List.of());
    }

    private static List<ObjectNode> inOrder(ObjectNode rules) {
        return rules.path("Rules").valueStream().map(rule -> (ObjectNode) rule.deepCopy())
                .sorted(Comparator.comparing(DnsFirewallService::byPriority)).toList();
    }

    private Stream<ObjectNode> rules(Predicate<ObjectNode> wanted) {
        return ruleStore.scan(key -> true).stream().map(DnsFirewallService::inOrder).flatMap(List::stream)
                .filter(wanted);
    }

    private List<ObjectNode> without(ObjectNode group, ObjectNode rule) {
        List<ObjectNode> others = new ArrayList<>(rulesOf(idOf(group)));
        others.removeIf(other -> key(other).equals(key(rule)));
        return others;
    }

    /**
     * The one rule of the group that {@code request} names by its domain list or its threat detector, and by its query
     * type when the group has several of them. An update may name a query type the rule doesn't have yet, its new one.
     */
    private ObjectNode findRule(JsonNode request, boolean changing) {
        String listId = resolver.text(request, "FirewallDomainListId");
        String threatId = resolver.text(request, "FirewallThreatProtectionId");
        if ((listId == null) == (threatId == null)) {
            throw invalid("Specify either FirewallDomainListId or FirewallThreatProtectionId.");
        }
        String groupId = resolver.text(request, "FirewallRuleGroupId");
        List<ObjectNode> named = rulesOf(groupId).stream()
                .filter(rule -> listId != null ? listId.equals(resolver.text(rule, "FirewallDomainListId"))
                        : threatId.equals(resolver.text(rule, "FirewallThreatProtectionId"))).toList();
        String type = resolver.text(request, "Qtype");
        List<ObjectNode> exact = named.stream()
                .filter(rule -> Objects.equals(type, resolver.text(rule, "Qtype"))).toList();
        if (exact.isEmpty() && named.size() == 1 && (changing || type == null)) {
            return named.getFirst();
        }
        return exact.stream().findFirst().orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "The firewall rule group " + groupId + " has no such rule.", 400));
    }

    /** What the rule matches: a domain list, or a detector, which gets the ID the rule is then named by. */
    private void matchSource(JsonNode request, ObjectNode rule) {
        String listId = resolver.text(request, "FirewallDomainListId");
        String threat = resolver.text(request, "DnsThreatProtection");
        JsonNode ruleType = request.path("FirewallRuleType");
        int sources = (listId == null ? 0 : 1) + (threat == null ? 0 : 1) + (ruleType.isObject() ? 1 : 0);
        if (sources != 1) {
            throw invalid(
                    "A rule takes exactly one of FirewallDomainListId, DnsThreatProtection and FirewallRuleType.");
        }
        if (listId != null) {
            rule.put("FirewallDomainListId", listId);
            return;
        }
        rule.put("FirewallThreatProtectionId", resolver.id("rslvr-ftp"));
        if (threat != null) {
            Route53ResolverService.requireEnum(threat, "DnsThreatProtection", THREATS, VALIDATION);
            resolver.requireText(request, "ConfidenceThreshold", VALIDATION);
            rule.put("DnsThreatProtection", threat);
            return;
        }
        if (ruleType.size() != 1) {
            throw invalid("FirewallRuleType takes exactly one of its members.");
        }
        if (ruleType.has("PartnerThreatProtection") || ruleType.has("AutoAllowlist")) {
            throw invalid("Floci has no PartnerThreatProtection and no AutoAllowlist rules.");
        }
        JsonNode detector = ruleType.path("DnsThreatProtection");
        if (detector.isObject()) {
            Route53ResolverService.requireEnum(resolver.requireText(detector, "Value", VALIDATION), "Value", THREATS,
                    VALIDATION);
            requireThreshold(resolver.requireText(detector, "ConfidenceThreshold", VALIDATION));
        }
        rule.set("FirewallRuleType", ruleType.deepCopy());
    }

    /** The rule's further settings as {@code request} gives them, without those its action has no use for. */
    private void settings(JsonNode request, ObjectNode rule) {
        resolver.copyIfPresent(request, rule, "BlockResponse", "BlockOverrideDomain", "BlockOverrideDnsType",
                "BlockOverrideTtl", "FirewallDomainRedirectionAction", "Qtype");
        boolean list = rule.has("FirewallDomainListId");
        String action = resolver.text(rule, "Action");
        Route53ResolverService.requireEnum(action, "Action", List.of("ALLOW", "BLOCK", "ALERT"), VALIDATION);
        if (!list && "ALLOW".equals(action)) {
            throw invalid("ALLOW is not available for DNS Firewall Advanced rules.");
        }
        if (rule.has("DnsThreatProtection")) {
            resolver.copyIfPresent(request, rule, "ConfidenceThreshold");
            requireThreshold(resolver.text(rule, "ConfidenceThreshold"));
        }
        String response = resolver.text(rule, "BlockResponse");
        if (!"BLOCK".equals(action)) {
            rule.remove("BlockResponse");
            response = null;
        } else {
            Route53ResolverService.requireEnum(response == null ? "" : response, "BlockResponse",
                    List.of("NODATA", "NXDOMAIN", "OVERRIDE"), VALIDATION);
        }
        if ("OVERRIDE".equals(response)) {
            resolver.requireText(rule, "BlockOverrideDomain", VALIDATION);
            Route53ResolverService.requireEnum(resolver.requireText(rule, "BlockOverrideDnsType", VALIDATION),
                    "BlockOverrideDnsType", List.of("CNAME"), VALIDATION);
            int ttl = JsonNodes.asInt(rule.path("BlockOverrideTtl"), -1);
            if (ttl < 0 || ttl > 604800) {
                throw invalid("BlockOverrideTtl must be between 0 and 604800.");
            }
        } else {
            rule.remove(List.of(OVERRIDE));
        }
        if (list) {
            String redirection = resolver.text(rule, "FirewallDomainRedirectionAction");
            if (redirection == null) {
                rule.put("FirewallDomainRedirectionAction", "INSPECT_REDIRECTION_DOMAIN");
            } else {
                Route53ResolverService.requireEnum(redirection, "FirewallDomainRedirectionAction",
                        List.of("INSPECT_REDIRECTION_DOMAIN", "TRUST_REDIRECTION_DOMAIN"), VALIDATION);
            }
        }
        requireQueryType(resolver.text(rule, "Qtype"));
    }

    private static void requireThreshold(String threshold) {
        Route53ResolverService.requireEnum(threshold, "ConfidenceThreshold", List.of("LOW", "MEDIUM", "HIGH"),
                VALIDATION);
    }

    private static void requireQueryType(String type) {
        if (type == null || QUERY_TYPES.containsKey(type)) {
            return;
        }
        Matcher numbered = NUMBERED_TYPE.matcher(type);
        if (!numbered.matches() || Integer.parseInt(numbered.group(1)) > 65534) {
            throw invalid("Invalid Qtype: " + type);
        }
    }

    private void requireFree(ObjectNode rule, List<ObjectNode> others) {
        for (ObjectNode other : others) {
            if (key(other).equals(key(rule))) {
                throw invalid("The rule group already has a rule for " + resolver.text(rule, "FirewallDomainListId")
                        + " and this query type.");
            }
            if (byPriority(other).equals(byPriority(rule))) {
                throw invalid("The rule group already has a rule with priority " + resolver.text(rule, "Priority")
                        + ".");
            }
        }
    }

    private void keep(ObjectNode group, List<ObjectNode> rules) {
        ObjectNode record = resolver.mapper().createObjectNode();
        ArrayNode kept = record.putArray("Rules");
        rules.forEach(rule -> kept.add(rule.deepCopy()));
        ruleStore.put(idOf(group), record);
        ObjectNode changed = group.deepCopy();
        changed.put("StatusMessage", "Finished rule group update");
        changed.put("ModificationTime", Instant.now().toString());
        resolver.firewallRuleGroups().put(idOf(group), changed);
    }

    /** What tells a rule from every other one: its group, what it matches and its query type. */
    public String key(ObjectNode rule) {
        String listId = resolver.text(rule, "FirewallDomainListId");
        String type = resolver.text(rule, "Qtype");
        return resolver.text(rule, "FirewallRuleGroupId") + "|"
                + (listId == null ? resolver.text(rule, "FirewallThreatProtectionId") : listId) + "|"
                + (type == null ? "" : type);
    }

    private static String byPriority(ObjectNode record) {
        return String.format("%011d", JsonNodes.asInt(record.path("Priority"), 0) - (long) Integer.MIN_VALUE);
    }

    // ---------- Associations with VPCs ----------

    public ObjectNode associate(JsonNode request, String region, String accountId) {
        String name = name(request);
        String token = resolver.requireText(request, "CreatorRequestId", VALIDATION);
        String groupId = resolver.requireText(request, "FirewallRuleGroupId", VALIDATION);
        String vpcId = resolver.requireText(request, "VpcId", VALIDATION);
        int priority = associationPriority(request);
        String protection = protection(request, "DISABLED");
        JsonNode tags = resolver.validatedTags(request.get("Tags"), VALIDATION);
        synchronized (resolver) {
            Optional<ObjectNode> replay = resolver.replayOf(resolver.firewallAssociations(), request, region);
            if (replay.isPresent()) {
                return replay.get();
            }
            ruleGroup(groupId, region);
            resolver.requireFirewallVpc(vpcId, region);
            if (associations(region, held -> vpcId.equals(resolver.text(held, "VpcId"))
                    && groupId.equals(resolver.text(held, "FirewallRuleGroupId"))).findAny().isPresent()) {
                throw conflict("The firewall rule group " + groupId + " is already associated with " + vpcId + ".");
            }
            requireFreePriority(vpcId, priority, null, region);
            String id = resolver.id("rslvr-frgassoc");
            ObjectNode association = resource(id, Route53ResolverResourceType.FIREWALL_RULE_GROUP_ASSOCIATION, region,
                    accountId);
            association.put("FirewallRuleGroupId", groupId);
            association.put("VpcId", vpcId);
            association.put("Name", name);
            association.put("Priority", priority);
            association.put("MutationProtection", protection);
            association.put("Status", "COMPLETE");
            association.put("StatusMessage", "Finished rule group association update");
            association.put("CreatorRequestId", token);
            created(association);
            resolver.firewallAssociations().put(id, association);
            resolver.putTags(association, tags);
            return association.deepCopy();
        }
    }

    public ObjectNode getAssociation(String id, String region) {
        return association(id, region).deepCopy();
    }

    public ObjectNode listAssociations(JsonNode request, String region) {
        List<ObjectNode> found = associations(region, association -> true).filter(association ->
                List.of("FirewallRuleGroupId", "VpcId", "Priority", "Status").stream().allMatch(member ->
                        !request.hasNonNull(member)
                                || resolver.text(request, member).equals(resolver.text(association, member)))).toList();
        return resolver.page(sorted(found), this::idOf, pageSize(request), resolver.text(request, "NextToken"),
                "firewall-associations", "FirewallRuleGroupAssociations", ArrayNode::add, VALIDATION);
    }

    /** Changes the association; one with mutation protection changes only in a request that turns it off. */
    public ObjectNode updateAssociation(JsonNode request, String region) {
        synchronized (resolver) {
            ObjectNode changed = association(
                    resolver.requireText(request, "FirewallRuleGroupAssociationId", VALIDATION), region).deepCopy();
            String held = resolver.text(changed, "MutationProtection");
            String protection = protection(request, held);
            if ("ENABLED".equals(held) && "ENABLED".equals(protection)
                    && (request.hasNonNull("Priority") || request.hasNonNull("Name"))) {
                throw protectedAssociation(changed);
            }
            if (request.hasNonNull("Name")) {
                changed.put("Name", name(request));
            }
            if (request.hasNonNull("Priority")) {
                int priority = associationPriority(request);
                requireFreePriority(resolver.text(changed, "VpcId"), priority, idOf(changed), region);
                changed.put("Priority", priority);
            }
            changed.put("MutationProtection", protection);
            changed.put("ModificationTime", Instant.now().toString());
            resolver.firewallAssociations().put(idOf(changed), changed);
            return changed.deepCopy();
        }
    }

    /** Puts back {@code earlier}, the association as it was, whatever its mutation protection says now. */
    public void restoreAssociation(ObjectNode earlier, String region) {
        synchronized (resolver) {
            association(idOf(earlier), region);
            resolver.firewallAssociations().put(idOf(earlier), earlier.deepCopy());
        }
    }

    public ObjectNode disassociate(String id, String region) {
        synchronized (resolver) {
            ObjectNode association = association(id, region).deepCopy();
            if ("ENABLED".equals(resolver.text(association, "MutationProtection"))) {
                throw protectedAssociation(association);
            }
            resolver.firewallAssociations().delete(id);
            resolver.deleteTags(association);
            association.put("Status", "DELETING");
            association.put("StatusMessage", "Deleting the Firewall Rule Group Association");
            return association;
        }
    }

    private ObjectNode association(String id, String region) {
        return resolver.require(resolver.firewallAssociations(), id, "firewall rule group association", region);
    }

    private Stream<ObjectNode> associations(String region, Predicate<ObjectNode> wanted) {
        return resolver.recordsIn(resolver.firewallAssociations(), region).stream().filter(wanted);
    }

    private void requireFreePriority(String vpcId, int priority, String own, String region) {
        if (associations(region, held -> vpcId.equals(resolver.text(held, "VpcId")) && !idOf(held).equals(own)
                && JsonNodes.asInt(held.path("Priority"), 0) == priority).findAny().isPresent()) {
            throw invalid("The VPC " + vpcId + " already has a rule group with priority " + priority + ".");
        }
    }

    private int associationPriority(JsonNode request) {
        int priority = requirePriority(request);
        if (priority < 100 || priority > 9900) {
            throw invalid("Priority must be between 100 and 9900.");
        }
        return priority;
    }

    private String protection(JsonNode request, String absent) {
        String protection = request.hasNonNull("MutationProtection") ? resolver.text(request, "MutationProtection")
                : absent;
        Route53ResolverService.requireEnum(protection, "MutationProtection", List.of("ENABLED", "DISABLED"),
                VALIDATION);
        return protection;
    }

    private AwsException protectedAssociation(ObjectNode association) {
        return conflict("Mutation protection is enabled for the firewall rule group association "
                + idOf(association) + ".");
    }

    // ---------- Fail-open settings of VPCs ----------

    public ObjectNode getConfig(String vpcId, String region, String accountId) {
        ObjectNode config = resolver.getFirewallConfig(vpcId, region, accountId);
        configStore.get(region + "|" + vpcId)
                .ifPresent(set -> config.put("FirewallFailOpen", resolver.text(set, "FirewallFailOpen")));
        return config;
    }

    /** The VPC the configuration {@code configId} is of, when UpdateFirewallConfig has made it. */
    public Optional<String> configuredVpc(String configId, String region) {
        return configStore.scan(key -> key.startsWith(region + "|")).stream()
                .filter(config -> configId.equals(idOf(config))).map(config -> resolver.text(config, "ResourceId"))
                .findFirst();
    }

    public ObjectNode updateConfig(JsonNode request, String region, String accountId) {
        String failOpen = resolver.requireText(request, "FirewallFailOpen", VALIDATION);
        Route53ResolverService.requireEnum(failOpen, "FirewallFailOpen",
                List.of("ENABLED", "DISABLED", "USE_LOCAL_RESOURCE_SETTING"), VALIDATION);
        ObjectNode config = resolver.getFirewallConfig(resolver.text(request, "ResourceId"), region, accountId);
        config.put("FirewallFailOpen", failOpen);
        configStore.put(region + "|" + resolver.text(config, "ResourceId"), config);
        return config.deepCopy();
    }

    /** The configurations UpdateFirewallConfig made: "the firewall configurations that you have defined". */
    public ObjectNode listConfigs(JsonNode request, String region) {
        List<ObjectNode> configs = configStore.scan(key -> key.startsWith(region + "|"));
        return resolver.page(sorted(configs), this::idOf,
                Route53ResolverService.pageSize(request.get("MaxResults"), 5, 10, 10, VALIDATION),
                resolver.text(request, "NextToken"), "firewall-configs", "FirewallConfigs", ArrayNode::add, VALIDATION);
    }

    // ---------- Queries ----------

    /**
     * What the VPC's rule groups answer to a query of {@code type} in place of the records of {@code name}, empty when
     * they let it through. "DNS Firewall processes rule groups for a VPC from the lowest numeric priority setting on
     * up", and so the rules in each; the first that matches decides. The domains of a managed list and what a threat
     * detector finds aren't known here, so their rules match nothing. Rules that can't be read fail the query, unless
     * the VPC is set to fail open.
     *
     * @see <a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/resolver-dns-firewall-overview.html">How
     * DNS Firewall works</a>
     */
    public Optional<DnsAnswer> blocked(String accountId, String region, String vpcId, String name, int type) {
        try {
            List<ObjectNode> groups = groupsOf(accountId, region, vpcId)
                    .sorted(Comparator.comparing(DnsFirewallService::byPriority)).toList();
            for (ObjectNode group : groups) {
                List<ObjectNode> rules = AccountAwareStorageBackend.getInAccount(ruleStore, accountId,
                        resolver.text(group, "FirewallRuleGroupId")).map(DnsFirewallService::inOrder).orElse(List.of());
                for (ObjectNode rule : rules) {
                    if (matches(rule, accountId, name, type)) {
                        return "BLOCK".equals(resolver.text(rule, "Action")) ? Optional.of(blockResponse(rule))
                                : Optional.empty();
                    }
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            if (AccountAwareStorageBackend.getInAccount(configStore, accountId, region + "|" + vpcId)
                    .filter(config -> "ENABLED".equals(resolver.text(config, "FirewallFailOpen"))).isPresent()) {
                LOG.warnv("DNS Firewall of {0} failed open for {1}: {2}", vpcId, name, e.getMessage());
                return Optional.empty();
            }
            throw e;
        }
    }

    /** Whether a rule group is associated with the VPC, whatever is in it. */
    public boolean isAssociatedWith(String accountId, String region, String vpcId) {
        return groupsOf(accountId, region, vpcId).findAny().isPresent();
    }

    private Stream<ObjectNode> groupsOf(String accountId, String region, String vpcId) {
        return AccountAwareStorageBackend.scanInAccount(resolver.firewallAssociations(), accountId, key -> true)
                .stream().filter(held -> vpcId.equals(resolver.text(held, "VpcId"))
                        && resolver.arnNamesRegion(held, region));
    }

    private boolean matches(ObjectNode rule, String accountId, String name, int type) {
        String listId = resolver.text(rule, "FirewallDomainListId");
        String queryType = resolver.text(rule, "Qtype");
        if (listId == null || queryType != null && typeNumber(queryType) != type) {
            return false;
        }
        String asked = name.toLowerCase(Locale.ROOT);
        String bare = asked.endsWith(".") ? asked.substring(0, asked.length() - 1) : asked;
        return AccountAwareStorageBackend.getInAccount(domainStore, accountId, listId)
                .map(DnsFirewallService::domainsIn).orElseGet(TreeSet::new).stream()
                .anyMatch(domain -> domain.startsWith("*") ? bare.endsWith(domain.substring(1)) : bare.equals(domain));
    }

    private static int typeNumber(String queryType) {
        Integer named = QUERY_TYPES.get(queryType);
        return named == null ? Integer.parseInt(queryType.substring("TYPE".length())) : named;
    }

    private DnsAnswer blockResponse(ObjectNode rule) {
        return switch (resolver.text(rule, "BlockResponse")) {
            case "NODATA" -> DnsAnswer.noData();
            case "NXDOMAIN" -> DnsAnswer.nxDomain();
            default -> DnsAnswer.typedRecords(List.of(new DnsRecord.Cname(
                    resolver.text(rule, "BlockOverrideDomain"))), JsonNodes.asInt(rule.path("BlockOverrideTtl"), 0));
        };
    }

    // ---------- Shared helpers ----------

    private ObjectNode resource(String id, Route53ResolverResourceType type, String region, String accountId) {
        ObjectNode resource = resolver.mapper().createObjectNode();
        resource.put("Id", id);
        resource.put("Arn", AwsArnUtils.Arn.of("route53resolver", region, accountId, type.prefix() + id).toString());
        return resource;
    }

    private static void created(ObjectNode record) {
        String now = Instant.now().toString();
        record.put("CreationTime", now);
        record.put("ModificationTime", now);
    }

    private String name(JsonNode request) {
        String name = resolver.requireText(request, "Name", VALIDATION);
        if (!NAME.matcher(name).matches()) {
            throw invalid("Invalid Name: " + name);
        }
        return name;
    }

    private static int requirePriority(JsonNode request) {
        JsonNode priority = request.path("Priority");
        if (!priority.isIntegralNumber() || !JsonNodes.canConvertToInt(priority)) {
            throw invalid("Priority must be an integer.");
        }
        return JsonNodes.intValue(priority);
    }

    private static int pageSize(JsonNode request) {
        return Route53ResolverService.pageSize(request.get("MaxResults"), 1, 100, 100, VALIDATION);
    }

    private List<ObjectNode> sorted(List<ObjectNode> records) {
        return records.stream().sorted(Comparator.comparing(this::idOf)).toList();
    }

    private String idOf(ObjectNode record) {
        return resolver.text(record, "Id");
    }

    private static AwsException invalid(String message) {
        return new AwsException(VALIDATION, message, 400);
    }

    private static AwsException conflict(String message) {
        return new AwsException("ConflictException", message, 400);
    }
}
