package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.TestAccount;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.Authorizer;
import software.amazon.awssdk.services.apigatewayv2.model.Deployment;
import software.amazon.awssdk.services.apigatewayv2.model.Integration;
import software.amazon.awssdk.services.apigatewayv2.model.Route;
import software.amazon.awssdk.services.apigatewayv2.model.Stage;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.List;

/** One stack of API Gateway V2 resources in an account that its test alone uses. */
abstract class ApiGatewayV2StackFixture {

    static final String STACK = "http-apis";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    final ApiGatewayV2Client api = account.client(ApiGatewayV2Client.builder());
    final CloudFormationClient cfn = account.client(CloudFormationClient.builder());

    /** The resources an API is the parent of, each with what a template has to say of it beside its {@code ApiId}. */
    enum Child {
        ROUTE("Route", "\"RouteKey\": \"GET /items\""),
        STAGE("Stage", "\"StageName\": \"prod\""),
        DEPLOYMENT("Deployment", "\"Description\": \"%s\""),
        INTEGRATION("Integration", "\"IntegrationType\": \"HTTP_PROXY\", \"IntegrationUri\": \"http://example.invalid\""),
        AUTHORIZER("Authorizer", """
                "Name": "auth", "AuthorizerType": "JWT", "IdentitySource": ["$request.header.Authorization"],
                "JwtConfiguration": {"Issuer": "https://example.invalid", "Audience": ["test"]}""");

        private final String type;
        private final String properties;

        Child(String type, String properties) {
            this.type = type;
            this.properties = properties;
        }

        /** A template whose resource {@code Child} is of this type, under the API that {@code apiId}, a JSON value, is. */
        String template(String apiId, String description) {
            return """
                    {"Description": "%1$s", "Resources": {
                      "Child": {"Type": "AWS::ApiGatewayV2::%2$s", "Properties": {"ApiId": %3$s, %4$s}}}}"""
                    .formatted(description, type, apiId, properties.formatted(description));
        }

        /** The identifiers of the API's children of this type. */
        List<String> idsIn(String apiId, ApiGatewayV2Client api) {
            return switch (this) {
                case ROUTE -> api.getRoutes(r -> r.apiId(apiId)).items().stream().map(Route::routeId).toList();
                case STAGE -> api.getStages(r -> r.apiId(apiId)).items().stream().map(Stage::stageName).toList();
                case DEPLOYMENT -> api.getDeployments(r -> r.apiId(apiId)).items().stream()
                        .map(Deployment::deploymentId).toList();
                case INTEGRATION -> api.getIntegrations(r -> r.apiId(apiId)).items().stream()
                        .map(Integration::integrationId).toList();
                case AUTHORIZER -> api.getAuthorizers(r -> r.apiId(apiId)).items().stream()
                        .map(Authorizer::authorizerId).toList();
            };
        }
    }

    String createApi() {
        return api.createApi(r -> r.name("api").protocolType("HTTP")).apiId();
    }

    void create(String template) {
        CfnStackWaits.createStack(cfn, STACK, template, "CREATE_COMPLETE");
    }

    void update(String template, String status) {
        CfnStackWaits.updateStack(cfn, STACK, template, status);
    }

    String physicalId(String logicalId) {
        return cfn.describeStackResource(r -> r.stackName(STACK).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    static String quoted(String value) {
        return "\"" + value + "\"";
    }

    /** {@code template} with a resource that fails once the one named {@code logicalId} is done. */
    static String failingAfter(String logicalId, String template) {
        return template.substring(0, template.length() - 2) + CfnStackWaits.failingResourceAfter(logicalId) + "}}";
    }
}
