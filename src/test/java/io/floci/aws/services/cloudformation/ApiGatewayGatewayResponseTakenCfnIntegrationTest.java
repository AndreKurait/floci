package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetGatewayResponseResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A gateway response the API already has for a type is not the stack's to take: a create naming it is refused and
 * the response is left as it was, whether the stack rolls back or is deleted afterwards.
 */
@QuarkusTest
class ApiGatewayGatewayResponseTakenCfnIntegrationTest {

    /** Registered first, so the stack that uses the API is deleted before the API's. */
    @Order(1)
    @RegisterExtension
    final CfnTestStack apiStack = new CfnTestStack("cfn-gwr-api");

    @Order(2)
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-gwr-taken");

    private static final String API_TEMPLATE = """
            {"Resources":{"Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-gwr-taken"}}},
             "Outputs":{"ApiId":{"Value":{"Ref":"Api"}}}}
            """;

    private static final String RESPONSE_TEMPLATE = """
            {"Resources":{"Response":{"Type":"AWS::ApiGateway::GatewayResponse","Properties":{"RestApiId":"%s",
              "ResponseType":"%s","StatusCode":"400"}}}}
            """;

    private ApiGatewayClient api() {
        return stack.client(ApiGatewayClient.builder());
    }

    private void assertHeld(String apiId, String type) {
        GetGatewayResponseResponse held = api().getGatewayResponse(request -> request.restApiId(apiId)
                .responseType(type));
        assertFalse(held.defaultResponse());
        assertEquals("418", held.statusCode());
        assertEquals(Map.of("application/json", "mine"), held.responseTemplates());
    }

    // Catches: a stack create that puts over a response the API had for the type and counts it as its own.
    @Test
    void aCreateNamingACustomisedTypeIsRefusedAndTheResponseIsLeftAsItWas() {
        Stack made = apiStack.create(API_TEMPLATE);
        String apiId = output(made, "ApiId");
        api().putGatewayResponse(request -> request.restApiId(apiId).responseType("DEFAULT_4XX")
                .statusCode("418").responseTemplates(Map.of("application/json", "mine")));
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());

        CfnStackWaits.createStack(cloudFormation, stack.name(), RESPONSE_TEMPLATE.formatted(apiId, "DEFAULT_4XX"),
                "ROLLBACK_COMPLETE");

        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
        assertHeld(apiId, "DEFAULT_4XX");
        CfnStackWaits.deleteStack(cloudFormation, stack.name());
        assertHeld(apiId, "DEFAULT_4XX");
    }

    // Catches: a refusal that is not keyed on the type, which would also refuse a type nobody customised.
    @Test
    void aCreateForAnotherTypeIsMadeAndTheCustomisedOneIsLeftAlone() {
        Stack made = apiStack.create(API_TEMPLATE);
        String apiId = output(made, "ApiId");
        api().putGatewayResponse(request -> request.restApiId(apiId).responseType("DEFAULT_4XX")
                .statusCode("418").responseTemplates(Map.of("application/json", "mine")));

        stack.create(RESPONSE_TEMPLATE.formatted(apiId, "DEFAULT_5XX"));

        assertFalse(api().getGatewayResponse(request -> request.restApiId(apiId).responseType("DEFAULT_5XX"))
                .defaultResponse());
        assertHeld(apiId, "DEFAULT_4XX");
    }
}
