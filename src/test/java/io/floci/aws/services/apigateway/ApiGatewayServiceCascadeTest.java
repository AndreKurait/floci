package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.IntegrationResponse;
import io.floci.aws.services.apigateway.model.Stage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a delete or a patch has to take with it, or leave alone, in the stores behind the REST API service. */
class ApiGatewayServiceCascadeTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private ApiGatewayService service;
    private String apiId;
    private String rootId;

    @BeforeEach
    void setUp() {
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation ->
                stores.computeIfAbsent(invocation.getArgument(1, String.class),
                        ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT)));
        when(storageFactory.create(anyString(), anyString(), any(), any())).thenAnswer(invocation ->
                stores.computeIfAbsent(invocation.getArgument(1, String.class),
                        ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT)));
        service = new ApiGatewayService(storageFactory, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(TlsCertificateManager.class), new RegionResolver(REGION, ACCOUNT));
        apiId = service.createRestApi(REGION, Map.of("name", "cascade")).getId();
        rootId = service.getResources(REGION, apiId).stream()
                .filter(resource -> "/".equals(resource.getPath()))
                .findFirst().orElseThrow().getId();
    }

    @Test
    void deletingAResourceDeletesTheResourcesBelowIt() {
        ApiGatewayResource users = service.createResource(REGION, apiId, rootId, Map.of("pathPart", "users"));
        ApiGatewayResource user = service.createResource(REGION, apiId, users.getId(), Map.of("pathPart", "{id}"));
        ApiGatewayResource orders = service.createResource(REGION, apiId, user.getId(), Map.of("pathPart", "orders"));
        ApiGatewayResource health = service.createResource(REGION, apiId, rootId, Map.of("pathPart", "health"));

        service.deleteResource(REGION, apiId, users.getId());

        assertThat(service.getResources(REGION, apiId).stream().map(ApiGatewayResource::getPath).sorted().toList(),
                contains("/", "/health"));
        assertNotFound(() -> service.getResource(REGION, apiId, user.getId()));
        assertNotFound(() -> service.getResource(REGION, apiId, orders.getId()));
        assertEquals("/health", service.getResource(REGION, apiId, health.getId()).getPath());
    }

    @Test
    void deletingResourcesWithCyclingParentLinksTerminatesAndLeavesOtherBranches() {
        ApiGatewayResource parent = service.createResource(REGION, apiId, rootId, Map.of("pathPart", "parent"));
        ApiGatewayResource child = service.createResource(REGION, apiId, parent.getId(), Map.of("pathPart", "child"));
        ApiGatewayResource sibling = service.createResource(REGION, apiId, rootId, Map.of("pathPart", "sibling"));
        parent.setParentId(child.getId());

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> service.deleteResource(REGION, apiId, parent.getId()));

        assertNotFound(() -> service.getResource(REGION, apiId, parent.getId()));
        assertNotFound(() -> service.getResource(REGION, apiId, child.getId()));
        assertEquals("/sibling", service.getResource(REGION, apiId, sibling.getId()).getPath());
        assertEquals("/", service.getResource(REGION, apiId, rootId).getPath());
    }

    @Test
    void patchingAnIntegrationResponseKeepsItsContentHandling() {
        service.putMethod(REGION, apiId, rootId, "GET", Map.of("authorizationType", "NONE"));
        service.putIntegration(REGION, apiId, rootId, "GET", Map.of("type", "MOCK"));
        service.putIntegrationResponse(REGION, apiId, rootId, "GET", "200",
                Map.of("selectionPattern", "", "contentHandling", "CONVERT_TO_BINARY"));

        IntegrationResponse patched = service.updateIntegrationResponse(REGION, apiId, rootId, "GET", "200",
                List.of(Map.of("op", "replace", "path", "/selectionPattern", "value", "2\\d{2}")));

        assertEquals("2\\d{2}", patched.selectionPattern());
        assertEquals("CONVERT_TO_BINARY", patched.contentHandling());
        assertEquals("CONVERT_TO_BINARY",
                service.getIntegrationResponse(REGION, apiId, rootId, "GET", "200").contentHandling());
    }

    @Test
    void deletingARestApiDeletesItsAuthorizers() {
        String authorizerId = service.createAuthorizer(REGION, apiId, Map.of(
                "name", "tokens", "type", "TOKEN", "identitySource", "method.request.header.Authorization",
                "authorizerUri", "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                        + "arn:aws:lambda:us-east-1:000000000000:function:auth/invocations")).getId();

        service.deleteRestApi(REGION, apiId);

        assertNotFound(() -> service.getAuthorizer(REGION, apiId, authorizerId));
    }

    @Test
    void removePatchDeletesAStageVariable() {
        String deploymentId = service.createDeployment(REGION, apiId, new HashMap<>()).id();
        Map<String, Object> request = new HashMap<>();
        request.put("stageName", "dev");
        request.put("deploymentId", deploymentId);
        request.put("variables", new HashMap<>(Map.of("keep", "1", "drop", "2")));
        service.createStage(REGION, apiId, request);

        Stage patched = service.updateStage(REGION, apiId, "dev",
                List.of(Map.of("op", "remove", "path", "/variables/drop")));

        assertEquals(Map.of("keep", "1"), patched.getVariables());
        assertFalse(service.getStage(REGION, apiId, "dev").getVariables().containsKey("drop"));
    }

    @Test
    void deletingAUsagePlanDeletesItsKeys() {
        String planId = service.createUsagePlan(REGION, Map.of("name", "plan")).getId();
        String keyId = service.createApiKey(REGION, Map.of("name", "key", "enabled", true)).getId();
        service.createUsagePlanKey(REGION, planId, Map.of("keyId", keyId, "keyType", "API_KEY"));

        service.deleteUsagePlan(REGION, planId);

        assertThat(service.getUsagePlanKeys(REGION, planId), empty());
    }

    /** A method without its authorizer answers no call, and one without its validator lets each through unchecked. */
    @Test
    void whatAMethodRefersToIsNotDeletedBeforeTheMethod() {
        String authorizer = service.createAuthorizer(REGION, apiId, Map.of(
                "name", "tokens", "type", "TOKEN", "identitySource", "method.request.header.Authorization",
                "authorizerUri", "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                        + "arn:aws:lambda:us-east-1:000000000000:function:auth/invocations")).getId();
        String validator = service.createRequestValidator(REGION, apiId,
                Map.of("name", "body", "validateRequestBody", true)).getId();
        service.createModel(REGION, apiId, Map.of("name", "Order", "contentType", "application/json", "schema", "{}"));
        String link = service.createVpcLink(REGION, Map.of("name", "link", "targetArns",
                List.of("arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/link/0123456789abcdef")))
                .getId();
        String orders = service.createResource(REGION, apiId, rootId, Map.of("pathPart", "orders")).getId();
        service.putMethod(REGION, apiId, orders, "POST", Map.of("authorizationType", "CUSTOM",
                "authorizerId", authorizer, "requestValidatorId", validator,
                "requestModels", Map.of("application/json", "Order")));
        service.putIntegration(REGION, apiId, orders, "POST", Map.of("type", "HTTP_PROXY", "httpMethod", "POST",
                "uri", "http://orders.example.com/", "connectionType", "VPC_LINK", "connectionId", link));

        assertRefused("ConflictException", "Cannot delete authorizer 'tokens', is referenced in method: POST//orders",
                () -> service.deleteAuthorizer(REGION, apiId, authorizer));
        assertRefused("ConflictException",
                "Cannot delete Request Validator 'body' referenced in method: POST//orders",
                () -> service.deleteRequestValidator(REGION, apiId, validator));
        assertRefused("ConflictException",
                "Cannot delete model 'Order', is referenced in method request: /orders/POST",
                () -> service.deleteModel(REGION, apiId, "Order"));
        assertRefused("BadRequestException", "Cannot delete vpc link. Vpc link '" + link + "', is referenced in ["
                + apiId + ":POST:" + orders + "] in format of [RESTApiId:Method:Resource].",
                () -> service.deleteVpcLink(REGION, link));
        assertEquals("tokens", service.getAuthorizer(REGION, apiId, authorizer).getName());
        assertEquals("body", service.getRequestValidator(REGION, apiId, validator).getName());
        assertEquals("Order", service.getModel(REGION, apiId, "Order").getName());
        assertEquals("link", service.getVpcLink(REGION, link).getName());

        service.deleteMethod(REGION, apiId, orders, "POST");
        service.deleteAuthorizer(REGION, apiId, authorizer);
        service.deleteRequestValidator(REGION, apiId, validator);
        service.deleteModel(REGION, apiId, "Order");
        service.deleteVpcLink(REGION, link);
        assertNotFound(() -> service.getRequestValidator(REGION, apiId, validator));
    }

    @Test
    void aDeploymentThatAStageServesIsNotDeleted() {
        String deployment = service.createDeployment(REGION, apiId, new HashMap<>()).id();
        String canary = service.createDeployment(REGION, apiId, new HashMap<>()).id();
        service.createStage(REGION, apiId, new HashMap<>(Map.of("stageName", "dev", "deploymentId", deployment,
                "canarySettings", Map.of("deploymentId", canary, "percentTraffic", 10.0))));

        for (String served : List.of(deployment, canary)) {
            assertRefused("BadRequestException", "Active stages pointing to this deployment must be moved or deleted",
                    () -> service.deleteDeployment(REGION, apiId, served));
            assertEquals(served, service.getDeployment(REGION, apiId, served).id());
        }
        service.deleteStage(REGION, apiId, "dev");
        service.deleteDeployment(REGION, apiId, deployment);
        assertNotFound(() -> service.getDeployment(REGION, apiId, deployment));
    }

    private static void assertRefused(String code, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(message, refused.getMessage());
        assertEquals(code, refused.getErrorCode());
        assertEquals("ConflictException".equals(code) ? 409 : 400, refused.getHttpStatus());
    }

    private static void assertNotFound(Runnable call) {
        AwsException thrown = assertThrows(AwsException.class, call::run);
        assertEquals("NotFoundException", thrown.getErrorCode());
        assertEquals(404, thrown.getHttpStatus());
    }
}
