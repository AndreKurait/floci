package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.securityhub.model.SecurityHubActionTarget;
import io.floci.aws.services.securityhub.model.SecurityHubAutomationRule;
import io.floci.aws.services.securityhub.model.SecurityHubInsight;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.securityhub.SecurityHubFixtures.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** What Floci stored of insights, custom actions and automation rules in one file is there in the file of its kind. */
class EarlierSecurityHubResourcesTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:securityhub:us-east-1:" + ACCOUNT + ":";
    private static final String CRITERIA = "'Criteria':{'Title':[{'Value':'open','Comparison':'EQUALS'}]}";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AccountAwareStorageBackend<ObjectNode> earlier = storage.create("securityhub",
            "securityhub-resources.json", new TypeReference<Map<String, ObjectNode>>() {});
    private final SecurityHubService hub = new SecurityHubService(storage, regions, mock(OrganizationsService.class));

    @Test
    void anInsightAndACustomActionAreReadAsTheyWereStored() {
        hub.enableSecurityHub(REGION, json("{}"));
        String insight = ARN + "insight/" + ACCOUNT + "/custom/one";
        store("InsightArn", insight,
                "'Name':'severe','GroupByAttribute':'ResourceId','Filters':{'Id':[{'Value':'a'}]}");
        store("ActionTargetArn", ARN + "action/custom/Fix", "'Name':'Fix it','Description':'d'");
        String others = insight.replace(ACCOUNT, "222222222222");
        earlier.putForAccount("222222222222", others, (ObjectNode) json("{'InsightArn':'" + others
                + "','Name':'theirs','GroupByAttribute':'Id','Filters':{}}"));

        InsightService insights = new InsightService(storage, hub, mock(SecurityHubFindingsService.class), regions);
        assertEquals(List.of(new SecurityHubInsight(insight, "severe", json("{'Id':[{'Value':'a'}]}"), "ResourceId")),
                insights.insights(REGION, json("{}")).items());
        assertEquals(List.of(new SecurityHubActionTarget(ARN + "action/custom/Fix", "Fix it", "d")),
                new ActionTargetService(storage, hub, regions).describe(REGION, json("{}")).items());
        assertEquals("theirs", storage.create("securityhub", "securityhub-insights.json",
                new TypeReference<Map<String, SecurityHubInsight>>() {}).getForAccount("222222222222", others)
                .orElseThrow().name());
        assertTrue(earlier.isEmptyInAllAccounts());

        // A start that ended between the two files leaves both, and what was changed since is the newer one.
        insights.update(REGION, insight, json("{'Name':'changed'}"));
        store("InsightArn", insight, "'Name':'severe','GroupByAttribute':'ResourceId','Filters':{}");
        assertEquals("changed", new InsightService(storage, hub, mock(SecurityHubFindingsService.class), regions)
                .insights(REGION, json("{}")).items().getFirst().name());
    }

    @Test
    void anAutomationRuleKeepsItsPlaceItsMakerAndItsTags() {
        hub.enableSecurityHub(REGION, json("{}"));
        rule("one", "'Tags':{'team':'red'}," + CRITERIA);
        rule("two", "'Criteria':{'Confidence':[{}]}");

        AutomationRuleService rules = new AutomationRuleService(storage, hub, regions,
                mock(RequestCallerResolver.class), Clock.systemUTC());
        SecurityHubAutomationRule one = rules.get(REGION, json("{'AutomationRulesArns':['" + ARN
                + "automation-rule/one']}")).rules().getFirst();
        assertEquals(new SecurityHubAutomationRule(ARN + "automation-rule/one", "r", "ENABLED", 7, "d", true,
                json("{'Title':[{'Value':'open','Comparison':'EQUALS'}]}"),
                json("[{'Type':'FINDING_FIELDS_UPDATE','FindingFieldsUpdate':{'Confidence':1}}]"),
                "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z", "arn:aws:iam::" + ACCOUNT + ":root",
                Map.of("team", "red")), one);
        ObjectNode finding = (ObjectNode) json("{'Title':'open','Confidence':50}");
        rules.findingRules(REGION).apply(finding.deepCopy(), finding, Clock.systemUTC().instant());
        assertEquals(1, finding.path("Confidence").asInt());
        assertFalse(rules.findingRules(REGION).isEmpty());
        assertEquals(List.of("ENABLED", "ENABLED"), rules.list(REGION, null, null).items().stream()
                .map(SecurityHubAutomationRule::status).toList());
    }

    private void rule(String id, String more) {
        store("RuleArn", ARN + "automation-rule/" + id, "'RuleName':'r','RuleStatus':'ENABLED','RuleOrder':7,"
                + "'Description':'d','IsTerminal':true,'CreatedAt':'2026-12-01T00:00:00Z',"
                + "'UpdatedAt':'2026-12-02T00:00:00Z','CreatedBy':'arn:aws:iam::" + ACCOUNT + ":root',"
                + "'Actions':[{'Type':'FINDING_FIELDS_UPDATE','FindingFieldsUpdate':{'Confidence':1}}]," + more);
    }

    private void store(String member, String arn, String more) {
        earlier.put(arn, (ObjectNode) json("{'" + member + "':'" + arn + "'," + more + "}"));
    }
}
