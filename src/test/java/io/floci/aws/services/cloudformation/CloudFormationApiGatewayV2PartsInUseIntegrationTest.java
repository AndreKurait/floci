package io.floci.aws.services.cloudformation;

import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Deployment;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.failingResourceAfter;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stackAction;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack takes away the integration and the deployment that its route and its stage used: once an update has moved
 * them, the new ones when the update fails, and all of them with the stack. The API is outside the stack, so that it
 * doesn't take its parts with it.
 */
@QuarkusTest
class CloudFormationApiGatewayV2PartsInUseIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    ApiGatewayV2Service service;

    @Inject
    CloudFormationService cloudFormationService;

    private final String stackName = "v2-parts-" + UUID.randomUUID();
    private String apiId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createApi() {
        apiId = service.createApi(REGION, Map.of("name", stackName, "protocolType", "HTTP")).getApiId();
    }

    @AfterEach
    void deleteApi() {
        service.deleteApi(REGION, apiId);
    }

    @Test
    void aRouteAndAStageMoveToNewPartsAndBack() {
        deploy("CreateStack", template("First", ""), "CREATE_COMPLETE");
        Stack created = assertInUse("First");

        deploy("UpdateStack", template("Second", failingResourceAfter("Route", "Stage")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(physicalId(created, "FirstIntegration"),
                physicalId(assertInUse("First"), "FirstIntegration"));

        deploy("UpdateStack", template("Second", ""), "UPDATE_COMPLETE");
        assertInUse("Second");

        deleteStack();
    }

    @Test
    void aDeploymentThatNamesItsStageGoesWithTheStack() {
        deploy("CreateStack", """
                {"Resources":{
                  "Stage":{"Type":"AWS::ApiGatewayV2::Stage","Properties":{"ApiId":"%1$s","StageName":"live"}},
                  "Deployment":{"Type":"AWS::ApiGatewayV2::Deployment","Properties":{
                    "ApiId":"%1$s","StageName":{"Ref":"Stage"}}}}}
                """.formatted(apiId), "CREATE_COMPLETE");
        assertEquals(physicalId(stack(cloudFormationService, stackName), "Deployment"),
                service.getStage(REGION, apiId, "live").getDeploymentId());

        deleteStack();
    }

    @Test
    void aRouteToAnIntegrationThatIsNotThereFailsTheStack() {
        stackAction("CreateStack", stackName, """
                {"Resources":{"Route":{"Type":"AWS::ApiGatewayV2::Route","Properties":{
                  "ApiId":"%s","RouteKey":"GET /items","Target":"integrations/abc1234"}}}}
                """.formatted(apiId));
        CfnStackWaits.awaitStatus(stackName, "ROLLBACK_COMPLETE");
        assertEquals("Unable to find route target of type integrations with ID abc1234",
                CfnStackWaits.failedResourceReason(stackName));
        assertEquals(List.of(), service.getRoutes(REGION, apiId));
    }

    private void deploy(String action, String template, String status) {
        stackAction(action, stackName, template);
        CfnStackWaits.awaitStatus(stackName, status);
    }

    private void deleteStack() {
        stackAction("DeleteStack", stackName, null);
        CfnStackWaits.awaitStackDeleted(stackName);
        assertEquals(List.of(), service.getRoutes(REGION, apiId));
        assertEquals(List.of(), service.getIntegrations(REGION, apiId));
        assertEquals(List.of(), service.getStages(REGION, apiId));
        assertEquals(List.of(), service.getDeployments(REGION, apiId));
    }

    /** The route and the stage use the {@code generation}'s parts, the only ones the API has. */
    private Stack assertInUse(String generation) {
        Stack stack = stack(cloudFormationService, stackName);
        String integrationId = physicalId(stack, generation + "Integration");
        String deploymentId = physicalId(stack, generation + "Deployment");
        assertEquals(List.of("integrations/" + integrationId),
                service.getRoutes(REGION, apiId).stream().map(Route::getTarget).toList());
        assertEquals(List.of(integrationId),
                service.getIntegrations(REGION, apiId).stream().map(Integration::getIntegrationId).toList());
        assertEquals(deploymentId, service.getStage(REGION, apiId, "live").getDeploymentId());
        assertEquals(List.of(deploymentId),
                service.getDeployments(REGION, apiId).stream().map(Deployment::getDeploymentId).toList());
        return stack;
    }

    private static String physicalId(Stack stack, String logicalId) {
        return stack.getResources().get(logicalId).getPhysicalId();
    }

    private String template(String generation, String extraResources) {
        return """
                {"Resources":{
                  "%2$sIntegration":{"Type":"AWS::ApiGatewayV2::Integration","Properties":{
                    "ApiId":"%1$s","IntegrationType":"HTTP_PROXY","IntegrationMethod":"GET",
                    "IntegrationUri":"https://a.example","PayloadFormatVersion":"1.0"}},
                  "Route":{"Type":"AWS::ApiGatewayV2::Route","Properties":{
                    "ApiId":"%1$s","RouteKey":"GET /items",
                    "Target":{"Fn::Join":["/",["integrations",{"Ref":"%2$sIntegration"}]]}}},
                  "%2$sDeployment":{"Type":"AWS::ApiGatewayV2::Deployment","DependsOn":"Route",
                    "Properties":{"ApiId":"%1$s"}},
                  "Stage":{"Type":"AWS::ApiGatewayV2::Stage","Properties":{
                    "ApiId":"%1$s","StageName":"live","DeploymentId":{"Ref":"%2$sDeployment"}}}%3$s}}
                """.formatted(apiId, generation, extraResources);
    }
}
