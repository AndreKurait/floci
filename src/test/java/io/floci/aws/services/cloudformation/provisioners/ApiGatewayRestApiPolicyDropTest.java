package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigateway.ApiGatewayResourcePolicyProvider;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a stack update does to the resource policy of a REST API, through the stored API and the
 * decision the policy gives a caller: a caller the policy let in is decided without it once an update
 * drops the Policy, and a policy that no template declared keeps deciding.
 */
class ApiGatewayRestApiPolicyDropTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CALLER = "arn:aws:iam::444455556666:user/caller";
    private static final String INVOKE = "execute-api:Invoke";
    private static final String DECLARED = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "execute-api:Invoke",
             "Principal": {"AWS": "%s"}, "Resource": "execute-api:/*"}]}
            """.formatted(CALLER);
    private static final String DECLARED_PROPERTIES = "{\"Name\": \"shop\", \"Policy\": " + DECLARED + "}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
    private ApiGatewayService gateway;
    private ApiGatewayRestApiCfnProvisioner provisioner;
    private ApiGatewayResourcePolicyProvider policies;

    @BeforeEach
    void setUp() {
        gateway = new ApiGatewayService(new InMemoryStorageFactory(ACCOUNT),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(TlsCertificateManager.class),
                new RegionResolver(REGION, ACCOUNT), mock(ApiGatewayV2Service.class));
        provisioner = new ApiGatewayRestApiCfnProvisioner(gateway, mock(CfnS3Documents.class), mapper,
                CfnResourceAccesses.unchecked());
        policies = new ApiGatewayResourcePolicyProvider(gateway, mapper);
    }

    @Test
    void aCallerTheDroppedPolicyLetInIsDecidedWithoutIt() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, mapper.readTree(DECLARED_PROPERTIES), context(null, null));
        String methodArn = methodArn(r.getPhysicalId());
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, decision(methodArn));

        provisioner.provision(r, mapper.readTree("{\"Name\": \"shop\"}"),
                context(r.getPhysicalId(), mapper.readTree(DECLARED_PROPERTIES)));

        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isEmpty());
        assertEquals(ResourcePolicyDecision.NEUTRAL, decision(methodArn));
    }

    @Test
    void aPolicyNoTemplateDeclaredKeepsDecidingAfterAnUpdate() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, mapper.readTree("{\"Name\": \"shop\"}"), context(null, null));
        gateway.updateRestApi(REGION, r.getPhysicalId(),
                List.of(Map.of("op", "replace", "path", "/policy", "value", mapper.readTree(DECLARED).toString())));
        String methodArn = methodArn(r.getPhysicalId());

        provisioner.provision(r, mapper.readTree("{\"Name\": \"shop\", \"Description\": \"v2\"}"),
                context(r.getPhysicalId(), mapper.readTree("{\"Name\": \"shop\"}")));

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, decision(methodArn));
    }

    @Test
    void anUpdateThatDropsThePolicyAndRollsBackDecidesTheCallerAsBefore() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, mapper.readTree(DECLARED_PROPERTIES), context(null, null));
        String methodArn = methodArn(r.getPhysicalId());

        provisioner.provision(r, mapper.readTree("{\"Name\": \"shop\"}"),
                context(r.getPhysicalId(), mapper.readTree(DECLARED_PROPERTIES)));
        assertEquals(ResourcePolicyDecision.NEUTRAL, decision(methodArn));
        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, decision(methodArn));
    }

    @Test
    void anUpdateWhosePolicyDoesNotResolveLeavesTheOneThatDecides() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        provisioner.provision(r, mapper.readTree(DECLARED_PROPERTIES), context(null, null));
        ProvisionContext unresolved = context(r.getPhysicalId(), mapper.readTree(DECLARED_PROPERTIES));
        AwsException failure = new AwsException("ValidationError", "Policy document contains unresolved intrinsics", 400);
        doThrow(failure).when(unresolved.engine()).resolveJsonAttributeStrict(any());

        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.provision(r, mapper.readTree(DECLARED_PROPERTIES), unresolved)));

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, decision(methodArn(r.getPhysicalId())));
    }

    private static String methodArn(String apiId) {
        return "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/prod/GET/items";
    }

    private ResourcePolicyDecision decision(String methodArn) {
        List<String> documents = policies.getResourcePolicies("execute-api", methodArn).stream()
                .map(ResourcePolicy::policyDocument).toList();
        return evaluator.evaluateResourcePolicy(documents, CALLER, INVOKE, methodArn, Map.of());
    }

    private ProvisionContext context(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node == null || node.isMissingNode() || node.isNull()) {
                return null;
            }
            return node.isString() ? JsonNodes.asText(node) : node.toString();
        });
        return priorProperties == null
                ? new ProvisionContext(engine, REGION, ACCOUNT, "my-stack", priorPhysicalId)
                : new ProvisionContext(engine, REGION, ACCOUNT, "my-stack", priorPhysicalId, null, priorProperties);
    }
}
