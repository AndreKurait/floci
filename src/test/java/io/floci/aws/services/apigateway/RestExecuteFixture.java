package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The REST API {@code api}, whose {@code POST /} in the stage {@code prod} invokes the function with a role. */
class RestExecuteFixture extends ExecuteApiFixture {
    static final String INVOKE = "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/POST/";

    final ApiGatewayService gateway = mock(ApiGatewayService.class);
    final Integration integration = new Integration();
    final MethodConfig method = new MethodConfig();
    final ApiGatewayResource resource = new ApiGatewayResource();
    final RestApi restApi = new RestApi();
    final Stage stage = new Stage();
    private ApiGatewayExecuteController controller;

    RestExecuteFixture() {
        integration.setType("AWS_PROXY");
        integration.setUri("backend:live");
        integration.setCredentials(ROLE);
        method.setAuthorizationType("NONE");
        method.setMethodIntegration(integration);
        resource.setId("root");
        resource.setPath("/");
        resource.setResourceMethods(Map.of("POST", method));
        when(gateway.resolveRestApiRegion(REGION, "api")).thenReturn(REGION);
        when(gateway.getRestApi(REGION, "api")).thenReturn(restApi);
        when(gateway.getResources(REGION, "api")).thenReturn(List.of(resource));
        when(gateway.getStage(REGION, "api", "prod")).thenReturn(stage);
        when(gateway.stageWithResponseCache(REGION, "api", "prod"))
                .thenReturn(new ApiGatewayService.StageWithResponseCache(stage, new ConcurrentHashMap<>()));
    }

    ApiGatewayExecuteController controller() {
        if (controller == null) {
            controller = controller(gateway, null, new ApiGatewayExecuteRouteContext());
        }
        return controller;
    }

    @Override
    Response call() {
        return controller().handlePost(headers, uri, "api", "prod", "", new byte[0]);
    }

    static String invocationOf(String function) {
        return "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/" + function + "/invocations";
    }

    /** Puts a TOKEN authorizer that invokes {@code function} before the method and sends it a token. */
    Authorizer tokenAuthorizer(String function, String ttlSeconds) {
        Authorizer authorizer = new Authorizer();
        authorizer.setId("auth");
        authorizer.setType("TOKEN");
        authorizer.setAuthorizerUri(invocationOf(function));
        authorizer.setAuthorizerResultTtlInSeconds(ttlSeconds);
        authorizer.setIdentitySource("method.request.header.Authorization");
        when(gateway.getAuthorizer(REGION, "api", "auth")).thenReturn(authorizer);
        method.setAuthorizationType("CUSTOM");
        method.setAuthorizerId("auth");
        sendToken("token");
        return authorizer;
    }

    /** Has the stage cache every method's responses for an hour. */
    void cacheResponses() {
        MethodSetting setting = new MethodSetting();
        setting.setCachingEnabled(true);
        setting.setCacheTtlInSeconds(3600);
        stage.setMethodSettings(Map.of("*/*", setting));
        stage.setCacheClusterEnabled(true);
    }

    /** Gives the API the resource policy {@code document}. */
    void policy(String document) {
        when(provider.getResourcePolicies("execute-api", INVOKE))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(document, OWNER)));
    }

    /** One statement on {@code execute-api:Invoke}; {@code condition} follows its resource as it is written. */
    static String document(String effect, String principal, String resource, String condition) {
        String value = "*".equals(principal) ? "\"*\"" : principal;
        return "{\"Statement\":{\"Effect\":\"" + effect + "\",\"Principal\":" + value
                + ",\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + resource + "\"" + condition + "}}";
    }
}
