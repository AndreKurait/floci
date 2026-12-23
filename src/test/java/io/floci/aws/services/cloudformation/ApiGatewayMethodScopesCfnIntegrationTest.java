package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.List;

import static io.floci.aws.services.cloudformation.CfnStackTestSupport.physicalId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The AuthorizationScopes of an AWS::ApiGateway::Method, created, changed, dropped and rolled back through a stack. */
@QuarkusTest
class ApiGatewayMethodScopesCfnIntegrationTest {

    @Test
    void stackMethodScopesAreCreatedChangedDroppedAndRolledBackThroughTheSdk() {
        String stack = "method-scopes";
        List<String> created = List.of("orders/read", "orders/write");
        List<String> changed = List.of("orders/admin");
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(scopes(created), ""), "CREATE_COMPLETE");
            try {
                String apiId = physicalId(cf, stack, "Api");
                String rootId = api.getResources(r -> r.restApiId(apiId)).items().get(0).id();
                assertEquals(created, scopesOf(api, apiId, rootId));

                CfnStackWaits.updateStack(cf, stack, template(scopes(changed), ""), "UPDATE_COMPLETE");
                assertEquals(changed, scopesOf(api, apiId, rootId));

                CfnStackWaits.updateStack(cf, stack, template(scopes(created), CfnStackWaits.failingResourceAfter("Method")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(changed, scopesOf(api, apiId, rootId));

                CfnStackWaits.updateStack(cf, stack, template("", ""), "UPDATE_COMPLETE");
                assertTrue(scopesOf(api, apiId, rootId).isEmpty());
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    private static List<String> scopesOf(ApiGatewayClient api, String apiId, String rootId) {
        return api.getMethod(r -> r.restApiId(apiId).resourceId(rootId).httpMethod("GET")).authorizationScopes();
    }

    private static String scopes(List<String> scopes) {
        return ",\"AuthorizationScopes\":[\"" + String.join("\",\"", scopes) + "\"]";
    }

    /** One API with a Cognito authorizer and a GET method on its root; {@code extra} adds method properties. */
    private static String template(String extra, String later) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-method-scopes"}},
                  "Authorizer":{"Type":"AWS::ApiGateway::Authorizer","Properties":{"RestApiId":{"Ref":"Api"},
                    "Name":"pool","Type":"COGNITO_USER_POOLS","IdentitySource":"method.request.header.Authorization",
                    "ProviderARNs":["arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_scopes"]}},
                  "Method":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api"},
                    "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},"HttpMethod":"GET",
                    "AuthorizationType":"COGNITO_USER_POOLS","AuthorizerId":{"Ref":"Authorizer"},
                    "Integration":{"Type":"MOCK"}%s}}%s}}
                """.formatted(extra, later);
    }
}
