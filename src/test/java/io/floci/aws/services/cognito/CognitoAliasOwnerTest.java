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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    private final InMemoryStorage<String, UserPool> pools = new InMemoryStorage<>();
    private final InMemoryStorage<String, UserPoolClient> clients = new InMemoryStorage<>();
    private final AtomicReference<CountDownLatch> bothLook = new AtomicReference<>();
    private final InMemoryStorage<String, CognitoUser> users = new InMemoryStorage<>() {
        @Override
        public List<CognitoUser> scan(Predicate<String> keyFilter) {
            List<CognitoUser> found = super.scan(keyFilter);
            CountDownLatch looking = bothLook.get();
            if (looking != null) {
                // As they were at the look: the store hands out the users themselves.
                found = found.stream()
                        .map(user -> JacksonConfig.jsonMapper().convertValue(user, CognitoUser.class)).toList();
                looking.countDown();
                try {
                    looking.await(500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return found;
        }
    };
    private LambdaService lambda;
    private CognitoMessageDispatcher messages;
    private CognitoService service;
    private String poolId;
    private UserPoolClient client;
    private String sentCode;
    private boolean undeliverable;

    @BeforeEach
    void setUp() {
        lambda = mock(LambdaService.class);
        messages = inlineMock(CognitoMessageDispatcher.class);
        Answer<Void> send = invocation -> {
            if (undeliverable) {
                throw new IllegalStateException("mail unavailable");
            }
            sentCode = invocation.getArgument(3);
            return null;
        };
        doAnswer(send).when(messages).dispatch(any(), any(), any(), anyString(), any(), any());
        doAnswer(send).when(messages).dispatch(any(), any(), any(), anyString(), any(), any(), any(Supplier.class));
        service = serviceOnTheStores();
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

    @Test
    void ofTwoUsersWhoProveTheSameAddressAtOnceOneGetsTheAlias() throws Exception {
        for (String username : List.of("bob", "carol")) {
            service.adminCreateUser(poolId, username, Map.of("email", SHARED), "TempPass1!");
        }
        bothLook.set(new CountDownLatch(2));
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (Future<?> done : List.of(
                    executor.submit(() -> service.markAttributeVerified(poolId, "bob", "email", SHARED)),
                    executor.submit(() -> service.markAttributeVerified(poolId, "carol", "email", SHARED)))) {
                done.get();
            }
        }
        bothLook.set(null);

        assertEquals(1, Stream.of("bob", "carol")
                .filter(username -> "true".equals(attribute(username, "email_verified"))).count());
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

    /** "Alias values must be unique in a user pool", and a username counts among them. */
    @ParameterizedTest
    @CsvSource({"bobby", "bob", "BOBBY"})
    void aPreferredUsernameThatNamesAnotherUserIsRefused(String name) {
        pool(Map.of("AliasAttributes", List.of("preferred_username"),
                "UsernameConfiguration", Map.of("CaseSensitive", false)));
        service.adminCreateUser(poolId, "bob", Map.of("preferred_username", "bobby"), "TempPass1!");
        String token = tokenOfCarol();
        Map<String, String> taken = Map.of("preferred_username", name);

        AwsRefusals.assertRefused("AliasExistsException", 400, TAKEN,
                () -> service.updateUserAttributes(token, taken));
        AwsRefusals.assertRefused("AliasExistsException", 400, TAKEN,
                () -> service.adminUpdateUserAttributes(poolId, "carol", taken));
        AwsRefusals.assertRefused("UsernameExistsException", 400, "User account already exists",
                () -> service.adminCreateUser(poolId, "dave", taken, "TempPass1!", null, true));
        assertNull(attribute("carol", "preferred_username"));
        assertEquals("bob", service.adminGetUser(poolId, name).getUsername());

        service.updateUserAttributes(token, Map.of("preferred_username", "carol"));
        service.updateUserAttributes(token, Map.of("preferred_username", "caro"));
        assertEquals("carol", service.adminGetUser(poolId, "caro").getUsername());
    }

    @Test
    void anAnswerToNewPasswordRequiredTakesNoPreferredUsernameOfAnotherUser() {
        pool(Map.of("AliasAttributes", List.of("preferred_username")));
        service.adminCreateUser(poolId, "bob", Map.of("preferred_username", "bobby"), "TempPass1!");
        service.adminCreateUser(poolId, "carol", Map.of(), "TempPass1!");
        Map<String, Object> challenge = service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", "carol", "PASSWORD", "TempPass1!"));

        AwsRefusals.assertRefused("AliasExistsException", 400, TAKEN,
                () -> service.respondToAuthChallenge(client.getClientId(), "NEW_PASSWORD_REQUIRED",
                        (String) challenge.get("Session"), Map.of("USERNAME", "carol", "NEW_PASSWORD", PASSWORD,
                                "userAttributes.preferred_username", "bobby")));

        assertEquals("FORCE_CHANGE_PASSWORD", service.adminGetUser(poolId, "carol").getUserStatus());
        assertEquals("bob", service.adminGetUser(poolId, "bobby").getUsername());
    }

    @Test
    void aUsernameThatIsAnotherUsersPreferredUsernameIsTaken() {
        pool(Map.of("AliasAttributes", List.of("preferred_username")));
        service.adminCreateUser(poolId, "bob", Map.of("preferred_username", "bobby"), "TempPass1!");

        AwsRefusals.assertRefused("UsernameExistsException", 400, "User already exists",
                () -> service.signUp(client.getClientId(), "bobby", PASSWORD, Map.of(), Map.of(), Map.of()));
        AwsRefusals.assertRefused("UsernameExistsException", 400, "User account already exists",
                () -> service.adminCreateUser(poolId, "bobby", Map.of(), "TempPass1!"));
        assertEquals("bob", service.adminGetUser(poolId, "bobby").getUsername());
    }

    /** "They can't provide the value during registration." Where it is no alias it is any attribute. */
    @Test
    void signUpTakesNoPreferredUsernameWhereItIsAnAlias() {
        pool(Map.of("AliasAttributes", List.of("preferred_username")));
        Map<String, String> attributes = Map.of("preferred_username", "caro");

        AwsRefusals.assertRefused("InvalidParameterException", 400,
                "Preferred username cannot be provided for unconfirmed account, since user pool is configured for "
                        + "preferred username alias.",
                () -> service.signUp(client.getClientId(), "carol", PASSWORD, attributes, Map.of(), Map.of()));
        AwsRefusals.assertRefused("UserNotFoundException", 400, "User does not exist.",
                () -> service.adminGetUser(poolId, "carol"));

        pool(Map.of());
        service.signUp(client.getClientId(), "carol", PASSWORD, attributes, Map.of(), Map.of());
        service.signUp(client.getClientId(), "dave", PASSWORD, attributes, Map.of(), Map.of());
        assertEquals("caro", attribute("dave", "preferred_username"));
    }

    @Test
    void aUsersOwnNameIsNoOtherUsersPreferredUsername() {
        pool(Map.of("AliasAttributes", List.of("preferred_username")));
        Map<String, String> ownName = Map.of("preferred_username", "carol");

        service.adminCreateUser(poolId, "carol", ownName, "TempPass1!");
        service.adminUpdateUserAttributes(poolId, "carol", ownName);

        assertEquals("carol", service.adminGetUser(poolId, "carol").getUsername());
        assertEquals("carol", attribute("carol", "preferred_username"));
    }

    /** Users stored with one value between them before it had to be unique. */
    @Test
    void storedUsersWhoShareAPreferredUsernameKeepTheirOwnNames() {
        pool(Map.of("AliasAttributes", List.of("preferred_username")));
        for (String username : List.of("bob", "carol")) {
            service.adminCreateUser(poolId, username, Map.of("preferred_username", username + "by"), "TempPass1!");
            service.adminSetUserPassword(poolId, username, PASSWORD, true);
            CognitoUser stored = users.get(poolId + "::" + username).orElseThrow();
            stored.getAttributes().put("preferred_username", "shared");
            users.put(poolId + "::" + username, stored);
        }

        service = serviceOnTheStores();

        for (String username : List.of("bob", "carol")) {
            String token = tokenOf(username);
            assertEquals(username, service.getUser(token).get("Username"));
            service.updateUserAttributes(token, Map.of("name", username));
            assertEquals(username, attribute(username, "name"));
            assertEquals("shared", attribute(username, "preferred_username"));
        }
        service.adminUpdateUserAttributes(poolId, "carol", Map.of("preferred_username", "caro"));
        assertEquals("bob", service.adminGetUser(poolId, "shared").getUsername());
    }

    private CognitoService serviceOnTheStores() {
        return new CognitoService(
                pools, clients, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), users,
                new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566",
                new RegionResolver("us-east-1", "000000000000"),
                new CognitoTriggerInvoker(lambda, allowServiceCalls()), null,
                new VerificationCodeService(new InMemoryStorageFactory("000000000000"), Clock.systemUTC()), messages,
                null);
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
        return tokenOf("carol");
    }

    private String tokenOf(String username) {
        Map<?, ?> tokens = (Map<?, ?>) service.initiateAuth(client.getClientId(), "USER_PASSWORD_AUTH",
                Map.of("USERNAME", username, "PASSWORD", PASSWORD)).get("AuthenticationResult");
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
