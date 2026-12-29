package io.floci.aws.services.cloudwatch.metrics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * A Contributor Insights rule. Its definition is kept as the request wrote it.
 *
 * @param ownerToken which resource of a stack made the rule, null for one no stack made
 * @param history what the rule counted of the log events stored since it was made
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record InsightRule(String name, String arn, String definition, String state, Map<String, String> tags,
                          String ownerToken, List<InsightContribution> history, boolean applyOnTransformedLogs) {

    public InsightRule {
        tags = tags == null ? Map.of() : Map.copyOf(tags);
        history = history == null ? List.of() : List.copyOf(history);
    }

    public boolean enabled() {
        return "ENABLED".equals(state);
    }

    public InsightRule withEnabled(boolean nowEnabled) {
        return new InsightRule(name, arn, definition, nowEnabled ? "ENABLED" : "DISABLED", tags, ownerToken, history,
                applyOnTransformedLogs);
    }

    public InsightRule withTags(Map<String, String> newTags) {
        return new InsightRule(name, arn, definition, state, newTags, ownerToken, history, applyOnTransformedLogs);
    }

    public InsightRule withHistory(List<InsightContribution> counted) {
        return new InsightRule(name, arn, definition, state, tags, ownerToken, counted, applyOnTransformedLogs);
    }
}
