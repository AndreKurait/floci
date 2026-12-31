package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2ServiceFixture;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.CfnProvisionerFixture.engine;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** What the AWS::ApiGatewayV2 resources store of their optional settings, over the real service. */
class ApiGatewayV2SettingsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String API = "AWS::ApiGatewayV2::Api";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:handler";
    private static final String ROLE = "arn:aws:iam::000000000000:role/gateway";
    private static final String DEPLOYMENT = "AWS::ApiGatewayV2::Deployment";
    private static final String INTEGRATION = "AWS::ApiGatewayV2::Integration";
    private static final String ROUTE = "AWS::ApiGatewayV2::Route";
    private static final String STAGE = "AWS::ApiGatewayV2::Stage";
    private static final String AUTHORIZER = "AWS::ApiGatewayV2::Authorizer";
    private static final String API_SETTINGS = """
            ,"Description":"first","Version":"1.0","DisableExecuteApiEndpoint":"true","DisableSchemaValidation":true,
            "IpAddressType":"dualstack","Tags":{"team":"one"}""";
    private static final String QUICK_CREATE = """
            ,"Target":"%s","CredentialsArn":"%s","RouteKey":"GET /items\"""".formatted(FUNCTION, ROLE);
    private static final String INTEGRATION_ROLE = """
            ,"Body":{"openapi":"3.0.1","info":{"title":"t","version":"1"},"paths":{"/items":{
              "x-amazon-apigateway-any-method":{"x-amazon-apigateway-integration":{"type":"aws_proxy",
              "uri":"%s","credentials":"%s","payloadFormatVersion":"1.0"}}}}}""";
    private static final String AUTHORIZER_ROLE = """
            ,"Body":{"openapi":"3.0.1","info":{"title":"t","version":"1"},"paths":{},"components":{"securitySchemes":{
              "own":{"type":"apiKey","name":"token","in":"header","x-amazon-apigateway-authorizer":{"type":"request",
              "authorizerUri":"%s","authorizerCredentials":"%s","identitySource":"$request.header.token",
              "authorizerPayloadFormatVersion":"2.0"}}}}}""";
    private static final String BODY = """
            ,"Body":{"openapi":"3.0.1","info":{"title":"t","version":"1"},"servers":[{"url":"https://a.example/v1"}],
              "paths":{"/%s":{"get":{"x-amazon-apigateway-integration":{"type":"http_proxy","httpMethod":"GET",
              "uri":"https://a.example","payloadFormatVersion":"1.0"}}}}}""";
    private static final String ROUTE_SETTINGS = """
            ,"ApiKeyRequired":"true","OperationName":"connect","ModelSelectionExpression":"$request.body.kind",
            "RouteResponseSelectionExpression":"$default","RequestModels":{"$default":"Order"},
            "RequestParameters":{"route.request.querystring.token":{"Required":true},"route.request.header.X-Id":{}}""";
    private static final String KEY_REFUSED = "ApiKeyRequired is not currently supported for HTTP APIs. "
            + "Please set ApiKeyRequired to false for route ";
    private static final String STAGE_SETTINGS = """
            ,"Description":"first","DeploymentId":"dep-1","ClientCertificateId":"cert-1",
            "AccessLogSettings":{"DestinationArn":"arn:aws:logs:us-east-1:000000000000:log-group:a","Format":"$context.requestId"},
            "DefaultRouteSettings":{"DetailedMetricsEnabled":"true","ThrottlingBurstLimit":"10","ThrottlingRateLimit":"2.5"},
            "RouteSettings":{"$connect":{"LoggingLevel":"ERROR","DataTraceEnabled":true}},
            "Tags":{"team":"one"}""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private ApiGatewayV2Service service;
    private CfnResourceDispatcher provisioner;
    private String apiId;

    @BeforeEach
    void setUp() {
        service = ApiGatewayV2ServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT);
        provisioner = provisioner(CfnResourceAccesses.unchecked());
        apiId = service.createApi(REGION, Map.of("name", "settings-api", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action")).getApiId();
        ApiGatewayV2ServiceFixture.putIntegrations(service, REGION, apiId, "int-1");
    }

    @Test
    void anApiIsCreatedWithEverySetting() throws Exception {
        assertApiSettings(create(API, api(API_SETTINGS + QUICK_CREATE)));
    }

    @Test
    void anApiSettingAddedByAnUpdateIsStoredAndOneTheTemplateDropsIsKept() throws Exception {
        StackResource created = create(API, api(""));
        assertEquals(List.of(), service.getRoutes(REGION, created.getPhysicalId()));

        update(created, api(""), api(API_SETTINGS + QUICK_CREATE));
        assertApiSettings(created);

        update(created, api(API_SETTINGS + QUICK_CREATE), api(API_SETTINGS));
        assertApiSettings(created);
    }

    @Test
    void anUpdateChangesWhatQuickCreateMade() throws Exception {
        StackResource created = create(API, api(QUICK_CREATE));
        String id = created.getPhysicalId();
        String integrationId = service.getIntegrations(REGION, id).getFirst().getIntegrationId();

        update(created, api(QUICK_CREATE), api(",\"Target\":\"https://b.example\",\"RouteKey\":\"GET /other\""));

        Integration integration = service.getIntegrations(REGION, id).getFirst();
        assertEquals(integrationId, integration.getIntegrationId());
        assertEquals("HTTP_PROXY", integration.getIntegrationType());
        assertEquals("ANY", integration.getIntegrationMethod());
        assertEquals("https://b.example", integration.getIntegrationUri());
        assertNull(integration.getCredentialsArn());
        assertEquals(List.of("GET /other"), routeKeys(id));
    }

    @Test
    void aTargetAddedToAnApiThatHasItsDefaultRouteIsRefusedAndChangesNothing() throws Exception {
        StackResource created = create(API, api(""));
        String id = created.getPhysicalId();
        service.createRoute(REGION, id, Map.of("routeKey", "$default"));

        StackResource refused = update(created, api(""),
                api(",\"Description\":\"second\",\"Target\":\"" + FUNCTION + "\""));

        assertEquals("Route with key '$default' already exists", refused.getStatusReason());
        assertNull(service.getApi(REGION, id).getDescription());
        assertEquals(List.of(), service.getIntegrations(REGION, id));
        assertEquals(List.of(), service.getStages(REGION, id));
    }

    @Test
    void aRolledBackApiUpdatePutsBackItsSettingsItsQuickCreateAndItsBody() throws Exception {
        String before = API_SETTINGS + QUICK_CREATE + BODY.formatted("before");
        StackResource created = create(API, api(before));
        String id = created.getPhysicalId();
        List<String> routes = routeKeys(id);
        assertEquals(List.of("GET /before", "GET /items"), routes);

        StackResource updated = update(created, api(before), api("""
                ,"Description":"second","DisableExecuteApiEndpoint":false,"Tags":{"a":"b"},"Target":"https://b.example",
                "RouteKey":"GET /other\"""" + BODY.formatted("after")));
        assertFalse(service.getApi(REGION, id).isDisableExecuteApiEndpoint());
        assertEquals(List.of("GET /after", "GET /other"), routeKeys(id));

        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(List.of("GET /before", "GET /items"), routeKeys(id));
        assertEquals(2, service.getIntegrations(REGION, id).size());
        assertApiSettings(created);
        assertFalse(updated.getAttributes().containsKey("__FlociApiGatewayV2ApiUpdate"));

        // The routes it put back are those of the body again, so the next update replaces them.
        update(updated, api(before), api(API_SETTINGS));
        assertEquals(List.of("GET /items"), routeKeys(id));
    }

    @Test
    void aRolledBackUpdateRemovesTheQuickCreateItAddedAndLeavesTheStacksOwnStage() throws Exception {
        StackResource created = create(API, api(""));
        StackResource staged = create(API, api(""));
        service.createStage(REGION, staged.getPhysicalId(), Map.of("stageName", "$default", "description", "mine"));

        for (StackResource resource : List.of(created, staged)) {
            StackResource updated = update(resource, api(""), api(QUICK_CREATE));
            assertEquals(1, service.getStages(REGION, resource.getPhysicalId()).size());
            assertTrue(provisioner.rollbackUpdate(updated));
            assertEquals(List.of(), service.getRoutes(REGION, resource.getPhysicalId()));
            assertEquals(List.of(), service.getIntegrations(REGION, resource.getPhysicalId()));
        }

        assertEquals(List.of(), service.getStages(REGION, created.getPhysicalId()));
        assertEquals("mine", service.getStage(REGION, staged.getPhysicalId(), "$default").getDescription());
    }

    @Test
    void theMaxAgeOfCorsMayBeText() throws Exception {
        String cors = ",\"CorsConfiguration\":{\"AllowOrigins\":[\"https://a.example\"],\"MaxAge\":\"%s\"}";

        StackResource created = create(API, api(cors.formatted("60")));
        assertEquals(60, service.getApi(REGION, created.getPhysicalId()).getCorsConfiguration().maxAge());

        StackResource refused = provisioner.provision("Resource", API, mapper.readTree(api(cors.formatted("long"))),
                engine(mapper, REGION, Map.of()), REGION, ACCOUNT, "test-stack", null, Map.of());
        assertEquals("Value of property MaxAge must be an integer.", refused.getStatusReason());
    }

    @Test
    void aCorsListWrittenAsAStringIsKeptUntilTheTemplateChangesIt() throws Exception {
        String cors = ",\"CorsConfiguration\":{\"AllowOrigins\":\"%s\"}%s";
        String earlier = api(cors.formatted("https://a.example", ""));

        // What an earlier version took.
        StackResource created = goBack(API, null, null, earlier);
        assertNull(created.getStatusReason());
        assertNull(update(created, earlier, api(cors.formatted("https://a.example", ",\"Description\":\"second\"")))
                .getStatusReason());
        Api api = service.getApi(REGION, created.getPhysicalId());
        assertEquals("second", api.getDescription());
        assertEquals(List.of("https://a.example"), api.getCorsConfiguration().allowOrigins());

        assertEquals("Property [AllowOrigins] expected type: JSONArray, found: String",
                update(created, earlier, api(cors.formatted("https://b.example", ""))).getStatusReason());
    }

    @Test
    void aBodyBringsItsCorsAndEndpointSettings() throws Exception {
        String body = """
                ,%s"Body":{"openapi":"3.0.1","info":{"title":"t","version":"1"},"paths":{},"servers":[
                  {"url":"https://a.example","x-amazon-apigateway-endpoint-configuration":{
                    "disableExecuteApiEndpoint":true,"ipAddressType":"dualstack"}},
                  {"url":"https://b.example","x-amazon-apigateway-endpoint-configuration":{
                    "disableExecuteApiEndpoint":false,"ipAddressType":"ipv4"}}],
                  "x-amazon-apigateway-cors":{"allowOrigins":["https://a.example"],"maxAge":60}}""";

        Api created = service.getApi(REGION, create(API, api(body.formatted(""))).getPhysicalId());
        assertTrue(created.isDisableExecuteApiEndpoint());
        assertEquals("dualstack", created.getIpAddressType());
        assertEquals(List.of("https://a.example"), created.getCorsConfiguration().allowOrigins());
        assertEquals(60, created.getCorsConfiguration().maxAge());

        Api own = service.getApi(REGION, create(API, api(body.formatted("""
                "CorsConfiguration":{"AllowOrigins":["https://own.example"]},"DisableExecuteApiEndpoint":false,
                "IpAddressType":"ipv4","""))).getPhysicalId());
        assertTrue(own.isDisableExecuteApiEndpoint());
        assertEquals("ipv4", own.getIpAddressType());
        assertEquals(List.of("https://own.example"), own.getCorsConfiguration().allowOrigins());
        assertNull(own.getCorsConfiguration().maxAge());
    }

    @Test
    void aBodyThatEnablesTheEndpointAgainDoesSoUnlessTheTemplateDisablesIt() throws Exception {
        String body = """
                ,%s"Body":{"openapi":"3.0.1","info":{"title":"t","version":"1"},"paths":{},"servers":[
                  {"url":"https://a.example","x-amazon-apigateway-endpoint-configuration":{%s}}]}""";
        String disabled = api(body.formatted("", "\"disableExecuteApiEndpoint\":true"));
        String silent = api(body.formatted("", ""));
        String enabled = api(body.formatted("", "\"disableExecuteApiEndpoint\":false"));
        StackResource resource = create(API, disabled);
        String id = resource.getPhysicalId();

        resource = update(resource, disabled, silent);
        assertTrue(service.getApi(REGION, id).isDisableExecuteApiEndpoint());
        resource = update(resource, silent, enabled);
        assertFalse(service.getApi(REGION, id).isDisableExecuteApiEndpoint());
        update(resource, enabled, api(body.formatted("\"DisableExecuteApiEndpoint\":true,",
                "\"disableExecuteApiEndpoint\":false")));
        assertTrue(service.getApi(REGION, id).isDisableExecuteApiEndpoint());
    }

    @Test
    void theBasePathOfABodyGoesBeforeItsRoutes() throws Exception {
        for (Map.Entry<String, String> mode : Map.of("prepend", "GET /v1/items", "ignore", "GET /items").entrySet()) {
            StackResource created = create(API,
                    api(",\"BasePath\":\"" + mode.getKey() + "\"" + BODY.formatted("items")));
            assertEquals(List.of(mode.getValue()), routeKeys(created.getPhysicalId()));
        }
    }

    private CfnResourceDispatcher provisioner(CfnResourceAccess access) {
        return CfnProvisionerFixture.builder()
                .apiGatewayV2(service)
                .objectMapper(mapper)
                .provisioners(new ApiGatewayV2CfnProvisioner(service, mock(CfnS3Documents.class), mapper))
                .access(access)
                .build();
    }

    /** The role of the integration a quick create makes, and those of an integration and an authorizer of a body. */
    @ParameterizedTest
    @ValueSource(strings = {",\"Target\":\"%s\",\"CredentialsArn\":\"%s\"", INTEGRATION_ROLE, AUTHORIZER_ROLE})
    void aRoleTheStackMayNotPassLeavesTheApiAsItWas(String naming) throws Exception {
        StackResource created = create(API, api(""));
        provisioner = provisioner(CfnResourceAccesses.enforcing("""
                {"Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                 {"Effect":"Deny","Action":"iam:PassRole","Resource":"%s"}]}""".formatted(ROLE)));

        StackResource refused = update(created, api(""), api(API_SETTINGS + naming.formatted(FUNCTION, ROLE)));

        assertTrue(refused.getStatusReason().contains("iam:PassRole on resource: " + ROLE), refused.getStatusReason());
        assertNull(service.getApi(REGION, created.getPhysicalId()).getVersion());
        assertEquals(List.of(), service.getIntegrations(REGION, created.getPhysicalId()));
    }

    private void assertApiSettings(StackResource resource) {
        String id = resource.getPhysicalId();
        Api api = service.getApi(REGION, id);
        assertEquals("first", api.getDescription());
        assertEquals("1.0", api.getVersion());
        assertTrue(api.isDisableExecuteApiEndpoint());
        assertTrue(api.isDisableSchemaValidation());
        assertEquals("dualstack", api.getIpAddressType());
        assertEquals(Map.of("team", "one"), api.getTags());
        Integration integration = service.getIntegrations(REGION, id).stream()
                .filter(Integration::isApiGatewayManaged).findFirst().orElseThrow();
        assertEquals("AWS_PROXY", integration.getIntegrationType());
        assertEquals(FUNCTION, integration.getIntegrationUri());
        assertEquals("POST", integration.getIntegrationMethod());
        assertEquals(ROLE, integration.getCredentialsArn());
        Route route = service.findRouteByKey(REGION, id, "GET /items");
        assertTrue(route.isApiGatewayManaged());
        assertEquals("integrations/" + integration.getIntegrationId(), route.getTarget());
        assertTrue(service.getStage(REGION, id, "$default").isApiGatewayManaged());
        assertTrue(service.getStage(REGION, id, "$default").isAutoDeploy());
    }

    private List<String> routeKeys(String id) {
        return service.getRoutes(REGION, id).stream().map(Route::getRouteKey).sorted().toList();
    }

    private static String api(String settings) {
        return "{\"Name\":\"stack-api\",\"ProtocolType\":\"HTTP\"" + settings + "}";
    }

    @Test
    void aStageIsCreatedWithEverySetting() throws Exception {
        create(STAGE, stage(STAGE_SETTINGS));

        assertStageSettings();
    }

    @Test
    void aStageSettingAddedByAnUpdateIsStored() throws Exception {
        StackResource created = create(STAGE, stage(""));

        update(created, stage(""), stage(STAGE_SETTINGS));

        assertStageSettings();
    }

    @Test
    void anUpdateReplacesTheTagsAndKeepsTheSettingsTheTemplateDrops() throws Exception {
        StackResource created = create(STAGE, stage(STAGE_SETTINGS));

        update(created, stage(STAGE_SETTINGS), stage(",\"Tags\":[{\"Key\":\"owner\",\"Value\":\"two\"}]"));

        Stage stage = service.getStage(REGION, apiId, "prod");
        assertEquals(Map.of("owner", "two"), stage.getTags());
        assertEquals("first", stage.getDescription());
        assertEquals("dep-1", stage.getDeploymentId());
        assertEquals("$context.requestId", stage.getAccessLogSettings().format());
        assertEquals(10, stage.getDefaultRouteSettings().throttlingBurstLimit());
        assertEquals("ERROR", stage.getRouteSettings().get("$connect").loggingLevel());

        update(created, stage(",\"Tags\":{\"owner\":\"two\"}"), stage(""));

        assertEquals(Map.of(), service.getStage(REGION, apiId, "prod").getTags());
    }

    @Test
    void tagsSetOutsideTheStackSurviveAnUpdateThatNeverDeclaredThem() throws Exception {
        StackResource created = create(STAGE, stage(""));
        service.tagResource("arn:aws:apigateway:us-east-1::/apis/" + apiId + "/stages/prod", Map.of("by", "hand"));

        update(created, stage(""), stage(",\"Description\":\"second\""));

        assertEquals(Map.of("by", "hand"), service.getStage(REGION, apiId, "prod").getTags());
    }

    @Test
    void aRolledBackStageUpdatePutsTheStageBack() throws Exception {
        StackResource created = create(STAGE, stage(STAGE_SETTINGS));

        StackResource updated = update(created, stage(STAGE_SETTINGS), stage(
                ",\"Description\":\"second\",\"DefaultRouteSettings\":{\"ThrottlingBurstLimit\":20},\"Tags\":{\"a\":\"b\"}"));
        assertEquals("second", service.getStage(REGION, apiId, "prod").getDescription());

        assertTrue(provisioner.rollbackUpdate(updated));
        assertStageSettings();
    }

    @Test
    void aStageSettingOfAnotherTypeIsRefused() throws Exception {
        StackResource created = create(STAGE, stage(STAGE_SETTINGS));

        StackResource rate = update(created, stage(STAGE_SETTINGS),
                stage(",\"DefaultRouteSettings\":{\"ThrottlingRateLimit\":\"fast\"}"));
        assertEquals("Value of property ThrottlingRateLimit must be a number.", rate.getStatusReason());
        StackResource logs = update(created, stage(STAGE_SETTINGS), stage(",\"AccessLogSettings\":\"on\""));
        assertTrue(logs.getStatusReason().contains("AccessLogSettings"), logs.getStatusReason());
        assertStageSettings();
    }

    @Test
    void aRouteIsCreatedWithEverySetting() throws Exception {
        assertRouteSettings(create(ROUTE, route(ROUTE_SETTINGS)));
    }

    @Test
    void aRouteSettingAddedByAnUpdateIsStoredAndOneTheTemplateDropsIsKeptSaveTheParameters() throws Exception {
        StackResource created = create(ROUTE, route(""));

        update(created, route(""), route(ROUTE_SETTINGS));
        assertRouteSettings(created);

        update(created, route(ROUTE_SETTINGS), route(",\"Target\":\"integrations/int-1\""));
        Route route = service.getRoute(REGION, apiId, created.getPhysicalId());
        assertKeptRouteSettings(route);
        assertNull(route.getRequestParameters());
        assertEquals("integrations/int-1", route.getTarget());
    }

    @Test
    void aRouteOfAnHttpApiCannotRequireAnApiKeyButKeepsAndGetsBackOneItHad() throws Exception {
        apiId = service.createApi(REGION, Map.of("name", "http-api", "protocolType", "HTTP")).getApiId();
        String keyed = httpRoute(",\"ApiKeyRequired\":true");
        assertEquals(KEY_REFUSED + "null", provisioner.provision("Resource", ROUTE, mapper.readTree(keyed),
                engine(mapper, REGION, Map.of()), REGION, ACCOUNT, "test-stack", null, Map.of()).getStatusReason());
        assertEquals(List.of(), service.getRoutes(REGION, apiId));

        StackResource created = create(ROUTE, httpRoute(""));
        String id = created.getPhysicalId();
        assertEquals(KEY_REFUSED + id, update(created, httpRoute(""), keyed).getStatusReason());
        assertFalse(service.getRoute(REGION, apiId, id).isApiKeyRequired());

        // What an earlier version took.
        assertNull(goBack(created, httpRoute(""), keyed).getStatusReason());
        assertTrue(service.getRoute(REGION, apiId, id).isApiKeyRequired());
        String renamed = httpRoute(",\"ApiKeyRequired\":true,\"OperationName\":\"list\"");
        assertNull(update(created, keyed, renamed).getStatusReason());
        assertEquals("list", service.getRoute(REGION, apiId, id).getOperationName());
        assertNull(goBack(null, null, keyed.replace("/items", "/again")).getStatusReason());
        assertEquals(List.of("GET /again", "GET /items"), routeKeys(apiId).stream().sorted().toList());
    }

    @Test
    void aRouteTargetsAnIntegrationThatIsThereButKeepsAndGetsBackOneThatIsGone() throws Exception {
        String gone = route(",\"Target\":\"integrations/gone\"");
        StackResource created = create(ROUTE, route(""));
        assertEquals("Unable to find route target of type integrations with ID gone",
                update(created, route(""), gone).getStatusReason());
        assertNull(service.getRoute(REGION, apiId, created.getPhysicalId()).getTarget());

        // What an earlier version took.
        assertNull(goBack(created, route(""), gone).getStatusReason());
        String renamed = route(",\"Target\":\"integrations/gone\",\"OperationName\":\"list\"");
        assertNull(update(created, gone, renamed).getStatusReason());
        Route route = service.getRoute(REGION, apiId, created.getPhysicalId());
        assertEquals("integrations/gone", route.getTarget());
        assertEquals("list", route.getOperationName());

        service.deleteRoute(REGION, apiId, created.getPhysicalId());
        assertNull(goBack(null, null, gone).getStatusReason());
        assertEquals("integrations/gone", service.getRoutes(REGION, apiId).getFirst().getTarget());
    }

    /** As RollbackStack provisions a resource, one that is gone too. */
    private StackResource goBack(StackResource created, String previous, String current) throws Exception {
        return goBack(ROUTE, created, previous, current);
    }

    private StackResource goBack(String type, StackResource created, String previous, String current)
            throws Exception {
        JsonNode prior = previous == null ? null : mapper.readTree(previous);
        return provisioner.provision("Resource", type, mapper.readTree(current), engine(mapper, REGION, Map.of()),
                REGION, ACCOUNT, "test-stack", created == null ? null : created.getPhysicalId(),
                created == null ? Map.of() : created.getAttributes(), event -> { }, prior,
                PropertyChanges.between(type, created != null, prior, mapper.readTree(current)).goingBack(),
                null, null, null, null, null, false);
    }

    @Test
    void aRolledBackRouteUpdatePutsTheRouteBack() throws Exception {
        String before = ROUTE_SETTINGS + ",\"Target\":\"integrations/int-1\"";
        StackResource created = create(ROUTE, route(before));

        StackResource updated = update(created, route(before),
                route(",\"ApiKeyRequired\":false,\"OperationName\":\"other\",\"RequestModels\":{}"));
        Route changed = service.getRoute(REGION, apiId, created.getPhysicalId());
        assertFalse(changed.isApiKeyRequired());
        assertNull(changed.getTarget());

        assertTrue(provisioner.rollbackUpdate(updated));
        assertRouteSettings(created);
        assertEquals("integrations/int-1", service.getRoute(REGION, apiId, created.getPhysicalId()).getTarget());
    }

    @Test
    void anIntegrationsTlsConfigFollowsTheTemplateAndComesBackWithARollback() throws Exception {
        StackResource created = create(INTEGRATION, integration(""));
        assertNull(service.getIntegration(REGION, apiId, created.getPhysicalId()).getTlsConfig());

        StackResource added = update(created, integration(""), integration(tlsConfig("a.example")));
        assertEquals("a.example", serverName(created));
        assertTrue(provisioner.rollbackUpdate(added));
        assertNull(service.getIntegration(REGION, apiId, created.getPhysicalId()).getTlsConfig());

        update(created, integration(""), integration(tlsConfig("a.example")));
        StackResource changed = update(created, integration(tlsConfig("a.example")),
                integration(tlsConfig("b.example")));
        assertEquals("b.example", serverName(created));
        assertTrue(provisioner.rollbackUpdate(changed));
        assertEquals("a.example", serverName(created));

        update(created, integration(tlsConfig("a.example")), integration(""));
        assertEquals("a.example", serverName(created));
    }

    private String serverName(StackResource resource) {
        return service.getIntegration(REGION, apiId, resource.getPhysicalId()).getTlsConfig().getServerNameToVerify();
    }

    private static String tlsConfig(String serverName) {
        return ",\"TlsConfig\":{\"ServerNameToVerify\":\"" + serverName + "\"}";
    }

    private String integration(String settings) {
        return "{\"ApiId\":\"" + apiId + "\",\"IntegrationType\":\"HTTP_PROXY\",\"IntegrationMethod\":\"GET\","
                + "\"IntegrationUri\":\"https://a.example\"" + settings + "}";
    }

    @Test
    void anAuthorizersValidationExpressionFollowsTheTemplateAndComesBackWithARollback() throws Exception {
        StackResource created = create(AUTHORIZER, authorizer(",\"IdentityValidationExpression\":\"a+\""));
        assertEquals("a+", validationExpression(created));

        StackResource changed = update(created, authorizer(",\"IdentityValidationExpression\":\"a+\""),
                authorizer(",\"IdentityValidationExpression\":\"b+\""));
        assertEquals("b+", validationExpression(created));
        assertTrue(provisioner.rollbackUpdate(changed));
        assertEquals("a+", validationExpression(created));

        update(created, authorizer(",\"IdentityValidationExpression\":\"a+\""), authorizer(""));
        assertEquals("a+", validationExpression(created));
    }

    private String validationExpression(StackResource resource) {
        return service.getAuthorizer(REGION, apiId, resource.getPhysicalId()).getIdentityValidationExpression();
    }

    private String authorizer(String settings) {
        return "{\"ApiId\":\"" + apiId + "\",\"Name\":\"tokens\",\"AuthorizerType\":\"REQUEST\","
                + "\"AuthorizerUri\":\"" + FUNCTION + "\"" + settings + "}";
    }

    @Test
    void aDeploymentIsGivenToTheStageItNamesAndARollbackGivesTheStageItsOldOne() throws Exception {
        service.createStage(REGION, apiId, Map.of("stageName", "a", "deploymentId", "dep-a"));
        service.createStage(REGION, apiId, Map.of("stageName", "b", "deploymentId", "dep-b"));
        StackResource created = create(DEPLOYMENT, deployment("a", "first"));
        String id = created.getPhysicalId();
        assertEquals(id, deploymentOf("a"));

        StackResource moved = update(created, deployment("a", "first"), deployment("b", "second"));
        assertEquals(id, moved.getPhysicalId());
        assertEquals(id, deploymentOf("b"));
        assertEquals("second", service.getDeployment(REGION, apiId, id).getDescription());

        assertTrue(provisioner.rollbackUpdate(moved));
        assertEquals("dep-b", deploymentOf("b"));
        assertEquals(id, deploymentOf("a"));
        assertEquals("first", service.getDeployment(REGION, apiId, id).getDescription());

        // The create is not committed yet, so deleting the resource is its rollback.
        provisioner.delete(created, REGION);
        assertEquals("dep-a", deploymentOf("a"));
    }

    @Test
    void aDeploymentUpdateThatNamesTheSameStageLeavesTheStageAlone() throws Exception {
        service.createStage(REGION, apiId, Map.of("stageName", "a"));
        StackResource created = create(DEPLOYMENT, deployment("a", "first"));
        service.updateStage(REGION, apiId, "a", Map.of("deploymentId", "newer"));

        StackResource updated = update(created, deployment("a", "first"), deployment("a", "second"));

        assertEquals("newer", deploymentOf("a"));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals("newer", deploymentOf("a"));
    }

    @Test
    void aDeploymentOfAStageThatDoesNotExistIsRefused() throws Exception {
        StackResource created = create(DEPLOYMENT, "{\"ApiId\":\"" + apiId + "\",\"Description\":\"first\"}");

        StackResource refused = update(created, "{\"ApiId\":\"" + apiId + "\",\"Description\":\"first\"}",
                deployment("missing", "second"));

        assertTrue(refused.getStatusReason().contains("tage"), refused.getStatusReason());
        assertEquals("first",
                service.getDeployment(REGION, apiId, created.getPhysicalId()).getDescription());
    }

    private String deploymentOf(String stageName) {
        return service.getStage(REGION, apiId, stageName).getDeploymentId();
    }

    private String deployment(String stageName, String description) {
        return "{\"ApiId\":\"" + apiId + "\",\"StageName\":\"" + stageName + "\",\"Description\":\""
                + description + "\"}";
    }

    private void assertRouteSettings(StackResource resource) {
        Route route = service.getRoute(REGION, apiId, resource.getPhysicalId());
        assertKeptRouteSettings(route);
        assertEquals(Map.of("route.request.querystring.token", new Route.ParameterConstraints(true),
                "route.request.header.X-Id", new Route.ParameterConstraints(null)), route.getRequestParameters());
    }

    /** What UpdateRoute keeps where it is given no value. A request parameter has a delete of its own. */
    private static void assertKeptRouteSettings(Route route) {
        assertTrue(route.isApiKeyRequired());
        assertEquals("connect", route.getOperationName());
        assertEquals("$request.body.kind", route.getModelSelectionExpression());
        assertEquals("$default", route.getRouteResponseSelectionExpression());
        assertEquals(Map.of("$default", "Order"), route.getRequestModels());
    }

    private String httpRoute(String settings) {
        return "{\"ApiId\":\"" + apiId + "\",\"RouteKey\":\"GET /items\"" + settings + "}";
    }

    private String route(String settings) {
        return "{\"ApiId\":\"" + apiId + "\",\"RouteKey\":\"$connect\"" + settings + "}";
    }

    private void assertStageSettings() {
        Stage stage = service.getStage(REGION, apiId, "prod");
        assertEquals("first", stage.getDescription());
        assertEquals("dep-1", stage.getDeploymentId());
        assertEquals("cert-1", stage.getClientCertificateId());
        assertEquals(new Stage.AccessLogSettings("arn:aws:logs:us-east-1:000000000000:log-group:a",
                "$context.requestId"), stage.getAccessLogSettings());
        assertEquals(new Stage.RouteSettings(true, null, null, 10, 2.5), stage.getDefaultRouteSettings());
        assertEquals(Map.of("$connect", new Stage.RouteSettings(null, true, "ERROR", null, null)),
                stage.getRouteSettings());
        assertEquals(Map.of("team", "one"), stage.getTags());
    }

    private String stage(String settings) {
        return "{\"ApiId\":\"" + apiId + "\",\"StageName\":\"prod\"" + settings + "}";
    }

    private StackResource create(String type, String properties) throws Exception {
        StackResource created = provisioner.provision("Resource", type, mapper.readTree(properties),
                engine(mapper, REGION, Map.of()), REGION, ACCOUNT, "test-stack", null, Map.of());
        assertNull(created.getStatusReason());
        return created;
    }

    private StackResource update(StackResource created, String previous, String current) throws Exception {
        return provisioner.provision("Resource", created.getResourceType(), mapper.readTree(current),
                engine(mapper, REGION, Map.of()), REGION, ACCOUNT, "test-stack", created.getPhysicalId(),
                created.getAttributes(), event -> { }, mapper.readTree(previous));
    }
}
