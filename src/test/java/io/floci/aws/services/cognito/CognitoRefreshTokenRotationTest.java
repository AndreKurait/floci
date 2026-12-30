package io.floci.aws.services.cognito;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.floci.aws.services.cognito.CognitoCustomDomainFixtures.jwtPayload;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Which refresh token of a sign-in is good on an app client with {@code RefreshTokenRotation}. */
@ResourceLock(ParallelLocks.PORTS)
class CognitoRefreshTokenRotationTest {

    private static final String USERNAME = "alice";
    private static final String PASSWORD = "Perm1234!";

    private MutableClock clock;
    private CognitoService service;
    private UserPool pool;
    private UserPoolClient client;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net",
                new RegionResolver("us-east-1", "000000000000"), null, mock(AcmService.class),
                null, null, null, clock);
        pool = service.createUserPool(Map.of("PoolName", "rotation"), "us-east-1");
        service.adminCreateUser(pool.getId(), USERNAME, Map.of("email", "alice@example.com"), null);
        service.adminSetUserPassword(pool.getId(), USERNAME, PASSWORD, true);
        client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH"));
    }

    @Test
    void eachRefreshSpendsItsTokenAndAnswersWithTheNext() {
        rotate(0);
        String first = signIn();

        String second = refreshed(first);
        assertNotEquals(first, second);
        assertReused(first);
        String third = refreshed(second);
        assertReused(second);
        assertReused(first);
        assertNotEquals(third, refreshed(third));
    }

    @Test
    void aSpentTokenIsGoodAgainOnlyInTheGracePeriodAfterItsFirstUse() {
        rotate(60);
        String first = signIn();
        refreshed(first);

        clock.advance(Duration.ofSeconds(50));
        String retried = refreshed(first);
        clock.advance(Duration.ofSeconds(20));

        assertReused(first);
        refreshed(retried);
    }

    @Test
    void theTokenOfARetryTakesThePlaceOfTheOneTheFirstTryGot() {
        rotate(60);
        String first = signIn();
        String lost = refreshed(first);
        String retried = refreshed(first);

        assertNotEquals(lost, retried);
        assertReused(lost);
        String next = refreshed(retried);
        assertReused(lost);
        refreshed(next);
    }

    /** "the original refresh token that you're rotating out can remain valid for a period of time". */
    @Test
    void aSpentTokenIsGoodInItsGracePeriodThoughItsSuccessorWasUsed() {
        rotate(60);
        String first = signIn();
        String second = refreshed(first);
        String third = refreshed(second);

        String retried = refreshed(first);

        assertReused(second);
        assertReused(third);
        clock.advance(Duration.ofSeconds(61));
        assertReused(first);
        refreshed(retried);
    }

    @Test
    void aLongerGracePeriodStoredEarlierCountsAsTheLongestAwsTakes() {
        rotate(3600);
        String first = signIn();
        refreshed(first);
        clock.advance(Duration.ofSeconds(59));
        refreshed(first);
        clock.advance(Duration.ofSeconds(1));
        assertReused(first);
    }

    @Test
    void ofTwoRefreshesAtOnceWithoutAGracePeriodOneIsRefused() throws Exception {
        rotate(0);
        String token = signIn();
        CyclicBarrier together = new CyclicBarrier(8);
        Callable<Boolean> refresh = () -> {
            together.await();
            try {
                refreshed(token);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        };

        long good = 0;
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            for (Future<Boolean> answer : threads.invokeAll(List.of(refresh, refresh, refresh, refresh, refresh, refresh,
                    refresh, refresh))) {
                good += answer.get() ? 1 : 0;
            }
        }
        assertEquals(1, good);
    }

    @Test
    void aTokenSpentWhileTheClientRotatedStaysSpentWhenItStops() {
        rotate(0);
        String first = signIn();
        String second = refreshed(first);
        client.setRefreshTokenRotation(Map.of("Feature", "DISABLED"));
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"));

        assertReused(first);
        assertRefused("NotAuthorizedException", "Refresh token reuse detected", () -> refreshFlow(first));
        assertFalse(refresh(second).containsKey("RefreshToken"));
        assertFalse(refresh(second).containsKey("RefreshToken"));
    }

    @Test
    void theRefreshFlowWithoutRotationIsRefusedAndSpendsNothing() {
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"));
        String token = signIn();
        rotate(0);

        assertRefused("UnsupportedOperationException", "This API does not support refresh token rotation",
                () -> refreshFlow(token));
        assertRefused("UnsupportedOperationException", "This API does not support refresh token rotation",
                () -> service.adminInitiateAuth(pool.getId(), client.getClientId(), "REFRESH_TOKEN_AUTH",
                        Map.of("REFRESH_TOKEN", token)));
        refreshed(token);
    }

    @Test
    void revokingASpentTokenRevokesTheWholeSignIn() {
        rotate(0);
        String first = signIn();
        Map<String, Object> tokens = refresh(first);

        service.revokeToken(client.getClientId(), first, null);

        assertRefused("NotAuthorizedException", "Refresh Token has been revoked",
                () -> refresh((String) tokens.get("RefreshToken")));
        assertRefused("NotAuthorizedException", "Access Token has been revoked",
                () -> service.getUser((String) tokens.get("AccessToken")));
        refreshed(signIn());
    }

    @Test
    void aGlobalSignOutEndsARotatedTokenToo() {
        rotate(0);
        String second = refreshed(signIn());

        service.adminUserGlobalSignOut(pool.getId(), USERNAME);

        assertRefused("NotAuthorizedException", "Refresh Token has been revoked", () -> refresh(second));
    }

    /** "Each new refresh token is valid only for the time remaining on the original RefreshTokenValidity period". */
    @Test
    void aRotatedTokenHasOnlyTheTimeTheFirstHasLeft() {
        rotate(0);
        long signedInAt = System.currentTimeMillis() - Duration.ofDays(29).toMillis();
        String old = service.buildRefreshToken(pool, USERNAME, client.getClientId(), signedInAt, "family",
                List.of("openid"), signedInAt / 1000L);
        client.setAllowedOAuthFlowsUserPoolClient(true);
        client.setAllowedOAuthScopes(List.of("openid"));

        String[] first = service.parseRefreshToken(old);
        String[] second = service.parseRefreshToken(refreshed(old));

        assertEquals(List.of(first), List.of(second).subList(0, first.length));
        client.setRefreshTokenValidity(28);
        assertTrue(service.isRefreshTokenExpired(client, second));
    }

    /** "After you enable refresh token rotation, new claims are added", {@code origin_jti} and {@code jti}. */
    @Test
    void theTokensOfARotatingClientNameTheirSignInWithoutTokenRevocationToo() throws Exception {
        client.setEnableTokenRevocation(false);
        assertFalse(jwtPayload((String) refresh(signIn()).get("AccessToken")).has("origin_jti"));

        rotate(0);

        assertTrue(jwtPayload((String) refresh(signIn()).get("AccessToken")).hasNonNull("origin_jti"));
    }

    @Test
    void rotationBesideTheRefreshFlowIsRefused() {
        assertRefused("InvalidParameterException", "ALLOW_REFRESH_TOKEN_AUTH is not a permitted ExplicitAuthFlow when "
                + "refresh token rotation is enabled.", () -> CognitoRefreshTokenRotation.checked(
                        Map.of("Feature", "ENABLED"), List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH")));
        assertEquals(Map.of("Feature", "DISABLED"), CognitoRefreshTokenRotation.checked(
                Map.of("Feature", "DISABLED"), List.of("ALLOW_REFRESH_TOKEN_AUTH")));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 61})
    void aGracePeriodOutsideItsRangeIsRefused(int seconds) {
        assertRefused("InvalidParameterException", "1 validation error detected: Value '" + seconds
                + "' at 'refreshTokenRotation.retryGracePeriodSeconds' failed to satisfy constraint: Member must have "
                + "value " + (seconds < 0 ? "greater than or equal to 0" : "less than or equal to 60"),
                () -> CognitoRefreshTokenRotation.checked(
                        Map.of("Feature", "ENABLED", "RetryGracePeriodSeconds", seconds), List.of()));
    }

    @Test
    void aTemplateMayGiveTheGracePeriodAsText() {
        assertEquals(Map.of("Feature", "ENABLED", "RetryGracePeriodSeconds", 10), CognitoRefreshTokenRotation.checked(
                Map.of("Feature", "ENABLED", "RetryGracePeriodSeconds", "10"), List.of()));
    }

    @Test
    void aFeatureOutsideItsValuesIsRefused() {
        Map<String, Object> rotation = new HashMap<>(Map.of("RetryGracePeriodSeconds", 10));
        assertRefused("InvalidParameterException", "1 validation error detected: Value null at "
                + "'refreshTokenRotation.feature' failed to satisfy constraint: Member must not be null",
                () -> CognitoRefreshTokenRotation.checked(rotation, List.of()));
        rotation.put("Feature", "enabled");
        assertRefused("InvalidParameterException", "1 validation error detected: Value 'enabled' at "
                + "'refreshTokenRotation.feature' failed to satisfy constraint: Member must satisfy enum value set: "
                + "[ENABLED, DISABLED]", () -> CognitoRefreshTokenRotation.checked(rotation, List.of()));
    }

    private void rotate(int graceSeconds) {
        client.setRefreshTokenRotation(Map.of("Feature", "ENABLED", "RetryGracePeriodSeconds", graceSeconds));
    }

    private String signIn() {
        return (String) tokens(service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", USERNAME, "PASSWORD", PASSWORD))).get("RefreshToken");
    }

    private Map<String, Object> refresh(String refreshToken) {
        return tokens(service.getTokensFromRefreshToken(client.getClientId(), refreshToken));
    }

    /** The refresh token that a good refresh with {@code refreshToken} answers with. */
    private String refreshed(String refreshToken) {
        String next = (String) refresh(refreshToken).get("RefreshToken");
        assertNotEquals(null, next);
        return next;
    }

    private void refreshFlow(String refreshToken) {
        service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", refreshToken));
    }

    private void assertReused(String refreshToken) {
        assertRefused("RefreshTokenReuseException", "Refresh token reuse detected", () -> refresh(refreshToken));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> tokens(Map<String, Object> answer) {
        return (Map<String, Object>) answer.get("AuthenticationResult");
    }
}
