package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.IamEnforcementFilter;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/** What the rules an account created counted of its log events, for their reports and for INSIGHT_RULE_METRIC. */
@ApplicationScoped
public class LogInsightRules implements InsightRuleSource {

    private static final String REPORT_ACTION = "cloudwatch:GetInsightRuleReport";

    private final InsightRuleService rules;
    private final IamEnforcementFilter enforcement;

    public LogInsightRules(InsightRuleService rules, IamEnforcementFilter enforcement) {
        this.rules = rules;
        this.enforcement = enforcement;
    }

    /** Refuses the report of a rule Floci only stores: an empty one would say that nobody contributed. */
    @Override
    public Optional<InsightRule> insightRule(String ruleName, String region) {
        return rules.find(ruleName, region).map(rule -> InsightRuleEvaluation.counted(rule).orElseThrow(() ->
                InsightRuleEvaluation.unsupported("The rule " + ruleName + " is stored but not evaluated: Floci "
                        + "evaluates Count rules of JSON log events.")));
    }

    /**
     * Refuses a request whose caller may not read the report of the rule. Whoever reads {@link #metric} for a caller
     * asks this first: "To use this metric math function, you must be signed in to an account that has both the
     * cloudwatch:GetMetricData and cloudwatch:GetInsightRuleReport permissions."
     * (https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/ContributorInsights-GraphReportData.html)
     *
     * @throws CloudWatchMetricsException {@code AccessDenied} when a policy does not allow it
     */
    void requireReportAccess(String ruleName, String region) {
        enforcement.operationRefusal(REPORT_ACTION, rules.arn(ruleName, region)).ifPresent(refusal -> {
            throw CloudWatchMetricsException.accessDenied(refusal);
        });
    }

    /**
     * The value of {@code metric} in each period of {@code period} seconds, the first of which starts at
     * {@code start}. Empty when the account has no such rule in the Region or Floci does not evaluate it.
     */
    Map<Instant, Double> metric(String ruleName, String metric, Instant start, Instant end, int period,
                                String region) {
        return rules.find(ruleName, region).flatMap(InsightRuleEvaluation::counted)
                .map(rule -> InsightRuleReportService.metric(rule, metric, start, end, period)).orElse(Map.of());
    }
}
