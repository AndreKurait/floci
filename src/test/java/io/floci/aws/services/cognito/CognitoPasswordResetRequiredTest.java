package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.VerificationCode;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Once an administrator has reset a user's password, the tokens the user has and the sign-ins that are open are good
 * for nothing until there is a password again. The tokens are not revoked: they go on from there.
 */
@ResourceLock(ParallelLocks.PORTS)
class CognitoPasswordResetRequiredTest {
    private static final String USERNAME = "alice";
    private static final String PASSWORD = "Pass1234!";
    private static final String RESET = "Password reset required for the user";
    private static final String TRIGGER = "arn:aws:lambda:us-east-1:000000000000:function:trigger";

    private CognitoService service;
    private LambdaService lambda;
    private MutableClock clock;
    private UserPool pool;
    private UserPoolClient client;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        lambda = mock(LambdaService.class);
        VerificationCodeService codes = inlineMock(VerificationCodeService.class);
        when(codes.issueTrackedFor(any(), any(), eq(VerificationCode.Purpose.PASSWORD_RESET), any(), any()))
                .thenReturn(new VerificationCodeService.IssuedCode("123456", "hash"));
        service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", "cloudfront.net", new RegionResolver("us-east-1", "000000000000"),
                new CognitoTriggerInvoker(lambda, allowServiceCalls()), mock(AcmService.class), codes,
                inlineMock(CognitoMessageDispatcher.class), null, clock);
        pool = service.createUserPool(Map.of("PoolName", "PasswordReset", "LambdaConfig", Map.of(
                "DefineAuthChallenge", TRIGGER, "CreateAuthChallenge", TRIGGER,
                "VerifyAuthChallengeResponse", TRIGGER)), "us-east-1");
        client = service.createUserPoolClient(pool.getId(), "app", false, false, List.of(), List.of());
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH", "ALLOW_USER_SRP_AUTH", "ALLOW_USER_AUTH",
                "ALLOW_CUSTOM_AUTH", "ALLOW_REFRESH_TOKEN_AUTH"));
        service.adminCreateUser(pool.getId(), USERNAME,
                Map.of("email", "alice@example.com", "email_verified", "true"), null);
        setPassword();
    }

    @Test
    void anAccessTokenIsRefusedUntilAPasswordIsSet() {
        String token = (String) signIn().get("AccessToken");
        reset();
        for (Executable call : List.<Executable>of(
                () -> service.getUser(token),
                () -> service.changePassword(token, PASSWORD, "Next1234!"),
                () -> service.deleteUser(token),
                () -> service.globalSignOut(token))) {
            assertRefused("PasswordResetRequiredException", 400, RESET, call);
        }
        setPassword();
        assertEquals(USERNAME, service.getUser(token).get("Username"));
    }

    @Test
    void aRefreshTokenIsRefusedUntilAPasswordIsSet() {
        String token = (String) signIn().get("RefreshToken");
        String clientId = client.getClientId();
        reset();
        assertRefused("InvalidParameterException", 400, RESET,
                () -> service.getTokensFromRefreshToken(clientId, token));
        assertRefused("PasswordResetRequiredException", 400, RESET,
                () -> service.initiateAuth(clientId, "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", token)));
        assertRefused("PasswordResetRequiredException", 400, RESET, () -> service.adminInitiateAuth(pool.getId(),
                clientId, "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", token)));
        setPassword();
        assertNotNull(service.getTokensFromRefreshToken(clientId, token).get("AuthenticationResult"));
        assertNotNull(service.initiateAuth(clientId, "REFRESH_TOKEN_AUTH", Map.of("REFRESH_TOKEN", token))
                .get("AuthenticationResult"));
    }

    /** The user's own state is told before the token's, and a disabled user as disabled first. */
    @Test
    void theResetIsToldBeforeARevocationAndAfterADisabledUser() {
        Map<?, ?> tokens = signIn();
        String access = (String) tokens.get("AccessToken");
        String refresh = (String) tokens.get("RefreshToken");
        service.revokeToken(client.getClientId(), refresh, null);
        reset();
        assertRefused("PasswordResetRequiredException", 400, RESET, () -> service.getUser(access));
        assertRefused("InvalidParameterException", 400, RESET,
                () -> service.getTokensFromRefreshToken(client.getClientId(), refresh));
        service.adminDisableUser(pool.getId(), USERNAME);
        assertRefused("NotAuthorizedException", 400, "User is disabled.", () -> service.getUser(access));
        assertRefused("NotAuthorizedException", 400, "User is disabled.",
                () -> service.getTokensFromRefreshToken(client.getClientId(), refresh));
    }

    @Test
    void anSrpSignInThatWasOpenIsNotFinished() throws Exception {
        String clientId = client.getClientId();
        Map<String, Object> started = service.initiateAuth(clientId, "USER_SRP_AUTH",
                Map.of("USERNAME", USERNAME, "SRP_A", CognitoSrpTestClient.publicA()));
        Map<String, String> proof = CognitoSrpTestClient.proof(pool.getId(), USERNAME, PASSWORD,
                (Map<?, ?>) started.get("ChallengeParameters"));
        reset();
        assertRefused("PasswordResetRequiredException", 400, RESET, () -> service.respondToAuthChallenge(clientId,
                "PASSWORD_VERIFIER", (String) started.get("Session"), proof));
    }

    @Test
    void aChoiceOfThePasswordThatWasOpenIsNotFinished() {
        String clientId = client.getClientId();
        Map<String, Object> started = service.initiateAuth(clientId, "USER_AUTH", Map.of("USERNAME", USERNAME));
        assertEquals("SELECT_CHALLENGE", started.get("ChallengeName"));
        reset();
        assertRefused("PasswordResetRequiredException", 400, RESET, () -> service.respondToAuthChallenge(clientId,
                "SELECT_CHALLENGE", (String) started.get("Session"),
                Map.of("USERNAME", USERNAME, "ANSWER", "PASSWORD", "PASSWORD", PASSWORD)));
    }

    @Test
    void anInvitationThatWasOpenSetsNoPassword() {
        String clientId = client.getClientId();
        service.adminSetUserPassword(pool.getId(), USERNAME, "Temp1234!", false);
        Map<String, Object> started = service.initiateAuth(clientId, "USER_PASSWORD_AUTH",
                Map.of("USERNAME", USERNAME, "PASSWORD", "Temp1234!"));
        assertEquals("NEW_PASSWORD_REQUIRED", started.get("ChallengeName"));
        setPassword();
        reset();
        assertRefused("PasswordResetRequiredException", 400, RESET, () -> service.respondToAuthChallenge(clientId,
                "NEW_PASSWORD_REQUIRED", (String) started.get("Session"),
                Map.of("USERNAME", USERNAME, "NEW_PASSWORD", "Next1234!")));
        assertEquals("RESET_REQUIRED", service.adminGetUser(pool.getId(), USERNAME).getUserStatus());
    }

    @Test
    void aCustomSignInThatWasOpenIsNotFinished() {
        String clientId = client.getClientId();
        when(lambda.invoke(anyString(), eq(TRIGGER), any(byte[].class), any())).thenAnswer(call -> {
            JsonNode event = JacksonConfig.jsonMapper().readTree((byte[]) call.getArgument(2));
            Map<String, Object> answer = switch (event.path("triggerSource").asString()) {
                case "DefineAuthChallenge_Authentication" -> event.path("request").path("session").isEmpty()
                        ? Map.of("challengeName", "CUSTOM_CHALLENGE") : Map.of("issueTokens", true);
                case "VerifyAuthChallengeResponse_Authentication" -> Map.of("answerCorrect", true);
                default -> Map.of();
            };
            return new InvokeResult(200, null,
                    JacksonConfig.jsonMapper().writeValueAsBytes(Map.of("response", answer)), null, "request");
        });
        Map<String, String> answer = Map.of("USERNAME", USERNAME, "ANSWER", "blue");
        assertNotNull(service.respondToAuthChallenge(clientId, "CUSTOM_CHALLENGE", customSignIn(), answer)
                .get("AuthenticationResult"));

        String open = customSignIn();
        reset();
        assertRefused("PasswordResetRequiredException", 400, RESET,
                () -> service.respondToAuthChallenge(clientId, "CUSTOM_CHALLENGE", open, answer));
    }

    private String customSignIn() {
        Map<String, Object> started = service.initiateAuth(client.getClientId(), "CUSTOM_AUTH",
                Map.of("USERNAME", USERNAME));
        assertEquals("CUSTOM_CHALLENGE", started.get("ChallengeName"));
        return (String) started.get("Session");
    }

    private Map<?, ?> signIn() {
        return (Map<?, ?>) service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", USERNAME, "PASSWORD", PASSWORD)).get("AuthenticationResult");
    }

    private void setPassword() {
        service.adminSetUserPassword(pool.getId(), USERNAME, PASSWORD, true);
    }

    private void reset() {
        service.adminResetUserPassword(pool.getId(), USERNAME);
        assertEquals("RESET_REQUIRED", service.adminGetUser(pool.getId(), USERNAME).getUserStatus());
    }
}
