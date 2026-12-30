package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetStageResponse;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * UpdateStage refuses a patch path it does not know with AWS's list of the paths it does, as AWS's evaluation suite
 * records it, instead of answering 200 and changing nothing.
 */
@QuarkusTest
class ApiGatewayStagePatchPathIntegrationTest {

    private static final String PATHS = "[/deploymentId, /description, /cacheClusterEnabled, /cacheClusterSize, "
            + "/clientCertificateId, /accessLogSettings, /accessLogSettings/destinationArn, "
            + "/accessLogSettings/format, /{resourcePath}/{httpMethod}/metrics/enabled, "
            + "/{resourcePath}/{httpMethod}/logging/dataTrace, /{resourcePath}/{httpMethod}/logging/loglevel, "
            + "/{resourcePath}/{httpMethod}/throttling/burstLimit/{resourcePath}/{httpMethod}/throttling/rateLimit"
            + "/{resourcePath}/{httpMethod}/caching/ttlInSeconds, /{resourcePath}/{httpMethod}/caching/enabled, "
            + "/{resourcePath}/{httpMethod}/caching/dataEncrypted, "
            + "/{resourcePath}/{httpMethod}/caching/requireAuthorizationForCacheControl, "
            + "/{resourcePath}/{httpMethod}/caching/unauthorizedCacheControlHeaderStrategy, "
            + "/*/*/metrics/enabled, /*/*/logging/dataTrace, /*/*/logging/loglevel, "
            + "/*/*/throttling/burstLimit /*/*/throttling/rateLimit /*/*/caching/ttlInSeconds, "
            + "/*/*/caching/enabled, /*/*/caching/dataEncrypted, "
            + "/*/*/caching/requireAuthorizationForCacheControl, "
            + "/*/*/caching/unauthorizedCacheControlHeaderStrategy, /variables/{variable_name}, /tracingEnabled]";

    private ApiGatewayClient client;
    private String apiId;

    @BeforeEach
    void createDeployedApi() {
        client = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder());
        apiId = client.createRestApi(r -> r.name("stage-patch-path")).id();
        client.createDeployment(r -> r.restApiId(apiId).stageName("dev"));
    }

    @AfterEach
    void deleteApi() {
        try {
            client.deleteRestApi(r -> r.restApiId(apiId));
        } finally {
            client.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/nope", "/sim2realNoSuchField", "/~1pets~1GET/throttling/rateLimit",
            "/metrics/enabled"})
    void aReplaceOnAnUnknownPathIsRefusedWithTheListOfPaths(String path) {
        AwsSdkErrors.assertAwsError("BadRequestException", 400,
                "Invalid method setting path: " + path + ". Must be one of: " + PATHS,
                () -> updateStage(patch(Op.REPLACE, path, "1")));
    }

    @Test
    void anAddOnAnUnknownPathIsRefusedAsAnAdd() {
        AwsSdkErrors.assertAwsError("BadRequestException", 400,
                "Invalid add operation with path: /sim2realNoSuchField",
                () -> updateStage(patch(Op.ADD, "/sim2realNoSuchField", "1")));
    }

    @Test
    void aRefusedOperationLeavesTheStageAsItWas() {
        updateStage(patch(Op.REPLACE, "/description", "before"));

        AwsSdkErrors.assertAwsError("BadRequestException", 400,
                "Invalid method setting path: /nope. Must be one of: " + PATHS,
                () -> updateStage(patch(Op.REPLACE, "/description", "after"), patch(Op.REPLACE, "/nope", "1")));

        assertEquals("before", stage().description());
    }

    @Test
    void aReplaceOnTheWholeAccessLogSettingsIsRefusedWithItsTwoPaths() {
        updateStage(patch(Op.REPLACE, "/accessLogSettings/format", "$context.requestId"));

        AwsSdkErrors.assertAwsError("BadRequestException", 400,
                "Invalid accessLogSettings path. Must be one of : [/accessLogSettings/destinationArn, "
                        + "/accessLogSettings/format]",
                () -> updateStage(patch(Op.REPLACE, "/accessLogSettings", "$context.status")));

        assertEquals("$context.requestId", stage().accessLogSettings().format());
    }

    @Test
    void aRemoveOnTheWholeAccessLogSettingsStaysAccepted() {
        updateStage(patch(Op.REPLACE, "/accessLogSettings/format", "$context.requestId"));

        updateStage(patch(Op.REMOVE, "/accessLogSettings", null));

        assertNull(stage().accessLogSettings());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/variables", "/methodSettings"})
    void aReplaceOnAWholeCollectionStaysAccepted(String path) {
        GetStageResponse before = stage();

        updateStage(patch(Op.REPLACE, path, "{}"));

        GetStageResponse after = stage();
        assertEquals(before.variables(), after.variables());
        assertEquals(before.methodSettings(), after.methodSettings());
    }

    @Test
    void aReplaceOnTheWholeCanarySettingsStaysAcceptedAndIsNotStored() {
        updateStage(patch(Op.REPLACE, "/canarySettings", "10"));

        assertNull(stage().canarySettings());
    }

    @Test
    void aReplaceOnACanaryMemberIsAnsweredAsAwsAnswersItAndIsNotStored() {
        updateStage(patch(Op.REPLACE, "/canarySettings/percentTraffic", "10"));

        assertNull(stage().canarySettings());
    }

    private void updateStage(PatchOperation... operations) {
        client.updateStage(r -> r.restApiId(apiId).stageName("dev").patchOperations(operations));
    }

    private GetStageResponse stage() {
        return client.getStage(r -> r.restApiId(apiId).stageName("dev"));
    }

    private static PatchOperation patch(Op op, String path, String value) {
        return PatchOperation.builder().op(op).path(path).value(value).build();
    }
}
