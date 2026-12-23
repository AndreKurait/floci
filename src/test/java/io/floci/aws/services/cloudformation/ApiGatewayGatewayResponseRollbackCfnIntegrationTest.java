package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetGatewayResponseResponse;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * What a failed update of an {@code AWS::ApiGateway::GatewayResponse} leaves behind, read back through the
 * AWS SDK's GetGatewayResponse: a later resource fails the update after the response took a new status
 * code, headers and body template, and the rollback gives back the ones it had.
 */
@QuarkusTest
class ApiGatewayGatewayResponseRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-gatewayresponse-rollback");

    // Catches: a gateway response whose update changed the status code, the headers and the body of the
    // API's generated answer kept the new ones after the rollback, so callers saw the failed update's answer.
    @Test
    void aLaterFailureGivesTheResponseItsPreviousStatusCodeHeadersAndTemplate() {
        ApiGatewayClient api = stack.client(ApiGatewayClient.builder());
        Stack created = stack.create(template("\"StatusCode\":\"401\",", "'https://old.example'", "old", ""));
        String apiId = output(created, "ApiId");

        stack.update(template("\"StatusCode\":\"404\",", "'https://new.example'", "new",
                CfnStackWaits.failingResourceAfter("Response")), "UPDATE_ROLLBACK_COMPLETE");

        GetGatewayResponseResponse response = api.getGatewayResponse(request -> request.restApiId(apiId)
                .responseType("DEFAULT_4XX"));
        assertFalse(response.defaultResponse());
        assertEquals("401", response.statusCode());
        assertEquals(Map.of("gatewayresponse.header.Access-Control-Allow-Origin", "'https://old.example'"),
                response.responseParameters());
        assertEquals(Map.of("application/json", "old"), response.responseTemplates());
    }

    // Catches: a gateway response that had no status code, given one by the update, kept it after the
    // rollback, so the API answered with a status the stack never set.
    @Test
    void aLaterFailureTakesBackAStatusCodeTheUpdateAdded() {
        ApiGatewayClient api = stack.client(ApiGatewayClient.builder());
        Stack created = stack.create(template("", "'https://old.example'", "old", ""));
        String apiId = output(created, "ApiId");

        stack.update(template("\"StatusCode\":\"418\",", "'https://old.example'", "old",
                CfnStackWaits.failingResourceAfter("Response")), "UPDATE_ROLLBACK_COMPLETE");

        GetGatewayResponseResponse response = api.getGatewayResponse(request -> request.restApiId(apiId)
                .responseType("DEFAULT_4XX"));
        assertFalse(response.defaultResponse());
        assertNull(response.statusCode());
    }

    private static String template(String statusCode, String origin, String body, String later) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-gatewayresponse-rollback"}},
                  "Response":{"Type":"AWS::ApiGateway::GatewayResponse","Properties":{"RestApiId":{"Ref":"Api"},
                    "ResponseType":"DEFAULT_4XX",%s
                    "ResponseParameters":{"gatewayresponse.header.Access-Control-Allow-Origin":"%s"},
                    "ResponseTemplates":{"application/json":"%s"}}}%s},
                 "Outputs":{"ApiId":{"Value":{"Ref":"Api"}}}}
                """.formatted(statusCode, origin, body, later);
    }
}
