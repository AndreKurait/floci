package io.floci.aws.services.route53.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * The tier of a hosted zone and which of the features that are off by default are on.
 *
 * @param guardrails   the names of those Change Guardrails, of the ones that are not always on
 * @param historySince when a zone of the {@code ADVANCED} tier got it, null for one of the {@code STANDARD} tier
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HostedZoneFeatures(String tier, boolean acceleratedRecovery, boolean publicDnsFallback,
                                 List<String> guardrails, String historySince) {

    public static final String STANDARD = "STANDARD";
    public static final String ADVANCED = "ADVANCED";
    /** What a zone has that asked for nothing else, and one stored before zones had a tier. */
    public static final HostedZoneFeatures DEFAULT = new HostedZoneFeatures(STANDARD, false, false, List.of(), null);

    public HostedZoneFeatures {
        guardrails = guardrails == null ? List.of() : List.copyOf(guardrails);
    }

    public boolean hasAdvancedTier() {
        return ADVANCED.equals(tier);
    }
}
