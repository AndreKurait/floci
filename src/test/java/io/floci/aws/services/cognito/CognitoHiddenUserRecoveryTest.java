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
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentMatchers;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** Password recovery and sign-up confirmation on an app client with {@code PreventUserExistenceErrors}. */
@ResourceLock(ParallelLocks.PORTS)
class CognitoHiddenUserRecoveryTest {
    private static final String NEXT = "Next1234!";

    private MutableClock clock;
    private CognitoService service;
    private UserPool pool;
    private UserPoolClient client;
    private final AtomicReference<String> sentCode = new AtomicReference<>();

    enum Kind { VERIFIED, UNVERIFIED, WITHOUT_ADDRESS, DISABLED, DISABLED_UNVERIFIED, DISABLED_INVITED }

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
        pool = service.createUserPool(Map.of("PoolName", "Recovery"), "us-east-1");
        client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setPreventUserExistenceErrors("ENABLED");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void everyUserIsAnsweredAsAMadeUpOne(Kind kind) {
        user("nora", kind);

        assertEquals(recovery("nobody"), recovery("nora"));
    }

    /** AWS's quotas allow a user several requests an hour, and its answer to a made-up user's repeat is recorded. */
    @Test
    void aSecondRequestIsTakenAtOnceAndItsCodeCounts() {
        user("nora", Kind.VERIFIED);
        service.forgotPassword(client.getClientId(), "nora", Map.of());
        String first = sentCode.get();
        service.forgotPassword(client.getClientId(), "nora", Map.of());
        String second = sentCode.get();

        assertRefused("CodeMismatchException", 400, "Invalid verification code provided, please try again.",
                () -> confirm("nora", first.equals(second) ? "none" : first));
        confirm("nora", second);
    }

    @Test
    void aUserDisabledAfterTheRequestIsRefusedTheRightCode() {
        user("nora", Kind.VERIFIED);
        service.forgotPassword(client.getClientId(), "nora", Map.of());
        service.adminDisableUser(pool.getId(), "nora");

        assertRefused("CodeMismatchException", 400, "Invalid verification code provided, please try again.",
                () -> confirm("nora", sentCode.get()));
        service.adminEnableUser(pool.getId(), "nora");
        confirm("nora", sentCode.get());
    }

    @Test
    void anExpiredCodeIsAnsweredAsAMadeUpUsersOnceTheUserIsDisabled() {
        user("nora", Kind.VERIFIED);
        for (String username : List.of("nora", "nobody")) {
            service.forgotPassword(client.getClientId(), username, Map.of());
        }
        service.adminDisableUser(pool.getId(), "nora");
        clock.advance(Duration.ofMinutes(61));

        for (String username : List.of("nobody", "nora")) {
            assertRefused("ExpiredCodeException", 400, "Invalid code provided, please request a code again.",
                    () -> confirm(username, "wrong"));
        }
        // The two walks below come one after the other, so the wrong codes above count for neither.
        clock.advance(Duration.ofHours(1));
        assertEquals(recovery("nobody"), recovery("nora"));
    }

    @Test
    void onlyAnEnabledUserWithAVerifiedAddressIsSentACode() {
        for (Kind kind : Kind.values()) {
            if (kind != Kind.VERIFIED) {
                user(kind.name(), kind);
                service.forgotPassword(client.getClientId(), kind.name(), Map.of());
                assertNull(sentCode.get(), kind.name());
            }
        }
    }

    @Test
    void aClientThatReportsUnknownUsersReportsTheMissingAddressToo() {
        client.setPreventUserExistenceErrors("LEGACY");
        user("nora", Kind.UNVERIFIED);
        user("dora", Kind.DISABLED);

        assertRefused("InvalidParameterException", 400,
                "Cannot reset password for the user as there is no registered/verified email or phone_number",
                () -> service.forgotPassword(client.getClientId(), "nora", Map.of()));
        service.forgotPassword(client.getClientId(), "dora", Map.of());
        confirm("dora", sentCode.get());
    }

    @ParameterizedTest
    @CsvSource({"email, nobody", "email, nobody@example.com", "email, +15555550111", "phone_number, nobody",
            "phone_number, nobody@example.com", "phone_number, +15555550111"})
    void aResentSignUpCodeIsReportedForAMadeUpUserToo(String verified, String username) {
        signUpPool(List.of(verified));
        signUp("nora");
        Map<String, String> sent = service.resendConfirmationCode(client.getClientId(), "nora");
        sentCode.set(null);

        Map<String, String> simulated = service.resendConfirmationCode(client.getClientId(), username);

        assertEquals(sent.keySet(), simulated.keySet());
        assertEquals(sent.get("AttributeName"), simulated.get("AttributeName"));
        assertEquals(sent.get("DeliveryMedium"), simulated.get("DeliveryMedium"));
        assertTrue(simulated.get("Destination").matches("email".equals(verified) ? "[a-z]\\*\\*\\*@[a-z]\\*\\*\\*"
                : "\\+\\*{7}[0-9]{4}"), simulated.get("Destination"));
        assertEquals(simulated, service.resendConfirmationCode(client.getClientId(), username));
        assertNull(sentCode.get());
    }

    @Test
    void aDisabledUserIsResentNoSignUpCode() {
        signUpPool(List.of("email"));
        signUp("nora");
        String code = sentCode.getAndSet(null);
        service.adminDisableUser(pool.getId(), "nora");

        assertEquals("email", service.resendConfirmationCode(client.getClientId(), "nora").get("AttributeName"));
        assertNull(sentCode.get());
        service.adminEnableUser(pool.getId(), "nora");
        service.confirmSignUp(client.getClientId(), "nora", code);
    }

    @Test
    void aPoolThatVerifiesNothingRefusesToResendForAMadeUpUserToo() {
        signUp("nora");
        for (String username : List.of("nora", "nobody")) {
            assertRefused("NotAuthorizedException", 400, "Cannot resend codes. Auto verification not turned on.",
                    () -> service.resendConfirmationCode(client.getClientId(), username));
        }
    }

    @Test
    void onlyAClientThatReportsUnknownUsersDoesSoWhenASignUpIsConfirmed() {
        signUpPool(List.of("email"));
        assertRefused("NotAuthorizedException", 400, "Username/client id combination not found.",
                () -> service.confirmSignUp(client.getClientId(), "nobody", "123456"));

        client.setPreventUserExistenceErrors("LEGACY");
        assertRefused("UserNotFoundException", 400, "Username/client id combination not found.",
                () -> service.confirmSignUp(client.getClientId(), "nobody", "123456"));
        assertRefused("UserNotFoundException", 400, "Username/client id combination not found.",
                () -> service.resendConfirmationCode(client.getClientId(), "nobody"));
    }

    private void signUpPool(List<String> autoVerifiedAttributes) {
        pool = service.createUserPool(Map.of("PoolName", "Sign-up", "AutoVerifiedAttributes", autoVerifiedAttributes),
                "us-east-1");
        client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setPreventUserExistenceErrors("ENABLED");
    }

    private void signUp(String username) {
        service.signUp(client.getClientId(), username, "Right1234!",
                Map.of("email", "nora@example.com", "phone_number", "+15555550100"), Map.of(), Map.of());
    }

    /** What {@code username} is answered by a caller who has no code: before a request, after one, and after two. */
    private List<String> recovery(String username) {
        List<String> trail = new ArrayList<>();
        trail.add(guessed(username));
        for (int request = 0; request < 3; request++) {
            trail.add(requested(username));
            trail.add(requested(username));
            for (int guess = 0; guess < 12; guess++) {
                trail.add(guessed(username));
            }
            clock.advance(Duration.ofMinutes(request == 1 ? 61 : 1));
            trail.add(guessed(username));
        }
        return trail;
    }

    private String requested(String username) {
        try {
            Map<String, Object> delivery = service.forgotPassword(client.getClientId(), username, Map.of());
            return delivery.get("AttributeName") + " " + delivery.get("DeliveryMedium") + " "
                    + ((String) delivery.get("Destination")).replaceAll("@[a-z]", "@x");
        } catch (AwsException refusal) {
            return refusal.getErrorCode() + ": " + refusal.getMessage();
        }
    }

    private String guessed(String username) {
        try {
            confirm(username, "wrong");
            return "confirmed";
        } catch (AwsException refusal) {
            return refusal.getErrorCode() + ": " + refusal.getMessage();
        }
    }

    private void confirm(String username, String code) {
        service.confirmForgotPassword(client.getClientId(), username, code, NEXT);
    }

    private void user(String username, Kind kind) {
        boolean verified = kind == Kind.VERIFIED || kind == Kind.DISABLED || kind == Kind.DISABLED_INVITED;
        service.adminCreateUser(pool.getId(), username, kind == Kind.WITHOUT_ADDRESS ? Map.of()
                : Map.of("email", "nora@example.com", "email_verified", Boolean.toString(verified)), "Invited1!");
        if (kind != Kind.DISABLED_INVITED) {
            service.adminSetUserPassword(pool.getId(), username, "Right1234!", true);
        }
        if (kind.name().startsWith("DISABLED")) {
            service.adminDisableUser(pool.getId(), username);
        }
        sentCode.set(null);
    }
}
