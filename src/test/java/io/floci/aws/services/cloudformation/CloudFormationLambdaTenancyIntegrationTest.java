package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetFunctionConfigurationResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.model.TenantIsolationMode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::Lambda::Function.TenancyConfig}, which is set when the function is created and replaces it later. */
@QuarkusTest
class CloudFormationLambdaTenancyIntegrationTest {

    private static final String ISOLATED = ", \"TenancyConfig\": {\"TenantIsolationMode\": \"PER_TENANT\"}";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lambda-tenancy");

    @Inject
    LambdaFunctionStore functions;

    private static String template(String description, String more) {
        return """
                {"Resources": {"Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                  "Runtime": "python3.14", "Handler": "index.handler",
                  "Role": "arn:aws:iam::000000000000:role/lambda-role",
                  "Code": {"ZipFile": "def handler(e, c): return 'ok'"},
                  "Description": "%s"%s}}}}
                """.formatted(description, more);
    }

    private String function() {
        return stack.resources(stack.name()).get("Fn");
    }

    private GetFunctionConfigurationResponse configuration(String name) {
        return stack.client(LambdaClient.builder()).getFunctionConfiguration(request -> request.functionName(name));
    }

    @Test
    void aFunctionIsCreatedWithItsIsolationAndKeepsItInAnUpdate() {
        stack.create(template("one", ISOLATED));
        String created = function();
        assertEquals(TenantIsolationMode.PER_TENANT, configuration(created).tenancyConfig().tenantIsolationMode());

        stack.update(template("two", ISOLATED), "UPDATE_COMPLETE");

        assertEquals(created, function());
        assertEquals("two", configuration(created).description());
        assertEquals(TenantIsolationMode.PER_TENANT, configuration(created).tenancyConfig().tenantIsolationMode());
    }

    @Test
    void addingTheIsolationAndDroppingItReplaceTheFunction() {
        stack.create(template("one", ""));
        String plain = function();

        stack.update(template("one", ISOLATED), "UPDATE_COMPLETE");
        String isolated = function();
        assertNotEquals(plain, isolated);
        assertEquals(TenantIsolationMode.PER_TENANT, configuration(isolated).tenancyConfig().tenantIsolationMode());
        assertThrows(ResourceNotFoundException.class, () -> configuration(plain));

        stack.update(template("one", ""), "UPDATE_COMPLETE");
        assertNotEquals(isolated, function());
        assertNull(configuration(function()).tenancyConfig());
        assertThrows(ResourceNotFoundException.class, () -> configuration(isolated));
    }

    @Test
    void aFunctionWithANameOfItsOwnIsNotReplaced() {
        String name = ", \"FunctionName\": \"%s-fn\"".formatted(stack.name());
        stack.create(template("one", name));

        stack.update(template("two", name + ISOLATED), "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(stack.reasonOf(stack.name(), "Fn").contains("without a new FunctionName"));
        assertEquals("one", configuration(function()).description());
        assertNull(configuration(function()).tenancyConfig());
    }

    @Test
    void aFunctionMadeWithoutTheIsolationItsTemplateAsksForStaysInAnUpdateOfOtherSettings() {
        stack.create(template("one", ISOLATED));
        String created = function();
        LambdaFunction stored = functions.getForAccount("000000000000", REGION, created).orElseThrow();
        stored.setTenantIsolationMode(null);
        functions.saveForAccount("000000000000", REGION, stored);

        stack.update(template("two", ISOLATED), "UPDATE_COMPLETE");

        assertEquals(created, function());
        assertEquals("two", configuration(created).description());
    }
}
