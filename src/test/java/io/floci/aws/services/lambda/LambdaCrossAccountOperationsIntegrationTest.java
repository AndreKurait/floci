package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.LambdaCrossAccountOperations.Operation;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Map;

import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.answer;
import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.state;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
        String user = LambdaRestFixtures.createUser(cleanup, CALLER, "user-" + suffix, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s","Resource":["%s","%s:*"]}]}""".formatted(action, theirs, theirs));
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
}
