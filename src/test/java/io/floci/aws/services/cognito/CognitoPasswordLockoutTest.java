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
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** From a user's fifth wrong password on, Cognito takes no password of that user for a while. */
@ResourceLock(ParallelLocks.PORTS)
class CognitoPasswordLockoutTest {
    private static final String ALICE = "alice";
    private static final String BOB = "bob";
    private static final String NOBODY = "nobody";
    private static final String RIGHT = "Right1234!";
    private static final String WRONG = "Wrong1234!";
    private static final String INCORRECT = "Incorrect username or password.";
    private static final String LOCKED = "Password attempts exceeded";
    private static final String DEFINE = "arn:aws:lambda:us-east-1:000000000000:function:define";

    private LambdaService lambda;
    private CognitoService service;
    private MutableClock clock;
    private UserPool pool;
    private UserPoolClient client;

    enum SignIn { PASSWORD, ADMIN_PASSWORD, SRP, CHOSEN_PASSWORD, CHOSEN_PASSWORD_AT_ONCE, CHOSEN_SRP, MANAGED_LOGIN }

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        lambda = mock(LambdaService.class);
        service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                AccountAwareStorageBackend.inMemory("000000000000"), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", new RegionResolver("us-east-1", "000000000000"),
                new CognitoTriggerInvoker(lambda, allowServiceCalls()), mock(AcmService.class), null, null, null,
                clock);
        pool = service.createUserPool(Map.of("PoolName", "Lockout",
                "Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors", List.of("PASSWORD"))),
                "LambdaConfig", Map.of("DefineAuthChallenge", DEFINE)), "us-east-1");
        client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_ADMIN_USER_PASSWORD_AUTH",
                "ALLOW_USER_SRP_AUTH", "ALLOW_USER_AUTH", "ALLOW_CUSTOM_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"));
        user(ALICE);
        user(BOB);
    }

    @ParameterizedTest
    @EnumSource(SignIn.class)
    void theFifthWrongPasswordLocksTheUserOutOfEveryFlow(SignIn signIn) throws Exception {
        for (int failure = 1; failure <= 5; failure++) {
            assertRefusedWith(INCORRECT, signIn, ALICE, WRONG);
        }
        for (SignIn other : SignIn.values()) {
            assertRefusedWith(LOCKED, other, ALICE, RIGHT);
        }
        assertRefusedWith(LOCKED, signIn, ALICE, WRONG);
        assertSignsIn(signIn, BOB);

        clock.advance(Duration.ofSeconds(1));

        assertSignsIn(signIn, ALICE);
    }

    @ParameterizedTest
    @EnumSource(SignIn.class)
    void fourWrongPasswordsLockNobodyOut(SignIn signIn) throws Exception {
        fail(4);
        assertSignsIn(signIn, ALICE);
        fail(4);
        assertSignsIn(signIn, ALICE);
    }

    @Test
    void eachFurtherFailureDoublesTheLockUpToFifteenMinutes() throws Exception {
        fail(5);
        for (int seconds = 1; seconds < 900; seconds *= 2) {
            clock.advance(Duration.ofMillis(seconds * 1000L - 500));
            assertRefusedWith(LOCKED, SignIn.PASSWORD, ALICE, RIGHT);
            clock.advance(Duration.ofMillis(500));
            fail(1);
        }
        for (int failure = 0; failure < 2; failure++) {
            clock.advance(Duration.ofSeconds(899));
            assertRefusedWith(LOCKED, SignIn.PASSWORD, ALICE, RIGHT);
            clock.advance(Duration.ofSeconds(1));
            fail(1);
        }
        clock.advance(Duration.ofSeconds(899));
        assertRefusedWith(LOCKED, SignIn.PASSWORD, ALICE, RIGHT);
        clock.advance(Duration.ofSeconds(1));
        assertSignsIn(SignIn.PASSWORD, ALICE);
        fail(4);
        assertSignsIn(SignIn.PASSWORD, ALICE);
    }

    @Test
    void anAttemptDuringTheLockDoesNotCount() throws Exception {
        fail(6);
        for (int attempt = 0; attempt < 20; attempt++) {
            assertRefusedWith(LOCKED, SignIn.PASSWORD, ALICE, WRONG);
        }
        clock.advance(Duration.ofSeconds(2));
        assertSignsIn(SignIn.PASSWORD, ALICE);
    }

    @Test
    void fifteenMinutesWithoutAnAttemptStartTheCountAnew() throws Exception {
        fail(9);
        clock.advance(Duration.ofMinutes(15));
        fail(4);
        assertSignsIn(SignIn.PASSWORD, ALICE);
    }

    @Test
    void tokensAndARefreshAreNotHeld() throws Exception {
        Map<?, ?> tokens = (Map<?, ?>) signIn(SignIn.PASSWORD, ALICE, RIGHT).get("AuthenticationResult");
        fail(5);
        assertNotNull(service.initiateAuth(client.getClientId(), "REFRESH_TOKEN_AUTH",
                Map.of("REFRESH_TOKEN", (String) tokens.get("RefreshToken"))).get("AuthenticationResult"));
        assertEquals(ALICE, service.getUser((String) tokens.get("AccessToken")).get("Username"));
        assertRefusedWith(LOCKED, SignIn.PASSWORD, ALICE, RIGHT);
    }

    /** Only a user that exists could be locked out, if a made-up one never were. */
    @ParameterizedTest
    @EnumSource(value = SignIn.class, names = {"PASSWORD", "ADMIN_PASSWORD", "SRP", "CHOSEN_PASSWORD_AT_ONCE",
            "MANAGED_LOGIN"})
    void aHiddenUnknownUserIsAnsweredAlike(SignIn signIn) throws Exception {
        client.setPreventUserExistenceErrors("ENABLED");
        for (String username : List.of(ALICE, NOBODY)) {
            for (int failure = 1; failure <= 5; failure++) {
                assertRefusedWith(INCORRECT, signIn, username, WRONG);
            }
            assertRefusedWith(LOCKED, signIn, username, WRONG);
            clock.advance(Duration.ofSeconds(1));
            assertRefusedWith(INCORRECT, signIn, username, WRONG);
        }
        assertRefusedWith(INCORRECT, signIn, "nobody-else", WRONG);
    }

    @Test
    void aUserMadeAgainUnderTheNameIsNotHeld() throws Exception {
        fail(12);
        service.adminDeleteUser(pool.getId(), ALICE);
        user(ALICE);
        assertSignsIn(SignIn.PASSWORD, ALICE);
    }

    /** A DefineAuthChallenge function can ask for the password in a custom sign-in without SRP. */
    @Test
    void thePasswordOfACustomSignInCountsToo() throws Exception {
        when(lambda.invoke(anyString(), eq(DEFINE), any(byte[].class), any())).thenAnswer(call -> {
            boolean first = JacksonConfig.jsonMapper().readTree((byte[]) call.getArgument(2)).path("request")
                    .path("session").isEmpty();
            Map<String, Object> next = first ? Map.of("challengeName", "PASSWORD_VERIFIER")
                    : Map.of("issueTokens", true);
            return new InvokeResult(200, null,
                    JacksonConfig.jsonMapper().writeValueAsBytes(Map.of("response", next)), null, "request");
        });
        for (int failure = 1; failure <= 5; failure++) {
            assertRefused("NotAuthorizedException", 400, INCORRECT, () -> customSignIn(WRONG));
        }
        assertRefused("NotAuthorizedException", 400, LOCKED, () -> customSignIn(RIGHT));
        assertRefusedWith(LOCKED, SignIn.PASSWORD, ALICE, RIGHT);
        clock.advance(Duration.ofSeconds(1));
        assertNotNull(customSignIn(RIGHT).get("AuthenticationResult"));
    }

    private void user(String username) {
        service.adminCreateUser(pool.getId(), username, Map.of(), "Temp1234!");
        service.adminSetUserPassword(pool.getId(), username, RIGHT, true);
    }

    private void fail(int times) {
        for (int failure = 0; failure < times; failure++) {
            assertRefusedWith(INCORRECT, SignIn.PASSWORD, ALICE, WRONG);
            // The lock this failure started is not what the next one is about.
            if (failure >= 4 && failure < times - 1) {
                clock.advance(Duration.ofSeconds(1L << (failure - 4)));
            }
        }
    }

    private void assertRefusedWith(String message, SignIn signIn, String username, String password) {
        assertRefused("NotAuthorizedException", 400, message, () -> signIn(signIn, username, password));
    }

    private void assertSignsIn(SignIn signIn, String username) throws Exception {
        Map<String, Object> answer = signIn(signIn, username, RIGHT);
        if (signIn == SignIn.MANAGED_LOGIN) {
            assertEquals(username, ((CognitoUser) answer.get("User")).getUsername());
        } else {
            assertNotNull(answer.get("AuthenticationResult"));
        }
    }

    private Map<String, Object> customSignIn(String password) {
        Map<String, Object> started = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", ALICE));
        return service.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER",
                (String) started.get("Session"), Map.of("USERNAME", ALICE, "ANSWER", password));
    }

    private Map<String, Object> signIn(SignIn signIn, String username, String password) throws Exception {
        String clientId = client.getClientId();
        Map<String, String> credentials = Map.of("USERNAME", username, "PASSWORD", password);
        return switch (signIn) {
            case PASSWORD -> service.initiateAuth(clientId, "USER_PASSWORD_AUTH", credentials);
            case ADMIN_PASSWORD -> service.adminInitiateAuth(pool.getId(), clientId, "ADMIN_USER_PASSWORD_AUTH",
                    credentials);
            case SRP -> proveSrp(username, password, service.initiateAuth(clientId, "USER_SRP_AUTH",
                    Map.of("USERNAME", username, "SRP_A", CognitoSrpTestClient.publicA())));
            case CHOSEN_PASSWORD -> {
                Map<String, Object> asked = choose(username, Map.of("USERNAME", username, "ANSWER", "PASSWORD"));
                yield service.respondToAuthChallenge(clientId, "PASSWORD", (String) asked.get("Session"), credentials);
            }
            case CHOSEN_PASSWORD_AT_ONCE -> choose(username,
                    Map.of("USERNAME", username, "ANSWER", "PASSWORD", "PASSWORD", password));
            case CHOSEN_SRP -> proveSrp(username, password, choose(username, Map.of("USERNAME", username,
                    "ANSWER", "PASSWORD_SRP", "SRP_A", CognitoSrpTestClient.publicA())));
            case MANAGED_LOGIN -> service.authenticateManagedLogin(client, username, password);
        };
    }

    private Map<String, Object> choose(String username, Map<String, String> answers) {
        Map<String, Object> offered = service.initiateAuth(client.getClientId(), "USER_AUTH",
                Map.of("USERNAME", username, "PREFERRED_CHALLENGE", "EMAIL_OTP"));
        assertEquals("SELECT_CHALLENGE", offered.get("ChallengeName"));
        return service.respondToAuthChallenge(client.getClientId(), "SELECT_CHALLENGE",
                (String) offered.get("Session"), answers);
    }

    private Map<String, Object> proveSrp(String username, String password, Map<String, Object> started)
            throws Exception {
        assertEquals("PASSWORD_VERIFIER", started.get("ChallengeName"));
        return service.respondToAuthChallenge(client.getClientId(), "PASSWORD_VERIFIER",
                (String) started.get("Session"), CognitoSrpTestClient.proof(pool.getId(), username, password,
                        (Map<?, ?>) started.get("ChallengeParameters")));
    }
}
