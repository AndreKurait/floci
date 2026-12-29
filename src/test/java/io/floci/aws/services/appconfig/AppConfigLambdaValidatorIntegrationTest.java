package io.floci.aws.services.appconfig;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What AppConfig sends a validating function and makes of its answer; no Lambda runtime runs. */
@QuarkusTest
class AppConfigLambdaValidatorIntegrationTest extends AppConfigLambdaValidatorFixture {

    @ParameterizedTest
    @ValueSource(strings = {"false", "object", "throw"})
    void hostedValidationUsesTheExactEventAndFunctionErrorWithoutChangingStoredConfiguration(String behavior) {
        outcome = behavior;
        Map<String, AwsResponse> before = snapshot();
        for (int version = 1; version <= CONTENTS.size(); version++) {
            int priorCalls = invocations.size();
            assertEquals("throw".equals(behavior) ? new Outcome(400, "BadRequestException") : new Outcome(204, null),
                    validate(Integer.toString(version)));
            assertInvokedOnce(priorCalls, version);
            assertEquals(before, snapshot());
        }
    }
}
