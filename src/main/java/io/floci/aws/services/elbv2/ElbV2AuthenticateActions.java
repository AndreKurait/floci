package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.model.Action;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * The settings of the two actions that sign users in, {@code authenticate-oidc} and {@code authenticate-cognito}, as
 * a request and a stack template both give them: the members each requires, and the defaults of the ones left out.
 */
public final class ElbV2AuthenticateActions {

    public static final String OIDC = "authenticate-oidc";
    public static final String COGNITO = "authenticate-cognito";

    // AuthenticateOidcActionConfig and AuthenticateCognitoActionConfig document these three
    // defaults, and AWS reports the resolved values on Describe rather than the caller's gaps.
    private static final String DEFAULT_SESSION_COOKIE = "AWSELBAuthSessionCookie";
    private static final String DEFAULT_SCOPE = "openid";
    private static final long DEFAULT_SESSION_TIMEOUT = 604800L;

    private ElbV2AuthenticateActions() {
    }

    /**
     * Gives {@code action} the settings of an {@code AuthenticateOidcConfig}.
     *
     * @param member      the value the config has for a member name, null for none
     * @param extraParams its {@code AuthenticationRequestExtraParams}
     * @param creating    true where the listener or rule is created. {@code ClientSecret} is required then, and may be
     *                    left out of a change only when {@code UseExistingClientSecret} is true
     *                    ({@link #keepExistingClientSecrets})
     */
    public static void setOidc(Action action, UnaryOperator<String> member, Map<String, String> extraParams,
                               boolean creating) {
        action.setOidcIssuer(required(member, "Issuer"));
        action.setOidcAuthorizationEndpoint(required(member, "AuthorizationEndpoint"));
        action.setOidcTokenEndpoint(required(member, "TokenEndpoint"));
        action.setOidcUserInfoEndpoint(required(member, "UserInfoEndpoint"));
        action.setOidcClientId(required(member, "ClientId"));
        String clientSecret = member.apply("ClientSecret");
        boolean useExisting = Boolean.parseBoolean(member.apply("UseExistingClientSecret"));
        if ((clientSecret == null || clientSecret.isBlank()) && (creating || !useExisting)) {
            throw new AwsException("ValidationError", creating
                    ? "ClientSecret is required."
                    : "ClientSecret is required unless UseExistingClientSecret is true.", 400);
        }
        action.setOidcClientSecret(clientSecret);
        action.setOidcUseExistingClientSecret(useExisting);
        action.setOidcSessionCookieName(orDefault(member.apply("SessionCookieName"), DEFAULT_SESSION_COOKIE));
        action.setOidcScope(orDefault(member.apply("Scope"), DEFAULT_SCOPE));
        action.setOidcSessionTimeout(sessionTimeout(member.apply("SessionTimeout")));
        action.setOidcOnUnauthenticatedRequest(member.apply("OnUnauthenticatedRequest"));
        action.setOidcAuthenticationRequestExtraParams(extraParams);
    }

    /** As {@link #setOidc}, for an {@code AuthenticateCognitoConfig}, which has no secret. */
    public static void setCognito(Action action, UnaryOperator<String> member, Map<String, String> extraParams) {
        action.setCognitoUserPoolArn(required(member, "UserPoolArn"));
        action.setCognitoUserPoolClientId(required(member, "UserPoolClientId"));
        action.setCognitoUserPoolDomain(required(member, "UserPoolDomain"));
        action.setCognitoSessionCookieName(orDefault(member.apply("SessionCookieName"), DEFAULT_SESSION_COOKIE));
        action.setCognitoScope(orDefault(member.apply("Scope"), DEFAULT_SCOPE));
        action.setCognitoSessionTimeout(sessionTimeout(member.apply("SessionTimeout")));
        action.setCognitoOnUnauthenticatedRequest(member.apply("OnUnauthenticatedRequest"));
        action.setCognitoAuthenticationRequestExtraParams(extraParams);
    }

    /**
     * Puts the stored client secret back on any authenticate-oidc action that asked to keep it.
     * Both modify operations replace the action list wholesale, so without this the documented
     * UseExistingClientSecret flow would blank the secret it was written to preserve. A rule or a
     * listener carries at most one authentication action, so the stored one is unambiguous.
     */
    public static void keepExistingClientSecrets(List<Action> parsed, List<Action> existing) {
        String stored = existing == null ? null : existing.stream()
                .filter(a -> OIDC.equals(a.getType()))
                .map(Action::getOidcClientSecret)
                .filter(Objects::nonNull)
                .findFirst().orElse(null);
        for (Action a : parsed) {
            if (OIDC.equals(a.getType()) && a.isOidcUseExistingClientSecret()
                    && (a.getOidcClientSecret() == null || a.getOidcClientSecret().isBlank())) {
                if (stored == null) {
                    throw new AwsException("ValidationError",
                            "UseExistingClientSecret is true but no client secret is stored.", 400);
                }
                a.setOidcClientSecret(stored);
            }
        }
    }

    private static String required(UnaryOperator<String> member, String name) {
        String value = member.apply(name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", name + " is required.", 400);
        }
        return value;
    }

    private static String orDefault(String value, String fallback) {
        return value != null && !value.isBlank() ? value : fallback;
    }

    private static Long sessionTimeout(String raw) {
        return raw == null || raw.isBlank() ? DEFAULT_SESSION_TIMEOUT : Long.parseLong(raw);
    }
}
