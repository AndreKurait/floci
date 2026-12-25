package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A transform of a listener rule, which rewrites a part of each request the rule forwards.
 *
 * @param type     the part it rewrites, {@link #HOST_HEADER} or {@link #URL}
 * @param rewrites what is replaced in it
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record RuleTransform(String type, List<Rewrite> rewrites) {

    public static final String HOST_HEADER = "host-header-rewrite";
    public static final String URL = "url-rewrite";

    public RuleTransform {
        rewrites = rewrites == null ? List.of() : List.copyOf(rewrites);
    }

    /** Replaces what {@code regex} matches with {@code replace}, in which {@code $1} is the first capture group. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Rewrite(String regex, String replace) {
    }
}
