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
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Signs users in for a rule's {@code authenticate-cognito} or {@code authenticate-oidc} action, as an Application
 * Load Balancer does, and decides whether a request may go on to the rule's own action.
 *
 * <p>A request carrying the session cookie of a live session, made for this listener, this rule and these action
 * settings, is admitted with the user's identity in {@code x-amzn-oidc-identity}, {@code x-amzn-oidc-accesstoken}
 * and {@code x-amzn-oidc-data}. Any other request is handled as {@code OnUnauthenticatedRequest} says: {@code deny}
 * answers 401, unless the cookie shows a session this rule opened, which has ended; {@code allow} lets it through with
 * no identity; and {@code authenticate} (the default, and what any other value means) redirects to the identity
 * provider's authorization endpoint with a {@code state} and a nonce cookie, as does {@code deny} for a session that
 * has ended. The provider comes back to {@code /oauth2/idpresponse}, where the {@code state} and the nonce cookie of
 * the same browser are both required before the authorization code is redeemed, with the user pool's own token and
 * user-info code for {@code authenticate-cognito} and with the provider's endpoints for {@code authenticate-oidc}.
 *
 * <p>A session lasts no longer than the user's own at the provider: once the access token has ended, the next request
 * renews it and the user's claims with the refresh token. A provider that refuses, cannot be reached or gave no
 * refresh token ends the session, and the request is handled as one without.
 *
 * <p>A sign-in that goes wrong gives no session: 401 for one that is not valid or that the user pool rejected, 500 for
 * a provider that cannot be used. An action whose settings cannot be used answers 500 to every request. A header a
 * client sends under an {@code x-amzn-oidc-} name is dropped, as the load balancer sets those itself.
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
    private static final int MAX_CODE = 4096;
    /** The longest {@code state} that still leaves the callback's request line room for the code and the rest. */
    private static final int MAX_STATE = ElbV2DataPlane.MAX_REQUEST_LINE_LENGTH - MAX_CODE - 512;
    private static final List<String> IDENTITY_HEADERS =
            List.of("x-amzn-oidc-identity", "x-amzn-oidc-accesstoken", "x-amzn-oidc-data");
    private static final Set<String> RESERVED_PARAMETERS =
            Set.of("response_type", "client_id", "redirect_uri", "scope", "state");
    private static final Pattern COOKIE_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}");
    private static final Pattern SECONDS = Pattern.compile("[1-9][0-9]{0,17}");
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

    /** What an authenticate action asks for, once checked; the settings that make two actions the same one. */
    private record Settings(boolean cognito, String binding, String clientId, String clientSecret,
                            String authorizationEndpoint, String tokenEndpoint, String userInfoEndpoint,
                            String issuer, String poolId, String poolArn, String poolAccount, String poolRegion,
                            String scope, String cookieName, long lifetimeSeconds, String onUnauthenticated,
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
    private final Map<String, CompletableFuture<ElbV2AuthSessions.Session>> renewals = new ConcurrentHashMap<>();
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

    /** The sessions, for a test that ends the access token of one. */
    ElbV2AuthSessions sessions() {
        return sessions;
    }

    void removeListeners(Predicate<String> listenerArn) {
        sessions.removeListeners(listenerArn);
    }

    /**
     * Decides a request that matched the rule {@code ruleArn}, which has the authenticate {@code action}. Runs
     * {@code next}, the rule's own action, for a request that may go on to it, and otherwise writes the answer. A
     * request of a user whose access token has ended is paused until the provider has renewed it or has not.
     */
    void admit(HttpServerRequest req, ListenerRef listener, String ruleArn, Action action, Runnable next) {
        // The load balancer sets these itself; one a client sends is never passed on.
        IDENTITY_HEADERS.forEach(req.headers()::remove);
        if (listener.plainHttp()) {
            // AWS accepts an authenticate action on an HTTPS listener alone, so there is no session to trust here.
            respond(req, 401, "Unauthorized");
            return;
        }
        Settings settings = settingsOf(listener, action);
        if (settings == null) {
            respond(req, 500, "Internal Server Error");
            return;
        }
        String key = cookie(req, settings.cookieName() + "-0");
        ElbV2AuthSessions.Session session = sessions.findSession(key);
        if (session == null || !session.listenerArn().equals(listener.arn()) || !session.ruleArn().equals(ruleArn)
                || !session.binding().equals(settings.binding())) {
            withoutSession(req, listener, ruleArn, settings,
                    sessions.opened(key, listener.arn(), ruleArn, settings.binding()), next);
            return;
        }
        if (accessLasts(session)) {
            withSession(req, listener, ruleArn, settings, session, next);
            return;
        }
        Context context = vertx.getOrCreateContext();
        req.pause();
        renew(key, settings).thenAccept(renewed -> context.runOnContext(ignored -> {
            if (req.response().ended() || req.response().closed()) {
                return;
            }
            // Resumed before the rule's action reads the request: what was held back is delivered on a later turn.
            req.resume();
            if (renewed == null) {
                withoutSession(req, listener, ruleArn, settings, true, next);
            } else {
                withSession(req, listener, ruleArn, settings, renewed, next);
            }
        }));
    }

    private void withSession(HttpServerRequest req, ListenerRef listener, String ruleArn, Settings settings,
                             ElbV2AuthSessions.Session session, Runnable next) {
        if (setIdentity(req, listener, settings, session.identity())) {
            next.run();
        } else {
            withoutSession(req, listener, ruleArn, settings, false, next);
        }
    }

    /**
     * Handles a request nobody is signed in for, {@code ended} when the client's session has. AWS says of
     * {@code deny}: "But if the user has expired authentication information, it redirects the client to the IdP
     * authorization endpoint."
     */
    private void withoutSession(HttpServerRequest req, ListenerRef listener, String ruleArn, Settings settings,
                                boolean ended, Runnable next) {
        if ("allow".equals(settings.onUnauthenticated())) {
            next.run();
        } else if ("deny".equals(settings.onUnauthenticated()) && !ended) {
            respond(req, 401, "Unauthorized");
        } else {
            redirectToProvider(req, listener, ruleArn, settings);
        }
    }

    private boolean accessLasts(ElbV2AuthSessions.Session session) {
        return clock.instant().isBefore(session.identity().accessEnds());
    }

    /**
     * The session {@code key} names, with an access token that has not ended, or null when there is none any more: the
     * provider gave no refresh token or did not take it. The requests that come in meanwhile share one renewal, as a
     * provider may take a refresh token only once.
     */
    private CompletableFuture<ElbV2AuthSessions.Session> renew(String key, Settings settings) {
        CompletableFuture<ElbV2AuthSessions.Session> started = new CompletableFuture<>();
        CompletableFuture<ElbV2AuthSessions.Session> running = renewals.putIfAbsent(key, started);
        if (running != null) {
            return running;
        }
        signInWorkers.execute(() -> {
            ElbV2AuthSessions.Session renewed = null;
            try {
                renewed = renewNow(key, settings);
            } finally {
                renewals.remove(key, started);
                started.complete(renewed);
            }
        });
        return started;
    }

    private ElbV2AuthSessions.Session renewNow(String key, Settings settings) {
        ElbV2AuthSessions.Session session = sessions.findSession(key);
        if (session == null || accessLasts(session)) {
            return session;
        }
        ElbV2AuthSessions.Identity identity = null;
        try {
            identity = refreshed(settings, session.identity());
        } catch (RuntimeException refused) {
            LOG.debugv("A session of {0} was not renewed: {1}", session.listenerArn(), refused.getMessage());
        }
        if (identity == null || !identity.subject().equals(session.identity().subject())) {
            sessions.endSession(key, session);
            return null;
        }
        return sessions.renewSession(key, session, identity);
    }

    /** What the provider now says of the user, or null without a refresh token: nothing then tells who is signed in. */
    private ElbV2AuthSessions.Identity refreshed(Settings settings, ElbV2AuthSessions.Identity held) {
        String refreshToken = held.refreshToken();
        if (refreshToken == null) {
            return null;
        }
        return settings.cognito()
                ? cognitoIdentity(settings, refreshToken, () -> oauthController.refreshForLoadBalancer(
                        settings.poolId(), settings.clientId(), refreshToken))
                : oidcIdentity(settings, refreshToken, provider -> oidcClient.refreshTokens(provider, refreshToken));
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
        ElbV2AuthSessions.Pending pending = sessions.openPending(listener.arn(), req.getParam("state"));
        Action action = pending == null ? null : authenticating.get(pending.ruleArn());
        Settings settings = action == null ? null : settingsOf(listener, action);
        String code = req.getParam("code");
        String host = hostOf(req);
        // Taken last, once the browser has shown it is the one the sign-in was started for: it is answered once.
        if (pending == null || settings == null || !pending.binding().equals(settings.binding()) || host == null
                || !pending.host().equalsIgnoreCase(host) || !sameNonce(pending.nonce(), cookie(req, NONCE_COOKIE))
                || req.getParam("error") != null || code == null || code.isBlank() || code.length() > MAX_CODE
                || !sessions.takePending(pending)) {
            LOG.debugv("Sign-in at {0} was not valid", listener.arn());
            respond(req, 401, "Unauthorized");
            return;
        }
        // A thread of its own, so that the sign-in sets up and ends its own request scope and does not
        // inherit the one of the callback request, which ends as soon as this handler returns.
        Context context = vertx.getOrCreateContext();
        CompletableFuture.supplyAsync(() -> signIn(settings, code, callbackOf(pending.host())), signInWorkers)
                .whenComplete((identity, failure) -> context.runOnContext(ignored -> {
                    if (failure == null) {
                        openSession(req, listener, pending, settings, identity);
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
        String nonce = sessions.newKey();
        String state = sessions.sealPending(listener.arn(),
                new ElbV2AuthSessions.Pending(ruleArn, settings.binding(), nonce, host, original));
        if (state.length() > MAX_STATE) {
            // AWS's answer when "The redirect URL is too long."
            respond(req, 507, "Insufficient Storage");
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
        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", settings.clientId());
        query.put("redirect_uri", callbackOf(host));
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

    /** The address the identity provider sends a user back to, who came to {@code host}. */
    private static String callbackOf(String host) {
        return "https://" + host + CALLBACK_PATH;
    }

    private String authorizationEndpoint(Settings settings) {
        String endpoint = settings.authorizationEndpoint();
        if (settings.cognito()) {
            endpoint = RequestScopes.callAs(settings.poolAccount(), settings.poolRegion(), () -> {
                // Found by its ID alone, so an ARN with another partition or Region is not the pool's.
                if (!settings.poolArn().equals(cognitoService.describeUserPool(settings.poolId()).getArn())) {
                    throw new SignInFailure(500, "The user pool has another ARN");
                }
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

    /** Puts the user's identity on the request; false, and nothing put on it, when a header cannot carry it. */
    private boolean setIdentity(HttpServerRequest req, ListenerRef listener, Settings settings,
                                ElbV2AuthSessions.Identity identity) {
        try {
            if (!(objectMapper.readTree(identity.claimsJson()) instanceof ObjectNode claims)) {
                return false;
            }
            req.headers().set("x-amzn-oidc-identity", identity.subject());
            req.headers().set("x-amzn-oidc-accesstoken", identity.accessToken());
            req.headers().set("x-amzn-oidc-data", signer.sign(listener.loadBalancerArn(), settings.clientId(),
                    identity.issuer(), claims, clock.instant()));
            return true;
        } catch (JacksonException | IllegalArgumentException unusable) {
            // Claims that are not JSON, or a subject or token that no header can carry.
            LOG.debugv("A session of {0} holds an identity that cannot be passed on", listener.arn());
            IDENTITY_HEADERS.forEach(req.headers()::remove);
            return false;
        }
    }

    private ElbV2AuthSessions.Identity signIn(Settings settings, String code, String redirectUri) {
        return settings.cognito()
                ? cognitoIdentity(settings, null, () -> oauthController.redeemForLoadBalancer(
                        settings.poolId(), settings.clientId(), code, redirectUri))
                : oidcIdentity(settings, null, provider -> oidcClient.exchangeCode(provider, code, redirectUri));
    }

    /** The user of the tokens {@code grant} gets from the user pool, who is refused once disabled. */
    private ElbV2AuthSessions.Identity cognitoIdentity(Settings settings, String heldRefreshToken,
                                                       Supplier<Response> grant) {
        return RequestScopes.callAs(settings.poolAccount(), settings.poolRegion(), () -> {
            Instant asked = clock.instant();
            Response token = grant.get();
            if (token.getStatus() != 200 || !(token.getEntity() instanceof ObjectNode tokens)) {
                throw new SignInFailure(401, "The user pool did not accept the grant");
            }
            String accessToken = text(tokens, "access_token");
            if (accessToken == null) {
                throw new SignInFailure(500, "The user pool gave no access token");
            }
            Response userInfo = userInfoController.userInfoOf("Bearer " + accessToken, settings.poolId());
            if (userInfo.getStatus() != 200 || !(userInfo.getEntity() instanceof ObjectNode claims)) {
                throw new SignInFailure(500, "The user pool gave no user information");
            }
            String username = text(claims, "username");
            if (username == null || !cognitoService.adminGetUser(settings.poolId(), username).isEnabled()) {
                // The token endpoint still answers a user who was disabled after signing in.
                throw new SignInFailure(401, "The user is disabled");
            }
            return identity(claims, tokens, accessToken, asked, heldRefreshToken,
                    cognitoService.getIssuer(settings.poolId()));
        });
    }

    /** The user of the tokens {@code grant} gets from the identity provider. */
    private ElbV2AuthSessions.Identity oidcIdentity(Settings settings, String heldRefreshToken,
                                                    Function<IdentityProvider, JsonNode> grant) {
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
        Instant asked = clock.instant();
        JsonNode tokens = grant.apply(provider);
        String accessToken = text(tokens, "access_token");
        if (accessToken == null) {
            throw new SignInFailure(500, "The identity provider gave no access token");
        }
        if (!(oidcClient.fetchClaims(provider, accessToken) instanceof ObjectNode claims)) {
            throw new SignInFailure(500, "The identity provider gave no user claims");
        }
        return identity(claims, tokens, accessToken, asked, heldRefreshToken, settings.issuer());
    }

    private ElbV2AuthSessions.Identity identity(ObjectNode claims, JsonNode tokens, String accessToken, Instant asked,
                                                String heldRefreshToken, String issuer) {
        String subject = text(claims, "sub");
        if (subject == null) {
            throw new SignInFailure(500, "The identity provider gave no subject");
        }
        String json = objectMapper.writeValueAsString(claims);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_CLAIMS_BYTES) {
            throw new SignInFailure(500, "The user claims are too large");
        }
        String lifetime = text(tokens, "expires_in");
        if (lifetime == null || !SECONDS.matcher(lifetime).matches()) {
            // Without it nothing says when to ask the provider again, so the session could outlive the user's.
            throw new SignInFailure(500, "The identity provider did not say when the access token ends");
        }
        Instant accessEnds = asked.plusSeconds(Math.min(Long.parseLong(lifetime), MAX_SESSION_SECONDS));
        String refreshToken = text(tokens, "refresh_token");
        return new ElbV2AuthSessions.Identity(subject, json, issuer, accessToken, accessEnds,
                refreshToken == null ? heldRefreshToken : refreshToken);
    }

    private void openSession(HttpServerRequest req, ListenerRef listener, ElbV2AuthSessions.Pending pending,
                             Settings settings, ElbV2AuthSessions.Identity identity) {
        if (req.response().ended() || req.response().closed()) {
            return;
        }
        String key = sessions.addSession(listener.arn(), pending.ruleArn(), pending.binding(),
                identity, Duration.ofSeconds(settings.lifetimeSeconds()));
        ElbV2TraceHeader.update(req.headers());
        req.response().setStatusCode(302)
                .putHeader("Location", "https://" + pending.host() + pending.originalUri())
                .putHeader("Cache-Control", "no-store")
                .putHeader("Content-Length", "0")
                .headers()
                // Kept past the end of a shorter session, so that the client can show that it had one.
                .add("Set-Cookie", settings.cookieName() + "-0=" + key + "; Path=/; Max-Age="
                        + MAX_SESSION_SECONDS + "; Secure; HttpOnly; SameSite=Lax")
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
                    cookieName), clientId, null, null, null, null, null, poolId, poolArn, parsed.accountId(),
                    parsed.region(), scope, cookieName, lifetime, normalized, extraParameters);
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
                null, scope, cookieName, lifetime, normalized, extraParameters);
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
