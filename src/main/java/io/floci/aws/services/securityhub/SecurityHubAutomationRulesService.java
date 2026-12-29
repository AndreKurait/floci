package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Automation rules, which update the findings they match as Security Hub takes them in. An administrator's rules apply
 * to its members' findings, and a member has none of its own.
 */
@ApplicationScoped
public class SecurityHubAutomationRulesService {

    static final String ARN = "RuleArn";
    /** What ListAutomationRules gives of a rule. */
    private static final List<String> METADATA = List.of(ARN, "RuleStatus", "RuleOrder", "RuleName", "Description",
            "IsTerminal", "CreatedAt", "UpdatedAt", "CreatedBy");
    private static final List<String> SETTINGS = List.of("RuleStatus", "RuleOrder", "RuleName", "Description",
            "IsTerminal", "Criteria", "Actions");
    private static final SecurityHubResourceType TYPE = SecurityHubResourceType.AUTOMATION_RULE;
    private static final int MAX_RULES = 100;

    private final SecurityHubService hub;
    private final SecurityHubResources resources;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public SecurityHubAutomationRulesService(SecurityHubService hub, SecurityHubResources resources,
                                             RegionResolver regionResolver, Clock clock) {
        this.hub = hub;
        this.resources = resources;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /** @param creator the ARN of the principal that makes the rule */
    public synchronized String create(String region, JsonNode request, String creator) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("CreateAutomationRule", request);
        check(request);
        SecurityHubService.validateTags(request.get("Tags"));
        if (resources.list(region, TYPE, ARN).size() >= MAX_RULES) {
            throw new AwsException("LimitExceededException",
                    "The account has " + MAX_RULES + " automation rules, the most it can have.", 429);
        }
        String arn = resources.arn(region, TYPE, UUID.randomUUID().toString());
        String now = now();
        ObjectNode rule = JacksonConfig.jsonMapper().createObjectNode().put(ARN, arn).put("RuleStatus", "ENABLED")
                .put("IsTerminal", false).put("CreatedAt", now).put("UpdatedAt", now).put("CreatedBy", creator);
        set(rule, request);
        if (request.hasNonNull(SecurityHubService.TAGS)) {
            rule.set(SecurityHubService.TAGS, request.get(SecurityHubService.TAGS).deepCopy());
        }
        resources.put(arn, rule);
        return arn;
    }

    public synchronized PaginatedResult<ObjectNode> list(String region, Integer maxResults, String nextToken) {
        requireAdministrator(region);
        return SecurityHubResources.page(resources.list(region, TYPE, ARN).stream()
                .map(rule -> rule.retain(METADATA)).toList(), ARN, maxResults, nextToken);
    }

    public synchronized Outcome<ObjectNode> get(String region, JsonNode request) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("BatchGetAutomationRules", request);
        return each(region, arns(request), (rule, processed) -> {
            rule.remove(SecurityHubService.TAGS);
            processed.add(rule);
        });
    }

    /** Changes what each item of the request gives, once all of them are known to be valid. */
    public synchronized Outcome<String> update(String region, JsonNode request) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("BatchUpdateAutomationRules", request);
        List<JsonNode> items = request.path("UpdateAutomationRulesRequestItems").valueStream().toList();
        items.forEach(this::check);
        List<String> processed = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (JsonNode item : items) {
            String arn = JsonNodes.asText(item.get(ARN));
            boolean found = resources.change(region, TYPE, arn, rule -> {
                set(rule, item);
                rule.put("UpdatedAt", now());
            });
            (found ? processed : missing).add(arn);
        }
        return new Outcome<>(processed, missing);
    }

    public synchronized Outcome<String> delete(String region, JsonNode request) {
        requireAdministrator(region);
        SecurityHubRequestShapes.check("BatchDeleteAutomationRules", request);
        return each(region, arns(request), (rule, processed) -> {
            String arn = JsonNodes.asText(rule.get(ARN));
            resources.delete(arn);
            processed.add(arn);
        });
    }

    /** The rules that look at the findings of {@code account}, in the order they apply. */
    synchronized List<ObjectNode> applying(String region, String account) {
        String administrator = hub.administratorOf(region, account).orElse(account);
        return resources.listOf(administrator, region, TYPE).stream()
                .filter(rule -> "ENABLED".equals(JsonNodes.asText(rule.path("RuleStatus"))))
                .sorted(Comparator.comparingInt((ObjectNode rule) -> rule.path("RuleOrder").intValue())
                        .thenComparing(rule -> Instant.parse(JsonNodes.asText(rule.path("UpdatedAt")))))
                .toList();
    }

    private void requireAdministrator(String region) {
        hub.requireSubscribed(region);
        String account = regionResolver.getAccountId();
        if (hub.administratorOf(region, account).filter(administrator -> !administrator.equals(account)).isPresent()) {
            throw new AwsException("AccessDeniedException",
                    "Automation rules can only be managed from the Security Hub administrator account.", 403);
        }
    }

    private void check(JsonNode settings) {
        JsonNode criteria = settings.path("Criteria");
        if (criteria.isObject()) {
            if (criteria.isEmpty()) {
                throw invalid("Criteria requires at least one criterion.");
            }
            SecurityHubFindingFilters.matching(criteria, clock.instant(), true);
        }
        for (JsonNode action : settings.path("Actions")) {
            JsonNode update = action.path("FindingFieldsUpdate");
            if (!action.hasNonNull("Type") || !SecurityHubFindingsService.updatesFindings(update)) {
                throw invalid("An action requires its Type and a FindingFieldsUpdate that gives a field.");
            }
            if (!SecurityHubFindingsService.withinFindingLimits(update)) {
                throw invalid("FindingFieldsUpdate is beyond the limits of a finding.");
            }
        }
    }

    private static void set(ObjectNode rule, JsonNode settings) {
        SETTINGS.stream().filter(settings::hasNonNull)
                .forEach(setting -> rule.set(setting, settings.get(setting).deepCopy()));
    }

    private static List<String> arns(JsonNode request) {
        return request.path("AutomationRulesArns").valueStream().map(JsonNodes::asText).distinct().toList();
    }

    private <T> Outcome<T> each(String region, List<String> arns, BiConsumer<ObjectNode, List<T>> process) {
        List<T> processed = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String arn : arns) {
            Optional<ObjectNode> rule = resources.find(region, TYPE, arn);
            rule.ifPresentOrElse(found -> process.accept(found, processed), () -> missing.add(arn));
        }
        return new Outcome<>(processed, missing);
    }

    private String now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }

    /** What a request did, and the ARNs it names of no rule of the account's. */
    public record Outcome<T>(List<T> processed, List<String> missing) {
    }
}
