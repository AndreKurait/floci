package io.floci.aws.services.appconfig;

import io.floci.aws.services.lambda.LambdaExecutorService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.quarkus.test.junit.QuarkusMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Answers;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.model.Validator;
import software.amazon.awssdk.services.appconfig.model.ValidatorType;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.AddPermissionRequest;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * An application whose first profile validates with a Lambda function and has four hosted versions. Only the
 * Lambda executor is scripted: it keeps each invocation and answers it as {@link #outcome} says.
 */
abstract class AppConfigLambdaValidatorFixture extends AppConfigOwnedApplicationFixture {
    static final List<byte[]> CONTENTS = Stream.of("{\"mode\":\"first\",\"message\":\"café\"}\n",
            "{ \"mode\": \"second\", \"values\": [1, 2, 3] }", "{\"mode\":\"third\",\"enabled\":false}",
            "{\"mode\":\"fourth\",\"nested\":{\"value\":\"λ\"}}")
            .map(content -> content.getBytes(StandardCharsets.UTF_8)).toList();

    final List<Captured> invocations = new CopyOnWriteArrayList<>();
    volatile String outcome = "false";
    LambdaClient lambda;
    IamClient iam;
    String functionArn;

    @BeforeEach
    void createValidatedApplication() {
        LambdaExecutorService executor = mock(LambdaExecutorService.class, call -> {
            if (!"invoke".equals(call.getMethod().getName())) {
                return Answers.RETURNS_DEFAULTS.answer(call);
            }
            LambdaFunction target = call.getArgument(0);
            byte[] payload = call.getArgument(1);
            invocations.add(new Captured(target.getFunctionArn(), call.getArgument(2), JSON.readTree(payload)));
            String response = switch (outcome) {
                case "false" -> "false";
                case "object" -> "{\"statusCode\":500,\"error\":\"ordinary return value\"}";
                case "throw" -> "{\"errorType\":\"ValueError\",\"errorMessage\":\"configuration rejected\"}";
                default -> throw new IllegalStateException("No scripted outcome selected");
            };
            return new InvokeResult(200, "throw".equals(outcome) ? "Unhandled" : null,
                    response.getBytes(StandardCharsets.UTF_8), null, "scripted-invocation");
        });
        QuarkusMock.installMockForType(executor, LambdaExecutorService.class);
        lambda = AwsTestClients.create(LambdaClient.builder(), accessKey(), Region.US_EAST_1);
        iam = AwsTestClients.create(IamClient.builder(), accessKey(), Region.US_EAST_1);
        functionArn = LambdaFunctionFixtures.createNodeJsFunction(lambda, marker,
                iam.createRole(request -> request.roleName(marker).assumeRolePolicyDocument("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                        """)).role().arn());
        permit(request -> { });
        createApplication(false);
        client.updateConfigurationProfile(request -> request.applicationId(application).configurationProfileId(profile)
                .validators(Validator.builder().type(ValidatorType.LAMBDA).content(functionArn).build()));
        for (byte[] content : CONTENTS) {
            createVersion(profile, null, content);
        }
    }

    @AfterEach
    void closeFunctionClients() {
        lambda.close();
        iam.close();
    }

    /** Lets AppConfig invoke the function, on the conditions {@code source} names. */
    void permit(Consumer<AddPermissionRequest.Builder> source) {
        lambda.addPermission(request -> source.accept(request.functionName(marker).statementId("appconfig-validation")
                .principal("appconfig.amazonaws.com").action("lambda:InvokeFunction")));
    }

    /** That the function was called once since {@code priorCalls}, with version {@code number} of the profile. */
    void assertInvokedOnce(int priorCalls, int number) {
        assertEquals(List.of(new Captured(functionArn, InvocationType.RequestResponse, JSON.valueToTree(Map.of(
                        "applicationId", application, "configurationProfileId", profile,
                        "configurationVersion", Integer.toString(number),
                        "content", Base64.getEncoder().encodeToString(CONTENTS.get(number - 1)), "uri", "hosted")))),
                invocations.subList(priorCalls, invocations.size()));
    }

    record Captured(String functionArn, InvocationType type, JsonNode event) {}
}
