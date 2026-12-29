package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.verification.CognitoMessageDispatcher;
import io.floci.aws.services.cognito.verification.VerificationCodeService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.stubbing.Answer;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An email address or phone number that is an alias names one user, the last who verified it: "only the last user who
 * has verified the attribute can sign in with it".
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoAliasOwnerTest {
    private static final String SHARED = "shared@example.com";
    private static final String PASSWORD = "Perm1234!";
    private static final String FUNCTION = "pre-sign-up";
    private static final String TAKEN = "User account already exists for the alias.";

    private LambdaService lambda;
    private CognitoService service;
    private String poolId;
    private UserPoolClient client;
    private String sentCode;
    private boolean undeliverable;

    @BeforeEach
    void setUp() {
        lambda = mock(LambdaService.class);
        CognitoMessageDispatcher messages = inlineMock(CognitoMessageDispatcher.class);
        Answer<Void> send = invocation -> {
            if (undeliverable) {
                throw new IllegalStateException("mail unavailable");
            }
            sentCode = invocation.getArgument(3);
            return null;
        };
        doAnswer(send).when(messages).dispatch(any(), any(), any(), anyString(), any(), any());
        doAnswer(send).when(messages).dispatch(any(), any(), any(), anyString(), any(), any(), any(Supplier.class));
        service = new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566",
                new RegionResolver("us-east-1", "000000000000"),
                new CognitoTriggerInvoker(lambda, allowServiceCalls()), null,
                new VerificationCodeService(new InMemoryStorageFactory("000000000000"), Clock.systemUTC()), messages,
                null);
        pool(Map.of("AliasAttributes", List.of("email"), "AutoVerifiedAttributes", List.of("email")));
    }

    @ParameterizedTest
    @CsvSource({"email, shared@example.com", "phone_number, +12025550123"})
    void adminCreateUserTakesAnAliasOnlyWithForceAliasCreation(String attribute, String contact) {
        pool(Map.of("AliasAttributes", List.of(attribute)));
        Map<String, String> verified = Map.of(attribute, contact, attribute + "_verified", "true");
        service.adminCreateUser(poolId, "bob", verified, "TempPass1!");

        AwsRefusals.assertRefused("UsernameExistsException", 400, "User account already exists",
                () -> service.adminCreateUser(poolId, "carol", verified, "TempPass1!"));
        AwsRefusals.assertRefused("UserNotFoundException", 400, "User does not exist.",
                () -> service.adminGetUser(poolId, "carol"));
        assertEquals("bob", service.adminGetUser(poolId, contact).getUsername());

        service.adminCreateUser(poolId, "carol", verified, "TempPass1!", null, true);

        assertEquals("carol", service.adminGetUser(poolId, contact).getUsername());
        assertEquals(contact, attribute("bob", attribute));
        assertEquals("false", attribute("bob", attribute + "_verified"));
    }

    @Test
    void anAddressNobodyVerifiedTakesNoAlias() {
        bobHoldsTheAddress();

        service.adminCreateUser(poolId, "carol", Map.of("email", SHARED), "TempPass1!");
        service.adminUpdateUserAttributes(poolId, "carol", Map.of("name", "Carol"));

        assertEquals("bob", service.adminGetUser(poolId, SHARED).getUsername());
        assertEquals("true", attribute("bob", "email_verified"));
    }

    @Test
    void adminUpdateUserAttributesMovesTheAliasItVerifies() {
        bobHoldsTheAddress();
        service.adminCreateUser(poolId, "carol", Map.of("email", SHARED), "TempPass1!");

        service.adminUpdateUserAttributes(poolId, "carol", Map.of("email_verified", "true"));

        assertEquals("carol", service.adminGetUser(poolId, SHARED).getUsername());
        assertEquals("false", attribute("bob", "email_verified"));
        service.adminUpdateUserAttributes(poolId, "bob", Map.of("name", "Bob"));
        assertEquals("carol", service.adminGetUser(poolId, SHARED).getUsername());
    }

    @Test
    void anUpdateTakesTheAddressUnverifiedAndItsCodeMovesTheAlias() {
        bobHoldsTheAddress();
        String token = tokenOfCarol();

        service.updateUserAttributes(token, Map.of("email", SHARED));

        assertEquals("false", attribute("carol", "email_verified"));
        assertEquals("bob", service.adminGetUser(poolId, SHARED).getUsername());
        AwsRefusals.assertRefused("CodeMismatchException", 400,
                "Invalid verification code provided, please try again.",
                () -> service.verifyUserAttribute(token, "email", wrongCode()));
        assertEquals("bob", service.adminGetUser(poolId, SHARED).getUsername());

        service.verifyUserAttribute(token, "email", sentCode);

        assertEquals("carol", service.adminGetUser(poolId, SHARED).getUsername());
        assertEquals("false", attribute("bob", "email_verified"));
    }

    /** The code is checked first, so the refusal tells only its holder that somebody has the address. */
    @Test
    void anAddressHeldBackUntilItIsVerifiedDoesNotTakeAnAlias() {
        pool(Map.of("AliasAttributes", List.of("email"), "AutoVerifiedAttributes", List.of("email"),
                "UserAttributeUpdateSettings", Map.of("AttributesRequireVerificationBeforeUpdate", List.of("email"))));
        bobHoldsTheAddress();
        String token = tokenOfCarol();
        service.updateUserAttributes(token, Map.of("email", SHARED));

        AwsRefusals.assertRefused("CodeMismatchException", 400,
                "Invalid verification code provided, please try again.",
                () -> service.verifyUserAttribute(token, "email", wrongCode()));
        AwsRefusals.assertRefused("AliasExistsException", 400, TAKEN,
                () -> service.verifyUserAttribute(token, "email", sentCode));
        assertEquals("carol@example.com", attribute("carol", "email"));
        assertEquals("true", attribute("carol", "email_verified"));
        assertEquals("bob", service.adminGetUser(poolId, SHARED).getUsername());

        service.adminDeleteUser(poolId, "bob");
        service.verifyUserAttribute(token, "email", sentCode);
        assertEquals("carol", service.adminGetUser(poolId, SHARED).getUsername());
    }

    @Test
    void confirmSignUpTakesAnAliasOnlyWithForceAliasCreation() {
        bobHoldsTheAddress();
        signUpCarol();

        AwsRefusals.assertRefused("CodeMismatchException", 400,
                "Invalid verification code provided, please try again.",
                () -> service.confirmSignUp(client.getClientId(), "carol", wrongCode(), true, Map.of()));
        AwsRefusals.assertRefused("AliasExistsException", 400, TAKEN,
                () -> service.confirmSignUp(client.getClientId(), "carol", sentCode, false, Map.of()));
        assertEquals("UNCONFIRMED", service.adminGetUser(poolId, "carol").getUserStatus());
        assertEquals("bob", service.adminGetUser(poolId, SHARED).getUsername());

        service.confirmSignUp(client.getClientId(), "carol", sentCode, true, Map.of());

        assertEquals("CONFIRMED", service.adminGetUser(poolId, "carol").getUserStatus());
        assertEquals("carol", service.adminGetUser(poolId, SHARED).getUsername());
        assertEquals("false", attribute("bob", "email_verified"));
    }

    /** "If an alias with that email address already exists, the alias is moved to the new user". */
    @Test
    void aSignUpItsFunctionVerifiesTakesTheAlias() {
        poolWhoseFunctionVerifiesTheAddress(true);
        bobHoldsTheAddress();

        signUpCarol();

        assertEquals("carol", service.adminGetUser(poolId, SHARED).getUsername());
        assertEquals("false", attribute("bob", "email_verified"));
    }

    @Test
    void aSignUpTakenBackGivesTheAliasBack() {
        poolWhoseFunctionVerifiesTheAddress(false);
        bobHoldsTheAddress();
        undeliverable = true;

        AwsRefusals.assertRefused("CodeDeliveryFailureException", 400, "Failed to deliver the message.",
                this::signUpCarol);

        assertEquals("bob", service.adminGetUser(poolId, SHARED).getUsername());
        assertEquals("true", attribute("bob", "email_verified"));
    }

    private void pool(Map<String, Object> settings) {
        Map<String, Object> request = new HashMap<>(settings);
        request.put("PoolName", "alias-pool");
        UserPool pool = service.createUserPool(request, "us-east-1");
        poolId = pool.getId();
        client = service.createUserPoolClient(poolId, "client", false, false, List.of(), List.of(), null, List.of(),
                null, List.of("ALLOW_USER_PASSWORD_AUTH"), null, null, List.of(), null, List.of(), null, null, null,
                List.of(), null, null);
    }

    private void poolWhoseFunctionVerifiesTheAddress(boolean confirms) {
        pool(Map.of("AliasAttributes", List.of("email"), "AutoVerifiedAttributes", List.of("email"),
                "LambdaConfig", Map.of("PreSignUp", FUNCTION)));
        when(lambda.invoke(anyString(), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, JacksonConfig.jsonMapper().writeValueAsBytes(
                        Map.of("response", Map.of("autoVerifyEmail", true, "autoConfirmUser", confirms))), null,
                        "request"));
    }

    private void bobHoldsTheAddress() {
        service.adminCreateUser(poolId, "bob", Map.of("email", SHARED, "email_verified", "true"), "TempPass1!");
    }

    private void signUpCarol() {
        service.signUp(client.getClientId(), "carol", PASSWORD, Map.of("email", SHARED), Map.of(), Map.of());
    }

    private String tokenOfCarol() {
        service.adminCreateUser(poolId, "carol", Map.of("email", "carol@example.com", "email_verified", "true"),
                "TempPass1!");
        service.adminSetUserPassword(poolId, "carol", PASSWORD, true);
        Map<?, ?> tokens = (Map<?, ?>) service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "carol", "PASSWORD", PASSWORD)).get("AuthenticationResult");
        return (String) tokens.get("AccessToken");
    }

    private String attribute(String username, String name) {
        CognitoUser user = service.adminGetUser(poolId, username);
        return user.getAttributes().get(name);
    }

    private String wrongCode() {
        String wrong = "000000".equals(sentCode) ? "111111" : "000000";
        return wrong;
    }
}
