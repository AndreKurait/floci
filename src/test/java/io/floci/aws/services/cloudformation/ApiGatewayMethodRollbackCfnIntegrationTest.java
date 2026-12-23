package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetMethodResponse;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * What a failed update of an {@code AWS::ApiGateway::Method} leaves behind, read back through the AWS
 * SDK's GetMethod: a later resource fails the update after the method took a new authorization, key
 * requirement, request settings, responses and integration, and the rollback gives back the ones it had.
 */
@QuarkusTest
class ApiGatewayMethodRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-method-rollback");

    // Catches: a method whose update changed who may call it (the authorization type and the key it
    // requires), its request settings and its responses kept the new ones after the rollback.
    @Test
    void aLaterFailureGivesTheMethodItsPreviousAuthorizationAndSettings() {
        ApiGatewayClient api = stack.client(ApiGatewayClient.builder());
        Stack created = stack.create(settingsTemplate("NONE", false, "listItems", "page", "X-Old", "old", ""));
        String apiId = output(created, "ApiId");
        String rootId = output(created, "RootId");

        stack.update(settingsTemplate("AWS_IAM", true, "changeItems", "size", "X-New", "new",
                CfnStackWaits.failingResourceAfter("Method")), "UPDATE_ROLLBACK_COMPLETE");

        GetMethodResponse method = api.getMethod(request -> request.restApiId(apiId).resourceId(rootId)
                .httpMethod("GET"));
        assertEquals("NONE", method.authorizationType());
        assertFalse(method.apiKeyRequired());
        assertEquals("listItems", method.operationName());
        assertEquals(Map.of("method.request.querystring.page", true), method.requestParameters());
        assertEquals(Map.of("method.response.header.X-Old", true),
                method.methodResponses().get("200").responseParameters());
        assertEquals(Map.of("application/json", "old"),
                method.methodIntegration().integrationResponses().get("200").responseTemplates());
    }

    // Catches: a method whose update pointed it at another authorizer kept that one after the rollback, so
    // the callers the first authorizer admitted were refused and the second one's were let in.
    @Test
    void aLaterFailureGivesTheMethodItsPreviousAuthorizer() {
        ApiGatewayClient api = stack.client(ApiGatewayClient.builder());
        Stack created = stack.create(authorizerTemplate("First", ""));
        String apiId = output(created, "ApiId");
        String rootId = output(created, "RootId");
        String first = output(created, "FirstId");

        stack.update(authorizerTemplate("Second", CfnStackWaits.failingResourceAfter("Method")),
                "UPDATE_ROLLBACK_COMPLETE");

        GetMethodResponse method = api.getMethod(request -> request.restApiId(apiId).resourceId(rootId)
                .httpMethod("GET"));
        assertEquals("COGNITO_USER_POOLS", method.authorizationType());
        assertEquals(first, method.authorizerId());
    }

    private static String settingsTemplate(String authorization, boolean keyRequired, String operation,
                                           String parameter, String header, String body, String later) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-method-settings"}},
                  "Method":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api"},
                    "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},"HttpMethod":"GET",
                    "AuthorizationType":"%s","ApiKeyRequired":%s,"OperationName":"%s",
                    "RequestParameters":{"method.request.querystring.%s":true},
                    "MethodResponses":[{"StatusCode":"200","ResponseParameters":{"method.response.header.%s":true}}],
                    "Integration":{"Type":"MOCK","RequestTemplates":{"application/json":"{\\"statusCode\\":200}"},
                      "IntegrationResponses":[{"StatusCode":"200","ResponseTemplates":{"application/json":"%s"}}]}}}%s},
                 "Outputs":{"ApiId":{"Value":{"Ref":"Api"}},
                            "RootId":{"Value":{"Fn::GetAtt":["Api","RootResourceId"]}}}}
                """.formatted(authorization, keyRequired, operation, parameter, header, body, later);
    }

    private static String authorizerTemplate(String authorizer, String later) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-method-authorizer"}},
                  "First":{"Type":"AWS::ApiGateway::Authorizer","Properties":{"RestApiId":{"Ref":"Api"},
                    "Name":"first","Type":"COGNITO_USER_POOLS","IdentitySource":"method.request.header.Authorization",
                    "ProviderARNs":["arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_first"]}},
                  "Second":{"Type":"AWS::ApiGateway::Authorizer","Properties":{"RestApiId":{"Ref":"Api"},
                    "Name":"second","Type":"COGNITO_USER_POOLS","IdentitySource":"method.request.header.Authorization",
                    "ProviderARNs":["arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_second"]}},
                  "Method":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api"},
                    "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},"HttpMethod":"GET",
                    "AuthorizationType":"COGNITO_USER_POOLS","AuthorizerId":{"Ref":"%s"},
                    "Integration":{"Type":"MOCK"}}}%s},
                 "Outputs":{"ApiId":{"Value":{"Ref":"Api"}},
                            "RootId":{"Value":{"Fn::GetAtt":["Api","RootResourceId"]}},
                            "FirstId":{"Value":{"Ref":"First"}}}}
                """.formatted(authorizer, later);
    }
}
