package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetStageResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code AWS::Serverless::Api} with a named stage, and the resources that real SAM output makes depend on the stage
 * SAM expands it to ({@code <Api><StageName>Stage}): a base path mapping naming the stage, and a usage plan and an API
 * key bound to it. Each must find the stage when it is provisioned, and the stage must carry the API's access log and
 * method settings. The other stage settings an Api declares (variables, tracing, tags, cache and canary) are handed to
 * the stage as SAM does; the Stage provisioner applies the ones {@code writable-property-gaps.tsv} does not list.
 */
@QuarkusTest
class SamApiNamedStageDependencyIntegrationTest {
    private static final String ACCOUNT = "000000000771";

    @Test
    void resourcesThatDependOnTheExpandedStageFindIt() {
        String stack = "sam-api-stage-" + UUID.randomUUID();
        String template = """
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "LogGroup":{"Type":"AWS::Logs::LogGroup"},
                  "Api":{"Type":"AWS::Serverless::Api","Properties":{
                    "StageName":"staging",
                    "AccessLogSetting":{"DestinationArn":{"Fn::GetAtt":["LogGroup","Arn"]},
                      "Format":"$context.requestId"},
                    "MethodSettings":[{"ResourcePath":"/*","HttpMethod":"*","ThrottlingBurstLimit":50,
                      "ThrottlingRateLimit":25}],
                    "DefinitionBody":{"openapi":"3.0.1","info":{"title":"named-stage","version":"1"},
                      "paths":{"/ping":{"get":{"responses":{"200":{"description":"ok"}},
                        "x-amazon-apigateway-integration":{"type":"MOCK",
                          "requestTemplates":{"application/json":"{\\"statusCode\\":200}"}}}}}}}},
                  "Domain":{"Type":"AWS::ApiGateway::DomainName","Properties":{
                    "DomainName":"named-stage.example.test","EndpointConfiguration":{"Types":["REGIONAL"]},
                    "RegionalCertificateArn":"arn:aws:acm:us-east-1:000000000771:certificate/test"}},
                  "Mapping":{"Type":"AWS::ApiGateway::BasePathMapping","DependsOn":"ApistagingStage","Properties":{
                    "DomainName":{"Ref":"Domain"},"RestApiId":{"Ref":"Api"},"Stage":"staging"}},
                  "Plan":{"Type":"AWS::ApiGateway::UsagePlan","DependsOn":"ApistagingStage","Properties":{
                    "ApiStages":[{"ApiId":{"Ref":"Api"},"Stage":"staging"}]}},
                  "Key":{"Type":"AWS::ApiGateway::ApiKey","DependsOn":"ApistagingStage","Properties":{
                    "Enabled":true,"StageKeys":[{"RestApiId":{"Ref":"Api"},"StageName":"staging"}]}},
                  "PlanKey":{"Type":"AWS::ApiGateway::UsagePlanKey","Properties":{
                    "KeyId":{"Ref":"Key"},"KeyType":"API_KEY","UsagePlanId":{"Ref":"Plan"}}}},
                 "Outputs":{"ApiId":{"Value":{"Ref":"Api"}},"PlanId":{"Value":{"Ref":"Plan"}}}}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             ApiGatewayClient gateway = AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            try {
                Map<String, String> out = CfnStackWaits.createStack(cfn, stack, template, "CREATE_COMPLETE").outputs()
                        .stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
                GetStageResponse stage = gateway.getStage(request -> request.restApiId(out.get("ApiId")).stageName("staging"));
                assertEquals("staging", stage.stageName());
                assertNotNull(stage.deploymentId(), "the stage points at the deployment");
                assertNotNull(stage.accessLogSettings(), "the stage carries the API's access log setting");
                assertEquals("$context.requestId", stage.accessLogSettings().format());
                assertTrue(stage.methodSettings().values().stream()
                        .anyMatch(settings -> settings.throttlingBurstLimit() != null
                                && settings.throttlingBurstLimit() == 50), stage.methodSettings().toString());
                assertEquals(out.get("ApiId"), gateway.getBasePathMappings(request ->
                        request.domainName("named-stage.example.test")).items().getFirst().restApiId());
                assertFalse(gateway.getUsagePlan(request -> request.usagePlanId(out.get("PlanId"))).apiStages().isEmpty(),
                        "the usage plan is bound to the stage");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }
}
