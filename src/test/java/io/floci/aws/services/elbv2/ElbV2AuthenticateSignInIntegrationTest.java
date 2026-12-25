package io.floci.aws.services.elbv2;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.Gateway;
import io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.Reply;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AuthenticateOidcActionConfig;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.encode;
import static io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.query;
import static io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.writeResponse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A rule with an authenticate-oidc action, behind an HTTPS listener, signs a caller in at the
 * identity provider before it forwards: a redirect to the authorization endpoint, the callback
 * with the one-time state and the nonce cookie, a session cookie bound to the rule, and the
 * x-amzn-oidc-* headers on the forwarded request. The identity provider here is a local server, and
 * the test plays the browser by following the redirects itself.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
@ResourceLock(ParallelLocks.PORTS)
class ElbV2AuthenticateSignInIntegrationTest {
    private static final String CODE = "good-code";
    private static final String ACCESS_TOKEN = "access-token-1";
    private static final String RENEWED_TOKEN = "access-token-2";
    private static final AtomicInteger REFRESHES = new AtomicInteger();
    private static final CountDownLatch SLOW_REFRESHES = new CountDownLatch(2);
    private static final Set<String> USED_REFRESH_TOKENS = ConcurrentHashMap.newKeySet();
    private static final String CALLBACK = "/oauth2/idpresponse";
    private static final String SESSION_COOKIE = "AWSELBAuthSessionCookie-0";
    private static final AtomicInteger SERIAL = new AtomicInteger();
    private static final AtomicInteger TARGET_HITS = new AtomicInteger();
    private static final List<Gateway> CREATED = new CopyOnWriteArrayList<>();
    private static HttpServer target;
    private static HttpServer provider;

    @Inject
    AcmService acmService;

    @Inject
    ElbV2Authentication authentication;

    @ConfigProperty(name = "floci.tls.https-port")
    int port;

    @BeforeAll
    static void startTargetAndProvider() throws IOException {
        RestAssuredJsonUtils.configureAwsContentTypes();
        target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/", exchange -> {
            TARGET_HITS.incrementAndGet();
            ElbV2AuthenticateTestSupport.echoHeaders(exchange);
        });
        target.createContext("/hash", exchange -> {
            byte[] received = exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("X-Received-Length", String.valueOf(received.length));
            exchange.getResponseHeaders().set("X-Received-Sha256", sha256(received));
            ElbV2AuthenticateTestSupport.writeResponse(exchange, 200, "");
        });
        target.start();
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/token", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String tokens = tokens(query("http://form/?" + form));
            writeResponse(exchange, tokens == null ? 400 : 200,
                    tokens == null ? "{\"error\":\"invalid_grant\"}" : tokens);
        });
        provider.createContext("/userinfo", exchange -> {
            String subject = switch (exchange.getRequestHeaders().getFirst("Authorization")) {
                case "Bearer " + ACCESS_TOKEN, "Bearer " + RENEWED_TOKEN -> "user-1";
                case "Bearer other-users-token" -> "user-2";
                default -> null;
            };
            writeResponse(exchange, subject == null ? 401 : 200, subject == null ? "{}"
                    : "{\"sub\":\"" + subject + "\",\"email\":\"user@example.test\"}");
        });
        provider.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        provider.start();
    }

    /**
     * The token endpoint's answer, or null for a grant it refuses. A code names what its refresh token is good for;
     * a refresh token is taken once, as a provider that rotates them does.
     */
    private static String tokens(Map<String, String> form) {
        if ("refresh_token".equals(form.get("grant_type"))) {
            REFRESHES.incrementAndGet();
            String refreshToken = form.get("refresh_token");
            if (refreshToken.startsWith("refresh-slow")) {
                SLOW_REFRESHES.countDown();
            }
            if (!USED_REFRESH_TOKENS.add(refreshToken)) {
                return null;
            }
            return switch (refreshToken.replaceAll("-[0-9]+$", "")) {
                case "refresh" -> tokens(RENEWED_TOKEN, "3600", null);
                case "refresh-slow" -> {
                    awaitAnotherRefresh();
                    yield tokens(RENEWED_TOKEN, "3600", null);
                }
                case "refresh-other-user" -> tokens("other-users-token", "3600", null);
                default -> null;
            };
        }
        String serial = "-" + SERIAL.incrementAndGet();
        return switch (form.getOrDefault("code", "")) {
            case CODE -> tokens(ACCESS_TOKEN, "3600", "refresh" + serial);
            case "slow-later" -> tokens(ACCESS_TOKEN, "3600", "refresh-slow" + serial);
            case "refused-later" -> tokens(ACCESS_TOKEN, "3600", "refresh-refused" + serial);
            case "other-user-later" -> tokens(ACCESS_TOKEN, "3600", "refresh-other-user" + serial);
            case "no-refresh" -> tokens(ACCESS_TOKEN, "3600", null);
            case "no-lifetime" -> tokens(ACCESS_TOKEN, null, "refresh" + serial);
            default -> null;
        };
    }

    /** Holds an answer back long enough for the other waiting requests to ask as well, if they do. */
    private static void awaitAnotherRefresh() {
        try {
            SLOW_REFRESHES.await(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String tokens(String accessToken, String lifetime, String refreshToken) {
        return "{\"access_token\":\"" + accessToken + "\",\"token_type\":\"Bearer\""
                + (lifetime == null ? "" : ",\"expires_in\":" + lifetime)
                + (refreshToken == null ? "" : ",\"refresh_token\":\"" + refreshToken + "\"") + "}";
    }

    @AfterAll
    static void stopTargetAndProvider() {
        target.stop(0);
        provider.stop(0);
    }

    @AfterEach
    void deleteGateways() {
        ElbV2AuthenticateTestSupport.delete(CREATED);
        CREATED.clear();
    }

    @Test
    void anUnauthenticatedRequestIsRedirectedToTheAuthorizationEndpointWithStateAndANonceCookie() throws Exception {
        Gateway gateway = gateway("signin-redirect");
        addRule(gateway, 10, "/app*", oidc("client-a", "authenticate", providerUrl("/token")));
        int hits = TARGET_HITS.get();

        Reply reply = send(gateway.dns(), "/app/page?x=1");

        assertEquals(302, reply.status());
        Map<String, String> query = query(reply.header("location"));
        assertTrue(reply.header("location").startsWith(providerUrl("/authorize") + "?"), reply.header("location"));
        assertEquals("code", query.get("response_type"));
        assertEquals("client-a", query.get("client_id"));
        assertEquals("https://" + gateway.dns() + CALLBACK, query.get("redirect_uri"));
        assertEquals("openid", query.get("scope"));
        assertFalse(query.get("state").isBlank());
        assertNotNull(reply.cookie("AWSALBAuthNonce"));
        assertEquals(hits, TARGET_HITS.get(), "an unauthenticated request must not reach the target");
    }

    @Test
    void denyAnswers401AndAllowForwardsAnonymouslyWithoutAnIdentity() throws Exception {
        Gateway gateway = gateway("signin-behaviors");
        addRule(gateway, 10, "/deny*", oidc("client-a", "deny", providerUrl("/token")));
        addRule(gateway, 20, "/allow*", oidc("client-a", "allow", providerUrl("/token")));

        Reply denied = send(gateway.dns(), "/deny");
        Reply allowed = send(gateway.dns(), "/allow", "x-amzn-oidc-identity: admin");

        assertEquals(401, denied.status());
        assertNull(denied.cookie("AWSALBAuthNonce"));
        assertEquals(200, allowed.status());
        assertFalse(allowed.body().contains("x-amzn-oidc-"), allowed.body());
    }

    @Test
    void aSessionFromTheCallbackReachesTheTargetWithTheIdentityHeadersAndAClientsOwnAreDropped() throws Exception {
        Gateway gateway = gateway("signin-session");
        addRule(gateway, 10, "/app*", oidc("client-a", "authenticate", providerUrl("/token")));

        Reply back = signIn(gateway, "/app/page?x=1");

        assertEquals(302, back.status());
        assertEquals("https://" + gateway.dns() + "/app/page?x=1", back.header("location"));
        String session = back.cookie(SESSION_COOKIE);
        assertNotNull(session);
        assertTrue(back.setCookie(SESSION_COOKIE).contains("Secure"), back.setCookie(SESSION_COOKIE));
        assertTrue(back.setCookie(SESSION_COOKIE).contains("HttpOnly"), back.setCookie(SESSION_COOKIE));

        Reply replay = send(gateway.dns(), "/app/page?x=1", "Cookie: " + SESSION_COOKIE + "=" + session,
                "x-amzn-oidc-identity: admin");

        assertEquals(200, replay.status());
        assertTrue(replay.body().contains("x-amzn-oidc-identity: user-1\n"), replay.body());
        assertTrue(replay.body().contains("x-amzn-oidc-accesstoken: " + ACCESS_TOKEN + "\n"), replay.body());
        assertFalse(replay.body().contains("admin"), replay.body());
        String[] jwt = replay.body().lines().filter(line -> line.startsWith("x-amzn-oidc-data: "))
                .findFirst().orElseThrow().substring("x-amzn-oidc-data: ".length()).split("\\.");
        assertEquals(3, jwt.length);
        String header = decode(jwt[0]);
        assertTrue(header.contains("\"alg\":\"ES256\""), header);
        assertTrue(header.contains("\"signer\":\"" + gateway.loadBalancerArn() + "\""), header);
        assertTrue(header.contains("\"client\":\"client-a\""), header);
        String claims = decode(jwt[1]);
        assertTrue(claims.contains("\"sub\":\"user-1\"") && claims.contains("\"email\":\"user@example.test\""), claims);
    }

    @Test
    void aForgedSessionCookieAndACookieFromAnotherRuleAreRedirectedInsteadOfForwarded() throws Exception {
        Gateway gateway = gateway("signin-binding");
        addRule(gateway, 10, "/one*", oidc("client-a", "authenticate", providerUrl("/token")));
        addRule(gateway, 20, "/two*", oidc("client-b", "authenticate", providerUrl("/token")));
        String session = signIn(gateway, "/one").cookie(SESSION_COOKIE);
        int hits = TARGET_HITS.get();

        Reply forged = send(gateway.dns(), "/one", "Cookie: " + SESSION_COOKIE + "=" + "forged-" + session);
        Reply otherRule = send(gateway.dns(), "/two", "Cookie: " + SESSION_COOKIE + "=" + session);
        Reply sameRule = send(gateway.dns(), "/one", "Cookie: " + SESSION_COOKIE + "=" + session);

        assertEquals(302, forged.status());
        assertEquals(302, otherRule.status());
        assertEquals(200, sameRule.status());
        assertEquals(hits + 1, TARGET_HITS.get(), "only the request of the rule that made the session may forward");
    }

    @Test
    void aCallbackWithoutTheMatchingStateNonceOrCodeIsRefusedAndMakesNoSession() throws Exception {
        Gateway gateway = gateway("signin-callback");
        addRule(gateway, 10, "/app*", oidc("client-a", "authenticate", providerUrl("/token")));
        Reply redirect = send(gateway.dns(), "/app");
        String state = query(redirect.header("location")).get("state");
        String nonce = redirect.cookie("AWSALBAuthNonce");

        Reply unknownState = send(gateway.dns(), CALLBACK + "?code=" + CODE + "&state=forged",
                "Cookie: AWSALBAuthNonce=" + nonce);
        Reply noNonce = send(gateway.dns(), CALLBACK + "?code=" + CODE + "&state=" + encode(state));
        Reply wrongNonce = send(gateway.dns(), CALLBACK + "?code=" + CODE + "&state=" + encode(state),
                "Cookie: AWSALBAuthNonce=forged");
        Reply forgedCode = send(gateway.dns(), CALLBACK + "?code=forged&state=" + encode(state),
                "Cookie: AWSALBAuthNonce=" + nonce);

        for (Reply refused : List.of(unknownState, noNonce, wrongNonce, forgedCode)) {
            assertTrue(refused.status() >= 400, "status " + refused.status());
            assertNull(refused.cookie(SESSION_COOKIE));
        }
        Reply used = send(gateway.dns(), CALLBACK + "?code=" + CODE + "&state=" + encode(state),
                "Cookie: AWSALBAuthNonce=" + nonce);
        Reply again = send(gateway.dns(), CALLBACK + "?code=" + CODE + "&state=" + encode(state),
                "Cookie: AWSALBAuthNonce=" + nonce);

        assertTrue(used.status() >= 400 || used.cookie(SESSION_COOKIE) != null);
        assertEquals(401, again.status(), "a state is good for one callback only");
        assertNull(again.cookie(SESSION_COOKIE));
    }

    @Test
    void aLongAddressSurvivesTheSignInAndOneTooLongForTheCallbackIsRefused() throws Exception {
        Gateway gateway = gateway("signin-long");
        addRule(gateway, 10, "/app*", oidc("client-a", "authenticate", providerUrl("/token")));
        String address = "/app?x=" + "a".repeat(8000);

        Reply back = signIn(gateway, address);
        Reply tooLong = send(gateway.dns(), "/app?x=" + "a".repeat(12000));

        assertEquals("https://" + gateway.dns() + address, back.header("location"));
        assertEquals(507, tooLong.status());
        assertNull(tooLong.header("location"));
        assertNull(tooLong.cookie("AWSALBAuthNonce"));
    }

    @Test
    void aProviderThatCannotBeReachedAtTheCallbackRefusesAndForwardsNothing() throws Exception {
        Gateway gateway = gateway("signin-unreachable");
        int closed;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        addRule(gateway, 10, "/app*", oidc("client-a", "authenticate", "http://127.0.0.1:" + closed + "/token"));
        int hits = TARGET_HITS.get();

        Reply back = signIn(gateway, "/app");
        Reply replay = send(gateway.dns(), "/app", "Cookie: " + SESSION_COOKIE + "=anything");

        assertEquals(500, back.status());
        assertNull(back.cookie(SESSION_COOKIE));
        assertEquals(302, replay.status());
        assertEquals(hits, TARGET_HITS.get());
    }

    @Test
    void anEndedAccessTokenIsRenewedOnceAndTheWaitingRequestsGoOnWithTheirBodies() throws Exception {
        Gateway gateway = gateway("signin-renew");
        addRule(gateway, 10, "/app*", oidc("client-a", "authenticate", providerUrl("/token")));
        String session = signIn(gateway, "/app", "slow-later").cookie(SESSION_COOKIE);
        ElbV2AuthenticateTestSupport.endAccessToken(authentication, session);
        int refreshes = REFRESHES.get();

        List<Future<Reply>> waiting = new ArrayList<>();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 4; i++) {
                String body = "body-of-" + i;
                waiting.add(callers.submit(() -> ElbV2AuthenticateTestSupport.post(port, gateway.dns(), "/app", body,
                        "Cookie: " + SESSION_COOKIE + "=" + session)));
            }
        }

        for (int i = 0; i < waiting.size(); i++) {
            Reply reply = waiting.get(i).get();
            assertEquals(200, reply.status());
            assertTrue(reply.body().contains("x-amzn-oidc-identity: user-1\n"), reply.body());
            assertTrue(reply.body().contains("x-amzn-oidc-accesstoken: " + RENEWED_TOKEN + "\n"), reply.body());
            assertTrue(reply.body().endsWith("body-of-" + i), reply.body());
        }
        assertEquals(refreshes + 1, REFRESHES.get(), "a refresh token is good for one use at some providers");
    }

    @ParameterizedTest
    @ValueSource(strings = {"refused-later", "other-user-later", "no-refresh"})
    void aSessionThatCannotBeRenewedIsNoSession(String code) throws Exception {
        Gateway gateway = gateway("signin-ended");
        AuthenticateOidcActionConfig config = oidc("client-a", "authenticate", providerUrl("/token"));
        addRule(gateway, 10, "/app*", config);
        String cookie = SESSION_COOKIE + "=";
        for (String onUnauthenticated : List.of("authenticate", "deny", "allow")) {
            changeRule(gateway, config);
            String session = signIn(gateway, "/app", code).cookie(SESSION_COOKIE);
            assertEquals(200, send(gateway.dns(), "/app", "Cookie: " + cookie + session).status());
            changeRule(gateway, config.toBuilder().onUnauthenticatedRequest(onUnauthenticated).build());
            ElbV2AuthenticateTestSupport.endAccessToken(authentication, session);
            int hits = TARGET_HITS.get();

            Reply ended = send(gateway.dns(), "/app", "Cookie: " + cookie + session);

            switch (onUnauthenticated) {
                case "allow" -> {
                    assertEquals(200, ended.status());
                    assertFalse(ended.body().contains("x-amzn-oidc-"), ended.body());
                }
                default -> assertEquals(302, ended.status(), onUnauthenticated);
            }
            assertEquals("allow".equals(onUnauthenticated) ? hits + 1 : hits, TARGET_HITS.get(), onUnauthenticated);
            assertNull(authentication.sessions().findSession(session), onUnauthenticated);
        }
    }

    @Test
    void denySendsAUserWhoseSessionEndedToSignInAgainAndNobodyElse() throws Exception {
        Gateway gateway = gateway("signin-deny");
        AuthenticateOidcActionConfig config = oidc("client-a", "authenticate", providerUrl("/token")).toBuilder()
                .sessionTimeout(3600L).build();
        addRule(gateway, 10, "/app*", config);
        Reply back = signIn(gateway, "/app");
        String session = back.cookie(SESSION_COOKIE);
        changeRule(gateway, config.toBuilder().onUnauthenticatedRequest("deny").build());
        addRule(gateway, 20, "/other*", config.toBuilder().onUnauthenticatedRequest("deny").build());
        authentication.sessions().endSession(session, authentication.sessions().findSession(session));
        int hits = TARGET_HITS.get();

        Reply otherRule = send(gateway.dns(), "/other", "Cookie: " + SESSION_COOKIE + "=" + session);
        Reply forged = send(gateway.dns(), "/app", "Cookie: " + SESSION_COOKIE + "=x" + session);
        Reply ended = send(gateway.dns(), "/app", "Cookie: " + SESSION_COOKIE + "=" + session);

        assertTrue(back.setCookie(SESSION_COOKIE).contains("; Max-Age=604800;"), back.setCookie(SESSION_COOKIE));
        assertEquals(401, otherRule.status());
        assertEquals(401, forged.status());
        assertEquals(302, ended.status());
        assertEquals(hits, TARGET_HITS.get());
        Reply again = send(gateway.dns(), CALLBACK + "?code=" + CODE + "&state="
                        + encode(query(ended.header("location")).get("state")),
                "Cookie: AWSALBAuthNonce=" + ended.cookie("AWSALBAuthNonce"));
        assertEquals(200, send(gateway.dns(), "/app", "Cookie: " + SESSION_COOKIE + "="
                + again.cookie(SESSION_COOKIE)).status());
    }

    @Test
    void aProviderThatDoesNotSayWhenTheAccessTokenEndsGivesNoSession() throws Exception {
        Gateway gateway = gateway("signin-endless");
        addRule(gateway, 10, "/app*", oidc("client-a", "authenticate", providerUrl("/token")));

        Reply back = signIn(gateway, "/app", "no-lifetime");

        assertEquals(500, back.status());
        assertNull(back.cookie(SESSION_COOKIE));
    }

    private static void changeRule(Gateway gateway, AuthenticateOidcActionConfig config) {
        ElbV2AuthenticateTestSupport.changeRule(gateway, Action.builder()
                .type(ActionTypeEnum.AUTHENTICATE_OIDC).authenticateOidcConfig(config).build());
    }

    @ParameterizedTest
    @ValueSource(ints = {8192, 1048576})
    void aSignedInPostReachesTheTargetWholeWithItsLengthAndDigest(int size) throws Exception {
        Gateway gateway = gateway("signin-body-" + size);
        addRule(gateway, 10, "/hash*", oidc("client-a", "authenticate", providerUrl("/token")));
        String session = signIn(gateway, "/hash").cookie(SESSION_COOKIE);
        assertNotNull(session);
        String body = bodyOf(size);

        Reply reply = ElbV2AuthenticateTestSupport.post(port, gateway.dns(), "/hash", body,
                "Cookie: " + SESSION_COOKIE + "=" + session);

        assertEquals(200, reply.status());
        assertEquals(String.valueOf(size), reply.header("x-received-length"));
        assertEquals(sha256(body.getBytes(StandardCharsets.US_ASCII)), reply.header("x-received-sha256"));
    }

    @ParameterizedTest
    @ValueSource(ints = {8192, 1048576})
    void aPostThatWaitsForARenewedTokenReachesTheTargetWhole(int size) throws Exception {
        Gateway gateway = gateway("renew-body-" + size);
        addRule(gateway, 10, "/hash*", oidc("client-a", "authenticate", providerUrl("/token")));
        String session = signIn(gateway, "/hash", "slow-later").cookie(SESSION_COOKIE);
        assertNotNull(session);
        ElbV2AuthenticateTestSupport.endAccessToken(authentication, session);
        String body = bodyOf(size);

        Reply reply = ElbV2AuthenticateTestSupport.post(port, gateway.dns(), "/hash", body,
                "Cookie: " + SESSION_COOKIE + "=" + session);

        assertEquals(200, reply.status());
        assertEquals(String.valueOf(size), reply.header("x-received-length"));
        assertEquals(sha256(body.getBytes(StandardCharsets.US_ASCII)), reply.header("x-received-sha256"));
    }

    @ParameterizedTest
    @ValueSource(ints = {8192, 1048576})
    void aPostWithoutASessionReachesTheTargetWholeWhenTheRuleAllowsIt(int size) throws Exception {
        Gateway gateway = gateway("allow-body-" + size);
        addRule(gateway, 10, "/hash*", oidc("client-a", "allow", providerUrl("/token")));
        String body = bodyOf(size);

        Reply reply = ElbV2AuthenticateTestSupport.post(port, gateway.dns(), "/hash", body);

        assertEquals(200, reply.status());
        assertEquals(String.valueOf(size), reply.header("x-received-length"));
        assertEquals(sha256(body.getBytes(StandardCharsets.US_ASCII)), reply.header("x-received-sha256"));
    }

    private static String bodyOf(int size) {
        String letters = "abcdefghijklmnopqrstuvwxyz0123456789";
        return letters.repeat(size / letters.length() + 1).substring(0, size);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Reply signIn(Gateway gateway, String path) throws Exception {
        return signIn(gateway, path, CODE);
    }

    private Reply signIn(Gateway gateway, String path, String code) throws Exception {
        Reply redirect = send(gateway.dns(), path);
        assertEquals(302, redirect.status());
        String state = query(redirect.header("location")).get("state");
        return send(gateway.dns(), CALLBACK + "?code=" + code + "&state=" + encode(state),
                "Cookie: AWSALBAuthNonce=" + redirect.cookie("AWSALBAuthNonce"));
    }

    private Gateway gateway(String name) {
        Gateway gateway = ElbV2AuthenticateTestSupport.gateway(name, acmService, port, target.getAddress().getPort());
        CREATED.add(gateway);
        return gateway;
    }

    private static void addRule(Gateway gateway, int priority, String path, AuthenticateOidcActionConfig config) {
        ElbV2AuthenticateTestSupport.addRule(gateway, priority, path, Action.builder()
                .type(ActionTypeEnum.AUTHENTICATE_OIDC).authenticateOidcConfig(config).build());
    }

    private Reply send(String dns, String path, String... headers) throws Exception {
        return ElbV2AuthenticateTestSupport.send(port, dns, path, headers);
    }

    private static AuthenticateOidcActionConfig oidc(String clientId, String onUnauthenticated, String tokenEndpoint) {
        return AuthenticateOidcActionConfig.builder().issuer(providerUrl("/issuer"))
                .authorizationEndpoint(providerUrl("/authorize")).tokenEndpoint(tokenEndpoint)
                .userInfoEndpoint(providerUrl("/userinfo")).clientId(clientId).clientSecret("secret-" + clientId)
                .onUnauthenticatedRequest(onUnauthenticated).build();
    }

    private static String providerUrl(String path) {
        return "http://127.0.0.1:" + provider.getAddress().getPort() + path;
    }

    private static String decode(String segment) {
        return new String(Base64.getUrlDecoder().decode(segment), StandardCharsets.UTF_8);
    }
}
