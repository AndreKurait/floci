package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The names a template gives in {@code DependsOn} for the stage SAM makes of an {@code AWS::Serverless::Api}. SAM names
 * that stage {@code <Api><StageName>Stage} for a literal alphanumeric StageName and {@code <Api>Stage} when the name is an
 * intrinsic, so a dependency on either must find the stage, and one on a name SAM does not produce is refused as a
 * dependency on a resource the template does not define.
 */
@QuarkusTest
class SamApiStageNamePatternsIntegrationTest {
    private static final String ACCOUNT = "000000000772";

    private static String template(String stageName, String dependsOn) {
        return """
                {"Transform":"AWS::Serverless-2016-10-31",
                 "Parameters":{"Stage":{"Type":"String","Default":"gamma"}},
                 "Resources":{
                  "Api":{"Type":"AWS::Serverless::Api","Properties":{"StageName":%s,
                    "DefinitionBody":{"swagger":"2.0","info":{"title":"patterns","version":"1"},"paths":{}}}},
                  "Domain":{"Type":"AWS::ApiGateway::DomainName","Properties":{
                    "DomainName":"patterns.example.test","EndpointConfiguration":{"Types":["REGIONAL"]},
                    "RegionalCertificateArn":"arn:aws:acm:us-east-1:000000000772:certificate/test"}},
                  "Mapping":{"Type":"AWS::ApiGateway::BasePathMapping","DependsOn":"%s","Properties":{
                    "DomainName":{"Ref":"Domain"},"RestApiId":{"Ref":"Api"},"Stage":"gamma"}}}}
                """.formatted(stageName, dependsOn);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "literal name|\"gamma\"|ApigammaStage|CREATE_COMPLETE",
            "intrinsic name|{\"Ref\":\"Stage\"}|ApiStage|CREATE_COMPLETE",
            "no Stage suffix|\"gamma\"|Apigamma|none",
            "wrong stage name|\"gamma\"|ApialphaStage|none"})
    void aDependencyOnTheExpandedStage(String ignored, String stageName, String dependsOn, String expected) {
        String stack = "sam-stage-names-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            if ("none".equals(expected)) {
                // CloudFormation refuses a dependency on a resource the template does not define, before creating anything.
                cfn.createStack(request -> request.stackName(stack).templateBody(template(stageName, dependsOn)));
                try {
                    Stack failed = CfnStackWaits.awaitStatus(cfn, stack, "CREATE_FAILED");
                    assertTrue(failed.stackStatusReason().contains("Unresolved resource dependencies [" + dependsOn + "]"),
                            failed.stackStatusReason());
                } finally {
                    CfnStackWaits.deleteStack(cfn, stack);
                }
                return;
            }
            try {
                CfnStackWaits.createStack(cfn, stack, template(stageName, dependsOn), expected);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }
}
