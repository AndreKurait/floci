package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DnsFirewallServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111122223333";
    private static final String VALIDATION = "ValidationException";
    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final String CONFLICT = "ConflictException";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Route53ResolverService resolver = new Route53ResolverService(new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), mapper);
    private final DnsFirewallService firewall = new DnsFirewallService(resolver);

    @Test
    void aListHoldsEachDomainOnceWhateverItsCase() {
        String list = list("one.example", "*.Two.example.");
        assertEquals(List.of("*.two.example.", "one.example."), domains(list));

        update(list, "ADD", "three.example");
        update(list, "ADD", "ONE.example.");
        assertEquals(List.of("*.two.example.", "one.example.", "three.example."), domains(list));
        update(list, "REMOVE", "One.example.", "none.example");
        assertEquals(List.of("*.two.example.", "three.example."), domains(list));
        assertEquals(2, resolver.getCustomFirewallDomainList(list, REGION).orElseThrow().path("DomainCount").asInt());

        update(list, "REPLACE", "*");
        assertEquals(List.of("*"), domains(list));
        assertError(VALIDATION, () -> update(list, "ADD", "under_score.example"));
        assertError(VALIDATION, () -> update(list, "ADD", "a.*.example"));
        assertError(VALIDATION, () -> update(list, "DENY", "a.example"));
        assertError(NOT_FOUND, () -> update("rslvr-fdl-0", "ADD", "a.example"));
    }

    @Test
    void theDomainsOfAManagedListAreNotShown() {
        String managed = resolver.listFirewallDomainLists(REGION).getFirst().id();

        assertError("AccessDeniedException", () -> domains(managed));
        assertError(NOT_FOUND, () -> update(managed, "ADD", "a.example"));
    }

    @Test
    void aRuleMatchesAListOnceForEachQueryType() {
        String group = group();
        String list = list("one.example");
        JsonNode rule = rule(group, list, 100, "\"Action\": \"ALLOW\"");
        assertEquals("INSPECT_REDIRECTION_DOMAIN", rule.path("FirewallDomainRedirectionAction").asString());
        assertFalse(rule.has("BlockResponse"));

        assertError(VALIDATION, () -> rule(group, list, 101, "\"Action\": \"ALERT\""));
        assertError(VALIDATION, () -> rule(group, list, 100, "\"Action\": \"ALERT\", \"Qtype\": \"A\""));
        rule(group, list, 101, "\"Action\": \"ALERT\", \"Qtype\": \"A\"");
        rule(group, list, 99, "\"Action\": \"ALERT\", \"Qtype\": \"TYPE65\"");
        assertError(VALIDATION, () -> rule(group, list, 102, "\"Action\": \"ALERT\", \"Qtype\": \"ANY\""));
        assertEquals(List.of(99, 100, 101), firewall.rulesOf(group).stream()
                .map(held -> held.path("Priority").asInt()).toList());
        assertEquals(3, firewall.getRuleGroup(group, REGION).path("RuleCount").asInt());

        firewall.deleteRule(json("{\"FirewallRuleGroupId\": \"%s\", \"FirewallDomainListId\": \"%s\"}", group, list),
                REGION);
        assertError(NOT_FOUND, () -> firewall.deleteRule(json(
                "{\"FirewallRuleGroupId\": \"%s\", \"FirewallDomainListId\": \"%s\"}", group, list), REGION));
        assertEquals(2, firewall.rulesOf(group).size());
        assertError(CONFLICT, () -> firewall.deleteDomainList(list, REGION));
        firewall.deleteRuleGroup(group, REGION);
        firewall.deleteDomainList(list, REGION);
        assertError(NOT_FOUND, () -> domains(list));
    }

    @Test
    void aBlockingRuleSaysHow() {
        String group = group();
        String list = list("one.example");
        String override = "\"Action\": \"BLOCK\", \"BlockResponse\": \"OVERRIDE\", \"BlockOverrideDomain\": \"sink\", "
                + "\"BlockOverrideDnsType\": \"CNAME\"";
        assertError(VALIDATION, () -> rule(group, list, 1, "\"Action\": \"BLOCK\""));
        assertError(VALIDATION, () -> rule(group, list, 1, override));
        assertError(VALIDATION, () -> rule(group, list, 1, "\"Action\": \"DROP\""));
        JsonNode rule = rule(group, list, 1, override + ", \"BlockOverrideTtl\": 60");
        assertEquals("sink", rule.path("BlockOverrideDomain").asString());

        JsonNode changed = firewall.updateRule(json("{\"FirewallRuleGroupId\": \"%s\", "
                + "\"FirewallDomainListId\": \"%s\", \"BlockResponse\": \"NODATA\", \"Priority\": 7}", group, list),
                REGION);
        assertEquals("NODATA", changed.path("BlockResponse").asString());
        assertEquals(7, changed.path("Priority").asInt());
        assertFalse(changed.has("BlockOverrideDomain"));
        assertFalse(firewall.updateRule(json("{\"FirewallRuleGroupId\": \"%s\", \"FirewallDomainListId\": \"%s\","
                + " \"Action\": \"ALLOW\"}", group, list), REGION).has("BlockResponse"));
    }

    @Test
    void aRuleHasOneMatchSourceAndADetectorAnIdOfItsOwn() {
        String group = group();
        String list = list("one.example");
        String detector = "\"DnsThreatProtection\": \"DGA\", \"ConfidenceThreshold\": \"HIGH\"";
        assertError(VALIDATION, () -> rule(group, list, 1, "\"Action\": \"ALERT\", " + detector));
        assertError(VALIDATION, () -> rule(group, null, 1, "\"Action\": \"ALERT\""));
        assertError(VALIDATION, () -> rule(group, null, 1, "\"Action\": \"ALLOW\", " + detector));
        assertError(VALIDATION, () -> rule(group, null, 1, "\"Action\": \"ALERT\", \"DnsThreatProtection\": \"DGA\""));
        assertError(VALIDATION, () -> rule(group, null, 1, "\"Action\": \"ALERT\", \"FirewallRuleType\": "
                + "{\"PartnerThreatProtection\": {\"Partner\": \"any\"}}"));
        assertError(NOT_FOUND, () -> rule(group, "rslvr-fdl-0", 1, "\"Action\": \"ALERT\""));
        rule(group, resolver.listFirewallDomainLists(REGION).getFirst().id(), 2, "\"Action\": \"ALERT\"");

        String id = rule(group, null, 1, "\"Action\": \"ALERT\", " + detector).path("FirewallThreatProtectionId")
                .asString();
        JsonNode changed = firewall.updateRule(json("{\"FirewallRuleGroupId\": \"%s\", "
                + "\"FirewallThreatProtectionId\": \"%s\", \"ConfidenceThreshold\": \"LOW\"}", group, id), REGION);
        assertEquals("LOW", changed.path("ConfidenceThreshold").asString());
        assertEquals("DGA", changed.path("DnsThreatProtection").asString());
        assertEquals(id, changed.path("FirewallThreatProtectionId").asString());
    }

    @Test
    void aGroupIsAssociatedWithAVpcOnceAndAtAPriorityOfItsOwn() {
        String group = group();
        String other = group();
        JsonNode made = associate(group, "vpc-1", 101, "\"MutationProtection\": \"ENABLED\"");
        String id = made.path("Id").asString();
        assertError(CONFLICT, () -> associate(group, "vpc-1", 102, "\"Tags\": []"));
        assertError(VALIDATION, () -> associate(other, "vpc-1", 101, "\"Tags\": []"));
        assertError(VALIDATION, () -> associate(other, "vpc-1", 99, "\"Tags\": []"));
        assertError(VALIDATION, () -> associate(other, "vpc-1", 9901, "\"Tags\": []"));
        assertError(NOT_FOUND, () -> associate("rslvr-frg-0", "vpc-1", 102, "\"Tags\": []"));
        associate(group, "vpc-2", 101, "\"Tags\": []");
        assertError(CONFLICT, () -> firewall.deleteRuleGroup(group, REGION));

        assertError(CONFLICT, () -> firewall.disassociate(id, REGION));
        assertError(CONFLICT, () -> updateAssociation(id, "\"Priority\": 200"));
        assertEquals(101, firewall.getAssociation(id, REGION).path("Priority").asInt());
        assertEquals(200, updateAssociation(id, "\"Priority\": 200, \"MutationProtection\": \"DISABLED\"")
                .path("Priority").asInt());
        firewall.disassociate(id, REGION);
        assertError(NOT_FOUND, () -> firewall.getAssociation(id, REGION));
        assertEquals(1, firewall.listAssociations(json("{\"FirewallRuleGroupId\": \"%s\"}", group), REGION)
                .path("FirewallRuleGroupAssociations").size());
        assertEquals(0, firewall.listAssociations(json("{\"VpcId\": \"vpc-1\"}"), REGION)
                .path("FirewallRuleGroupAssociations").size());
    }

    @Test
    void aRepeatedRequestAnswersWithWhatItMade() {
        String group = group();
        String list = list("one.example");
        JsonNode request = json("{\"CreatorRequestId\": \"same\", \"FirewallRuleGroupId\": \"%s\", \"Name\": \"rule\", "
                + "\"FirewallDomainListId\": \"%s\", \"Priority\": 1, \"Action\": \"ALERT\"}", group, list);
        assertEquals(firewall.createRule(request, REGION), firewall.createRule(request, REGION));
        JsonNode made = json("{\"CreatorRequestId\": \"same\", \"Name\": \"group\"}");
        assertEquals(firewall.createRuleGroup(made, REGION, ACCOUNT), firewall.createRuleGroup(made, REGION, ACCOUNT));
        assertError(NOT_FOUND, () -> firewall.getRuleGroup(group, "eu-west-1"));
    }

    @Test
    void rulesReplacedTogetherKeepWhatTheyMatchAndTheirNames() {
        String group = group();
        String one = list("one.example");
        String two = list("two.example");
        JsonNode first = rule(group, one, 100, "\"Action\": \"ALERT\"");
        rule(group, two, 200, "\"Action\": \"ALERT\"");

        List<ObjectNode> same = firewall.plannedRules(group, List.of(wanted(one, 100), wanted(two, 200)), REGION);
        assertEquals(firewall.rulesOf(group), same);
        String three = list("three.example");
        List<ObjectNode> planned = firewall.plannedRules(group, List.of(wanted(three, 100), wanted(one, 200)), REGION);
        firewall.setRules(group, planned, REGION);

        assertEquals(planned, firewall.rulesOf(group));
        JsonNode moved = planned.getLast();
        assertEquals(first.path("Name"), moved.path("Name"));
        assertEquals(first.path("CreationTime"), moved.path("CreationTime"));
        assertEquals(200, moved.path("Priority").asInt());
        assertError(VALIDATION, () -> firewall.plannedRules(group, List.of(wanted(one, 1), wanted(two, 1)), REGION));
        assertError(VALIDATION, () -> firewall.plannedRules(group, List.of(wanted(one, 1), wanted(one, 2)), REGION));
        assertTrue(firewall.rulesOf(group).equals(planned));
    }

    @Test
    void onlyAConfiguredVpcIsListed() {
        assertEquals("DISABLED", firewall.getConfig("vpc-1", REGION, ACCOUNT).path("FirewallFailOpen").asString());
        assertEquals(0, firewall.listConfigs(json("{}"), REGION).path("FirewallConfigs").size());

        JsonNode config = firewall.updateConfig(json("{\"ResourceId\": \"vpc-1\", \"FirewallFailOpen\": \"ENABLED\"}"),
                REGION, ACCOUNT);
        assertEquals(config, firewall.getConfig("vpc-1", REGION, ACCOUNT));
        assertEquals(config, firewall.listConfigs(json("{\"MaxResults\": 5}"), REGION).path("FirewallConfigs").get(0));
        assertEquals("DISABLED", firewall.getConfig("vpc-1", "eu-west-1", ACCOUNT).path("FirewallFailOpen").asString());
        assertError(VALIDATION, () -> firewall.listConfigs(json("{\"MaxResults\": 11}"), REGION));
    }

    @Test
    void aQueryFailsWithRulesThatCannotBeReadUnlessItsVpcFailsOpen() {
        String group = group();
        rule(group, list("one.example"), 1, "\"Action\": \"BLOCK\", \"BlockResponse\": \"NXDOMAIN\"");
        associate(group, "vpc-1", 101, "\"Tags\": []");
        assertEquals(DnsAnswer.nxDomain(),
                firewall.blocked(ACCOUNT, REGION, "vpc-1", "one.example.", 1).orElseThrow());
        assertTrue(firewall.blocked(ACCOUNT, "eu-west-1", "vpc-1", "one.example", 1).isEmpty());

        ObjectNode broken = firewall.rulesOf(group).getFirst();
        firewall.setRules(group, List.of(broken.put("Qtype", "TYPEx")), REGION);
        assertThrows(RuntimeException.class, () -> firewall.blocked(ACCOUNT, REGION, "vpc-1", "one.example", 1));
        firewall.updateConfig(json("{\"ResourceId\": \"vpc-1\", \"FirewallFailOpen\": \"ENABLED\"}"), REGION, ACCOUNT);
        assertTrue(firewall.blocked(ACCOUNT, REGION, "vpc-1", "one.example", 1).isEmpty());
    }

    private ObjectNode wanted(String list, int priority) {
        return (ObjectNode) json("{\"FirewallDomainListId\": \"%s\", \"Priority\": %d, \"Action\": \"ALERT\", "
                + "\"Name\": \"other\", \"CreatorRequestId\": \"%s\"}", list, priority, UUID.randomUUID());
    }

    private String list(String... domains) {
        String id = resolver.createFirewallDomainList(json("{\"Name\": \"list\"}"), REGION, ACCOUNT).path("Id")
                .asString();
        update(id, "ADD", domains);
        return id;
    }

    private void update(String list, String operation, String... domains) {
        firewall.updateDomains(json("{\"FirewallDomainListId\": \"%s\", \"Operation\": \"%s\", \"Domains\": [\"%s\"]}",
                list, operation, String.join("\", \"", domains)), REGION);
    }

    private List<String> domains(String list) {
        return firewall.listDomains(json("{\"FirewallDomainListId\": \"%s\"}", list), REGION).path("Domains")
                .valueStream().map(JsonNode::asString).toList();
    }

    private String group() {
        return firewall.createRuleGroup(json("{\"CreatorRequestId\": \"%s\", \"Name\": \"group\"}", UUID.randomUUID()),
                REGION, ACCOUNT).path("Id").asString();
    }

    private JsonNode rule(String group, String list, int priority, String settings) {
        String source = list == null ? "" : "\"FirewallDomainListId\": \"" + list + "\", ";
        return firewall.createRule(json("{\"CreatorRequestId\": \"%s\", \"FirewallRuleGroupId\": \"%s\", "
                + "\"Name\": \"rule\", \"Priority\": %d, %s%s}", UUID.randomUUID(), group, priority, source, settings),
                REGION);
    }

    private JsonNode associate(String group, String vpc, int priority, String settings) {
        return firewall.associate(json("{\"CreatorRequestId\": \"%s\", \"FirewallRuleGroupId\": \"%s\", "
                + "\"VpcId\": \"%s\", \"Name\": \"link\", \"Priority\": %d, %s}", UUID.randomUUID(), group, vpc,
                priority, settings), REGION, ACCOUNT);
    }

    private JsonNode updateAssociation(String id, String settings) {
        return firewall.updateAssociation(json("{\"FirewallRuleGroupAssociationId\": \"%s\", %s}", id, settings),
                REGION);
    }

    private JsonNode json(String text, Object... values) {
        return mapper.readTree(text.formatted(values));
    }

    private static void assertError(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }
}
