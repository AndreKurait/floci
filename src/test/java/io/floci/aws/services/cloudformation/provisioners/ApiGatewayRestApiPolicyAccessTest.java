package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Who may give a REST API a resource policy through a stack: the stack's caller needs
 * {@code apigateway:UpdateRestApiPolicy} on the API wherever the same request made directly does, whether the
 * policy is the template's Policy or the one an OpenAPI Body holds, and is refused before anything is written.
 */
class ApiGatewayRestApiPolicyAccessTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String UPDATE_POLICY = "apigateway:UpdateRestApiPolicy";
    private static final String DENY_POLICY_UPDATES = """
            {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Action": "*", "Resource": "*"},
              {"Effect": "Deny", "Action": "apigateway:UpdateRestApiPolicy", "Resource": "*"}]}
            """;
    private static final String ALLOW_ALL = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"}]}
            """;
    private static final String POLICY = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "execute-api:Invoke",
             "Principal": "*", "Resource": "execute-api:/*"}]}
            """;
    private static final String OTHER_POLICY = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Action": "execute-api:Invoke",
             "Principal": "*", "Resource": "execute-api:/*"}]}
            """;
    private static final String PLAIN = "{\"Name\": \"shop\"}";
    private static final String DECLARED = "{\"Name\": \"shop\", \"Policy\": " + POLICY + "}";
    private static final String DOCUMENT = "{\"openapi\": \"3.0.1\", \"info\": {\"title\": \"shop\", \"version\": \"1\"},"
            + " \"paths\": {}}";
    private static final String DOCUMENT_WITH_POLICY = "{\"openapi\": \"3.0.1\","
            + " \"info\": {\"title\": \"shop\", \"version\": \"1\"}, \"paths\": {},"
            + " \"x-amazon-apigateway-policy\": " + POLICY + "}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private ApiGatewayService gateway;
    private CfnS3Documents documents;
    private ApiGatewayRestApiCfnProvisioner unchecked;

    @BeforeEach
    void setUp() {
        gateway = new ApiGatewayService(new InMemoryStorageFactory(ACCOUNT),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(TlsCertificateManager.class),
                new RegionResolver(REGION, ACCOUNT), mock(ApiGatewayV2Service.class));
        documents = mock(CfnS3Documents.class);
        unchecked = provisioner(CfnResourceAccesses.unchecked());
    }

    @Test
    void aCreateWithAPolicyIsRefusedBeforeTheApiExists() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException refused = assertThrows(AwsException.class,
                () -> enforcing(DENY_POLICY_UPDATES).provision(r, props(DECLARED), context(null, null)));

        assertRefused(refused);
        assertTrue(gateway.getRestApis(REGION).isEmpty());
    }

    @Test
    void aCreateWithoutAPolicyNeedsNoSuchCheck() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        enforcing(DENY_POLICY_UPDATES).provision(r, props(PLAIN), context(null, null));

        assertEquals(1, gateway.getRestApis(REGION).size());
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isEmpty());
    }

    @Test
    void aCreateWithAPolicyIsAllowedWhereTheActionIs() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        enforcing(ALLOW_ALL).provision(r, props(DECLARED), context(null, null));

        assertEquals(mapper.readTree(POLICY), mapper.readTree(
                gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).orElseThrow()));
    }

    @Test
    void anUpdateThatAddsAPolicyIsRefusedAndChangesNothing() throws Exception {
        StackResource r = created(PLAIN);

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props("{\"Name\": \"shop-2\", \"Policy\": " + POLICY + "}"), context(r.getPhysicalId(), props(PLAIN))));

        assertRefused(refused);
        assertEquals("shop", gateway.getRestApi(REGION, r.getPhysicalId()).getName());
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isEmpty());
    }

    @Test
    void anUpdateThatChangesThePolicyIsRefusedAndKeepsTheOne() throws Exception {
        StackResource r = created(DECLARED);
        String stored = gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).orElseThrow();

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props("{\"Name\": \"shop\", \"Policy\": " + OTHER_POLICY + "}"),
                context(r.getPhysicalId(), props(DECLARED))));

        assertRefused(refused);
        assertEquals(stored, gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).orElseThrow());
    }

    @Test
    void anUpdateThatDropsThePolicyIsRefusedAndKeepsIt() throws Exception {
        StackResource r = created(DECLARED);

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props(PLAIN), context(r.getPhysicalId(), props(DECLARED))));

        assertRefused(refused);
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isPresent());
    }

    @Test
    void anUpdateThatDropsThePolicyIsAllowedWhereTheActionIs() throws Exception {
        StackResource r = created(DECLARED);

        enforcing(ALLOW_ALL).provision(r, props(PLAIN), context(r.getPhysicalId(), props(DECLARED)));

        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isEmpty());
    }

    @Test
    void anUpdateThatLeavesThePolicyAsItWasNeedsNoSuchCheck() throws Exception {
        StackResource r = created(DECLARED);

        enforcing(DENY_POLICY_UPDATES).provision(r,
                props("{\"Name\": \"shop\", \"Description\": \"v2\", \"Policy\": " + POLICY + "}"),
                context(r.getPhysicalId(), props(DECLARED)));

        assertEquals("v2", gateway.getRestApi(REGION, r.getPhysicalId()).getDescription());
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isPresent());
    }

    @Test
    void anUpdateThatNeverDeclaredThePolicyNeedsNoSuchCheckAndKeepsIt() throws Exception {
        StackResource r = created(PLAIN);
        gateway.updateRestApi(REGION, r.getPhysicalId(), List.of(Map.of("op", "replace", "path", "/policy",
                "value", mapper.readTree(POLICY).toString())));

        enforcing(DENY_POLICY_UPDATES).provision(r, props("{\"Name\": \"shop\", \"Description\": \"v2\"}"),
                context(r.getPhysicalId(), props(PLAIN)));

        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isPresent());
    }

    @Test
    void aDenyOnOneApiRefusesThePolicyOfThatApiAlone() throws Exception {
        StackResource first = created(PLAIN);
        StackResource second = created(PLAIN);
        ApiGatewayRestApiCfnProvisioner firstDenied = enforcing("""
                {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "*", "Resource": "*"},
                  {"Effect": "Deny", "Action": "apigateway:UpdateRestApiPolicy",
                   "Resource": "arn:aws:apigateway:us-east-1::/restapis/%s"}]}
                """.formatted(first.getPhysicalId()));

        assertRefused(assertThrows(AwsException.class, () -> firstDenied.provision(first, props(DECLARED),
                context(first.getPhysicalId(), props(PLAIN)))));
        assertDoesNotThrow(() -> firstDenied.provision(second, props(DECLARED),
                context(second.getPhysicalId(), props(PLAIN))));

        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, first.getPhysicalId()).isEmpty());
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, second.getPhysicalId()).isPresent());
    }

    @Test
    void aCreateFromADocumentWithAPolicyIsRefusedBeforeTheApiExists() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props("{\"Name\": \"shop\", \"Body\": " + DOCUMENT_WITH_POLICY + "}"), context(null, null)));

        assertRefused(refused);
        assertTrue(gateway.getRestApis(REGION).isEmpty());
    }

    @Test
    void aCreateFromADocumentWithoutAPolicyNeedsNoSuchCheck() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        enforcing(DENY_POLICY_UPDATES).provision(r, props("{\"Name\": \"shop\", \"Body\": " + DOCUMENT + "}"),
                context(null, null));

        assertEquals(1, gateway.getRestApis(REGION).size());
    }

    @Test
    void aCreateFromADocumentWithAPolicyIsAllowedWhereTheActionIs() throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");

        enforcing(ALLOW_ALL).provision(r, props("{\"Name\": \"shop\", \"Body\": " + DOCUMENT_WITH_POLICY + "}"),
                context(null, null));

        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isPresent());
    }

    @Test
    void anUpdateToADocumentWithAPolicyIsRefusedAndKeepsTheApiAsItWas() throws Exception {
        String before = "{\"Name\": \"shop\", \"Body\": " + DOCUMENT + "}";
        StackResource r = created(before);
        String after = "{\"Name\": \"shop\", \"Description\": \"v2\", \"Body\": " + DOCUMENT_WITH_POLICY + "}";

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props(after), context(r.getPhysicalId(), props(before))));

        assertRefused(refused);
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isEmpty());
        assertNull(gateway.getRestApi(REGION, r.getPhysicalId()).getDescription());
    }

    @Test
    void anUpdateThatLeavesADocumentWithAPolicyAsItWasNeedsNoSuchCheck() throws Exception {
        String before = "{\"Name\": \"shop\", \"Body\": " + DOCUMENT_WITH_POLICY + "}";
        StackResource r = created(before);
        String after = "{\"Name\": \"shop\", \"Description\": \"v2\", \"Body\": " + DOCUMENT_WITH_POLICY + "}";

        enforcing(DENY_POLICY_UPDATES).provision(r, props(after), context(r.getPhysicalId(), props(before)));

        assertEquals("v2", gateway.getRestApi(REGION, r.getPhysicalId()).getDescription());
    }

    @Test
    void anUpdateToADocumentWithoutAPolicyNeedsNoSuchCheck() throws Exception {
        String before = "{\"Name\": \"shop\", \"Body\": " + DOCUMENT + "}";
        StackResource r = created(before);
        String after = "{\"Name\": \"shop\", \"Description\": \"v2\", \"Body\": "
                + DOCUMENT.replace("\"paths\": {}", "\"paths\": {\"/items\": {}}") + "}";

        enforcing(DENY_POLICY_UPDATES).provision(r, props(after), context(r.getPhysicalId(), props(before)));

        assertEquals("v2", gateway.getRestApi(REGION, r.getPhysicalId()).getDescription());
    }

    @Test
    void anUpdatePutsBackAPolicyChangedOnTheApiOnlyWithThePermission() throws Exception {
        StackResource r = created(DECLARED);
        gateway.updateRestApi(REGION, r.getPhysicalId(), List.of(Map.of("op", "replace", "path", "/policy",
                "value", mapper.readTree(OTHER_POLICY).toString())));
        String changed = gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).orElseThrow();
        String update = "{\"Name\": \"shop\", \"Description\": \"v2\", \"Policy\": " + POLICY + "}";

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props(update), context(r.getPhysicalId(), props(DECLARED))));

        assertRefused(refused);
        assertEquals(changed, gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).orElseThrow());
        enforcing(ALLOW_ALL).provision(r, props(update), context(r.getPhysicalId(), props(DECLARED)));
        assertEquals(mapper.readTree(POLICY), mapper.readTree(
                gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).orElseThrow()));
    }

    @Test
    void anUpdateThatAppliesADocumentPolicyTheApiNoLongerHasNeedsThePermission() throws Exception {
        String properties = "{\"Name\": \"shop\", \"Body\": " + DOCUMENT_WITH_POLICY + "}";
        StackResource r = created(properties);
        gateway.updateRestApi(REGION, r.getPhysicalId(),
                List.of(Map.of("op", "replace", "path", "/policy", "value", "")));
        String update = "{\"Name\": \"shop\", \"Description\": \"v2\", \"Body\": " + DOCUMENT_WITH_POLICY + "}";

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props(update), context(r.getPhysicalId(), props(properties))));

        assertRefused(refused);
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isEmpty());
    }

    @Test
    void anUpdateWhoseDocumentInS3HasNewContentNeedsThePermission() throws Exception {
        String properties = "{\"Name\": \"shop\", \"BodyS3Location\": {\"Bucket\": \"docs\", \"Key\": \"api.json\"}}";
        when(documents.read(any(), any())).thenReturn(DOCUMENT, DOCUMENT_WITH_POLICY);
        StackResource r = created(properties);

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props(properties), context(r.getPhysicalId(), props(properties))));

        assertRefused(refused);
        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isEmpty());
    }

    @Test
    void anUpdateWhoseDocumentInS3IsTheSameNeedsNoSuchCheck() throws Exception {
        String properties = "{\"Name\": \"shop\", \"BodyS3Location\": {\"Bucket\": \"docs\", \"Key\": \"api.json\"}}";
        when(documents.read(any(), any())).thenReturn(DOCUMENT_WITH_POLICY);
        StackResource r = created(properties);

        enforcing(DENY_POLICY_UPDATES).provision(r, props(properties), context(r.getPhysicalId(), props(properties)));

        assertTrue(gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).isPresent());
    }

    @Test
    void anUpdateThatChangesTheDocumentNeedsThePermissionWhateverPolicyIsDeclared() throws Exception {
        String before = "{\"Name\": \"shop\", \"Policy\": " + POLICY + ", \"Body\": " + DOCUMENT + "}";
        StackResource r = created(before);
        String after = "{\"Name\": \"shop\", \"Description\": \"v2\", \"Policy\": " + POLICY
                + ", \"Body\": " + DOCUMENT_WITH_POLICY.replace(POLICY, OTHER_POLICY) + "}";

        AwsException refused = assertThrows(AwsException.class, () -> enforcing(DENY_POLICY_UPDATES).provision(r,
                props(after), context(r.getPhysicalId(), props(before))));

        assertRefused(refused);
        assertNull(gateway.getRestApi(REGION, r.getPhysicalId()).getDescription());
        assertEquals(mapper.readTree(POLICY), mapper.readTree(
                gateway.findRestApiPolicy(ACCOUNT, REGION, r.getPhysicalId()).orElseThrow()));
    }

    @Test
    void anUpdateThatLeavesTheDocumentAsItWasNeedsNoSuchCheckWhereAPolicyIsDeclared() throws Exception {
        String properties = "{\"Name\": \"shop\", \"Policy\": " + POLICY + ", \"Body\": "
                + DOCUMENT_WITH_POLICY.replace(POLICY, OTHER_POLICY) + "}";
        StackResource r = created(properties);
        String after = properties.replace("{\"Name\": \"shop\",", "{\"Name\": \"shop\", \"Description\": \"v2\",");

        enforcing(DENY_POLICY_UPDATES).provision(r, props(after), context(r.getPhysicalId(), props(properties)));

        assertEquals("v2", gateway.getRestApi(REGION, r.getPhysicalId()).getDescription());
    }

    private static void assertRefused(AwsException refused) {
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(UPDATE_POLICY), refused.getMessage());
    }

    private ApiGatewayRestApiCfnProvisioner enforcing(String policy) {
        return provisioner(CfnResourceAccesses.enforcing(policy));
    }

    private ApiGatewayRestApiCfnProvisioner provisioner(CfnResourceAccess access) {
        return new ApiGatewayRestApiCfnProvisioner(gateway, documents, mapper, access);
    }

    /** A stack's API as its first template made it, with no check in the way. */
    private StackResource created(String properties) throws Exception {
        StackResource r = resource("AWS::ApiGateway::RestApi", "Api");
        unchecked.provision(r, props(properties), context(null, null));
        return r;
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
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
