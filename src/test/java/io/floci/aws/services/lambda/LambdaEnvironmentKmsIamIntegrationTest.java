package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionResponse;
import software.amazon.awssdk.services.lambda.model.EnvironmentResponse;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.lambda.model.FunctionVersion;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A function with a customer managed key keeps its environment variables under it, and a call is checked for the
 * AWS KMS permissions AWS's pages give: "Users without Decrypt permissions can still manage functions, but they can't
 * view environment variables", so a caller the key does not allow {@code kms:Decrypt} gets the function with
 * {@code Environment.Error} where the variables would be (the {@code EnvironmentResponse} shape: "If it fails, the
 * response contains details about the error"); configuring a key takes {@code kms:CreateGrant} and {@code kms:Encrypt}
 * on it ("Lambda uses your permissions to create a grant on the key"). A function without a key of its own is on
 * Lambda's AWS managed key, which asks nothing of the caller. The KMS requests carry {@code kms:ViaService} for
 * Lambda and the function's ARN as the {@code aws:lambda:FunctionArn} encryption context.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaEnvironmentKmsIamIntegrationTest {

    private static final String ACCOUNT = "741681410021";
    private static final String OWNER = "741681410022";
    private static final Region REGION = Region.US_EAST_1;
    private static final Map<String, String> VARIABLES = Map.of("SECRET", "value");

    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"lambda:*\",\"kms:*\","
            + "\"iam:PassRole\"],\"Resource\":\"*\"}";
    private static final String ALLOW_LAMBDA = "{\"Effect\":\"Allow\",\"Action\":[\"lambda:*\",\"iam:PassRole\"],"
            + "\"Resource\":\"*\"}";
    private static final String ALLOWED = policy(ALLOW_ALL);

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    DockerClient dockerClient;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDecryptDenyOnTheKeyWithholdsTheVariablesFromEveryResponse() throws Exception {
        String key = key();
        String name = function(key, VARIABLES);
        admin(lambda -> {
            lambda.publishVersion(r -> r.functionName(name));
            lambda.createAlias(r -> r.functionName(name).name("live").functionVersion("1"));
            return null;
        });
        asUser(denied("kms:Decrypt", key), user -> {
            assertWithheld(user.getFunction(r -> r.functionName(name)).configuration().environment());
            assertWithheld(user.getFunction(r -> r.functionName(name).qualifier("1")).configuration().environment());
            assertWithheld(user.getFunction(r -> r.functionName(name).qualifier("live")).configuration()
                    .environment());
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name)).environment());
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name).qualifier("1")).environment());
            assertWithheld(of(user.listFunctions().functions(), name).environment());
            for (FunctionConfiguration version : user.listFunctions(r -> r.functionVersion(FunctionVersion.ALL))
                    .functions().stream().filter(fn -> name.equals(fn.functionName())).toList()) {
                assertWithheld(version.environment());
            }
            List<FunctionConfiguration> versions = user.listVersionsByFunction(r -> r.functionName(name)).versions();
            assertEquals(2, versions.size());
            versions.forEach(version -> assertWithheld(version.environment()));
            assertWithheld(user.publishVersion(r -> r.functionName(name).description("second")).environment());
            assertWithheld(user.updateFunctionCode(r -> r.functionName(name).zipFile(zip())).environment());
            assertWithheld(user.updateFunctionConfiguration(r -> r.functionName(name).description("next"))
                    .environment());
        });
        assertEquals(VARIABLES, variables(name));
    }

    @Test
    void aCallerAllowedTheKeyGetsTheVariables() throws Exception {
        String key = key();
        String name = function(key, VARIABLES);
        asUser(ALLOWED, user -> {
            assertEquals(VARIABLES, user.getFunction(r -> r.functionName(name)).configuration().environment()
                    .variables());
            assertEquals(VARIABLES, user.getFunctionConfiguration(r -> r.functionName(name)).environment()
                    .variables());
            assertEquals(VARIABLES, of(user.listFunctions().functions(), name).environment().variables());
            assertEquals(VARIABLES, user.listVersionsByFunction(r -> r.functionName(name)).versions().getFirst()
                    .environment().variables());
            assertNull(user.getFunctionConfiguration(r -> r.functionName(name)).environment().error());
        });
    }

    @Test
    void aCallerWithNoAllowOnTheKeyIsWithheldTheVariablesAndMayNotSetTheKey() throws Exception {
        String key = key();
        String name = function(key, VARIABLES);
        asUser(policy(ALLOW_LAMBDA), user -> {
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name)).environment());
            assertWithheld(of(user.listFunctions().functions(), name).environment());
            assertDenied(() -> create(user, "keyed-" + suffix(), key, VARIABLES), "kms:");
        });
    }

    @Test
    void aCreateByACallerDeniedDecryptCarriesTheErrorInItsResponse() throws Exception {
        String key = key();
        String name = "created-" + suffix();
        asUser(denied("kms:Decrypt", key), user -> {
            CreateFunctionResponse created = create(user, name, key, VARIABLES);
            assertEquals(key, created.kmsKeyArn());
            assertWithheld(created.environment());
        });
        assertEquals(VARIABLES, variables(name));
    }

    /** Lambda "uses your permissions to create a grant on the key", and encrypts the variables with it. */
    @Test
    void settingAKeyNeedsCreateGrantAndEncryptOnIt() throws Exception {
        String key = key();
        String plain = function(null, VARIABLES);
        for (String action : List.of("kms:CreateGrant", "kms:Encrypt")) {
            String name = "refused-" + suffix();
            asUser(denied(action, key), user -> {
                assertDenied(() -> create(user, name, key, VARIABLES), action);
                assertDenied(() -> user.updateFunctionConfiguration(r -> r.functionName(plain).kmsKeyArn(key)),
                        action);
            });
            admin(lambda -> assertThrows(ResourceNotFoundException.class, () -> lambda.getFunction(
                    r -> r.functionName(name))));
            assertNull(admin(lambda -> lambda.getFunctionConfiguration(r -> r.functionName(plain)).kmsKeyArn()));
        }
        asUser(denied("kms:Decrypt", key), user -> {
            assertEquals(key, user.updateFunctionConfiguration(r -> r.functionName(plain).kmsKeyArn(key)).kmsKeyArn());
        });
    }

    @Test
    void changingTheVariablesUnderTheKeyNeedsEncryptOnIt() throws Exception {
        String key = key();
        String name = function(key, VARIABLES);
        asUser(denied("kms:Encrypt", key), user -> {
            assertDenied(() -> user.updateFunctionConfiguration(r -> r.functionName(name)
                    .environment(e -> e.variables(Map.of("SECRET", "other")))), "kms:Encrypt");
            assertEquals("next", user.updateFunctionConfiguration(r -> r.functionName(name).description("next"))
                    .description());
        });
        assertEquals(VARIABLES, variables(name));
        asUser(denied("kms:Decrypt", key), user -> assertWithheld(user.updateFunctionConfiguration(
                r -> r.functionName(name).environment(e -> e.variables(Map.of("SECRET", "other")))).environment()));
        assertEquals(Map.of("SECRET", "other"), variables(name));
    }

    /**
     * Moving the variables out of a key, or off it, without sending others leaves them to be read from where they were
     * kept, which takes {@code kms:Decrypt} on that key; sending others does not.
     */
    @Test
    void takingTheVariablesOutOfAKeyNeedsDecryptOnIt() throws Exception {
        String key = key();
        String next = key();
        String name = function(key, VARIABLES);
        String empty = function(key, null);
        asUser(denied("kms:Decrypt", key), user -> {
            assertDenied(() -> user.updateFunctionConfiguration(r -> r.functionName(name).kmsKeyArn(next)),
                    "kms:Decrypt");
            assertDenied(() -> user.updateFunctionConfiguration(r -> r.functionName(name).kmsKeyArn("")),
                    "kms:Decrypt");
            assertEquals(next, user.updateFunctionConfiguration(r -> r.functionName(empty).kmsKeyArn(next))
                    .kmsKeyArn());
            assertEquals(next, user.updateFunctionConfiguration(r -> r.functionName(name).kmsKeyArn(next)
                    .environment(e -> e.variables(Map.of("OTHER", "new")))).kmsKeyArn());
        });
        assertEquals(Map.of("OTHER", "new"), variables(name));
        asUser(ALLOWED, user -> assertEquals(key, user.updateFunctionConfiguration(r -> r.functionName(name)
                .kmsKeyArn(key)).kmsKeyArn()));
    }

    /**
     * A function that names its key by an alias is recorded under the key the alias pointed at then, as an alias
     * pointed elsewhere later must not release what a deny on that key keeps.
     */
    @Test
    void anAliasIsRecordedAsTheKeyItNamed() throws Exception {
        String key = key();
        String other = key();
        String alias = "alias/lambda-env-" + suffix();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(key)));
        String name = function("arn:aws:kms:" + REGION.id() + ":" + ACCOUNT + ":" + alias, VARIABLES);
        assertEquals(key, admin(lambda -> lambda.getFunctionConfiguration(r -> r.functionName(name)).kmsKeyArn()));
        asUser(denied("kms:Decrypt", key), user -> {
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name)).environment());
            kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(other)));
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name)).environment());
            kms(kms -> kms.deleteAlias(r -> r.aliasName(alias)));
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name)).environment());
        });
    }

    /**
     * A key of another account needs its key policy to let the caller use it, as well as the caller's own policies,
     * where it is the key's account that the caller's does not own.
     */
    @Test
    void aKeyOfAnotherAccountNeedsItsKeyPolicy() throws Exception {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), OWNER, REGION, endpoint)) {
            String key = kms.createKey().keyMetadata().arn();
            String name = "shared-" + suffix();
            asUser(ALLOWED, user -> assertDenied(() -> create(user, name, key, VARIABLES), "kms:"));
            admin(lambda -> assertThrows(ResourceNotFoundException.class, () -> lambda.getFunction(
                    r -> r.functionName(name))));

            kms.putKeyPolicy(r -> r.keyId(key).policy("{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"arn:aws:iam::" + OWNER + ":root\","
                    + "\"arn:aws:iam::" + ACCOUNT + ":root\"]},\"Action\":\"kms:*\",\"Resource\":\"*\"}]}"));
            asUser(ALLOWED, user -> assertEquals(VARIABLES, create(user, name, key, VARIABLES).environment()
                    .variables()));
            asUser(denied("kms:Decrypt", key), user -> assertWithheld(user.getFunctionConfiguration(
                    r -> r.functionName(name)).environment()));
            asUser(policy(ALLOW_LAMBDA), user -> assertWithheld(user.getFunctionConfiguration(
                    r -> r.functionName(name)).environment()));
        }
    }

    /** A function with no key of its own is on Lambda's AWS managed key, which asks nothing of the caller. */
    @Test
    void aFunctionWithoutAKeyNeedsNoKmsPermission() throws Exception {
        String name = function(null, VARIABLES);
        asUser(policy(ALLOW_LAMBDA), user -> {
            assertEquals(VARIABLES, user.getFunctionConfiguration(r -> r.functionName(name)).environment()
                    .variables());
            assertEquals(VARIABLES, create(user, "managed-" + suffix(), null, VARIABLES).environment().variables());
            assertEquals(Map.of("A", "b"), user.updateFunctionConfiguration(r -> r.functionName(name)
                    .environment(e -> e.variables(Map.of("A", "b")))).environment().variables());
        });
        asUser(denied("kms:*", "*"), user -> assertEquals(Map.of("A", "b"), user.getFunction(
                r -> r.functionName(name)).configuration().environment().variables()));
    }

    @Test
    void theRequestIsMadeViaLambda() throws Exception {
        String key = key();
        String name = function(key, VARIABLES);
        asUser(allowing(key, "{\"StringEquals\":{\"kms:ViaService\":\"lambda." + REGION.id() + ".amazonaws.com\"}}"),
                user -> assertEquals(VARIABLES, user.getFunctionConfiguration(r -> r.functionName(name))
                        .environment().variables()));
        asUser(allowing(key, "{\"StringEquals\":{\"kms:ViaService\":\"lambda.eu-west-1.amazonaws.com\"}}"),
                user -> assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name)).environment()));
    }

    /** The request is made for the caller, so a policy sees {@code aws:CalledVia} name Lambda. */
    @Test
    void theRequestIsMadeOnTheCallersBehalfViaLambda() throws Exception {
        String key = key();
        String name = function(key, VARIABLES);
        String viaOnly = policy(ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\"kms:*\",\"Resource\":\"*\","
                + "\"Condition\":{\"ForAllValues:StringNotEquals\":{\"aws:CalledVia\":\"%s.amazonaws.com\"}}}");
        asUser(viaOnly.formatted("lambda"), user -> assertEquals(VARIABLES, user.getFunctionConfiguration(
                r -> r.functionName(name)).environment().variables()));
        asUser(viaOnly.formatted("dynamodb"), user -> {
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(name)).environment());
            assertDenied(() -> create(user, "via-" + suffix(), key, VARIABLES), "kms:");
        });
    }

    @Test
    void theRequestCarriesTheFunctionsArnAsItsEncryptionContext() throws Exception {
        String key = key();
        String name = function(key, VARIABLES);
        String other = function(key, VARIABLES);
        String arn = admin(lambda -> lambda.getFunctionConfiguration(r -> r.functionName(name)).functionArn());
        admin(lambda -> lambda.publishVersion(r -> r.functionName(name)));
        asUser(allowing(key, "{\"StringEquals\":{\"kms:EncryptionContext:aws:lambda:FunctionArn\":\"" + arn
                + "\"}}"), user -> {
            assertEquals(VARIABLES, user.getFunctionConfiguration(r -> r.functionName(name)).environment()
                    .variables());
            // A version is read with the context of the function it belongs to.
            assertEquals(VARIABLES, user.getFunctionConfiguration(r -> r.functionName(name).qualifier("1"))
                    .environment().variables());
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(other)).environment());
        });
    }

    /**
     * Lambda's answers for a key it cannot decrypt with, whoever asks: "KMSDisabledException" and
     * "KMSInvalidStateException" of Invoke, in the words AWS's page gives them.
     */
    @Test
    void aKeyKmsNoLongerUsesWithholdsTheVariablesFromEveryone() throws Exception {
        String disabled = key();
        String doomed = key();
        String disabledName = function(disabled, VARIABLES);
        String doomedName = function(doomed, VARIABLES);
        kms(kms -> {
            kms.disableKey(r -> r.keyId(disabled));
            kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
            return null;
        });
        asUser(ALLOWED, user -> {
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(disabledName)).environment(),
                    "KMSDisabledException", "the AWS KMS key used is disabled");
            assertWithheld(user.getFunctionConfiguration(r -> r.functionName(doomedName)).environment(),
                    "KMSInvalidStateException", "the state of the AWS KMS key used is not valid for Decrypt");
        });
    }

    /**
     * Lambda gets the variables of a function through a grant it holds on the key, not from the invoker or the
     * execution role: an invocation of a function whose key is disabled or pending deletion gives the 502 error of
     * Invoke whoever invokes, and a DryRun, which runs nothing, does not.
     */
    @Test
    void anInvocationOfAFunctionWhoseKeyKmsNoLongerUsesGivesTheKmsErrorOfInvoke() throws Exception {
        String disabled = key();
        String doomed = key();
        String disabledName = function(disabled, VARIABLES);
        String doomedName = function(doomed, VARIABLES);
        admin(lambda -> lambda.publishVersion(r -> r.functionName(disabledName)));
        kms(kms -> {
            kms.disableKey(r -> r.keyId(disabled));
            kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
            return null;
        });
        for (String policy : List.of(ALLOWED, policy(ALLOW_LAMBDA))) {
            asUser(policy, user -> {
                assertInvokeRefused(user, disabledName, null, "KMSDisabledException",
                        "the AWS KMS key used is disabled");
                assertInvokeRefused(user, disabledName, "1", "KMSDisabledException",
                        "the AWS KMS key used is disabled");
                assertInvokeRefused(user, doomedName, null, "KMSInvalidStateException",
                        "the state of the AWS KMS key used is not valid for Decrypt");
                assertEquals(204, user.invoke(r -> r.functionName(disabledName)
                        .invocationType(InvocationType.DRY_RUN)).statusCode());
            });
        }
    }

    /** Needs a container runtime: the invocations that are not refused run the function. */
    @Test
    void anInvocationRunsWhateverTheCallerIsAllowedOnTheKeyAndWhateverTheKeysOfOtherFunctionsAre() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available to run a function");
        String enabled = key();
        String disabled = key();
        String keyless = runnableFunction(null);
        String keyed = runnableFunction(enabled);
        String stopped = runnableFunction(disabled);
        kms(kms -> kms.disableKey(r -> r.keyId(disabled)));
        asUser(denied("kms:*", "*"), user -> {
            for (String name : List.of(keyless, keyed)) {
                InvokeResponse invoked = user.invoke(r -> r.functionName(name));
                assertEquals(200, invoked.statusCode());
                assertNull(invoked.functionError());
            }
            assertInvokeRefused(user, stopped, null, "KMSDisabledException", "the AWS KMS key used is disabled");
        });
    }

    /** A key KMS holds nothing under cannot be set on a function, so the check never has to answer for one. */
    @Test
    void aKeyKmsHoldsNothingUnderCannotBeSetOnAFunction() throws Exception {
        String gone = "arn:aws:kms:" + REGION.id() + ":" + ACCOUNT + ":key/" + UUID.randomUUID();
        String name = function(null, VARIABLES);
        String created = "gone-" + suffix();
        admin(lambda -> {
            assertThrows(InvalidParameterValueException.class, () -> create(lambda, created, gone, VARIABLES));
            assertThrows(InvalidParameterValueException.class, () -> lambda.updateFunctionConfiguration(
                    r -> r.functionName(name).kmsKeyArn(gone)));
            assertThrows(ResourceNotFoundException.class, () -> lambda.getFunction(r -> r.functionName(created)));
            assertNull(lambda.getFunctionConfiguration(r -> r.functionName(name)).kmsKeyArn());
            return null;
        });
    }

    /**
     * Lambda creates a grant on the key a request sets and encrypts the variables with it, which KMS refuses for a
     * key that is disabled or pending deletion: such a key cannot be set on a function, nor have variables put under
     * it, so no function is left that fails every run. The refusal is the error KMS itself gives for the key's state,
     * its code and its text.
     */
    @Test
    void aKeyKmsNoLongerUsesCannotBeSetOnAFunctionOrHaveVariablesPutUnderIt() throws Exception {
        String disabled = key();
        String doomed = key();
        String held = key();
        String name = function(held, VARIABLES);
        String created = "stopped-" + suffix();
        kms(kms -> {
            kms.disableKey(r -> r.keyId(disabled));
            kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
            return null;
        });
        admin(lambda -> {
            assertKmsRefusal("DisabledException", disabled + " is disabled.", () -> create(lambda, created, disabled,
                    VARIABLES));
            assertKmsRefusal("DisabledException", disabled + " is disabled.", () -> lambda.updateFunctionConfiguration(
                    r -> r.functionName(name).kmsKeyArn(disabled)));
            assertKmsRefusal("KMSInvalidStateException", doomed + " is pending deletion.", () -> create(lambda,
                    created, doomed, VARIABLES));
            assertKmsRefusal("KMSInvalidStateException", doomed + " is pending deletion.",
                    () -> lambda.updateFunctionConfiguration(r -> r.functionName(name).kmsKeyArn(doomed)));
            assertThrows(ResourceNotFoundException.class, () -> lambda.getFunction(r -> r.functionName(created)));
            assertEquals(held, lambda.getFunctionConfiguration(r -> r.functionName(name)).kmsKeyArn());
            return null;
        });
        kms(kms -> kms.disableKey(r -> r.keyId(held)));
        admin(lambda -> {
            assertKmsRefusal("DisabledException", held + " is disabled.", () -> lambda.updateFunctionConfiguration(
                    r -> r.functionName(name).environment(e -> e.variables(Map.of("OTHER", "value")))));
            return null;
        });
    }

    private static void assertKmsRefusal(String errorCode, String kmsMessage, Executable request) {
        LambdaException refused = assertThrows(LambdaException.class, request);
        assertEquals(errorCode, refused.awsErrorDetails().errorCode());
        assertEquals(400, refused.statusCode());
        assertTrue(refused.getMessage().contains(kmsMessage), refused.getMessage());
    }

    private String runnableFunction(String key) {
        String name = "kms-env-run-" + suffix();
        admin(lambda -> create(lambda, name, key, VARIABLES, "nodejs20.x"));
        return name;
    }

    private String key() {
        return kms(kms -> kms.createKey(r -> r.description("function key")).keyMetadata().arn());
    }

    /** A function of the account holding {@code variables} under {@code key}, or Lambda's own key for null. */
    private String function(String key, Map<String, String> variables) {
        String name = "kms-env-" + suffix();
        admin(lambda -> create(lambda, name, key, variables));
        return name;
    }

    private CreateFunctionResponse create(LambdaClient lambda, String name, String key,
                                          Map<String, String> variables) {
        return create(lambda, name, key, variables, "nodejs22.x");
    }

    private CreateFunctionResponse create(LambdaClient lambda, String name, String key,
                                          Map<String, String> variables, String runtime) {
        String role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        CreateFunctionResponse created = lambda.createFunction(r -> {
            r.functionName(name).runtime(runtime).handler("index.handler").role(role).code(code ->
                    code.zipFile(zip()));
            if (key != null) {
                r.kmsKeyArn(key);
            }
            if (variables != null) {
                r.environment(e -> e.variables(variables));
            }
        });
        cleanup.register(() -> admin(cleanupLambda -> cleanupLambda.deleteFunction(r -> r.functionName(name))));
        return created;
    }

    private Map<String, String> variables(String name) {
        return admin(lambda -> lambda.getFunctionConfiguration(r -> r.functionName(name)).environment().variables());
    }

    private static SdkBytes zip() {
        return SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';"));
    }

    private static FunctionConfiguration of(List<FunctionConfiguration> functions, String name) {
        return functions.stream().filter(fn -> name.equals(fn.functionName())).findFirst().orElseThrow();
    }

    /** Lambda's answer for a caller the key does not allow Decrypt: the error of {@code EnvironmentResponse}. */
    private static void assertWithheld(EnvironmentResponse environment) {
        assertWithheld(environment, "AccessDeniedException", "kms:Decrypt");
    }

    private static void assertWithheld(EnvironmentResponse environment, String code, String message) {
        assertNotNull(environment.error(), environment.toString());
        assertEquals(code, environment.error().errorCode());
        assertTrue(environment.error().message().contains(message), environment.error().message());
        assertFalse(environment.hasVariables(), environment.toString());
    }

    private static void assertDenied(Runnable call, String action) {
        LambdaException refused = assertThrows(LambdaException.class, call::run);
        assertEquals(403, refused.statusCode());
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(action), refused.awsErrorDetails().errorMessage());
    }

    /** Invoke's 502 error for a key Lambda cannot decrypt the variables with, in the words of its API reference. */
    private static void assertInvokeRefused(LambdaClient lambda, String name, String qualifier, String code,
                                            String message) {
        LambdaException refused = assertThrows(LambdaException.class, () -> lambda.invoke(r -> {
            r.functionName(name);
            if (qualifier != null) {
                r.qualifier(qualifier);
            }
        }));
        assertEquals(502, refused.statusCode());
        assertEquals(code, refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(message),
                refused.awsErrorDetails().errorMessage());
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** Every action of Lambda and KMS allowed, but {@code action} denied on {@code resource}. */
    private static String denied(String action, String resource) {
        return policy(ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource
                + "\"}");
    }

    /** Lambda allowed, and {@code kms:Decrypt} on {@code key} only where {@code condition} holds. */
    private static String allowing(String key, String condition) {
        return policy(ALLOW_LAMBDA + ",{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key
                + "\",\"Condition\":" + condition + "}");
    }

    private void asUser(String policy, Consumer<LambdaClient> body) throws Exception {
        String user = "kms-env-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "p", policy);
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION, endpoint)) {
            body.accept(lambda);
        }
    }

    private <T> T admin(Function<LambdaClient, T> body) {
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            return body.apply(lambda);
        }
    }

    private <T> T kms(Function<KmsClient, T> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            return body.apply(kms);
        }
    }
}
