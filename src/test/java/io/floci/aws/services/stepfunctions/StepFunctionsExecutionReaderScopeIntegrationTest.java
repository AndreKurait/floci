package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.stepfunctions.StepFunctionsExecutionCloud.Outcome;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** SDK controls for the signing Region and partition of both public execution readers. */
@QuarkusTest
class StepFunctionsExecutionReaderScopeIntegrationTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DEFINITION =
            "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final String ACCOUNT = "771661203101";

    @TestHTTPResource
    URI endpoint;

    @ParameterizedTest
    @CsvSource({"us-west-2,aws", "cn-north-1,aws-cn"})
    void publicReadersRefuseAnExecutionOutsideTheirSigningScope(String region, String partition) throws Exception {
        try (StepFunctionsExecutionCloud owner = cloud(ACCOUNT, "us-east-1", "aws", "owner");
             StepFunctionsExecutionCloud foreign = cloud(ACCOUNT, region, partition, "foreign")) {
            String machine = owner.create().stateMachineArn();
            String execution = owner.start(machine);
            Outcome ownerRead = owner.observe("owner-execution", () -> owner.sfn.describeExecution(request ->
                    request.executionArn(execution)));
            Outcome foreignExecution = foreign.observe("foreign-execution", () -> foreign.sfn.describeExecution(
                    request -> request.executionArn(execution)));
            Outcome foreignConfiguration = foreign.observe("foreign-configuration", () ->
                    foreign.sfn.describeStateMachineForExecution(request -> request.executionArn(execution)));
            assertAll(
                    () -> assertEquals(new Outcome(200, ""), ownerRead),
                    () -> assertEquals(new Outcome(400, "InvalidArn"), foreignExecution),
                    () -> assertEquals(new Outcome(400, "InvalidArn"), foreignConfiguration));
        }
    }

    private StepFunctionsExecutionCloud cloud(String account, String region, String partition, String label) {
        return new StepFunctionsExecutionCloud(endpoint, account, region, partition, label, "execution-scope-", DEFINITION,
                "sfn-execution-scope");
    }
}
