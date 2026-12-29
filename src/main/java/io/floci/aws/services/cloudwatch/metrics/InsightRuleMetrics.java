package io.floci.aws.services.cloudwatch.metrics;

import java.time.Instant;
import java.util.Map;

/** The metrics of Contributor Insights rules, for the metric math function INSIGHT_RULE_METRIC. */
public interface InsightRuleMetrics {

    /**
     * Refuses a request whose caller may not read the report of the rule. Whoever reads {@link #insightRuleMetric} for
     * a caller asks this first.
     *
     * @throws CloudWatchMetricsException {@code AccessDenied} when a policy does not allow it
     */
    void requireReportAccess(String ruleName, String region);

    /**
     * The value of {@code metric} in each period of {@code periodSeconds}, the first of which starts at
     * {@code start}. Empty when the account has no such rule in the Region or Floci does not evaluate it.
     */
    Map<Instant, Double> insightRuleMetric(String ruleName, String metric, Instant start, Instant end,
                                           int periodSeconds, String region);
}
