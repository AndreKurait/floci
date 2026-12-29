package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Choice-based sign-in on an app client with {@code PreventUserExistenceErrors} {@code ENABLED}: each step of it
 * answers a name no user has as it answers a user's.
 */
@ResourceLock(ParallelLocks.PORTS)
class CognitoUserAuthUnknownUserTest {
    private static final String WRONG = "Wrong1234!";
    private static final String UUID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private MutableClock clock;
    private CognitoService service;
    private UserPool pool;
    private UserPoolClient client;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                AccountAwareStorageBackend.inMemory("000000000000"), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", new RegionResolver("us-east-1", "000000000000"),
                new CognitoTriggerInvoker(mock(LambdaService.class), allowServiceCalls()), mock(AcmService.class),
                new VerificationCodeService(new InMemoryStorageFactory("000000000000"), clock),
                inlineMock(CognitoMessageDispatcher.class), null, clock);
        pool(Map.of(), "EMAIL_OTP", "PASSWORD", "SMS_OTP");
        user("alice");
    }

    @ParameterizedTest
    @CsvSource({
            "PASSWORD, true, true", "PASSWORD, true, false", "PASSWORD, false, true", "PASSWORD, false, false",
            "PASSWORD_SRP, true, true", "PASSWORD_SRP, true, false", "PASSWORD_SRP, false, true",
            "PASSWORD_SRP, false, false", "EMAIL_OTP, true, false", "EMAIL_OTP, false, false",
            "SMS_OTP, true, false", "SMS_OTP, false, false", "WEB_AUTHN, false, false", "NONE, false, false"
    })
    void eachWayToSignInAnswersAlike(String factor, boolean preferred, boolean atOnce) throws Exception {
        assertEquals(signIn("alice", factor, preferred, atOnce), signIn("nobody", factor, preferred, atOnce));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PASSWORD", "PASSWORD_SRP", "EMAIL_OTP"})
    void aUserKnownByTheEmailAddressIsAnsweredWithAnIdAsTheUsername(String factor) throws Exception {
        pool(Map.of("UsernameAttributes", List.of("email")), "PASSWORD", "EMAIL_OTP");
        user("alice@example.com");
        for (boolean preferred : new boolean[] {true, false}) {
            assertEquals(signIn("alice@example.com", factor, preferred, false),
                    signIn("nobody@example.com", factor, preferred, false));
            clock.advance(Duration.ofSeconds(31));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"EMAIL_OTP", "SMS_OTP"})
    void aSecondCodeIsAsSoonForBoth(String factor) throws Exception {
        assertEquals(signInTwice("alice", factor), signInTwice("nobody", factor));
    }

    @Test
    void theFifthWrongPasswordLocksBothOutWhicheverWayItCame() throws Exception {
        pool(Map.of("UsernameAttributes", List.of("email")), "PASSWORD");
        user("alice@example.com");
        assertEquals(wrongPasswords("alice@example.com"), wrongPasswords("nobody@example.com"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PASSWORD", "PASSWORD_SRP", "EMAIL_OTP"})
    void anAnswerWithoutTheSecretHashIsRefusedAlike(String factor) throws Exception {
        List<List<String>> trails = new ArrayList<>();
        for (String username : List.of("alice", "nobody")) {
            client.setClientSecret(null);
            Map<String, Object> start = service.initiateAuth(client.getClientId(), "USER_AUTH",
                    Map.of("USERNAME", username, "PREFERRED_CHALLENGE", factor));
            client.setClientSecret("a-client-secret");
            List<String> trail = new ArrayList<>();
            trails.add(trail);
            goOn(username, start, trail);
        }
        assertEquals(2, trails.getFirst().size());
        assertEquals(trails.getFirst(), trails.getLast());
    }

    private List<String> wrongPasswords(String username) throws Exception {
        List<String> trail = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            trail.addAll(signIn(username, "PASSWORD", true, true));
            trail.addAll(signIn(username, "PASSWORD_SRP", true, true));
        }
        return trail;
    }

    private List<String> signInTwice(String username, String factor) throws Exception {
        List<String> trail = new ArrayList<>(signIn(username, factor, true, false));
        trail.addAll(signIn(username, factor, false, false));
        clock.advance(Duration.ofSeconds(31));
        trail.addAll(signIn(username, factor, true, false));
        return trail;
    }

    /** What {@code username} is answered on the way to the refusal of a wrong password or code. */
    private List<String> signIn(String username, String factor, boolean preferred, boolean atOnce) throws Exception {
        List<String> trail = new ArrayList<>();
        Map<String, String> answer = new HashMap<>(Map.of("USERNAME", username));
        if (atOnce) {
            answer.putAll(answerTo(factor, username, Map.of()));
        }
        try {
            Map<String, Object> start = new HashMap<>();
            if (preferred) {
                answer.put("PREFERRED_CHALLENGE", factor);
                start.putAll(service.initiateAuth(client.getClientId(), "USER_AUTH", answer));
            } else {
                // Neither has a passkey, so both are given the choice.
                start.putAll(service.initiateAuth(client.getClientId(), "USER_AUTH",
                        Map.of("USERNAME", username, "PREFERRED_CHALLENGE", "WEB_AUTHN")));
                trail.add(described(start));
                answer.put("ANSWER", factor);
                start = answered("SELECT_CHALLENGE", start, answer);
            }
            goOn(username, start, trail);
        } catch (AwsException refusal) {
            trail.add(described(refusal));
        }
        return trail;
    }

    private void goOn(String username, Map<String, Object> start, List<String> trail) throws Exception {
        Map<String, Object> last = start;
        trail.add(described(last));
        try {
            while (last.get("ChallengeName") instanceof String challenge) {
                last = answered(challenge, last, answerTo(challenge, username, parametersOf(last)));
                trail.add(described(last));
            }
        } catch (AwsException refusal) {
            trail.add(described(refusal));
        }
    }

    private static String described(AwsException refusal) {
        return refusal.getErrorCode() + ": " + refusal.getMessage();
    }

    private Map<String, Object> answered(String challenge, Map<String, Object> to, Map<String, String> answer) {
        return service.respondToAuthChallenge(client.getClientId(), challenge, (String) to.get("Session"), answer);
    }

    private Map<String, String> answerTo(String challenge, String username, Map<?, ?> parameters) throws Exception {
        String name = parameters.get("USERNAME") instanceof String told ? told : username;
        return switch (challenge) {
            case "PASSWORD" -> Map.of("USERNAME", name, "PASSWORD", WRONG);
            case "PASSWORD_SRP" -> Map.of("USERNAME", name, "SRP_A", CognitoSrpTestClient.publicA());
            case "PASSWORD_VERIFIER" -> CognitoSrpTestClient.proof(pool.getId(), name, WRONG, parameters);
            case "EMAIL_OTP", "SMS_OTP" -> Map.of("USERNAME", name, challenge + "_CODE", "wrong");
            default -> throw new AssertionError("asked for " + challenge);
        };
    }

    private static Map<?, ?> parametersOf(Map<String, Object> response) {
        return (Map<?, ?>) response.get("ChallengeParameters");
    }

    /** The challenge with its parameters, of which only the form is compared. */
    private static String described(Map<String, Object> response) {
        Map<String, String> parameters = new TreeMap<>();
        parametersOf(response).forEach((name, value) -> parameters.put((String) name, switch ((String) name) {
            case "CODE_DELIVERY_DELIVERY_MEDIUM" -> (String) value;
            case "CODE_DELIVERY_DESTINATION" -> ((String) value).replaceAll("[a-z0-9]", "x");
            default -> ((String) value).matches(UUID) ? "an ID" : "set";
        }));
        return response.get("ChallengeName") + " " + parameters + " " + response.get("AvailableChallenges");
    }

    private void pool(Map<String, Object> settings, String... factors) {
        Map<String, Object> request = new HashMap<>(settings);
        request.put("PoolName", "Choice");
        request.put("Policies", Map.of("SignInPolicy", Map.of("AllowedFirstAuthFactors", List.of(factors))));
        pool = service.createUserPool(request, "us-east-1");
        client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setExplicitAuthFlows(List.of("ALLOW_USER_AUTH"));
        client.setPreventUserExistenceErrors("ENABLED");
    }

    private void user(String username) {
        service.adminCreateUser(pool.getId(), username, Map.of("email", "alice@example.com", "email_verified", "true",
                "phone_number", "+12025550123", "phone_number_verified", "true"), null);
        service.adminSetUserPassword(pool.getId(), username, "Right1234!", true);
    }
}
