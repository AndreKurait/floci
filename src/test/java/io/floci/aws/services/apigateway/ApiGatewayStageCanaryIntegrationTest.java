package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ApiGatewayException;
import software.amazon.awssdk.services.apigateway.model.CanarySettings;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stage's canary and client certificate id: given at creation, patched, removed, and kept when a patch is refused. */
@QuarkusTest
class ApiGatewayStageCanaryIntegrationTest {

    @Test
    void aStageKeepsTheCanaryAndClientCertificateItIsCreatedWithAndTakesPatchesToThem() {
        try (ApiGatewayClient client = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder())) {
            String apiId = client.createRestApi(r -> r.name("stage-canary")).id();
            String certificate = client.generateClientCertificate(r -> r.description("canary")).clientCertificateId();
            try {
                String deploymentId = client.createDeployment(r -> r.restApiId(apiId)).id();
                String canaryId = client.createDeployment(r -> r.restApiId(apiId)).id();
                CanarySettings canary = CanarySettings.builder().percentTraffic(10.0).deploymentId(canaryId)
                        .useStageCache(false).stageVariableOverrides(Map.of("a", "x")).build();
                assertEquals(canary, client.createStage(r -> r.restApiId(apiId).stageName("prod")
                        .deploymentId(deploymentId).canarySettings(canary).variables(Map.of("a", "1")))
                        .canarySettings());
                assertEquals(canary, client.getStage(r -> r.restApiId(apiId).stageName("prod")).canarySettings());
                assertNull(client.getStage(r -> r.restApiId(apiId).stageName("prod")).clientCertificateId());

                CanarySettings patched = client.updateStage(r -> r.restApiId(apiId).stageName("prod").patchOperations(
                        patch(Op.REPLACE, "/canarySettings/percentTraffic", "30"),
                        patch(Op.REPLACE, "/canarySettings/stageVariableOverrides/b", "y"),
                        patch(Op.REMOVE, "/canarySettings/stageVariableOverrides/a", null),
                        patch(Op.REPLACE, "/clientCertificateId", certificate))).canarySettings();
                assertEquals(CanarySettings.builder().percentTraffic(30.0).deploymentId(canaryId).useStageCache(false)
                        .stageVariableOverrides(Map.of("b", "y")).build(), patched);
                assertEquals(certificate,
                        client.getStage(r -> r.restApiId(apiId).stageName("prod")).clientCertificateId());

                ApiGatewayException refused = assertThrows(ApiGatewayException.class,
                        () -> client.updateStage(r -> r.restApiId(apiId).stageName("prod").patchOperations(
                                patch(Op.REPLACE, "/description", "never stored"),
                                patch(Op.REPLACE, "/canarySettings/percentTraffic", "120"))));
                assertEquals(400, refused.statusCode());
                assertEquals(patched, client.getStage(r -> r.restApiId(apiId).stageName("prod")).canarySettings());
                assertNull(client.getStage(r -> r.restApiId(apiId).stageName("prod")).description());

                client.updateStage(r -> r.restApiId(apiId).stageName("prod")
                        .patchOperations(patch(Op.REMOVE, "/canarySettings", null)));
                assertNull(client.getStage(r -> r.restApiId(apiId).stageName("prod")).canarySettings());
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
                client.deleteClientCertificate(r -> r.clientCertificateId(certificate));
            }
        }
    }

    @Test
    void aStageCreatedWithAnOutOfRangeCanaryShareIsRefused() {
        try (ApiGatewayClient client = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder())) {
            String apiId = client.createRestApi(r -> r.name("stage-canary-range")).id();
            try {
                String deploymentId = client.createDeployment(r -> r.restApiId(apiId)).id();
                ApiGatewayException refused = assertThrows(ApiGatewayException.class,
                        () -> client.createStage(r -> r.restApiId(apiId).stageName("prod").deploymentId(deploymentId)
                                .canarySettings(CanarySettings.builder().percentTraffic(101.0).build())));
                assertEquals(400, refused.statusCode());
                assertThrows(ApiGatewayException.class, () -> client.getStage(r -> r.restApiId(apiId).stageName("prod")));
            } finally {
                client.deleteRestApi(r -> r.restApiId(apiId));
            }
        }
    }

    private static PatchOperation patch(Op op, String path, String value) {
        return PatchOperation.builder().op(op).path(path).value(value).build();
    }
}
