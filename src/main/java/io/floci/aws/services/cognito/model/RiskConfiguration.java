package io.floci.aws.services.cognito.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * Threat protection settings, stored on the user pool or app client they were set for. The settings AWS acts on
 * from a risk score, which Floci does not compute, are kept as the request gave them; the IP address ranges are
 * read at sign-in. A member the request left out is null.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record RiskConfiguration(Map<String, Object> compromisedCredentials, Map<String, Object> accountTakeover,
                                RiskExceptions exceptions, long lastModifiedDate) {

    /**
     * As it is stored, and as Floci stored it before it took the settings apart: {@code settings} held the members of
     * the request by their own names. The address ranges in it go on blocking.
     */
    @JsonCreator
    static RiskConfiguration stored(@JsonProperty("compromisedCredentials") Map<String, Object> compromisedCredentials,
                                    @JsonProperty("accountTakeover") Map<String, Object> accountTakeover,
                                    @JsonProperty("exceptions") RiskExceptions exceptions,
                                    @JsonProperty("lastModifiedDate") long lastModifiedDate,
                                    @JsonProperty("settings") RequestedSettings settings) {
        return settings == null
                ? new RiskConfiguration(compromisedCredentials, accountTakeover, exceptions, lastModifiedDate)
                : new RiskConfiguration(settings.compromisedCredentials(), settings.accountTakeover(),
                settings.exceptions(), lastModifiedDate);
    }

    /** The members of SetRiskConfiguration's request that {@code settings} held. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record RequestedSettings(
            @JsonProperty("CompromisedCredentialsRiskConfiguration") Map<String, Object> compromisedCredentials,
            @JsonProperty("AccountTakeoverRiskConfiguration") Map<String, Object> accountTakeover,
            @JsonProperty("RiskExceptionConfiguration") RequestedExceptions requested) {

        RiskExceptions exceptions() {
            return requested == null ? null : new RiskExceptions(requested.blocked(), requested.skipped());
        }
    }

    /** The members of its {@code RiskExceptionConfiguration}. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record RequestedExceptions(@JsonProperty("BlockedIPRangeList") List<String> blocked,
                               @JsonProperty("SkippedIPRangeList") List<String> skipped) {
    }

    /** The IP address ranges, in CIDR notation, that always block a sign-in or are never assessed. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RiskExceptions(List<String> blockedIpRanges, List<String> skippedIpRanges) {
    }
}
