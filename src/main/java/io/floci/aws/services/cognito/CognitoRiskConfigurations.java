package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.RiskConfiguration;
import io.floci.aws.services.cognito.model.RiskConfiguration.RiskExceptions;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Threat protection settings of a user pool and of single app clients. A client with settings of its own uses them
 * in place of the user pool's, all of them.
 *
 * <p>Floci computes no risk score, so nothing acts on the compromised-credentials and account-takeover settings.
 * The IP address ranges need none: an address in {@code BlockedIPRangeList} cannot sign up or sign in while threat
 * protection is in {@code ENFORCED} mode.
 */
public final class CognitoRiskConfigurations {

    private final CognitoService service;
    private final CognitoMessageDispatcher messageDispatcher;
    private final ObjectMapper mapper;
    private final Clock clock;

    CognitoRiskConfigurations(CognitoService service, CognitoMessageDispatcher messageDispatcher,
                              ObjectMapper mapper, Clock clock) {
        this.service = service;
        this.messageDispatcher = messageDispatcher;
        this.mapper = mapper;
        this.clock = clock;
    }

    /**
     * Replaces the settings whole; a request that names none removes them. The user pool needs threat protection on,
     * as the model gives the operation {@code UserPoolAddOnNotEnabledException}.
     */
    public RiskConfiguration set(JsonNode request) {
        CognitoRequestShapes.check("SetRiskConfiguration", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), null);
        JsonNode modeled = CognitoRequestShapes.modeled("SetRiskConfigurationRequest", request);
        UserPool pool = service.describeUserPool(poolId);
        CognitoService.requireThreatProtection(pool);
        if (clientId != null) {
            service.describeUserPoolClient(poolId, clientId);
        }
        RiskExceptions exceptions = exceptions(modeled.path("RiskExceptionConfiguration"));
        requireNotificationSender(pool,
                modeled.path("AccountTakeoverRiskConfiguration").path("NotifyConfiguration").path("SourceArn"));
        RiskConfiguration configuration = new RiskConfiguration(
                members(modeled.path("CompromisedCredentialsRiskConfiguration")),
                members(modeled.path("AccountTakeoverRiskConfiguration")), exceptions,
                clock.instant().getEpochSecond());
        boolean sets = configuration.compromisedCredentials() != null || configuration.accountTakeover() != null
                || configuration.exceptions() != null;
        put(poolId, clientId, sets ? configuration : null);
        return configuration;
    }

    /** Gives the app client or, with a null {@code clientId}, the user pool {@code configuration}, null for none. */
    public void put(String poolId, String clientId, RiskConfiguration configuration) {
        if (clientId == null) {
            service.changeUserPool(poolId, changed -> {
                changed.setRiskConfiguration(configuration);
                return changed;
            });
        } else {
            service.changeUserPoolClient(poolId, clientId, changed -> {
                changed.setRiskConfiguration(configuration);
                return changed;
            });
        }
    }

    /** The settings of the request's client or user pool itself, empty for a client that uses the user pool's. */
    Optional<RiskConfiguration> describe(JsonNode request) {
        CognitoRequestShapes.check("DescribeRiskConfiguration", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        CognitoService.requireThreatProtection(service.describeUserPool(poolId));
        return find(poolId, JsonNodes.asText(request.path("ClientId"), null));
    }

    /** What the app client itself has or, with a null {@code clientId}, the user pool. */
    public Optional<RiskConfiguration> find(String poolId, String clientId) {
        return Optional.ofNullable(clientId == null
                ? service.describeUserPool(poolId).getRiskConfiguration()
                : service.describeUserPoolClient(poolId, clientId).getRiskConfiguration());
    }

    /**
     * Whether {@code address} is always blocked in the settings that apply to {@code client}. An address that is not
     * known, or cannot be read, is blocked where the settings have a range to block: it may be in one.
     */
    static boolean blocks(UserPool pool, UserPoolClient client, String address, boolean customAuthentication) {
        RiskConfiguration configuration = client.getRiskConfiguration() != null
                ? client.getRiskConfiguration() : pool.getRiskConfiguration();
        if (configuration == null || configuration.exceptions() == null
                || configuration.exceptions().blockedIpRanges() == null
                || configuration.exceptions().blockedIpRanges().isEmpty() || !enforced(pool, customAuthentication)) {
            return false;
        }
        String plain = withoutZone(address);
        return !readable(plain) || configuration.exceptions().blockedIpRanges().stream()
                .anyMatch(range -> CidrCanonicalizer.contains(range, plain));
    }

    /**
     * Whether the threat protection of the kind of sign-in is in full-function mode. Custom authentication may have a
     * mode of its own, {@code CustomAuthMode}; without one it is taken to be enforced as the rest is.
     */
    private static boolean enforced(UserPool pool, boolean customAuthentication) {
        if (!"PLUS".equals(pool.getUserPoolTier()) || pool.getUserPoolAddOns() == null) {
            return false;
        }
        Object mode = pool.getUserPoolAddOns().get("AdvancedSecurityMode");
        if (customAuthentication
                && pool.getUserPoolAddOns().get("AdvancedSecurityAdditionalFlows") instanceof Map<?, ?> flows
                && flows.get("CustomAuthMode") != null) {
            mode = flows.get("CustomAuthMode");
        }
        return "ENFORCED".equals(mode);
    }

    private static String withoutZone(String address) {
        int zone = address == null ? -1 : address.indexOf('%');
        return zone < 0 ? address : address.substring(0, zone);
    }

    private static boolean readable(String address) {
        return address != null && CidrCanonicalizer.canonicalize(address + "/0").isPresent();
    }

    private static RiskExceptions exceptions(JsonNode requested) {
        if (!requested.isObject()) {
            return null;
        }
        return new RiskExceptions(ranges(requested, "BlockedIPRangeList"), ranges(requested, "SkippedIPRangeList"));
    }

    private static List<String> ranges(JsonNode requested, String member) {
        if (!requested.hasNonNull(member)) {
            return null;
        }
        List<String> ranges = JsonNodes.asTexts(requested.path(member));
        for (String range : ranges) {
            if (CidrCanonicalizer.canonicalize(range).isEmpty()) {
                throw new AwsException("InvalidParameterException",
                        member + " has " + range + ", which is not an IP address range in CIDR notation.", 400);
            }
        }
        return ranges;
    }

    private Map<String, Object> members(JsonNode requested) {
        return requested.isObject()
                ? mapper.convertValue(requested, new TypeReference<Map<String, Object>>() {}) : null;
    }

    /**
     * Refuses a notification sender that is not an SES identity of the user pool's account, whose Region or sending
     * authorization policy does not let Cognito send from it ({@link CognitoSesIdentityAccess#checkIdentity}), or that
     * SES has not verified.
     */
    private void requireNotificationSender(UserPool pool, JsonNode sourceArn) {
        if (!sourceArn.isString()) {
            return;
        }
        String arn = JsonNodes.asText(sourceArn);
        if (CognitoMessageDispatcher.sesIdentity(arn) == null
                || !AwsArnUtils.parse(arn).accountId().equals(AwsArnUtils.accountOrDefault(pool.getArn(), null))) {
            throw new AwsException("NotAuthorizedException", "Email arn does not belong to your account.", 400);
        }
        service.requireSesIdentity("NotifyConfiguration", arn, pool.getArn());
        if (messageDispatcher != null && !messageDispatcher.isVerifiedSender(arn, pool)) {
            throw new AwsException("CodeDeliveryFailureException", "Cognito received the following error from Amazon "
                    + "SES when attempting to send email: Email address is not verified. The following identities "
                    + "failed the check in region " + AwsArnUtils.parse(arn).region().toUpperCase(Locale.ROOT) + ": "
                    + arn, 400);
        }
    }
}
