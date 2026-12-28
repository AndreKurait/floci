package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.route53.model.HostedZoneFeatures;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a hosted zone's tier lets be turned on and off, by the Route 53 developer guide's
 * <a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/hosted-zone-tiers.html">Hosted zone tiers</a> and
 * <a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/hosted-zones-change-guardrails.html">Change
 * Guardrails for hosted zones</a>.
 */
public final class Route53ZoneFeatures {

    static final String ENABLED = "ENABLED";
    static final String DISABLED = "DISABLED";

    enum Guardrail {
        NS_FORMAT_CHECK, NS_DELEGATION_AUTHORITY_CHECK, NS_OCCLUSION_CHECK, ALIAS_TARGET_CHECK, ACTIVE_RECORD_CHECK,
        ACTIVE_DELEGATION_CHECK;

        /** "The two always-on guardrails can't be turned off." */
        boolean isAlwaysOn() {
            return this == NS_FORMAT_CHECK || this == NS_DELEGATION_AUTHORITY_CHECK;
        }

        boolean needsAdvancedTier() {
            return !isAlwaysOn() && this != NS_OCCLUSION_CHECK;
        }

        /** The authority check "verifies public delegations, it doesn't apply to private hosted zones". */
        boolean isOnFor(HostedZoneFeatures features, boolean privateZone) {
            return isAlwaysOn() ? this == NS_FORMAT_CHECK || !privateZone : features.guardrails().contains(name());
        }

        static Optional<Guardrail> named(String name) {
            return Arrays.stream(values()).filter(guardrail -> guardrail.name().equals(name)).findFirst();
        }
    }

    /**
     * What a request says of the features of a zone.
     *
     * @param acceleratedRecovery whether to turn it on or off, null for a request that leaves it as it is
     * @param publicDnsFallback   as {@code acceleratedRecovery}
     * @param guardrails          the status by the name of each Change Guardrail the request gives
     */
    public record Change(Boolean acceleratedRecovery, Boolean publicDnsFallback, Map<String, String> guardrails) {

        public static final Change NONE = new Change(null, null, Map.of());

        /** This change with what {@code prior} turned on and this one does not name turned off. */
        public Change insteadOf(Change prior) {
            Map<String, String> statuses = new LinkedHashMap<>(guardrails);
            prior.guardrails().forEach((name, status) -> {
                if (ENABLED.equals(status) && Guardrail.named(name).filter(Guardrail::isAlwaysOn).isEmpty()) {
                    statuses.putIfAbsent(name, DISABLED);
                }
            });
            return new Change(offIfDropped(acceleratedRecovery, prior.acceleratedRecovery()),
                    offIfDropped(publicDnsFallback, prior.publicDnsFallback()), statuses);
        }

        private static Boolean offIfDropped(Boolean asked, Boolean before) {
            return asked == null && Boolean.TRUE.equals(before) ? Boolean.FALSE : asked;
        }
    }

    private Route53ZoneFeatures() { }

    /** The features after {@code change}, or a refusal of what the zone or its tier does not have. */
    static HostedZoneFeatures changed(HostedZoneFeatures features, boolean privateZone, Change change) {
        if (Boolean.TRUE.equals(change.acceleratedRecovery()) && privateZone) {
            throw invalid("Accelerated recovery is available only for public hosted zones.");
        }
        if (Boolean.TRUE.equals(change.publicDnsFallback())) {
            if (!privateZone) {
                throw invalid("Public DNS fallback is supported only for private hosted zones.");
            }
            requireAdvanced(features, "Public DNS fallback");
        }
        List<String> on = new ArrayList<>(features.guardrails());
        change.guardrails().forEach((name, status) -> {
            Guardrail guardrail = Guardrail.named(name)
                    .orElseThrow(() -> invalid("Invalid Change Guardrail name: " + name));
            if (!ENABLED.equals(status) && !DISABLED.equals(status)) {
                throw invalid("Invalid status of the Change Guardrail " + name + ": " + status);
            }
            boolean enable = ENABLED.equals(status);
            if (guardrail.isAlwaysOn()) {
                if (!enable) {
                    throw invalid("The Change Guardrail " + name + " is always on and can't be turned off.");
                }
                return;
            }
            if (enable && guardrail.needsAdvancedTier()) {
                requireAdvanced(features, "The Change Guardrail " + name);
            }
            on.remove(name);
            if (enable) {
                on.add(name);
            }
        });
        return new HostedZoneFeatures(features.tier(), chosen(change.acceleratedRecovery(),
                features.acceleratedRecovery()), chosen(change.publicDnsFallback(), features.publicDnsFallback()), on,
                features.historySince());
    }

    /**
     * The features in another tier. "Before the change, you must turn off the ADVANCED-only optional features", and one
     * that was changed before starts "a new history".
     *
     * @param now when the zone gets the tier
     */
    static HostedZoneFeatures inTier(HostedZoneFeatures features, String tier, String now) {
        if (!HostedZoneFeatures.STANDARD.equals(tier) && !HostedZoneFeatures.ADVANCED.equals(tier)) {
            throw invalid("Invalid HostedZoneTier: " + tier + ". It must be STANDARD or ADVANCED.");
        }
        if (tier.equals(features.tier())) {
            return features;
        }
        boolean advanced = HostedZoneFeatures.ADVANCED.equals(tier);
        List<String> left = features.guardrails().stream()
                .filter(name -> Guardrail.named(name).filter(Guardrail::needsAdvancedTier).isPresent()).toList();
        if (!advanced && (features.publicDnsFallback() || !left.isEmpty())) {
            throw invalid("Before you change the hosted zone to the STANDARD tier, turn off "
                    + (left.isEmpty() ? "public DNS fallback" : String.join(", ", left)) + ".");
        }
        return new HostedZoneFeatures(tier, features.acceleratedRecovery(), features.publicDnsFallback(),
                features.guardrails(), advanced ? now : null);
    }

    static String status(boolean on) {
        return on ? ENABLED : DISABLED;
    }

    private static boolean chosen(Boolean asked, boolean held) {
        return asked == null ? held : asked;
    }

    private static void requireAdvanced(HostedZoneFeatures features, String feature) {
        if (!features.hasAdvancedTier()) {
            throw invalid(feature + " is available only for hosted zones that use the ADVANCED tier.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInput", message, 400);
    }
}
