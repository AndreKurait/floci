package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.GetIntegrationResponseResponse;
import software.amazon.awssdk.services.apigatewayv2.model.GetRouteResponseResponse;
import software.amazon.awssdk.services.apigatewayv2.model.NotFoundException;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::ApiGatewayV2::RouteResponse} and {@code AWS::ApiGatewayV2::IntegrationResponse}. */
@QuarkusTest
class CloudFormationWebSocketResponseIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ws-response");

    @Test
    void responsesChangeInPlaceAndMoveToAnotherRouteOrIntegration() {
        Stack created = stack.create(template("old", "One", ""));
        assertEquals(output(created, "RouteResponse"), output(created, "RouteResponseId"));
        assertEquals(output(created, "IntegrationResponse"), output(created, "IntegrationResponseId"));
        assertResponses(created, "old", "One");

        stack.update(template("new", "One", CfnStackWaits.failingResourceAfter("IntegrationResponse")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertResponses(created, "old", "One");
        Stack changed = stack.update(template("new", "One", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "RouteResponse"), output(changed, "RouteResponse"));
        assertEquals(output(created, "IntegrationResponse"), output(changed, "IntegrationResponse"));
        assertResponses(changed, "new", "One");

        Stack moved = stack.update(template("new", "Two", ""), "UPDATE_COMPLETE");
        assertNotEquals(output(changed, "RouteResponse"), output(moved, "RouteResponse"));
        assertNotEquals(output(changed, "IntegrationResponse"), output(moved, "IntegrationResponse"));
        assertResponses(moved, "new", "Two");
        assertThrows(NotFoundException.class, () -> routeResponse(changed, "One"));
        assertThrows(NotFoundException.class, () -> integrationResponse(changed, "One"));
    }

    private void assertResponses(Stack from, String stage, String parent) {
        boolean old = "old".equals(stage);
        GetRouteResponseResponse route = routeResponse(from, parent);
        assertEquals("$default", route.routeResponseKey());
        assertEquals(Map.of("$default", stage), route.responseModels());
        assertEquals(old, route.responseParameters().get("route.response.header." + stage).required());
        GetIntegrationResponseResponse integration = integrationResponse(from, parent);
        assertEquals(old ? "$default" : "/5\\d\\d/", integration.integrationResponseKey());
        assertEquals(Map.of("$default", "{\"" + stage + "\": 1}"), integration.responseTemplates());
        assertEquals(Map.of("integration.response.header." + stage, "'1'"), integration.responseParameters());
        if (old) {
            assertNull(route.modelSelectionExpression());
            assertNull(integration.templateSelectionExpression());
            assertNull(integration.contentHandlingStrategy());
        } else {
            assertEquals("$request.body.kind", route.modelSelectionExpression());
            assertEquals("$request.body.kind", integration.templateSelectionExpression());
            assertEquals("CONVERT_TO_TEXT", integration.contentHandlingStrategyAsString());
        }
    }

    private GetRouteResponseResponse routeResponse(Stack from, String route) {
        return stack.client(ApiGatewayV2Client.builder()).getRouteResponse(request -> request
                .apiId(output(from, "Api")).routeId(output(from, "Route" + route))
                .routeResponseId(output(from, "RouteResponse")));
    }

    private GetIntegrationResponseResponse integrationResponse(Stack from, String integration) {
        return stack.client(ApiGatewayV2Client.builder()).getIntegrationResponse(request -> request
                .apiId(output(from, "Api")).integrationId(output(from, "Integration" + integration))
                .integrationResponseId(output(from, "IntegrationResponse")));
    }

    private static String template(String stage, String parent, String more) {
        boolean old = "old".equals(stage);
        return """
                {"Resources": {
                  "Api": {"Type": "AWS::ApiGatewayV2::Api", "Properties": {"Name": "responses",
                    "ProtocolType": "WEBSOCKET", "RouteSelectionExpression": "$request.body.action"}},
                  "RouteOne": {"Type": "AWS::ApiGatewayV2::Route", "Properties": {"ApiId": {"Ref": "Api"},
                    "RouteKey": "$default"}},
                  "RouteTwo": {"Type": "AWS::ApiGatewayV2::Route", "Properties": {"ApiId": {"Ref": "Api"},
                    "RouteKey": "two"}},
                  "IntegrationOne": {"Type": "AWS::ApiGatewayV2::Integration", "Properties": {
                    "ApiId": {"Ref": "Api"}, "IntegrationType": "MOCK"}},
                  "IntegrationTwo": {"Type": "AWS::ApiGatewayV2::Integration", "Properties": {
                    "ApiId": {"Ref": "Api"}, "IntegrationType": "MOCK"}},
                  "RouteResponse": {"Type": "AWS::ApiGatewayV2::RouteResponse", "Properties": {
                    "ApiId": {"Ref": "Api"}, "RouteId": {"Ref": "Route%2$s"}, "RouteResponseKey": "$default",
                    "ResponseModels": {"$default": "%1$s"}, %4$s
                    "ResponseParameters": {"route.response.header.%1$s": {"Required": "%3$s"}}}},
                  "IntegrationResponse": {"Type": "AWS::ApiGatewayV2::IntegrationResponse",
                    "DependsOn": "RouteResponse", "Properties": {
                      "ApiId": {"Ref": "Api"}, "IntegrationId": {"Ref": "Integration%2$s"},
                      "IntegrationResponseKey": "%5$s", "ResponseTemplates": {"$default": "{\\"%1$s\\": 1}"}, %6$s
                      "ResponseParameters": {"integration.response.header.%1$s": "'1'"}}}%7$s},
                 "Outputs": {
                  "Api": {"Value": {"Ref": "Api"}},
                  "RouteOne": {"Value": {"Ref": "RouteOne"}}, "RouteTwo": {"Value": {"Ref": "RouteTwo"}},
                  "IntegrationOne": {"Value": {"Ref": "IntegrationOne"}},
                  "IntegrationTwo": {"Value": {"Ref": "IntegrationTwo"}},
                  "RouteResponse": {"Value": {"Ref": "RouteResponse"}},
                  "RouteResponseId": {"Value": {"Fn::GetAtt": ["RouteResponse", "RouteResponseId"]}},
                  "IntegrationResponse": {"Value": {"Ref": "IntegrationResponse"}},
                  "IntegrationResponseId": {"Value":
                    {"Fn::GetAtt": ["IntegrationResponse", "IntegrationResponseId"]}}}}"""
                .formatted(stage, parent, old,
                        old ? "" : "\"ModelSelectionExpression\": \"$request.body.kind\",",
                        old ? "$default" : "/5\\\\d\\\\d/",
                        old ? "" : "\"TemplateSelectionExpression\": \"$request.body.kind\","
                                + " \"ContentHandlingStrategy\": \"CONVERT_TO_TEXT\",", more);
    }
}
