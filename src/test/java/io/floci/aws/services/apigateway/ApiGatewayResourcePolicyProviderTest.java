package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApiGatewayResourcePolicyProviderTest {

    private final ApiGatewayService service = mock(ApiGatewayService.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ApiGatewayResourcePolicyProvider provider = new ApiGatewayResourcePolicyProvider(service, mapper);

    @Test
    void expandsOnlyResourcesWithoutChangingStoredPolicy() throws Exception {
        String arn = "arn:aws-cn:execute-api:cn-north-1:111122223333:api/prod/GET/items";
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":"*","Action":"execute-api:Invoke",
                  "Resource":["execute-api:/prod/GET/items","*"],
                  "Condition":{"StringEquals":{"literal":"execute-api:/unchanged"}}},
                  {"Effect":"Deny","NotResource":"execute-api:/prod/GET/items"}]}
                """;
        RestApi api = new RestApi();
        api.setPolicy(policy);
        when(service.findRestApiPolicy("111122223333", "cn-north-1", "api"))
                .thenReturn(Optional.of(api.getPolicy()));
        List<ResourcePolicy> policies = provider.getResourcePolicies("execute-api", arn);
        assertEquals("111122223333", policies.getFirst().ownerAccountId());
        assertEquals(arn, mapper.readTree(policies.getFirst().policyDocument()).at("/Statement/0/Resource/0").asString());
        assertEquals("*", mapper.readTree(policies.getFirst().policyDocument()).at("/Statement/0/Resource/1").asString());
        assertEquals(arn, mapper.readTree(policies.getFirst().policyDocument()).at("/Statement/1/NotResource").asString());
        assertEquals("execute-api:/unchanged", mapper.readTree(policies.getFirst().policyDocument())
                .at("/Statement/0/Condition/StringEquals/literal").asString());
        assertEquals(policy, api.getPolicy());
    }

    @Test
    void returnsOwnerWithoutPolicyAndDoesNotSwallowStorageErrors() {
        when(service.findRestApiPolicy("111122223333", "us-east-1", "api")).thenReturn(Optional.empty());
        String arn = "arn:aws:execute-api:us-east-1:111122223333:api/prod/GET/items";
        List<ResourcePolicy> policies = provider.getResourcePolicies("execute-api", arn);
        assertTrue(policies.isEmpty());
        assertEquals("111122223333", ResourcePolicyProviders.ownerAccount(policies, arn));
        when(service.findRestApiPolicy("111122223333", "us-east-1", "api"))
                .thenThrow(new AwsException("InternalFailure", "failure", 500));
        assertThrows(AwsException.class, () -> provider.getResourcePolicies("execute-api", arn));
    }

    @Test
    void otherServicesAndMissingRestApisDoNotSupplyPolicies() {
        assertTrue(provider.getResourcePolicies("lambda", "arn:aws:lambda:us-east-1:111122223333:function:f").isEmpty());
        verifyNoInteractions(service);
        when(service.findRestApiPolicy("111122223333", "us-east-1", "api")).thenReturn(Optional.empty());
        assertTrue(provider.getResourcePolicies("execute-api", "arn:aws:execute-api:us-east-1:111122223333:api/prod/GET/").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not JSON", "null"})
    void malformedDocumentRemainsForSharedEvaluator(String document) {
        RestApi api = new RestApi();
        api.setPolicy(document);
        when(service.findRestApiPolicy("111122223333", "us-east-1", "api"))
                .thenReturn(Optional.of(api.getPolicy()));
        assertEquals(document, provider.getResourcePolicies("execute-api",
                "arn:aws:execute-api:us-east-1:111122223333:api/prod/GET/").getFirst().policyDocument());
    }
}
