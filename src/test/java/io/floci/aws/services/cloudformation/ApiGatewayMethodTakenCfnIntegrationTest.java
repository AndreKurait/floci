package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetMethodResponse;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A method the resource already has is not the stack's to take: a create, or a move onto that verb, is refused
 * and the method is left as it was, whether the stack rolls back or is deleted afterwards.
 */
@QuarkusTest
class ApiGatewayMethodTakenCfnIntegrationTest {

    /** Registered first, so the stack that uses the API is deleted before the API's. */
    @Order(1)
    @RegisterExtension
    final CfnTestStack apiStack = new CfnTestStack("cfn-method-api");

    @Order(2)
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-method-taken");

    private static final String API_TEMPLATE = """
            {"Resources":{"Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-method-taken"}}},
             "Outputs":{"ApiId":{"Value":{"Ref":"Api"}},
               "RootId":{"Value":{"Fn::GetAtt":["Api","RootResourceId"]}}}}
            """;

    private static final String METHOD_TEMPLATE = """
            {"Resources":{"Method":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":"%s",
              "ResourceId":"%s","HttpMethod":"%s","AuthorizationType":"NONE"}}}}
            """;

    /** An integration the API refuses, after the method it belongs to was put. */
    private static final String REFUSED_METHOD_TEMPLATE = """
            {"Resources":{"Method":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":"%s",
              "ResourceId":"%s","HttpMethod":"%s","AuthorizationType":"NONE",
              "Integration":{"Type":"MOCK","Credentials":"*"}}}}}
            """;

    private ApiGatewayClient api() {
        return stack.client(ApiGatewayClient.builder());
    }

    private void holdMethod(String apiId, String resourceId, String verb) {
        api().putMethod(request -> request.restApiId(apiId).resourceId(resourceId).httpMethod(verb)
                .authorizationType("NONE").operationName("mine"));
        api().putMethodResponse(request -> request.restApiId(apiId).resourceId(resourceId).httpMethod(verb)
                .statusCode("200"));
    }

    private void assertHeld(String apiId, String resourceId, String verb) {
        GetMethodResponse held = api().getMethod(request -> request.restApiId(apiId).resourceId(resourceId)
                .httpMethod(verb));
        assertEquals("mine", held.operationName());
        assertTrue(held.methodResponses().containsKey("200"), held.methodResponses().toString());
    }

    // Catches: a stack create that puts over a method the resource had and counts it as its own.
    @Test
    void aCreateNamingAMethodTheResourceHasIsRefusedAndTheMethodIsLeftAsItWas() {
        Stack made = apiStack.create(API_TEMPLATE);
        String apiId = output(made, "ApiId");
        String rootId = output(made, "RootId");
        holdMethod(apiId, rootId, "GET");
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());

        CfnStackWaits.createStack(cloudFormation, stack.name(), METHOD_TEMPLATE.formatted(apiId, rootId, "GET"),
                "ROLLBACK_COMPLETE");

        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
        assertHeld(apiId, rootId, "GET");
        CfnStackWaits.deleteStack(cloudFormation, stack.name());
        assertHeld(apiId, rootId, "GET");
    }

    // Catches: a stack update that moves its method onto a verb the resource had and puts over that one.
    @Test
    void aMoveOntoAMethodTheResourceHasIsRefusedAndBothMethodsAreLeftAsTheyWere() {
        Stack made = apiStack.create(API_TEMPLATE);
        String apiId = output(made, "ApiId");
        String rootId = output(made, "RootId");
        stack.create(METHOD_TEMPLATE.formatted(apiId, rootId, "GET"));
        holdMethod(apiId, rootId, "POST");

        stack.update(METHOD_TEMPLATE.formatted(apiId, rootId, "POST"), "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
        assertHeld(apiId, rootId, "POST");
        assertEquals("NONE", api().getMethod(request -> request.restApiId(apiId).resourceId(rootId)
                .httpMethod("GET")).authorizationType());
        CfnStackWaits.deleteStack(stack.client(CloudFormationClient.builder()), stack.name());
        assertHeld(apiId, rootId, "POST");
    }

    // Catches: a create whose integration is refused that leaves the method on an API outside the stack, so the
    // corrected template is then refused as one the resource already has.
    @Test
    void aCreateWhoseIntegrationIsRefusedLeavesNoMethodAndTheCorrectedTemplateIsMade() {
        Stack made = apiStack.create(API_TEMPLATE);
        String apiId = output(made, "ApiId");
        String rootId = output(made, "RootId");
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());

        CfnStackWaits.createStack(cloudFormation, stack.name(), REFUSED_METHOD_TEMPLATE.formatted(apiId, rootId, "GET"),
                "ROLLBACK_COMPLETE");

        assertThrows(NotFoundException.class, () -> api().getMethod(request -> request.restApiId(apiId)
                .resourceId(rootId).httpMethod("GET")));
        CfnStackWaits.deleteStack(cloudFormation, stack.name());
        CfnStackWaits.createStack(cloudFormation, stack.name(), METHOD_TEMPLATE.formatted(apiId, rootId, "GET"),
                "CREATE_COMPLETE");
        assertEquals("NONE", api().getMethod(request -> request.restApiId(apiId).resourceId(rootId)
                .httpMethod("GET")).authorizationType());
        CfnStackWaits.deleteStack(cloudFormation, stack.name());
    }

    // Catches: a move whose integration is refused that leaves the new method behind, so the corrected template is
    // then refused as one the resource already has.
    @Test
    void aMoveWhoseIntegrationIsRefusedLeavesTheNewMethodOutAndTheCorrectedTemplateIsMade() {
        Stack made = apiStack.create(API_TEMPLATE);
        String apiId = output(made, "ApiId");
        String rootId = output(made, "RootId");
        stack.create(METHOD_TEMPLATE.formatted(apiId, rootId, "GET"));

        stack.update(REFUSED_METHOD_TEMPLATE.formatted(apiId, rootId, "POST"), "UPDATE_ROLLBACK_COMPLETE");

        assertThrows(NotFoundException.class, () -> api().getMethod(request -> request.restApiId(apiId)
                .resourceId(rootId).httpMethod("POST")));
        assertEquals("NONE", api().getMethod(request -> request.restApiId(apiId).resourceId(rootId)
                .httpMethod("GET")).authorizationType());
        stack.update(METHOD_TEMPLATE.formatted(apiId, rootId, "POST"), "UPDATE_COMPLETE");
        assertEquals("NONE", api().getMethod(request -> request.restApiId(apiId).resourceId(rootId)
                .httpMethod("POST")).authorizationType());
        assertThrows(NotFoundException.class, () -> api().getMethod(request -> request.restApiId(apiId)
                .resourceId(rootId).httpMethod("GET")));
    }
}
