package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.securityhub.SecurityHubFixtures.assertRefused;
import static io.floci.aws.services.securityhub.SecurityHubFixtures.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class SecurityHubAutomationRulesServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-15T10:00:00Z"));
    private SecurityHubAutomationRulesService service;

    @BeforeEach
    void setUp() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        SecurityHubResources resources = new SecurityHubResources(storage, regions);
        SecurityHubService hub = new SecurityHubService(storage, resources, regions, mock(OrganizationsService.class));
        hub.enableSecurityHub(REGION, json("{}"));
        service = new SecurityHubAutomationRulesService(hub, resources, regions, clock);
    }

    @Test
    void ofTwoRulesWithOneOrderTheOneEditedLastAppliesLast() {
        String first = rule(1);
        clock.advance(Duration.ofSeconds(1));
        String second = rule(1);
        assertEquals(List.of(first, second), applying());

        clock.advance(Duration.ofMillis(500));
        service.update(REGION, json("{'UpdateAutomationRulesRequestItems':[{'RuleArn':'" + first + "'}]}"));
        assertEquals(List.of(second, first), applying());
    }

    @Test
    void anUpdateWithAnItemThatIsNotValidChangesNothing() {
        String arn = rule(1);
        assertRefused("InvalidInputException", () -> service.update(REGION,
                json("{'UpdateAutomationRulesRequestItems':[{'RuleArn':'" + arn + "','RuleOrder':5},"
                        + "{'RuleArn':'" + arn + "','Criteria':{}}]}")));
        assertEquals(1, service.list(REGION, null, null).items().getFirst().path("RuleOrder").intValue());
    }

    @Test
    void aRuleUpdatedBetweenTwoPagesIsListedOnce() {
        List<String> arns = List.of(rule(1), rule(2), rule(3));
        PaginatedResult<ObjectNode> page = service.list(REGION, 1, null);
        List<String> listed = new ArrayList<>(arnsOf(page.items()));
        clock.advance(Duration.ofSeconds(1));
        service.update(REGION, json("{'UpdateAutomationRulesRequestItems':[{'RuleArn':'" + listed.getFirst()
                + "','RuleOrder':9}]}"));
        listed.addAll(arnsOf(service.list(REGION, 5, page.nextToken()).items()));
        assertEquals(arns.stream().sorted().toList(), listed);
    }

    @Test
    void anAccountCanHaveAHundredRules() {
        for (int number = 1; number <= 100; number++) {
            rule(number);
        }
        assertRefused("LimitExceededException", () -> rule(1));
        assertEquals(100, service.list(REGION, null, null).items().size());
    }

    private String rule(int order) {
        return service.create(REGION, json("{'RuleOrder':" + order + ",'RuleName':'r','Description':'d',"
                + "'Criteria':{'Title':[{'Value':'open','Comparison':'EQUALS'}]},"
                + "'Actions':[{'Type':'FINDING_FIELDS_UPDATE','FindingFieldsUpdate':{'Confidence':1}}]}"),
                "arn:aws:iam::" + ACCOUNT + ":root");
    }

    private List<String> applying() {
        return arnsOf(service.applying(REGION, ACCOUNT));
    }

    private static List<String> arnsOf(List<ObjectNode> rules) {
        return rules.stream().map(rule -> JsonNodes.asText(rule.path("RuleArn"))).toList();
    }
}
