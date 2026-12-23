package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.CanarySettings;
import software.amazon.awssdk.services.apigateway.model.GetStageResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.Map;

import static io.floci.aws.services.cloudformation.CfnStackTestSupport.physicalId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The DeploymentCanarySettings of an AWS::ApiGateway::Deployment: a canary release on a stage that exists. */
@QuarkusTest
class ApiGatewayDeploymentCanaryCfnIntegrationTest {

    @Test
    void aDeploymentWithCanarySettingsBecomesTheCanaryOfTheStageThatKeepsItsOwnDeployment() {
        String stack = "deployment-canary";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(true), "CREATE_COMPLETE");
            try {
                String apiId = physicalId(cf, stack, "Api");
                String first = physicalId(cf, stack, "First");
                String second = physicalId(cf, stack, "Second");

                GetStageResponse stage = api.getStage(r -> r.restApiId(apiId).stageName("prod"));
                assertEquals(first, stage.deploymentId());
                CanarySettings canary = stage.canarySettings();
                assertNotNull(canary);
                assertEquals(second, canary.deploymentId());
                assertEquals(10.5, canary.percentTraffic().doubleValue());
                assertEquals(Map.of("color", "blue"), canary.stageVariableOverrides());
                assertEquals(false, canary.useStageCache());
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void aCanaryReleaseForAStageThatDoesNotExistFailsTheResourceAndMakesNoDeployment() {
        String stack = "deployment-canary-no-stage";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(false), "ROLLBACK_COMPLETE");
            try {
                String reason = CfnStackWaits.failedResourceReason(stack);
                assertTrue(reason.contains("Stage prod does not exist"), reason);
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }

            String apiId = api.createRestApi(r -> r.name("canary-no-stage")).id();
            try {
                BadRequestException refused = assertThrows(BadRequestException.class,
                        () -> api.createDeployment(r -> r.restApiId(apiId).stageName("prod")
                                .canarySettings(c -> c.percentTraffic(10.0))));
                assertTrue(refused.getMessage().contains("Stage prod does not exist"), refused.getMessage());
                assertTrue(api.getDeployments(r -> r.restApiId(apiId)).items().isEmpty());
            } finally {
                api.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }

    /** One API with a GET method on its root; {@code withFirst} adds the deployment that creates the stage prod. */
    private static String template(boolean withFirst) {
        String first = withFirst ? """
                  "First":{"Type":"AWS::ApiGateway::Deployment","DependsOn":"M","Properties":{
                    "RestApiId":{"Ref":"Api"},"StageName":"prod"}},
                """ : "";
        String after = withFirst ? "\"First\"" : "\"M\"";
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-deployment-canary"}},
                  "M":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api"},
                    "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},"HttpMethod":"GET",
                    "AuthorizationType":"NONE","Integration":{"Type":"MOCK"}}},
                %s
                  "Second":{"Type":"AWS::ApiGateway::Deployment","DependsOn":%s,"Properties":{
                    "RestApiId":{"Ref":"Api"},"StageName":"prod","DeploymentCanarySettings":{
                      "PercentTraffic":10.5,"UseStageCache":false,"StageVariableOverrides":{"color":"blue"}}}}
                }}
                """.formatted(first, after);
    }
}
