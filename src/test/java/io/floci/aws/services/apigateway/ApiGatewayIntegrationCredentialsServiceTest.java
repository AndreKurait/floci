package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ApiGatewayIntegrationCredentialsServiceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String URI = "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
            + "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:backend/invocations";
    private ApiGatewayService service;
    private String apiId;
    private String rootId;

    @BeforeEach
    void setup() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new ApiGatewayService(factory, mock(EmulatorConfig.class), mock(TlsCertificateManager.class),
                new RegionResolver(REGION, ACCOUNT));
        apiId = service.createRestApi(REGION, Map.of("name", "credentials")).getId();
        rootId = service.getResources(REGION, apiId).get(0).getId();
        service.putMethod(REGION, apiId, rootId, "GET", Map.of("authorizationType", "NONE"));
    }

    @Test
    void literalStarCredentialsAreRefusedAndNothingIsStored() {
        AwsException refusal = assertThrows(AwsException.class, () -> service.putIntegration(REGION, apiId, rootId,
                "GET", Map.of("type", "AWS_PROXY", "uri", URI, "credentials", "*")));

        assertEquals("BadRequestException", refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        assertEquals("Invalid ARN specified in the request", refusal.getMessage());
        assertThrows(AwsException.class, () -> service.getIntegration(REGION, apiId, rootId, "GET"));
    }

    @Test
    void literalStarCredentialsLeaveAnExistingIntegrationAsItWas() {
        String role = "arn:aws:iam::" + ACCOUNT + ":role/service-role/integration";
        service.putIntegration(REGION, apiId, rootId, "GET",
                Map.of("type", "AWS_PROXY", "uri", URI, "credentials", role));

        assertThrows(AwsException.class, () -> service.putIntegration(REGION, apiId, rootId, "GET",
                Map.of("type", "AWS_PROXY", "uri", URI, "credentials", "*")));

        assertEquals(role, service.getIntegration(REGION, apiId, rootId, "GET").getCredentials());
    }

    @Test
    void aRoleNoCredentialsAndTheCallerPassthroughAreAccepted() {
        for (String credentials : new String[] {"arn:aws:iam::" + ACCOUNT + ":role/service-role/integration",
                "arn:aws:iam::*:user/*", null}) {
            Map<String, Object> request = new HashMap<>(Map.of("type", "AWS_PROXY", "uri", URI));
            request.put("credentials", credentials);
            service.putIntegration(REGION, apiId, rootId, "GET", request);
            assertEquals(credentials, service.getIntegration(REGION, apiId, rootId, "GET").getCredentials());
        }
    }
}
