package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.cognito.model.RiskConfiguration;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The IP address a user signs in or up from: the one {@code connection} gives, or the one the application
 * {@code reported} for its user. An administrator's {@code ContextData} may report one, and {@code UserContextData}
 * where the app client has {@code EnablePropagateAdditionalUserContextData}: "If you don't include this parameter, you
 * can't send the source IP address to Amazon Cognito threat protection features."
 */
record CognitoClientAddress(Supplier<String> connection, String reported, boolean administrator) {

    /** An address no application reported. */
    static CognitoClientAddress of(Supplier<String> connection) {
        return new CognitoClientAddress(connection, null, false);
    }

    /**
     * Refuses an address on the "always block" list of the app client's risk configuration, or of the user pool's when
     * the client has none of its own ("If you specify risk configuration for a particular client, it no longer falls
     * back to the ALL configuration"), while threat protection is enforced. An address that cannot be read is refused
     * where there is such a list.
     */
    void requireNotBlocked(UserPool pool, UserPoolClient client, boolean customAuthentication) {
        RiskConfiguration risk = client.getRiskConfiguration() != null
                ? client.getRiskConfiguration() : pool.getRiskConfiguration();
        if (risk == null || !enforced(pool, customAuthentication)
                || !(risk.settings().get("RiskExceptionConfiguration") instanceof Map<?, ?> exceptions)
                || !(exceptions.get("BlockedIPRangeList") instanceof List<?> ranges) || ranges.isEmpty()) {
            return;
        }
        boolean takesReported = administrator || client.isEnablePropagateAdditionalUserContextData();
        String address = withoutZone(reported != null && takesReported ? reported : connection.get());
        if (!readable(address) || ranges.stream().anyMatch(range ->
                CidrCanonicalizer.contains(String.valueOf(range), address))) {
            throw new AwsException("NotAuthorizedException",
                    "The user pool's risk configuration blocks the IP address of this request.", 400);
        }
    }

    /**
     * Whether the threat protection of the kind of sign-in is in full-function mode. A user pool that gives custom
     * authentication no mode of its own is taken to enforce it as it enforces the rest.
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
}
