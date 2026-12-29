package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A temporary password is good for the pool's TemporaryPasswordValidityDays, then an administrator sets a new one. */
@ResourceLock(ParallelLocks.PORTS)
class CognitoTemporaryPasswordExpiryTest {
    private static final String USERNAME = "alice";
    private static final String TEMPORARY = "Temp1234!";
    private static final String NEXT = "Next1234!";
    private static final String EXPIRED = "Temporary password has expired and must be reset by an administrator.";

    private static final String DEFINE = "arn:aws:lambda:us-east-1:000000000000:function:define";

    private static final String OTHER_ACCOUNT = "111111111111";

    private AccountAwareStorageBackend<CognitoUser> userStore;
    private CognitoService service;
    private LambdaService lambda;
    private MutableClock clock;

    enum SignIn { PASSWORD, ADMIN_PASSWORD, SRP }

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        lambda = mock(LambdaService.class);
        userStore = AccountAwareStorageBackend.inMemory("000000000000");
        service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                userStore, new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", new RegionResolver("us-east-1", "000000000000"),
                new CognitoTriggerInvoker(lambda, allowServiceCalls()), mock(AcmService.class), null, null, null,
                clock);
    }

    @ParameterizedTest
    @EnumSource(SignIn.class)
    void aTemporaryPasswordIsRefusedAfterSevenDaysByDefault(SignIn signIn) throws Exception {
        UserPool pool = pool(Map.of());
        invite(pool);
        clock.advance(Duration.ofDays(7).minusSeconds(1));
        assertNewPasswordAsked(signIn, pool, TEMPORARY);
        clock.advance(Duration.ofSeconds(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> signIn(signIn, pool, TEMPORARY));
    }

    @ParameterizedTest
    @EnumSource(SignIn.class)
    void thePoolsOwnValidityCounts(SignIn signIn) throws Exception {
        UserPool pool = pool(validity(2));
        invite(pool);
        clock.advance(Duration.ofDays(2).minusSeconds(1));
        assertNewPasswordAsked(signIn, pool, TEMPORARY);
        clock.advance(Duration.ofSeconds(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> signIn(signIn, pool, TEMPORARY));
    }

    /** A DefineAuthChallenge function can ask for the password in a custom sign-in without SRP. */
    @Test
    void aCustomSignInThatAsksForThePasswordRefusesItToo() throws Exception {
        when(lambda.invoke(anyString(), eq(DEFINE), any(byte[].class), any())).thenAnswer(call -> {
            JsonNode asked = JacksonConfig.jsonMapper().readTree((byte[]) call.getArgument(2)).path("request")
                    .path("session");
            Map<String, Object> next = asked.isEmpty() ? Map.of("challengeName", "PASSWORD_VERIFIER")
                    : Map.of("issueTokens", true);
            return new InvokeResult(200, null,
                    JacksonConfig.jsonMapper().writeValueAsBytes(Map.of("response", next)), null, "request");
        });
        UserPool pool = pool(Map.of("LambdaConfig", Map.of("DefineAuthChallenge", DEFINE)));
        invite(pool);
        clock.advance(Duration.ofDays(7).minusSeconds(1));
        assertNotNull(customSignIn(pool).get("AuthenticationResult"));
        clock.advance(Duration.ofSeconds(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> customSignIn(pool));
    }

    @Test
    void zeroDaysAreTheDefault() throws Exception {
        UserPool pool = pool(validity(0));
        invite(pool);
        clock.advance(Duration.ofDays(6));
        assertNewPasswordAsked(SignIn.PASSWORD, pool, TEMPORARY);
        clock.advance(Duration.ofDays(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> signIn(SignIn.PASSWORD, pool, TEMPORARY));
    }

    @ParameterizedTest
    @CsvSource({"30,,30", "3,,3", "30,7,30", "30,2,2"})
    void theOlderLimitForUnusedAccountsCountsUntilThePolicyHasItsOwn(int unused, Integer policy, int days)
            throws Exception {
        Map<String, Object> settings = new HashMap<>(policy == null ? Map.of() : validity(policy));
        settings.put("AdminCreateUserConfig", Map.of("UnusedAccountValidityDays", unused));
        UserPool pool = pool(settings);
        invite(pool);
        clock.advance(Duration.ofDays(days).minusSeconds(1));
        assertNewPasswordAsked(SignIn.PASSWORD, pool, TEMPORARY);
        clock.advance(Duration.ofSeconds(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> signIn(SignIn.PASSWORD, pool, TEMPORARY));
    }

    @ParameterizedTest
    @EnumSource(SignIn.class)
    void aWrongPasswordIsNotToldThatItExpired(SignIn signIn) {
        UserPool pool = pool(Map.of());
        invite(pool);
        clock.advance(Duration.ofDays(8));
        assertRefused("NotAuthorizedException", 400, "Incorrect username or password.",
                () -> signIn(signIn, pool, "Wrong1234!"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherTemporaryPasswordStartsItsOwnDays(boolean resent) throws Exception {
        UserPool pool = pool(Map.of());
        invite(pool);
        clock.advance(Duration.ofDays(8));
        if (resent) {
            service.adminCreateUser(pool.getId(), USERNAME, Map.of(), NEXT, "RESEND");
        } else {
            service.adminSetUserPassword(pool.getId(), USERNAME, NEXT, false);
        }
        clock.advance(Duration.ofDays(6));
        assertNewPasswordAsked(SignIn.PASSWORD, pool, NEXT);
        clock.advance(Duration.ofDays(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> signIn(SignIn.PASSWORD, pool, NEXT));
    }

    @Test
    void aChangeOfTheUserDoesNotExtendTheDays() {
        UserPool pool = pool(Map.of());
        invite(pool);
        clock.advance(Duration.ofDays(6));
        service.adminUpdateUserAttributes(pool.getId(), USERNAME, Map.of("name", "Alice"));
        clock.advance(Duration.ofDays(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> signIn(SignIn.PASSWORD, pool, TEMPORARY));
    }

    @ParameterizedTest
    @EnumSource(SignIn.class)
    void aPermanentPasswordStaysGood(SignIn signIn) throws Exception {
        UserPool pool = pool(Map.of());
        invite(pool);
        clock.advance(Duration.ofDays(8));
        service.adminSetUserPassword(pool.getId(), USERNAME, NEXT, true);
        clock.advance(Duration.ofDays(400));
        assertNotNull(signIn(signIn, pool, NEXT).get("AuthenticationResult"));
    }

    /** Users of an older release have no date. None is refused at the first start; the days count from there. */
    @Test
    void anOlderUsersDaysCountFromTheFirstStart() throws Exception {
        UserPool pool = pool(Map.of());
        invite(pool);
        CognitoUser older = service.adminGetUser(pool.getId(), USERNAME);
        older.setPasswordSetDate(null);
        String key = pool.getId() + "::" + USERNAME;
        assertTrue(userStore.get(key).isPresent());
        CognitoUser elsewhere = JacksonConfig.jsonMapper().convertValue(older, CognitoUser.class);
        userStore.putForAccount(OTHER_ACCOUNT, key, elsewhere);
        clock.advance(Duration.ofDays(400));

        assertEquals(2, service.dateOlderTemporaryPasswords());
        long started = clock.instant().getEpochSecond();
        assertEquals(started, userStore.getForAccount(OTHER_ACCOUNT, key).orElseThrow().getPasswordSetDate());
        clock.advance(Duration.ofDays(6));
        assertNewPasswordAsked(SignIn.PASSWORD, pool, TEMPORARY);

        assertEquals(0, service.dateOlderTemporaryPasswords());
        assertEquals(started, userStore.get(key).orElseThrow().getPasswordSetDate(), "a later start keeps the date");
        clock.advance(Duration.ofDays(1));
        assertRefused("NotAuthorizedException", 400, EXPIRED, () -> signIn(SignIn.PASSWORD, pool, TEMPORARY));

        service.adminSetUserPassword(pool.getId(), USERNAME, NEXT, false);
        clock.advance(Duration.ofDays(6));
        assertNewPasswordAsked(SignIn.PASSWORD, pool, NEXT);
    }

    @Test
    void theStartDatesNoPermanentPassword() throws Exception {
        UserPool pool = pool(Map.of());
        invite(pool);
        service.adminSetUserPassword(pool.getId(), USERNAME, NEXT, true);
        service.adminGetUser(pool.getId(), USERNAME).setPasswordSetDate(null);

        assertEquals(0, service.dateOlderTemporaryPasswords());

        assertNull(service.adminGetUser(pool.getId(), USERNAME).getPasswordSetDate());
        clock.advance(Duration.ofDays(400));
        assertNotNull(signIn(SignIn.PASSWORD, pool, NEXT).get("AuthenticationResult"));
    }

    private UserPool pool(Map<String, Object> settings) {
        Map<String, Object> request = new HashMap<>(settings);
        request.put("PoolName", "TemporaryPasswords");
        return service.createUserPool(request, "us-east-1");
    }

    private static Map<String, Object> validity(int days) {
        return Map.of("Policies", Map.of("PasswordPolicy",
                Map.of("MinimumLength", 8, "TemporaryPasswordValidityDays", days)));
    }

    private void invite(UserPool pool) {
        service.adminCreateUser(pool.getId(), USERNAME, Map.of(), TEMPORARY);
    }

    private void assertNewPasswordAsked(SignIn signIn, UserPool pool, String password) throws Exception {
        assertEquals("NEW_PASSWORD_REQUIRED", signIn(signIn, pool, password).get("ChallengeName"));
    }

    private Map<String, Object> customSignIn(UserPool pool) {
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setExplicitAuthFlows(List.of("ALLOW_CUSTOM_AUTH"));
        Map<String, Object> started = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", USERNAME));
        assertEquals("PASSWORD_VERIFIER", started.get("ChallengeName"));
        return service.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER",
                (String) started.get("Session"), Map.of("USERNAME", USERNAME, "ANSWER", TEMPORARY));
    }

    private Map<String, Object> signIn(SignIn signIn, UserPool pool, String password) throws Exception {
        UserPoolClient client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH",
                "ALLOW_USER_SRP_AUTH"));
        String clientId = client.getClientId();
        Map<String, String> credentials = Map.of("USERNAME", USERNAME, "PASSWORD", password);
        return switch (signIn) {
            case PASSWORD -> service.initiateAuth(clientId, "USER_PASSWORD_AUTH", credentials);
            case ADMIN_PASSWORD -> service.adminInitiateAuth(pool.getId(), clientId, "ADMIN_USER_PASSWORD_AUTH",
                    credentials);
            case SRP -> {
                Map<String, Object> started = service.initiateAuth(clientId, "USER_SRP_AUTH",
                        Map.of("USERNAME", USERNAME, "SRP_A", CognitoSrpTestClient.publicA()));
                yield service.respondToAuthChallenge(clientId, "PASSWORD_VERIFIER", (String) started.get("Session"),
                        CognitoSrpTestClient.proof(pool.getId(), USERNAME, password,
                                (Map<?, ?>) started.get("ChallengeParameters")));
            }
        };
    }
}
