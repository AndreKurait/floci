package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Custom insights: saved filters, whose results count the findings they match by the values of one attribute. */
@ApplicationScoped
public class SecurityHubInsightsService {

    static final String ARN = "InsightArn";
    private static final SecurityHubResourceType TYPE = SecurityHubResourceType.INSIGHT;
    private static final List<String> SETTINGS = List.of("Name", "Filters", "GroupByAttribute");
    private static final int MAX_INSIGHTS = 100;
    private static final int MAX_RESULTS = 100;

    private final SecurityHubService hub;
    private final SecurityHubFindingsService findings;
    private final SecurityHubResources resources;
    private final RegionResolver regionResolver;

    @Inject
    public SecurityHubInsightsService(SecurityHubService hub, SecurityHubFindingsService findings,
                                      SecurityHubResources resources, RegionResolver regionResolver) {
        this.hub = hub;
        this.findings = findings;
        this.resources = resources;
        this.regionResolver = regionResolver;
    }

    public synchronized String create(String region, JsonNode request) {
        hub.requireSubscribed(region);
        check("CreateInsight", request);
        if (resources.list(region, TYPE, ARN).size() >= MAX_INSIGHTS) {
            throw new AwsException("LimitExceededException",
                    "The account has " + MAX_INSIGHTS + " custom insights, the most it can have.", 429);
        }
        String arn = resources.arn(region, TYPE, regionResolver.getAccountId() + "/custom/" + UUID.randomUUID());
        ObjectNode insight = JacksonConfig.jsonMapper().createObjectNode().put(ARN, arn);
        SETTINGS.forEach(setting -> insight.set(setting, request.get(setting).deepCopy()));
        resources.put(arn, insight);
        return arn;
    }

    /** The insights named, or all. */
    public synchronized PaginatedResult<ObjectNode> insights(String region, JsonNode request) {
        hub.requireSubscribed(region);
        SecurityHubRequestShapes.check("GetInsights", request);
        return resources.page(region, TYPE, ARN, request, "InsightArns",
                arn -> Optional.of(insight(region, arn)));
    }

    public ObjectNode insight(String region, String arn) {
        hub.requireSubscribed(region);
        return resources.find(region, TYPE, arn).orElseThrow(() -> unknown("ResourceNotFoundException", 404));
    }

    /** The insight whose results are asked for: AWS answers an unknown one here as input that is not valid. */
    public ObjectNode insightOfResults(String region, String arn) {
        hub.requireSubscribed(region);
        return resources.find(region, TYPE, arn).orElseThrow(() -> unknown("InvalidInputException", 400));
    }

    public synchronized void update(String region, String arn, JsonNode request) {
        ObjectNode insight = insight(region, arn);
        check("UpdateInsight", SecurityHubRequestShapes.withPathMember(request, ARN, arn));
        SETTINGS.stream().filter(request::hasNonNull)
                .forEach(setting -> insight.set(setting, request.get(setting).deepCopy()));
        resources.put(arn, insight);
    }

    public synchronized void delete(String region, String arn) {
        insight(region, arn);
        resources.delete(arn);
    }

    /** The values of the insight's attribute among the findings it matches, the most frequent first. */
    public List<Map.Entry<String, Integer>> results(String region, ObjectNode insight) {
        return findings.count(region, insight.path("Filters"), JsonNodes.asText(insight.path("GroupByAttribute")))
                .entrySet().stream().sorted(Map.Entry.comparingByValue(Comparator.reverseOrder())).limit(MAX_RESULTS)
                .toList();
    }

    private static AwsException unknown(String code, int status) {
        return new AwsException(code, "Cannot find any insight for the given Arn", status);
    }

    private void check(String operation, JsonNode request) {
        SecurityHubRequestShapes.check(operation, request);
        if (request.hasNonNull("Filters")) {
            findings.matching(request.get("Filters"));
        }
        if (request.hasNonNull("GroupByAttribute")) {
            SecurityHubFindingFilters.requireAttribute(JsonNodes.asText(request.get("GroupByAttribute")));
        }
    }
}
