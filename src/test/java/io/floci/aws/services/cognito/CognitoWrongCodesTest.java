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
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static io.floci.aws.services.cognito.CognitoWrongCodes.Operation.CONFIRM_FORGOT_PASSWORD;
import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** AWS allows a user a limited number of ConfirmForgotPassword, ConfirmSignUp and VerifyUserAttribute an hour. */
@ResourceLock(ParallelLocks.PORTS)
class CognitoWrongCodesTest {
    private static final String PASSWORD = "Right1234!";
    private static final String NEXT = "Next1234!";
    private static final AwsException WRONG_CODE = new AwsException("CodeMismatchException",
            "Invalid verification code provided, please try again.", 400);

    private MutableClock clock;
    private CognitoService service;
    private UserPool pool;
    private UserPoolClient client;
    private final AtomicReference<String> sentCode = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        CognitoMessageDispatcher messages = inlineMock(CognitoMessageDispatcher.class);
        Answer<Void> keepsCode = sent -> {
            sentCode.set(sent.getArgument(3));
            return null;
        };
        doAnswer(keepsCode).when(messages).dispatch(any(), any(), any(), anyString(), any(), any());
        doAnswer(keepsCode).when(messages).dispatch(any(), any(), any(), anyString(), any(), any(),
                ArgumentMatchers.<Supplier<String>>any());
        service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                AccountAwareStorageBackend.inMemory("000000000000"), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", new RegionResolver("us-east-1", "000000000000"),
                new CognitoTriggerInvoker(mock(LambdaService.class), allowServiceCalls()), mock(AcmService.class),
                new VerificationCodeService(new InMemoryStorageFactory("000000000000"), clock), messages, null, clock);
        pool = service.createUserPool(Map.of("PoolName", "Codes", "AutoVerifiedAttributes", List.of("email")),
                "us-east-1");
        client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"));
        client.setPreventUserExistenceErrors("ENABLED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"nora", "nobody"})
    void noResetCodeIsTakenAfterTwentyWrongOnesHoweverManyWereSent(String username) {
        confirmedUser("nora");
        for (int sent = 0; sent < 4; sent++) {
            requestReset(username);
            for (int guess = 0; guess < 5; guess++) {
                assertWrongCode(() -> reset(username, "wrong"));
            }
        }
        requestReset(username);

        assertLimited(() -> reset(username, "wrong"));
        assertLimited(() -> reset(username, sentCode.get()));
    }

    @Test
    void theRightResetCodeIsTakenOnceTheFirstWrongOneIsAnHourOld() {
        confirmedUser("nora");
        confirmedUser("dora");
        requestReset("nora");
        assertWrongCode(() -> reset("nora", "wrong"));
        clock.advance(Duration.ofMinutes(30));
        for (int guess = 1; guess < 20; guess++) {
            requestReset("nora");
            assertWrongCode(() -> reset("nora", "wrong"));
        }
        clock.advance(Duration.ofMinutes(29));
        assertLimited(() -> reset("nora", sentCode.get()));
        requestReset("dora");
        reset("dora", sentCode.get());

        clock.advance(Duration.ofMinutes(1));
        requestReset("nora");
        assertWrongCode(() -> reset("nora", "wrong"));
        assertLimited(() -> reset("nora", sentCode.get()));
        clock.advance(Duration.ofMinutes(30));
        requestReset("nora");
        reset("nora", sentCode.get());
    }

    @Test
    void rightCodesDoNotCount() {
        confirmedUser("nora");
        for (int request = 0; request < 25; request++) {
            requestReset("nora");
            assertRefused("InvalidPasswordException", 400,
                    "Password does not conform to policy: Password not long enough", () ->
                            service.confirmForgotPassword(client.getClientId(), "nora", sentCode.get(), "weak"));
            reset("nora", sentCode.get());
        }
        requestReset("nora");
        assertWrongCode(() -> reset("nora", "wrong"));
    }

    /** The answers AWS's evaluation suite records for a user who was sent no code. */
    @Test
    void aSignUpWithoutACodeEndsInTheRecordedRefusal() {
        service.signUp(client.getClientId(), "nora", PASSWORD, Map.of(), Map.of(), Map.of());
        for (int guess = 0; guess < 5; guess++) {
            assertRefused("ExpiredCodeException", 400, "Invalid code provided, please request a code again.",
                    () -> confirm("nora", "0000000"));
        }
        assertAttemptsSpent(() -> confirm("nora", "0000000"));
        assertAttemptsSpent(() -> confirm("nora", "0000000"));

        service.signUp(client.getClientId(), "dora", PASSWORD, Map.of(), Map.of(), Map.of());
        assertRefused("ExpiredCodeException", 400, "Invalid code provided, please request a code again.",
                () -> confirm("dora", "0000000"));
        service.adminConfirmSignUp(pool.getId(), "nora");
        assertEquals("CONFIRMED", service.adminGetUser(pool.getId(), "nora").getUserStatus());
    }

    @Test
    void aSentSignUpCodeIsSpentAfterFiveWrongOnesAndTheUserLimitedAfterFifteen() {
        service.signUp(client.getClientId(), "nora", PASSWORD, Map.of("email", "nora@example.com"),
                Map.of(), Map.of());
        for (int guess = 0; guess < 5; guess++) {
            assertWrongCode(() -> confirm("nora", "wrong"));
        }
        assertAttemptsSpent(() -> confirm("nora", sentCode.get()));
        for (int guess = 6; guess < 15; guess++) {
            service.resendConfirmationCode(client.getClientId(), "nora");
            assertWrongCode(() -> confirm("nora", "wrong"));
        }
        service.resendConfirmationCode(client.getClientId(), "nora");
        assertLimited(() -> confirm("nora", sentCode.get()));

        clock.advance(Duration.ofHours(1));
        confirm("nora", sentCode.get());
    }

    @Test
    void anAttributeCodeIsRefusedAfterFifteenWrongOnesForEitherAttribute() {
        confirmedUser("nora");
        service.adminUpdateUserAttributes(pool.getId(), "nora", Map.of("phone_number", "+15555550100"));
        String token = accessToken("nora");
        for (int guess = 0; guess < 15; guess++) {
            String attribute = guess % 2 == 0 ? "email" : "phone_number";
            service.getUserAttributeVerificationCode(token, attribute);
            assertWrongCode(() -> service.verifyUserAttribute(token, attribute, "wrong"));
        }
        service.getUserAttributeVerificationCode(token, "email");
        assertLimited(() -> service.verifyUserAttribute(token, "email", sentCode.get()));
        // Each operation has its own quota.
        requestReset("nora");
        reset("nora", sentCode.get());

        clock.advance(Duration.ofHours(1));
        String later = accessToken("nora", NEXT);
        service.getUserAttributeVerificationCode(later, "email");
        service.verifyUserAttribute(later, "email", sentCode.get());
    }

    /** Each redemption starts the next before it is refused, as requests made at once do. */
    @Test
    void codesPresentedAtOnceKeepTheLimitTogether() {
        CognitoWrongCodes codes = new CognitoWrongCodes(clock);

        assertLimited(() -> redeemAtOnce(codes, 21));
        assertWrongCode(() -> redeemAtOnce(codes, 20));
        assertEquals(20, codes.count(CONFIRM_FORGOT_PASSWORD, "pool", "nora"));
        assertLimited(() -> redeemAtOnce(codes, 1));
    }

    private static void redeemAtOnce(CognitoWrongCodes codes, int requests) {
        codes.redeem(CONFIRM_FORGOT_PASSWORD, "pool", "nora", () -> {
            if (requests > 1) {
                redeemAtOnce(codes, requests - 1);
            }
            throw WRONG_CODE;
        });
    }

    @Test
    void madeUpNamesNeitherPileUpNorPushAUsersCountOut() {
        CognitoWrongCodes codes = new CognitoWrongCodes(clock);
        for (int guess = 0; guess < 20; guess++) {
            assertWrongCode(() -> redeemAtOnce(codes, 1));
            assertWrongCode(() -> redeemOfUnknownUser(codes, "nobody"));
        }
        assertLimited(() -> redeemOfUnknownUser(codes, "nobody"));

        for (int name = 0; name < CognitoWrongCodes.MAX_UNKNOWN_USERS; name++) {
            String username = "nobody" + name;
            assertWrongCode(() -> redeemOfUnknownUser(codes, username));
        }
        assertWrongCode(() -> redeemOfUnknownUser(codes, "nobody"));
        assertLimited(() -> redeemAtOnce(codes, 1));
    }

    private static void redeemOfUnknownUser(CognitoWrongCodes codes, String username) {
        codes.redeemOfUnknownUser(CONFIRM_FORGOT_PASSWORD, "pool", username, () -> {
            throw WRONG_CODE;
        });
    }

    private void confirmedUser(String username) {
        service.adminCreateUser(pool.getId(), username,
                Map.of("email", username + "@example.com", "email_verified", "true"), "Invited1!");
        service.adminSetUserPassword(pool.getId(), username, PASSWORD, true);
    }

    private String accessToken(String username) {
        return accessToken(username, PASSWORD);
    }

    @SuppressWarnings("unchecked")
    private String accessToken(String username, String password) {
        Map<String, Object> answer = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", username, "PASSWORD", password));
        return (String) ((Map<String, Object>) answer.get("AuthenticationResult")).get("AccessToken");
    }

    private void requestReset(String username) {
        service.forgotPassword(client.getClientId(), username, Map.of());
    }

    private void reset(String username, String code) {
        service.confirmForgotPassword(client.getClientId(), username, code == null ? "none" : code, NEXT);
    }

    private void confirm(String username, String code) {
        service.confirmSignUp(client.getClientId(), username, code);
    }

    private static void assertWrongCode(Runnable call) {
        assertRefused("CodeMismatchException", 400, "Invalid verification code provided, please try again.",
                call::run);
    }

    private static void assertAttemptsSpent(Runnable call) {
        assertRefused("CodeMismatchException", 400,
                "Exceed max confirmation code attempts. Please resend confirmation code and retry.", call::run);
    }

    private static void assertLimited(Runnable call) {
        assertRefused("LimitExceededException", 400, "Attempt limit exceeded, please try after some time.",
                call::run);
    }
}
