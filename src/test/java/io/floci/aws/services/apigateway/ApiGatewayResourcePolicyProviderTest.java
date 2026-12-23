package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A REST API's resource policy reaches IAM policy evaluation with each {@code execute-api:/...} resource written out
 * as the ARN it stands for under that API, in the partition, Region and account of the call being evaluated.
 */
class ApiGatewayResourcePolicyProviderTest {

    private static final String OWNER = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String API = "abc123";
    private static final String PREFIX = "arn:aws:execute-api:" + REGION + ":" + OWNER + ":" + API + "/";
    private static final String CALL = PREFIX + "v1/GET/x";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private ApiGatewayService apiGatewayService;
    private ApiGatewayResourcePolicyProvider provider;

    @BeforeEach
    void setUp() {
        apiGatewayService = mock(ApiGatewayService.class);
        when(apiGatewayService.findRestApiPolicy(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        provider = new ApiGatewayResourcePolicyProvider(apiGatewayService, objectMapper);
    }

    @Test
    void aShortResourceIsWrittenOutAsTheArnUnderItsApi() {
        store(REGION, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                  "Action":"execute-api:Invoke","Resource":"execute-api:/*/GET/x"}]}""");

        JsonNode statement = onlyStatement(provider.getResourcePolicies("execute-api", CALL));

        assertEquals(PREFIX + "*/GET/x", statement.path("Resource").asString());
    }

    @Test
    void eachShortResourceOfAnArrayIsWrittenOutAndAFullArnIsKept() {
        String other = "arn:aws:execute-api:us-west-2:999999999999:other/*";
        store(REGION, """
                {"Version":"2012-10-17","Statement":{"Effect":"Deny","Principal":"*","Action":"execute-api:Invoke",
                  "Resource":["execute-api:/v1/*/open","%s","execute-api:/*"]}}""".formatted(other));

        JsonNode resources = onlyStatement(provider.getResourcePolicies("execute-api", CALL)).path("Resource");

        assertEquals(List.of(PREFIX + "v1/*/open", other, PREFIX + "*"),
                List.of(resources.get(0).asString(), resources.get(1).asString(), resources.get(2).asString()));
    }

    @Test
    void aShortNotResourceIsWrittenOutToo() {
        store(REGION, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                  "Action":"execute-api:Invoke","NotResource":["execute-api:/*/GET/x"]}]}""");

        JsonNode statement = onlyStatement(provider.getResourcePolicies("execute-api", CALL));

        assertEquals(PREFIX + "*/GET/x", statement.path("NotResource").get(0).asString());
        assertTrue(statement.path("Resource").isMissingNode());
    }

    @Test
    void aStatementNamingNoResourceIsAboutTheCallItself() {
        store(REGION, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                  "Action":"execute-api:Invoke"}]}""");

        JsonNode statement = onlyStatement(provider.getResourcePolicies("execute-api", CALL));

        assertEquals(CALL, statement.path("Resource").asString());
    }

    @Test
    void aPolicyOfOnlyFullArnsIsSuppliedAsItIsStored() {
        String stored = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                + "\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + PREFIX + "*\"}]}";
        store(REGION, stored);

        assertEquals(List.of(new ResourcePolicy(stored, OWNER)), provider.getResourcePolicies("execute-api", CALL));
    }

    @Test
    void theArnIsWrittenInThePartitionOfTheCall() {
        String call = "arn:aws-cn:execute-api:cn-north-1:" + OWNER + ":" + API + "/v1/GET/x";
        store("cn-north-1", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                  "Action":"execute-api:Invoke","Resource":"execute-api:/*/GET/x"}]}""");

        JsonNode statement = onlyStatement(provider.getResourcePolicies("execute-api", call));

        assertEquals("arn:aws-cn:execute-api:cn-north-1:" + OWNER + ":" + API + "/*/GET/x",
                statement.path("Resource").asString());
    }

    /**
     * An API that does not exist supplies nothing, and one without a policy supplies its owner with no document, so
     * another account's call on it is judged across accounts, where nothing grants it.
     */
    @Test
    void anApiWithoutAPolicySuppliesItsOwnerAndOneThatDoesNotExistNothing() {
        assertTrue(provider.getResourcePolicies("execute-api", CALL).isEmpty());
        store(REGION, " ");
        assertEquals(List.of(new ResourcePolicy(null, OWNER)),
                provider.getResourcePolicies("execute-api", CALL));
    }

    @Test
    void anotherServicesCallIsLeftToItsOwnProvider() {
        // IoT's data plane is signed for execute-api too, and its resources are IoT's
        assertTrue(provider.getResourcePolicies("execute-api",
                "arn:aws:iot:" + REGION + ":" + OWNER + ":thing/lamp").isEmpty());
        assertTrue(provider.getResourcePolicies("apigateway", CALL).isEmpty());
        assertTrue(provider.getResourcePolicies("execute-api", "*").isEmpty());
        assertTrue(provider.getResourcePolicies("execute-api",
                "arn:aws:execute-api:" + REGION + "::" + API + "/v1/GET/x").isEmpty());
        verifyNoInteractions(apiGatewayService);
    }

    @Test
    void aStoredPolicyThatIsNoJsonIsSuppliedAsItIs() {
        store(REGION, "not json");

        assertEquals(List.of(new ResourcePolicy("not json", OWNER)),
                provider.getResourcePolicies("execute-api", CALL));
    }

    @Test
    void expandsOnlyResourcesWithoutChangingStoredPolicy() {
        String arn = "arn:aws-cn:execute-api:cn-north-1:111122223333:api/prod/GET/items";
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":"*","Action":"execute-api:Invoke",
                  "Resource":["execute-api:/prod/GET/items","*"],
                  "Condition":{"StringEquals":{"literal":"execute-api:/unchanged"}}},
                  {"Effect":"Deny","NotResource":"execute-api:/prod/GET/items"}]}
                """;
        when(apiGatewayService.findRestApiPolicy("111122223333", "cn-north-1", "api")).thenReturn(Optional.of(policy));
        JsonNode document = objectMapper.readTree(
                provider.getResourcePolicies("execute-api", arn).getFirst().policyDocument());
        assertEquals(arn, document.at("/Statement/0/Resource/0").asString());
        assertEquals("*", document.at("/Statement/0/Resource/1").asString());
        assertEquals(arn, document.at("/Statement/1/NotResource").asString());
        assertEquals("execute-api:/unchanged", document.at("/Statement/0/Condition/StringEquals/literal").asString());
    }

    @Test
    void returnsOwnerWithoutPolicyAndDoesNotSwallowStorageErrors() {
        List<ResourcePolicy> policies = provider.getResourcePolicies("execute-api", CALL);
        assertTrue(policies.isEmpty());
        assertEquals(OWNER, ResourcePolicyProviders.ownerAccount(policies, CALL));
        when(apiGatewayService.findRestApiPolicy(OWNER, REGION, API))
                .thenThrow(new AwsException("InternalFailure", "failure", 500));
        assertThrows(AwsException.class, () -> provider.getResourcePolicies("execute-api", CALL));
    }

    @Test
    void aStoredJsonNullIsSuppliedAsItIs() {
        store(REGION, "null");

        assertEquals(List.of(new ResourcePolicy("null", OWNER)), provider.getResourcePolicies("execute-api", CALL));
    }

    private void store(String region, String policy) {
        when(apiGatewayService.findRestApiPolicy(OWNER, region, API)).thenReturn(Optional.of(policy));
    }

    private JsonNode onlyStatement(List<ResourcePolicy> policies) {
        assertEquals(1, policies.size());
        assertEquals(OWNER, policies.getFirst().ownerAccountId());
        JsonNode statements = objectMapper.readTree(policies.getFirst().policyDocument()).path("Statement");
        return statements.isArray() ? statements.get(0) : statements;
    }
}
