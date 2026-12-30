package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::ApiGatewayV2::RouteResponse} and {@code AWS::ApiGatewayV2::IntegrationResponse} through a stack. */
@QuarkusTest
class ApiGatewayV2ResponseCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ws-response");

    @Test
    void responsesChangeInPlaceMoveToAnotherParentAndGoWithoutIt() {
        Stack created = stack.create(template("old", "One", ""));
        assertEquals(output(created, "RouteResponse"), output(created, "RouteResponseId"));
        assertEquals(output(created, "IntegrationResponse"), output(created, "IntegrationResponseId"));
        assertOld(created);

        stack.update(template("new", "One", CfnStackWaits.failingResourceAfter("IntegrationResponse")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertOld(created);

        Stack changed = stack.update(template("new", "One", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "RouteResponse"), output(changed, "RouteResponse"));
        assertEquals(output(created, "IntegrationResponse"), output(changed, "IntegrationResponse"));
        assertNew(changed, "One");

        Stack moved = stack.update(template("new", "Two", ""), "UPDATE_COMPLETE");
        assertNotEquals(output(changed, "RouteResponse"), output(moved, "RouteResponse"));
        assertNotEquals(output(changed, "IntegrationResponse"), output(moved, "IntegrationResponse"));
        assertNew(moved, "Two");
        routeResponses(moved, "One").body("items", equalTo(List.of()));
        integrationResponses(moved, "One").body("items", equalTo(List.of()));

        // The route and the integration stay, so the update itself has to delete their responses.
        stack.update(withoutResponses(), "UPDATE_COMPLETE");
        routeResponses(moved, "Two").body("items", equalTo(List.of()));
        integrationResponses(moved, "Two").body("items", equalTo(List.of()));
    }

    private static void assertOld(Stack from) {
        routeResponses(from, "One").body("items.routeResponseId", equalTo(List.of(output(from, "RouteResponse"))))
                .body("items[0].routeResponseKey", equalTo("$default"))
                .body("items[0]", not(hasKey("modelSelectionExpression")));
        integrationResponses(from, "One")
                .body("items.integrationResponseId", equalTo(List.of(output(from, "IntegrationResponse"))))
                .body("items[0].integrationResponseKey", equalTo("$default"))
                .body("items[0].responseTemplates", equalTo(Map.of("$default", "old")))
                .body("items[0]", not(hasKey("templateSelectionExpression")));
    }

    private static void assertNew(Stack from, String parent) {
        routeResponses(from, parent).body("items.routeResponseId", equalTo(List.of(output(from, "RouteResponse"))))
                .body("items[0].modelSelectionExpression", equalTo("$request.body.kind"));
        integrationResponses(from, parent)
                .body("items.integrationResponseId", equalTo(List.of(output(from, "IntegrationResponse"))))
                .body("items[0].integrationResponseKey", equalTo("/5\\d\\d/"))
                .body("items[0].responseTemplates", equalTo(Map.of("$default", "new")))
                .body("items[0].templateSelectionExpression", equalTo("$integration.response.statuscode"));
    }

    private static ValidatableResponse routeResponses(Stack from, String route) {
        return given().get("/v2/apis/{api}/routes/{route}/routeresponses", output(from, "Api"),
                output(from, "Route" + route)).then().statusCode(200);
    }

    private static ValidatableResponse integrationResponses(Stack from, String integration) {
        return given().get("/v2/apis/{api}/integrations/{integration}/integrationresponses", output(from, "Api"),
                output(from, "Integration" + integration)).then().statusCode(200);
    }

    private static String template(String text, String parent, String more) {
        boolean old = "old".equals(text);
        return template("""
                , "RouteResponse": {"Type": "AWS::ApiGatewayV2::RouteResponse", "Properties": {%3$s
                    "ApiId": {"Ref": "Api"}, "RouteId": {"Ref": "Route%2$s"}, "RouteResponseKey": "$default"}},
                  "IntegrationResponse": {"Type": "AWS::ApiGatewayV2::IntegrationResponse",
                    "DependsOn": "RouteResponse", "Properties": {%4$s
                      "ApiId": {"Ref": "Api"}, "IntegrationId": {"Ref": "Integration%2$s"},
                      "ResponseTemplates": {"$default": "%1$s"}}}%5$s""".formatted(text, parent,
                        old ? "" : "\"ModelSelectionExpression\": \"$request.body.kind\",",
                        old ? "\"IntegrationResponseKey\": \"$default\"," : """
                                "IntegrationResponseKey": "/5\\\\d\\\\d/",
                                "TemplateSelectionExpression": "$integration.response.statuscode",""", more),
                """
                , "RouteResponse": {"Value": {"Ref": "RouteResponse"}},
                  "RouteResponseId": {"Value": {"Fn::GetAtt": ["RouteResponse", "RouteResponseId"]}},
                  "IntegrationResponse": {"Value": {"Ref": "IntegrationResponse"}},
                  "IntegrationResponseId": {"Value":
                    {"Fn::GetAtt": ["IntegrationResponse", "IntegrationResponseId"]}}""");
    }

    private static String withoutResponses() {
        return template("", "");
    }

    private static String template(String responses, String outputs) {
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
                    "ApiId": {"Ref": "Api"}, "IntegrationType": "MOCK"}}%s},
                 "Outputs": {
                  "Api": {"Value": {"Ref": "Api"}},
                  "RouteOne": {"Value": {"Ref": "RouteOne"}}, "RouteTwo": {"Value": {"Ref": "RouteTwo"}},
                  "IntegrationOne": {"Value": {"Ref": "IntegrationOne"}},
                  "IntegrationTwo": {"Value": {"Ref": "IntegrationTwo"}}%s}}""".formatted(responses, outputs);
    }
}
