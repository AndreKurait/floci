package io.floci.aws.services.ce.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A cost category with each definition it has had, the oldest first. The months of two definitions don't overlap. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CostCategory(String arn, String name, Map<String, String> tags, List<Definition> definitions) {

    /**
     * The rules in effect from {@code start} until {@code end}, both the start of a month; no end is the last one.
     * They are also read as upstream's images store them: by other names, with the rule version, of which there is one,
     * and with a null for what is not set.
     */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Definition(@JsonAlias("effectiveStart") Instant start, @JsonAlias("endsBefore") Instant end,
                             JsonNode rules, String defaultValue,
                             JsonNode splitChargeRules) {

        public Definition {
            splitChargeRules = splitChargeRules == null || splitChargeRules.isNull() ? null : splitChargeRules;
        }

        boolean covers(Instant time) {
            return !time.isBefore(start) && (end == null || time.isBefore(end));
        }

        Definition endedAt(Instant time) {
            return end != null && !end.isAfter(time) ? this
                    : new Definition(start, time, rules, defaultValue, splitChargeRules);
        }
    }

    public Optional<Definition> effectiveOn(Instant time) {
        return definitions.stream().filter(definition -> definition.covers(time)).findFirst();
    }

    public CostCategory withTags(Map<String, String> changed) {
        return new CostCategory(arn, name, changed, definitions);
    }

    /** This category without what was in effect from {@code time} on. */
    public CostCategory endedAt(Instant time) {
        return new CostCategory(arn, name, tags, definitions.stream()
                .filter(definition -> definition.start().isBefore(time))
                .map(definition -> definition.endedAt(time)).toList());
    }

    /** This category with {@code changed} in effect from its start on, instead of what was from then on. */
    public CostCategory with(Definition changed) {
        List<Definition> all = new ArrayList<>(endedAt(changed.start()).definitions());
        all.add(changed);
        return new CostCategory(arn, name, tags, all);
    }
}
