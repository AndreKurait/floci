package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2ServiceFixture;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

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
    private static final String ROUTE = "AWS::ApiGatewayV2::Route";
    private static final String STAGE = "AWS::ApiGatewayV2::Stage";
    private static final String ROUTE_SETTINGS = """
            ,"ApiKeyRequired":"true","OperationName":"connect","ModelSelectionExpression":"$request.body.kind",
            "RouteResponseSelectionExpression":"$default","RequestModels":{"$default":"Order"},
            "RequestParameters":{"route.request.querystring.token":{"Required":true},"route.request.header.X-Id":{}}""";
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
        provisioner = CfnProvisionerFixture.builder()
                .apiGatewayV2(service)
                .objectMapper(mapper)
                .provisioners(new ApiGatewayV2CfnProvisioner(service, mock(S3Service.class), mapper))
                .build();
        apiId = service.createApi(REGION, Map.of("name", "settings-api", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action")).getApiId();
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
    void aRouteSettingAddedByAnUpdateIsStoredAndOneTheTemplateDropsIsKept() throws Exception {
        StackResource created = create(ROUTE, route(""));

        update(created, route(""), route(ROUTE_SETTINGS));
        assertRouteSettings(created);

        update(created, route(ROUTE_SETTINGS), route(",\"Target\":\"integrations/int-1\""));
        assertRouteSettings(created);
        assertEquals("integrations/int-1", service.getRoute(REGION, apiId, created.getPhysicalId()).getTarget());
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

    private void assertRouteSettings(StackResource resource) {
        Route route = service.getRoute(REGION, apiId, resource.getPhysicalId());
        assertTrue(route.isApiKeyRequired());
        assertEquals("connect", route.getOperationName());
        assertEquals("$request.body.kind", route.getModelSelectionExpression());
        assertEquals("$default", route.getRouteResponseSelectionExpression());
        assertEquals(Map.of("$default", "Order"), route.getRequestModels());
        assertEquals(Map.of("route.request.querystring.token", new Route.ParameterConstraints(true),
                "route.request.header.X-Id", new Route.ParameterConstraints(null)), route.getRequestParameters());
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
