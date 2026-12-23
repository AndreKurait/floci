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

/** The StageKeys of an AWS::ApiGateway::ApiKey: stored and returned by the key, changed in place by an update. */
@QuarkusTest
class ApiGatewayApiKeyStageKeysCfnIntegrationTest {

    private static final String LIVE = "[{\"RestApiId\":{\"Ref\":\"Api\"},\"StageName\":{\"Ref\":\"Live\"}}]";
    private static final String LIVE_AND_BETA = "[{\"RestApiId\":{\"Ref\":\"Api\"},\"StageName\":{\"Ref\":\"Live\"}},"
            + "{\"RestApiId\":{\"Ref\":\"Api\"},\"StageName\":\"beta\"}]";

    @Test
    void theKeyReturnsTheStagesOfTheTemplateAndAnUpdateChangesThemInPlace() {
        String stack = "apikey-stage-keys";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(LIVE, ""), "CREATE_COMPLETE");
            try {
                String apiId = physicalId(cf, stack, "Api");
                String keyId = physicalId(cf, stack, "Key");
                assertEquals(List.of(apiId + "/live"), stages(api, keyId));

                CfnStackWaits.updateStack(cf, stack, template(LIVE_AND_BETA, ""), "UPDATE_COMPLETE");
                assertEquals(keyId, physicalId(cf, stack, "Key"), "updated in place");
                assertEquals(List.of(apiId + "/live", apiId + "/beta"), stages(api, keyId));

                CfnStackWaits.updateStack(cf, stack, template(null, ""), "UPDATE_COMPLETE");
                assertEquals(List.of(apiId + "/live", apiId + "/beta"), stages(api, keyId), "a drop keeps them");

                CfnStackWaits.updateStack(cf, stack, template("[]", ""), "UPDATE_COMPLETE");
                assertEquals(List.of(), stages(api, keyId), "an empty list removes them");
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void aFailedStackUpdatePutsBackTheStagesOfTheKey() {
        String stack = "apikey-stage-keys-rollback";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(LIVE, ""), "CREATE_COMPLETE");
            try {
                String apiId = physicalId(cf, stack, "Api");
                String keyId = physicalId(cf, stack, "Key");

                CfnStackWaits.updateStack(cf, stack, template(LIVE_AND_BETA, CfnStackWaits.failingResourceAfter("Key")),
                        "UPDATE_ROLLBACK_COMPLETE");

                assertEquals(List.of(apiId + "/live"), stages(api, keyId));
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void aStageKeyWithoutItsStageNameFailsTheResource() {
        String stack = "apikey-stage-keys-incomplete";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cf, stack, template("[{\"RestApiId\":{\"Ref\":\"Api\"}}]", ""),
                    "ROLLBACK_COMPLETE");
            try {
                String reason = CfnStackWaits.failedResourceReason(stack);
                assertTrue(reason.contains("needs both RestApiId and StageName"), reason);
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    private static List<String> stages(ApiGatewayClient api, String keyId) {
        return api.getApiKey(r -> r.apiKey(keyId)).stageKeys();
    }

    /** A stage "live" on a one-method API and a key; {@code stageKeys} is the key's property, left out when null. */
    private static String template(String stageKeys, String later) {
        String keys = stageKeys == null ? "" : ",\"StageKeys\":" + stageKeys;
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{"Name":"cfn-apikey-stage-keys"}},
                  "M":{"Type":"AWS::ApiGateway::Method","Properties":{"RestApiId":{"Ref":"Api"},
                    "ResourceId":{"Fn::GetAtt":["Api","RootResourceId"]},"HttpMethod":"GET",
                    "AuthorizationType":"NONE","Integration":{"Type":"MOCK"}}},
                  "D":{"Type":"AWS::ApiGateway::Deployment","DependsOn":"M","Properties":{"RestApiId":{"Ref":"Api"}}},
                  "Live":{"Type":"AWS::ApiGateway::Stage","Properties":{"RestApiId":{"Ref":"Api"},
                    "DeploymentId":{"Ref":"D"},"StageName":"live"}},
                  "Key":{"Type":"AWS::ApiGateway::ApiKey","DependsOn":"Live","Properties":{"Enabled":true%s}}%s
                }}
                """.formatted(keys, later);
    }
}
