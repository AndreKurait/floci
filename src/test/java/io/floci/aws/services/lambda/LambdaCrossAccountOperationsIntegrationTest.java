package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.LambdaCrossAccountOperations.Operation;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.s3.model.S3Checksum;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.EVENT_INVOKE;
import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.FUNCTION;
import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.answer;
import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.state;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement, each operation the Lambda guide says a function's resource-based policy can grant another
 * account (https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html), given that function's
 * ARN, acts on that function once both its policy and the caller's allow it, and never on the caller's function of
 * that name, which a caller allowed the other account's function alone need not be allowed.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaCrossAccountOperationsIntegrationTest {

    private static final String OWNER = "444455556666";
    private static final String CALLER = "777788889999";

    /** Starts no container: a provisioned configuration is kept, its allocation failed. */
    @InjectMock
    LambdaRuntimeLauncher launcher;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void provisionedConcurrencyIsSupported() {
        when(launcher.supportsProvisionedConcurrency()).thenReturn(true);
        when(launcher.launchProvisioned(any())).thenThrow(new IllegalStateException("no container is started"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("io.floci.aws.services.lambda.LambdaCrossAccountOperations#operations")
    void aGrantedOperationActsOnTheOtherAccountsFunctionAlone(Operation operation) {
        String suffix = suffix();
        String name = "shared-" + suffix;
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, name, 1);
        String own = LambdaCrossAccountOperations.createFunction(cleanup, CALLER, name, 2);
        String action = "lambda:" + operation.name();
        String user = userAllowed(suffix, action, theirs);
        String callersBefore = state(CALLER, own);
        String ownersBefore = state(OWNER, theirs);

        assertEquals(403, operation.call(user, theirs).statusCode(), "before the function's policy allows it");
        assertEquals(ownersBefore, state(OWNER, theirs));

        LambdaRestFixtures.addPermission(OWNER, theirs, operation.qualifier(),
                Map.of("Principal", CALLER, "Action", action));
        ownersBefore = state(OWNER, theirs);
        Response response = operation.call(user, theirs);

        assertEquals(2, response.statusCode() / 100, response.asString());
        if (operation.reads()) {
            assertEquals(answer(operation.call(OWNER, theirs)), answer(response));
            assertNotEquals(answer(operation.call(CALLER, own)), answer(response));
            assertEquals(ownersBefore, state(OWNER, theirs));
        } else {
            assertNotEquals(ownersBefore, state(OWNER, theirs));
        }
        assertEquals(callersBefore, state(CALLER, own));
    }

    /** An operation on the function itself is not given by a grant on version 1, named in its {@code FunctionName}. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("io.floci.aws.services.lambda.LambdaCrossAccountOperations#operationsNamingTheFunctionAlone")
    void aGrantOnAVersionDoesNotGiveAnOperationOnTheFunction(Operation operation) {
        String suffix = suffix();
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String action = "lambda:" + operation.name();
        String user = userAllowed(suffix, action, theirs);
        LambdaRestFixtures.addPermission(OWNER, theirs, "1", Map.of("Principal", CALLER, "Action", action));
        String before = state(OWNER, theirs);

        assertEquals(403, operation.call(user, theirs + ":1").statusCode());
        assertEquals(before, state(OWNER, theirs));
    }

    /**
     * UpdateFunctionCode's {@code S3Bucket} "can be in a different Amazon Web Services account" from the function's: it
     * is the caller's, for a dry run too, where the function's account has a bucket of that name. An upload to the
     * caller's redeploys the function, and one to the other bucket does not.
     */
    @Test
    void anUpdateDeploysTheObjectOfTheCallersBucketAlone() {
        String suffix = suffix();
        String bucket = "code-" + suffix;
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        LambdaRestFixtures.addPermission(OWNER, theirs, null,
                Map.of("Principal", CALLER, "Action", "lambda:UpdateFunctionCode"));
        String user = LambdaRestFixtures.createUser(cleanup, CALLER, "user-" + suffix, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:UpdateFunctionCode","s3:*"],"Resource":"*"}]}""");
        byte[] owners = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'owner';");
        byte[] callers = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'caller';");
        LambdaRestFixtures.putCode(cleanup, OWNER, bucket, "code.zip", owners);
        assertNoCodeInS3(user, theirs, bucket);

        LambdaRestFixtures.putCode(cleanup, CALLER, bucket, "code.zip", callers);
        String before = state(OWNER, theirs);
        LambdaRestFixtures.updateCodeFromS3(user, theirs, bucket, "code.zip", true).then().statusCode(200);
        assertEquals(before, state(OWNER, theirs));
        LambdaRestFixtures.updateCodeFromS3(user, theirs, bucket, "code.zip", false).then().statusCode(200)
                .body("FunctionArn", equalTo(theirs)).body("CodeSha256", equalTo(S3Checksum.sha256Base64(callers)));

        LambdaRestFixtures.putCode(cleanup, OWNER, bucket, "code.zip", owners);
        assertEquals(S3Checksum.sha256Base64(callers), LambdaRestFixtures.codeSha256(OWNER, theirs));
        byte[] next = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'next';");
        LambdaRestFixtures.putCode(cleanup, CALLER, bucket, "code.zip", next);
        assertEquals(S3Checksum.sha256Base64(next), LambdaRestFixtures.codeSha256(OWNER, theirs));

        given().header("Authorization", LambdaRestFixtures.authorization(CALLER, "s3"))
                .delete("/" + bucket + "/code.zip").then().statusCode(204);
        assertNoCodeInS3(user, theirs, bucket);
    }

    private static void assertNoCodeInS3(String user, String function, String bucket) {
        String before = state(OWNER, function);
        for (boolean dryRun : new boolean[] {true, false}) {
            LambdaRestFixtures.updateCodeFromS3(user, function, bucket, "code.zip", dryRun).then().statusCode(400)
                    .body("message", startsWith("Unable to fetch code from s3://" + bucket + "/code.zip"));
        }
        assertEquals(before, state(OWNER, function));
    }

    @Test
    void aGrantOnAVersionDeletesThatVersionAlone() {
        String suffix = suffix();
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        LambdaRestFixtures.lambda(OWNER).body("{}").post(FUNCTION + "/versions", theirs).then().statusCode(201);
        String user = userAllowed(suffix, "lambda:DeleteFunction", theirs);
        LambdaRestFixtures.addPermission(OWNER, theirs, "2",
                Map.of("Principal", CALLER, "Action", "lambda:DeleteFunction"));

        LambdaRestFixtures.lambda(user).delete(FUNCTION, theirs).then().statusCode(403);
        LambdaRestFixtures.lambda(user).queryParam("Qualifier", "1").delete(FUNCTION, theirs + ":2")
                .then().statusCode(400);
        LambdaRestFixtures.lambda(user).delete(FUNCTION, theirs + ":2").then().statusCode(204);

        LambdaRestFixtures.lambda(OWNER).get(FUNCTION + "/versions", theirs).then().statusCode(200)
                .body("Versions.Version", contains("$LATEST", "1"));
    }

    /** The event-invoke configuration a version's ARN names is that version's, the function's own left as it was. */
    @Test
    void aGrantOnAVersionReachesThatVersionsEventInvokeConfigurationAlone() {
        String suffix = suffix();
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String version = theirs + ":1";
        String user = userAllowed(suffix, "lambda:*", theirs);
        for (String action : List.of("Put", "Update", "Get", "Delete")) {
            LambdaRestFixtures.addPermission(OWNER, theirs, "1",
                    Map.of("Principal", CALLER, "Action", "lambda:" + action + "FunctionEventInvokeConfig"));
        }
        String functions = LambdaRestFixtures.lambda(OWNER).get(EVENT_INVOKE, theirs).asString();

        LambdaRestFixtures.lambda(user).body("{\"MaximumRetryAttempts\":0}").put(EVENT_INVOKE, version)
                .then().statusCode(200).body("FunctionArn", equalTo(version));
        LambdaRestFixtures.lambda(user).body("{\"MaximumRetryAttempts\":2}").post(EVENT_INVOKE, version)
                .then().statusCode(200).body("FunctionArn", equalTo(version));
        LambdaRestFixtures.lambda(user).get(EVENT_INVOKE, version)
                .then().statusCode(200).body("MaximumRetryAttempts", equalTo(2));
        LambdaRestFixtures.lambda(user).queryParam("Qualifier", "live").get(EVENT_INVOKE, version)
                .then().statusCode(400);
        assertEquals(functions, LambdaRestFixtures.lambda(OWNER).get(EVENT_INVOKE, theirs).asString());
        LambdaRestFixtures.lambda(user).delete(EVENT_INVOKE, version).then().statusCode(204);
        LambdaRestFixtures.lambda(user).get(EVENT_INVOKE, version).then().statusCode(404);
        assertEquals(functions, LambdaRestFixtures.lambda(OWNER).get(EVENT_INVOKE, theirs).asString());
    }

    /** A provisioned configuration is the {@code Qualifier}'s: a name giving another version is refused. */
    @Test
    void aGrantOnAVersionDoesNotGiveTheProvisionedConcurrencyOfAnother() {
        String suffix = suffix();
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        LambdaRestFixtures.lambda(OWNER).body("{}").post(FUNCTION + "/versions", theirs).then().statusCode(201);
        String user = userAllowed(suffix, "lambda:*", theirs);
        for (String action : List.of("Put", "Get", "Delete")) {
            LambdaRestFixtures.addPermission(OWNER, theirs, "2", Map.of("Principal", CALLER,
                    "Action", "lambda:" + action + "ProvisionedConcurrencyConfig"));
        }
        String before = state(OWNER, theirs);

        LambdaCrossAccountOperations.operations().stream()
                .filter(operation -> operation.name().endsWith("ProvisionedConcurrencyConfig"))
                .forEach(operation -> assertEquals(400, operation.call(user, theirs + ":2").statusCode(),
                        operation.name()));
        assertEquals(before, state(OWNER, theirs));
    }

    /**
     * An ARN whose partition is not its Region's names no function, so IAM checks it as no function's: it reaches
     * neither the other account's function, which granted nothing, nor one of the caller's own past a Deny on it.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"arn::", "arn:aws-cn:", "arn:aws-us-gov:"})
    void anArnOfAnotherPartitionReachesNoFunction(String start) {
        String suffix = suffix();
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String own = LambdaCrossAccountOperations.createFunction(cleanup, CALLER, "shared-" + suffix, 2);
        String user = userDenied(suffix, own);

        for (String function : List.of(theirs, own)) {
            String account = function.equals(theirs) ? OWNER : CALLER;
            String before = state(account, function);
            String given = function.replaceFirst("^arn:aws:", start);
            for (Operation operation : everyOperation()) {
                assertRefused(operation, operation.call(user, given), given);
            }
            assertEquals(before, state(account, function));
        }
    }

    /** A name with a Region or an account in front that is no whole partial ARN does not pass a Deny on the function. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"arn:aws:lambda:us-east-1:777788889999:", "us-east-1:777788889999:", "777788889999:",
            "us-east-1:", "us-east-1:function:"})
    void aNameThatIsNoWholeArnDoesNotPassADenyOnTheFunction(String start) {
        String suffix = suffix();
        String name = "own-" + suffix;
        String own = LambdaCrossAccountOperations.createFunction(cleanup, CALLER, name, 2);
        String user = userDenied(suffix, own);
        String before = state(CALLER, own);

        for (Operation operation : everyOperation()) {
            Response response = operation.call(user, start + name);
            assertTrue(response.statusCode() / 100 == 4, operation + ": " + response.asString());
        }
        assertEquals(before, state(CALLER, own));
        for (Operation setting : settings()) {
            assertRefused(setting, setting.call(user, start + name), start + name);
        }
    }

    private static void assertRefused(Operation operation, Response response, String function) {
        assertTrue(List.of(400, 403, 404).contains(response.statusCode()),
                operation + " of " + function + ": " + response.statusCode() + " " + response.asString());
    }

    private static List<Operation> everyOperation() {
        List<Operation> every = new ArrayList<>(LambdaCrossAccountOperations.operations());
        every.add(new Operation("GetFunction", "GET", FUNCTION, Map.of(), null));
        every.add(new Operation("UpdateFunctionConfiguration", "PUT", FUNCTION + "/configuration", Map.of(),
                "{\"Description\":\"changed\"}"));
        every.addAll(settings());
        return every;
    }

    /** The operations on a function's settings, which read its name by a pattern of their own. */
    private static List<Operation> settings() {
        String recursion = "/2024-08-31/functions/{f}/recursion-config";
        String runtime = "/2021-07-20/functions/{f}/runtime-management-config";
        String codeSigning = "/2020-06-30/functions/{f}/code-signing-config";
        return List.of(
                new Operation("GetFunctionRecursionConfig", "GET", recursion, Map.of(), null),
                new Operation("PutFunctionRecursionConfig", "PUT", recursion, Map.of(),
                        "{\"RecursiveLoop\":\"Allow\"}"),
                new Operation("GetRuntimeManagementConfig", "GET", runtime, Map.of(), null),
                new Operation("PutRuntimeManagementConfig", "PUT", runtime, Map.of(),
                        "{\"UpdateRuntimeOn\":\"FunctionUpdate\"}"),
                new Operation("GetFunctionCodeSigningConfig", "GET", codeSigning, Map.of(), null),
                new Operation("DeleteFunctionCodeSigningConfig", "DELETE", codeSigning, Map.of(), null));
    }

    private String userDenied(String suffix, String function) {
        return LambdaRestFixtures.createUser(cleanup, CALLER, "user-" + suffix, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:*","Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:*","Resource":["%s","%s:*"]}]}""".formatted(function, function));
    }

    private String userAllowed(String suffix, String action, String function) {
        return LambdaRestFixtures.createUser(cleanup, CALLER, "user-" + suffix, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s","Resource":["%s","%s:*"]}]}""".formatted(action, function, function));
    }
}
