package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ApiGatewayBasePathStageOrderIntegrationTest {
    @ParameterizedTest
    @CsvSource({"gamma, CREATE_COMPLETE", "absent, ROLLBACK_COMPLETE"})
    void mappingToLiteralStage(String stage, String expectedStatus) {
        String stack = "rest-stage-order-" + stage;
        String template = """
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Api":{"Type":"AWS::Serverless::Api","Properties":{"StageName":"gamma",
                    "DefinitionBody":{"swagger":"2.0","info":{"title":"stage-order","version":"1"},"paths":{}}}},
                  "Domain":{"Type":"AWS::ApiGateway::DomainName","Properties":{
                    "DomainName":"%s.example.test","EndpointConfiguration":{"Types":["REGIONAL"]},
                    "RegionalCertificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/test"}},
                  "Mapping":{"Type":"AWS::ApiGateway::BasePathMapping","Properties":{
                    "DomainName":{"Ref":"Domain"},"RestApiId":{"Ref":"Api"},"Stage":"%s"}}}}
                """.formatted(stack, stage);
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            try {
                CfnStackWaits.createStack(cf, stack, template, expectedStatus);
                if ("absent".equals(stage)) {
                    assertTrue(cf.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                            .anyMatch(e -> "Mapping".equals(e.logicalResourceId())
                                    && "Invalid stage identifier specified".equals(e.resourceStatusReason())));
                }
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }
}
