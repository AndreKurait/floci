package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cognito.CognitoOAuthController;
import io.floci.aws.services.cognito.CognitoOidcClient;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.CognitoUserInfoController;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.elbv2.model.Action;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Signs users in for a rule's {@code authenticate-cognito} or {@code authenticate-oidc} action, as an Application
 * Load Balancer does, and decides whether a request may go on to the rule's own action.
 *
 * <p>A request carrying the session cookie of a live session, made for this listener, this rule and these action
 * settings, is admitted with the user's identity in {@code x-amzn-oidc-identity}, {@code x-amzn-oidc-accesstoken}
 * and {@code x-amzn-oidc-data}. Any other request is handled as {@code OnUnauthenticatedRequest} says: {@code deny}
 * answers 401, {@code allow} lets it through with no identity, and {@code authenticate} (the default, and what any
 * other value means) redirects to the identity provider's authorization endpoint with a {@code state} and a nonce
 * cookie. The provider comes back to {@code /oauth2/idpresponse}, where the {@code state} and the nonce cookie of
 * the same browser are both required before the authorization code is redeemed, with the user pool's own token and
 * user-info code for {@code authenticate-cognito} and with the provider's endpoints for {@code authenticate-oidc}.
 * Whatever goes wrong, the request is refused and never reaches the rule's action, with a session or without one:
 * 401 for a sign-in that is not valid or that the provider rejected, 500 for a provider or settings that cannot
 * be used. A header a client sends under an {@code x-amzn-oidc-} name is dropped, as the load balancer sets those itself.
 */
@ApplicationScoped
public class ElbV2Authentication {

    private static final Logger LOG = Logger.getLogger(ElbV2Authentication.class);

    static final String CALLBACK_PATH = "/oauth2/idpresponse";
    static final String NONCE_COOKIE = "AWSALBAuthNonce";

    private static final String DEFAULT_SESSION_COOKIE = "AWSELBAuthSessionCookie";
    private static final String DEFAULT_SCOPE = "openid";
    private static final long MAX_SESSION_SECONDS = 604800;
    private static final int MAX_CLAIMS_BYTES = 11 * 1024;
    private static final int MAX_ORIGINAL_URI = 8192;
    private static final int MAX_CODE = 4096;
    private static final List<String> IDENTITY_HEADERS =
            List.of("x-amzn-oidc-identity", "x-amzn-oidc-accesstoken", "x-amzn-oidc-data");
    private static final Set<String> RESERVED_PARAMETERS =
            Set.of("response_type", "client_id", "redirect_uri", "scope", "state");
    private static final Pattern COOKIE_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}");
    private static final Pattern HOST =
            Pattern.compile("[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?|\\[[0-9A-Fa-f:.]{2,45}](:[0-9]{1,5})?");

    /** The listener a request came to: its ARN, its load balancer's, and whether it serves plain HTTP. */
    record ListenerRef(String arn, String loadBalancerArn, boolean plainHttp) {}

    /** Why a sign-in is refused: the status the load balancer answers with. */
    private static final class SignInFailure extends RuntimeException {
        private final int status;

        SignInFailure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private record SignedIn(String claimsJson, String accessToken, String issuer) {}

    /** What an authenticate action asks for, once checked; the settings that make two actions the same one. */
    private record Settings(boolean cognito, String binding, String clientId, String clientSecret,
                            String authorizationEndpoint, String tokenEndpoint, String userInfoEndpoint,
                            String issuer, String poolId, String poolAccount, String poolRegion, String scope,
                            String cookieName, long lifetimeSeconds, String onUnauthenticated,
                            Map<String, String> extraParameters) {}

    private final Vertx vertx;
    private final CognitoService cognitoService;
    private final CognitoOAuthController oauthController;
    private final CognitoUserInfoController userInfoController;
    private final CognitoOidcClient oidcClient;
    private final ObjectMapper objectMapper;
    private final ExecutorService signInWorkers = Executors.newVirtualThreadPerTaskExecutor();
    private final Clock clock = Clock.systemUTC();
    private final ElbV2AuthSessions sessions = new ElbV2AuthSessions(clock);
    private final ElbV2OidcDataSigner signer;

    @Inject
    public ElbV2Authentication(Vertx vertx, CognitoService cognitoService, CognitoOAuthController oauthController,
                               CognitoUserInfoController userInfoController, CognitoOidcClient oidcClient,
                               ObjectMapper objectMapper) {
        this.vertx = vertx;
        this.cognitoService = cognitoService;
        this.oauthController = oauthController;
        this.userInfoController = userInfoController;
        this.oidcClient = oidcClient;
        this.objectMapper = objectMapper;
        this.signer = new ElbV2OidcDataSigner(objectMapper);
    }

    /** Whether {@code req} is an identity provider's answer to a sign-in. */
    static boolean isCallback(HttpServerRequest req) {
        return req.method() == HttpMethod.GET && CALLBACK_PATH.equals(req.path());
    }

    void clear() {
        sessions.clear();
    }

    void removeListeners(Predicate<String> listenerArn) {
        sessions.removeListeners(listenerArn);
    }

    /**
     * Decides a request that matched the rule {@code ruleArn}, which has the authenticate {@code action}. True lets
     * it go on to the rule's own action; false means the answer has been written and nothing goes on.
     */
    boolean admit(HttpServerRequest req, ListenerRef listener, String ruleArn, Action action) {
        // The load balancer sets these itself; one a client sends is never passed on.
        IDENTITY_HEADERS.forEach(req.headers()::remove);
        if (listener.plainHttp()) {
            // AWS accepts an authenticate action on an HTTPS listener alone, so there is no session to trust here.
            respond(req, 401, "Unauthorized");
            return false;
        }
        Settings settings = settingsOf(listener, action);
        if (settings == null) {
            respond(req, 500, "Internal Server Error");
            return false;
        }
        ElbV2AuthSessions.Session session = sessions.findSession(cookie(req, settings.cookieName() + "-0"));
        if (session != null && session.listenerArn().equals(listener.arn()) && session.ruleArn().equals(ruleArn)
                && session.binding().equals(settings.binding()) && setIdentity(req, listener, settings, session)) {
            return true;
        }
        return switch (settings.onUnauthenticated()) {
            case "allow" -> true;
            case "deny" -> {
                respond(req, 401, "Unauthorized");
                yield false;
            }
            default -> {
                redirectToProvider(req, listener, ruleArn, settings);
                yield false;
            }
        };
    }

    /**
     * Completes the sign-in an identity provider answers to at {@code /oauth2/idpresponse}. {@code authenticating}
     * holds the authenticate action of each rule of the listener that signs users in, by rule ARN.
     */
    void completeSignIn(HttpServerRequest req, ListenerRef listener, Map<String, Action> authenticating) {
        IDENTITY_HEADERS.forEach(req.headers()::remove);
        if (listener.plainHttp()) {
            respond(req, 401, "Unauthorized");
            return;
        }
        // Taken whatever comes next: a sign-in is answered once.
        ElbV2AuthSessions.Pending pending = sessions.takePending(req.getParam("state"));
        Action action = pending == null ? null : authenticating.get(pending.ruleArn());
        Settings settings = action == null ? null : settingsOf(listener, action);
        String code = req.getParam("code");
        String host = hostOf(req);
        if (pending == null || settings == null || !pending.listenerArn().equals(listener.arn())
                || !pending.binding().equals(settings.binding()) || host == null
                || !pending.host().equalsIgnoreCase(host) || !sameNonce(pending.nonce(), cookie(req, NONCE_COOKIE))
                || req.getParam("error") != null || code == null || code.isBlank() || code.length() > MAX_CODE) {
            LOG.debugv("Sign-in at {0} was not valid", listener.arn());
            respond(req, 401, "Unauthorized");
            return;
        }
        // A thread of its own, so that the sign-in sets up and ends its own request scope and does not
        // inherit the one of the callback request, which ends as soon as this handler returns.
        Context context = vertx.getOrCreateContext();
        CompletableFuture.supplyAsync(() -> signIn(settings, code, pending.redirectUri()), signInWorkers)
                .whenComplete((signedIn, failure) -> context.runOnContext(ignored -> {
                    if (failure == null) {
                        openSession(req, listener, pending, settings, signedIn);
                    } else {
                        refuse(req, listener, failure instanceof CompletionException && failure.getCause() != null
                                ? failure.getCause() : failure);
                    }
                }));
    }

    private void redirectToProvider(HttpServerRequest req, ListenerRef listener, String ruleArn, Settings settings) {
        String host = hostOf(req);
        String original = req.uri();
        if (host == null || !original.startsWith("/")) {
            respond(req, 400, "Bad Request");
            return;
        }
        if (original.length() > MAX_ORIGINAL_URI) {
            respond(req, 414, "URI Too Long");
            return;
        }
        String endpoint;
        try {
            endpoint = authorizationEndpoint(settings);
        } catch (RuntimeException unusable) {
            // A pool, a client or an endpoint that cannot be used is the load balancer's failure, never the user's.
            LOG.debugv("The authenticate action at {0} cannot send a user to sign in", listener.arn());
            respond(req, 500, "Internal Server Error");
            return;
        }
        String redirectUri = "https://" + host + CALLBACK_PATH;
        String nonce = sessions.newKey();
        String state = sessions.addPending(listener.arn(), ruleArn, settings.binding(), nonce, redirectUri, original,
                host);
        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", settings.clientId());
        query.put("redirect_uri", redirectUri);
        query.put("scope", settings.scope());
        query.put("state", state);
        settings.extraParameters().forEach((name, value) -> {
            if (!RESERVED_PARAMETERS.contains(name.toLowerCase(Locale.ROOT))) {
                query.put(name, value);
            }
        });
        ElbV2TraceHeader.update(req.headers());
        req.response().setStatusCode(302)
                .putHeader("Location", endpoint + (endpoint.contains("?") ? "&" : "?") + formEncode(query))
                .putHeader("Cache-Control", "no-store")
                .putHeader("Content-Length", "0")
                .headers().add("Set-Cookie", NONCE_COOKIE + "=" + nonce + "; Path=/; Max-Age="
                        + ElbV2AuthSessions.PENDING_LIFETIME.toSeconds() + "; Secure; HttpOnly; SameSite=Lax");
        req.response().end();
    }

    private String authorizationEndpoint(Settings settings) {
        String endpoint = settings.authorizationEndpoint();
        if (settings.cognito()) {
            endpoint = RequestScopes.callAs(settings.poolAccount(), settings.poolRegion(), () -> {
                // Throws when the pool or its client is gone.
                cognitoService.describeUserPoolClient(settings.poolId(), settings.clientId());
                return cognitoService.getAuthorizeEndpoint(settings.poolId());
            });
        }
        URI uri = URI.create(endpoint);
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null) {
            throw new IllegalArgumentException("The authorization endpoint is not an HTTP address");
        }
        return endpoint;
    }

    /** Puts the user's identity on the request; false when the session's claims cannot be read. */
    private boolean setIdentity(HttpServerRequest req, ListenerRef listener, Settings settings,
                                ElbV2AuthSessions.Session session) {
        try {
            JsonNode claims = objectMapper.readTree(session.claimsJson());
            String subject = text(claims, "sub");
            if (!(claims instanceof ObjectNode node) || subject == null) {
                return false;
            }
            String issuer = settings.cognito() ? cognitoService.getIssuer(settings.poolId()) : settings.issuer();
            req.headers().set("x-amzn-oidc-identity", subject);
            req.headers().set("x-amzn-oidc-accesstoken", session.accessToken());
            req.headers().set("x-amzn-oidc-data",
                    signer.sign(listener.loadBalancerArn(), settings.clientId(), issuer, node, clock.instant()));
            return true;
        } catch (JacksonException unreadable) {
            LOG.debugv("A session of {0} holds claims that cannot be read", listener.arn());
            return false;
        }
    }

    private SignedIn signIn(Settings settings, String code, String redirectUri) {
        return settings.cognito() ? signInWithCognito(settings, code, redirectUri)
                : signInWithOidc(settings, code, redirectUri);
    }

    private SignedIn signInWithCognito(Settings settings, String code, String redirectUri) {
        return RequestScopes.callAs(settings.poolAccount(), settings.poolRegion(), () -> {
            Response token = oauthController.redeemForLoadBalancer(settings.poolId(), settings.clientId(), code,
                    redirectUri);
            if (token.getStatus() != 200 || !(token.getEntity() instanceof ObjectNode tokens)) {
                throw new SignInFailure(401, "The user pool did not accept the authorization code");
            }
            String accessToken = text(tokens, "access_token");
            if (accessToken == null) {
                throw new SignInFailure(500, "The user pool gave no access token");
            }
            Response userInfo = userInfoController.userInfoOf("Bearer " + accessToken, settings.poolId());
            if (userInfo.getStatus() != 200 || !(userInfo.getEntity() instanceof ObjectNode claims)) {
                throw new SignInFailure(500, "The user pool gave no user information");
            }
            return signedIn(claims, accessToken, cognitoService.getIssuer(settings.poolId()));
        });
    }

    private SignedIn signInWithOidc(Settings settings, String code, String redirectUri) {
        Map<String, String> details = new HashMap<>();
        details.put("client_id", settings.clientId());
        if (settings.clientSecret() != null) {
            details.put("client_secret", settings.clientSecret());
        }
        details.put("token_url", settings.tokenEndpoint());
        details.put("attributes_url", settings.userInfoEndpoint());
        IdentityProvider provider = new IdentityProvider();
        provider.setProviderName("authenticate-oidc");
        provider.setProviderDetails(details);
        JsonNode tokens = oidcClient.exchangeCode(provider, code, redirectUri);
        String accessToken = text(tokens, "access_token");
        if (accessToken == null) {
            throw new SignInFailure(500, "The identity provider gave no access token");
        }
        if (!(oidcClient.fetchClaims(provider, accessToken) instanceof ObjectNode claims)) {
            throw new SignInFailure(500, "The identity provider gave no user claims");
        }
        return signedIn(claims, accessToken, settings.issuer());
    }

    private SignedIn signedIn(ObjectNode claims, String accessToken, String issuer) {
        if (text(claims, "sub") == null) {
            throw new SignInFailure(500, "The identity provider gave no subject");
        }
        String json = objectMapper.writeValueAsString(claims);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_CLAIMS_BYTES) {
            throw new SignInFailure(500, "The user claims are too large");
        }
        return new SignedIn(json, accessToken, issuer);
    }

    private void openSession(HttpServerRequest req, ListenerRef listener, ElbV2AuthSessions.Pending pending,
                             Settings settings, SignedIn signedIn) {
        if (req.response().ended() || req.response().closed()) {
            return;
        }
        String key = sessions.addSession(pending.listenerArn(), pending.ruleArn(), pending.binding(),
                signedIn.claimsJson(), signedIn.accessToken(), Duration.ofSeconds(settings.lifetimeSeconds()));
        ElbV2TraceHeader.update(req.headers());
        req.response().setStatusCode(302)
                .putHeader("Location", "https://" + pending.host() + pending.originalUri())
                .putHeader("Cache-Control", "no-store")
                .putHeader("Content-Length", "0")
                .headers()
                .add("Set-Cookie", settings.cookieName() + "-0=" + key + "; Path=/; Max-Age="
                        + settings.lifetimeSeconds() + "; Secure; HttpOnly; SameSite=Lax")
                .add("Set-Cookie", NONCE_COOKIE + "=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Lax");
        req.response().end();
    }

    private void refuse(HttpServerRequest req, ListenerRef listener, Throwable failure) {
        if (req.response().ended() || req.response().closed()) {
            return;
        }
        // The provider's own words stay out of the answer, which says no more than a status.
        int status = failure instanceof SignInFailure refused ? refused.status : 500;
        if (!(failure instanceof SignInFailure)) {
            LOG.warnv(failure, "Sign-in at {0} failed unexpectedly", listener.arn());
        }
        LOG.debugv("Sign-in at {0} failed with {1}", listener.arn(), status);
        respond(req, status, status == 401 ? "Unauthorized" : "Internal Server Error");
    }

    private static void respond(HttpServerRequest req, int status, String body) {
        ElbV2TraceHeader.update(req.headers());
        req.response().setStatusCode(status).putHeader("Content-Type", "text/plain")
                .putHeader("Cache-Control", "no-store").end(body);
    }

    /**
     * The checked settings of an authenticate action, or null for one that cannot be served: no client, a user pool
     * that is not a user pool's ARN or not one of the load balancer's account, a cookie name that is not a cookie
     * name, a listener whose load balancer is not known.
     */
    private static Settings settingsOf(ListenerRef listener, Action action) {
        boolean cognito = "authenticate-cognito".equals(action.getType());
        if (!cognito && !"authenticate-oidc".equals(action.getType()) || listener.loadBalancerArn() == null) {
            return null;
        }
        String clientId = cognito ? action.getCognitoUserPoolClientId() : action.getOidcClientId();
        String cookieName = orDefault(cognito ? action.getCognitoSessionCookieName() : action.getOidcSessionCookieName(),
                DEFAULT_SESSION_COOKIE);
        String scope = orDefault(cognito ? action.getCognitoScope() : action.getOidcScope(), DEFAULT_SCOPE);
        Long timeout = cognito ? action.getCognitoSessionTimeout() : action.getOidcSessionTimeout();
        String onUnauthenticated = cognito ? action.getCognitoOnUnauthenticatedRequest()
                : action.getOidcOnUnauthenticatedRequest();
        Map<String, String> extra = cognito ? action.getCognitoAuthenticationRequestExtraParams()
                : action.getOidcAuthenticationRequestExtraParams();
        if (clientId == null || clientId.isBlank() || !COOKIE_NAME.matcher(cookieName).matches()) {
            return null;
        }
        long lifetime = timeout == null ? MAX_SESSION_SECONDS : Math.min(Math.max(timeout, 1), MAX_SESSION_SECONDS);
        Map<String, String> extraParameters = extra == null ? Map.of() : extra;
        String normalized = "allow".equals(onUnauthenticated) || "deny".equals(onUnauthenticated)
                ? onUnauthenticated : "authenticate";
        if (cognito) {
            String poolArn = action.getCognitoUserPoolArn();
            String poolId = AwsArnUtils.resourceIfArnFor(poolArn, "cognito-idp", "userpool").orElse(null);
            if (poolId == null) {
                return null;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(poolArn);
            if (!parsed.accountId().equals(AwsArnUtils.parse(listener.loadBalancerArn()).accountId())) {
                // The pool and its client's secret are read as the pool's account, which the load balancer may only
                // do in its own.
                return null;
            }
            return new Settings(true, binding("cognito", poolArn, clientId, action.getCognitoUserPoolDomain(), scope,
                    cookieName), clientId, null, null, null, null, null, poolId, parsed.accountId(), parsed.region(),
                    scope, cookieName, lifetime, normalized, extraParameters);
        }
        String authorizationEndpoint = action.getOidcAuthorizationEndpoint();
        String tokenEndpoint = action.getOidcTokenEndpoint();
        String userInfoEndpoint = action.getOidcUserInfoEndpoint();
        if (authorizationEndpoint == null || tokenEndpoint == null || userInfoEndpoint == null) {
            return null;
        }
        String secret = action.getOidcClientSecret();
        return new Settings(false, binding("oidc", action.getOidcIssuer(), clientId, authorizationEndpoint,
                tokenEndpoint, userInfoEndpoint, secret == null ? "" : secret, scope, cookieName), clientId, secret,
                authorizationEndpoint, tokenEndpoint, userInfoEndpoint, action.getOidcIssuer(), null, null, null,
                scope, cookieName, lifetime, normalized, extraParameters);
    }

    /** A fingerprint of the settings a session is only good for; it holds no secret, only a hash of them. */
    private static String binding(String... parts) {
        StringBuilder joined = new StringBuilder();
        for (String part : parts) {
            joined.append(part == null ? "" : part).append('\0');
        }
        return Digests.sha256Hex(joined.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isValueNode() || value.isNull()) {
            return null;
        }
        String text = JsonNodes.asText(value);
        return text == null || text.isBlank() ? null : text;
    }

    /** The request's Host, when it is a host name or address with a port and nothing else a redirect could carry. */
    private static String hostOf(HttpServerRequest req) {
        String host = RequestHost.of(req);
        return host != null && HOST.matcher(host).matches() ? host : null;
    }

    private static boolean sameNonce(String expected, String presented) {
        return presented != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    private static String cookie(HttpServerRequest req, String name) {
        for (String header : req.headers().getAll("Cookie")) {
            for (String pair : header.split(";")) {
                int equals = pair.indexOf('=');
                if (equals > 0 && pair.substring(0, equals).trim().equals(name)) {
                    return pair.substring(equals + 1).trim();
                }
            }
        }
        return null;
    }

    private static String formEncode(Map<String, String> parameters) {
        StringBuilder query = new StringBuilder();
        parameters.forEach((name, value) -> {
            if (!query.isEmpty()) {
                query.append('&');
            }
            query.append(URLEncoder.encode(name, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8));
        });
        return query.toString();
    }
}
