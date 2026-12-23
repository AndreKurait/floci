package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetAuthorizerResponse;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import static io.floci.aws.services.cloudformation.CfnStackTestSupport.physicalId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The IdentityValidationExpression and AuthType of an AWS::ApiGateway::Authorizer, created, changed, dropped
 * and rolled back through a stack, and cleared by an UpdateAuthorizer patch.
 */
@QuarkusTest
class ApiGatewayAuthorizerSettingsCfnIntegrationTest {

    @Test
    void stackAuthorizerSettingsAreCreatedChangedDroppedAndRolledBackThroughTheSdk() {
        String stack = "authorizer-settings";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(settings("^Bearer .*", "custom"), ""), "CREATE_COMPLETE");
            try {
                String apiId = physicalId(cf, stack, "Api");
                String authorizerId = physicalId(cf, stack, "Authorizer");
                assertSettings(api, apiId, authorizerId, "^Bearer .*", "custom");

                CfnStackWaits.updateStack(cf, stack, template(settings("^Token .*", "jwt-ish"), ""), "UPDATE_COMPLETE");
                assertEquals(authorizerId, physicalId(cf, stack, "Authorizer"));
                assertSettings(api, apiId, authorizerId, "^Token .*", "jwt-ish");

                CfnStackWaits.updateStack(cf, stack,
                        template(settings("^Bearer .*", "custom"), CfnStackWaits.failingResourceAfter("Authorizer")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertSettings(api, apiId, authorizerId, "^Token .*", "jwt-ish");

                CfnStackWaits.updateStack(cf, stack, template("", ""), "UPDATE_COMPLETE");
                assertSettings(api, apiId, authorizerId, null, null);

                api.updateAuthorizer(r -> r.restApiId(apiId).authorizerId(authorizerId).patchOperations(
                        PatchOperation.builder().op(Op.REPLACE).path("/identityValidationExpression").value("^A.*").build(),
                        PatchOperation.builder().op(Op.REPLACE).path("/authType").value("custom").build()));
                assertSettings(api, apiId, authorizerId, "^A.*", "custom");
                api.updateAuthorizer(r -> r.restApiId(apiId).authorizerId(authorizerId).patchOperations(
                        PatchOperation.builder().op(Op.REMOVE).path("/identityValidationExpression").build(),
                        PatchOperation.builder().op(Op.REMOVE).path("/authType").build()));
                assertSettings(api, apiId, authorizerId, null, null);
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    private static void assertSettings(ApiGatewayClient api, String apiId, String authorizerId, String expression,
                                       String authType) {
        GetAuthorizerResponse authorizer = api.getAuthorizer(r -> r.restApiId(apiId).authorizerId(authorizerId));
        if (expression == null) {
            assertNull(authorizer.identityValidationExpression());
        } else {
            assertEquals(expression, authorizer.identityValidationExpression());
        }
        if (authType == null) {
            assertNull(authorizer.authType());
        } else {
            assertEquals(authType, authorizer.authType());
        }
    }

    private static String settings(String expression, String authType) {
        return ",\"IdentityValidationExpression\":\"" + expression + "\",\"AuthType\":\"" + authType + "\"";
    }

    /** One API with a TOKEN authorizer; {@code extra} adds authorizer properties and {@code later} resources. */
    private static String template(String extra, String later) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-authorizer-settings"}},
                  "Authorizer":{"Type":"AWS::ApiGateway::Authorizer","Properties":{"RestApiId":{"Ref":"Api"},
                    "Name":"token","Type":"TOKEN","AuthorizerUri":"arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:auth/invocations",
                    "IdentitySource":"method.request.header.Authorization"%s}}%s}}
                """.formatted(extra, later);
    }
}
