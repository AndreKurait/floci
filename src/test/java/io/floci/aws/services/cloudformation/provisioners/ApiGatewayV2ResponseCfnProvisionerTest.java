package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.IntegrationResponse;
import io.floci.aws.services.apigatewayv2.model.RouteResponse;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** The two response types against an in-memory API Gateway, so what a stack leaves behind is read back from it. */
class ApiGatewayV2ResponseCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROUTE_RESPONSE = "RouteResponse";
    private static final String INTEGRATION_RESPONSE = "IntegrationResponse";

    private ApiGatewayV2Service apiGateway;
    private ApiGatewayV2ResponseCfnProvisioner provisioner;
    private String api;
    private String route;
    private String integration;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        apiGateway = spy(new ApiGatewayV2Service(factory, mock(EmulatorConfig.class),
                new RegionResolver(REGION, ACCOUNT)));
        provisioner = new ApiGatewayV2ResponseCfnProvisioner(apiGateway);
        api = apiGateway.createApi(REGION, Map.of("name", "chat", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action")).getApiId();
        route = apiGateway.createRoute(REGION, api, Map.of("routeKey", "$default")).getRouteId();
        integration = apiGateway.createIntegration(REGION, api, Map.of("integrationType", "MOCK")).getIntegrationId();
    }

    @Test
    void theApiGetsEveryPropertyUnderItsOwnName() {
        provisioned(ROUTE_RESPONSE, """
                {"ModelSelectionExpression":"$request.body.kind","ResponseModels":{"Ack":"AckReply"}}""");
        provisioned(INTEGRATION_RESPONSE, """
                {"ContentHandlingStrategy":"CONVERT_TO_TEXT","TemplateSelectionExpression":"$default",
                 "ResponseTemplates":{"Ok":"{}"},"ResponseParameters":{"integration.response.header.X":"'1'"}}""");

        RouteResponse ofRoute = apiGateway.getRouteResponses(REGION, api, route).getFirst();
        assertEquals("$request.body.kind", ofRoute.getModelSelectionExpression());
        assertEquals(Map.of("Ack", "AckReply"), ofRoute.getResponseModels());
        IntegrationResponse ofIntegration = apiGateway.getIntegrationResponses(REGION, api, integration).getFirst();
        assertEquals("CONVERT_TO_TEXT", ofIntegration.getContentHandlingStrategy());
        assertEquals("$default", ofIntegration.getTemplateSelectionExpression());
        assertEquals(Map.of("Ok", "{}"), ofIntegration.getResponseTemplates());
        assertEquals(Map.of("integration.response.header.X", "'1'"), ofIntegration.getResponseParameters());
    }

    /** An update can't take a setting away, so putting a response back writes it as it was. */
    @ParameterizedTest
    @ValueSource(strings = {ROUTE_RESPONSE, INTEGRATION_RESPONSE})
    void anUpdateThatFailsAfterItsWriteAndOneRolledBackLeaveTheResponseAsItWas(String kind) {
        StackResource created = provisioned(kind, "{}");
        String selection = """
                {"ModelSelectionExpression":"$request.body.kind"}""";
        if (INTEGRATION_RESPONSE.equals(kind)) {
            selection = selection.replace("Model", "Template");
        }

        StackResource updated = updated(created, "{}", selection);
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals("$request.body.kind", selection(kind));
        provisioner.rollbackUpdate(updated);
        assertNull(selection(kind));
        assertEquals(created.getAttributes(), updated.getAttributes());

        doAnswer(call -> {
            call.callRealMethod();
            throw new AwsException("TooManyRequestsException", "later", 429);
        }).when(apiGateway).updateRouteResponse(any(), any(), any(), any(), any());
        doAnswer(call -> {
            call.callRealMethod();
            throw new AwsException("TooManyRequestsException", "later", 429);
        }).when(apiGateway).updateIntegrationResponse(any(), any(), any(), any(), any());
        assertEquals("CREATE_FAILED", updated(created, "{}", selection).getStatus());
        assertNull(selection(kind));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            RouteResponse | {"RouteResponseKey":null} | InvalidRequest \
            | Model validation failed (#: required key [RouteResponseKey] not found)
            IntegrationResponse | {"IntegrationResponseKey":null} | InvalidRequest \
            | Model validation failed (#: required key [IntegrationResponseKey] not found)
            RouteResponse | {"ResponseParameters":{"route.response.header.x":{"Required":true}}} | BadRequestException \
            | Parameter mappings are only applicable to HTTP-protocol APIs
            """)
    void aTemplateTheTypeDoesNotTakeMakesNoResponse(String kind, String properties, String code, String message) {
        AwsRefusals.assertRefused(code, message, () -> provisioned(kind, properties));

        assertEquals(List.of(), apiGateway.getRouteResponses(REGION, api, route));
        assertEquals(List.of(), apiGateway.getIntegrationResponses(REGION, api, integration));
    }

    @ParameterizedTest
    @ValueSource(strings = {ROUTE_RESPONSE, INTEGRATION_RESPONSE})
    void aTemplateThatSetsTheReadOnlyIdMakesNoResponse(String kind) {
        AwsRefusals.assertRefused("InvalidRequest",
                kind + "Id is a ReadOnly property which cannot be specified in the template",
                () -> provisioned(kind, "{\"" + kind + "Id\":\"mine\"}"));

        assertEquals(List.of(), apiGateway.getRouteResponses(REGION, api, route));
        assertEquals(List.of(), apiGateway.getIntegrationResponses(REGION, api, integration));
    }

    /** The stack resource keeps no API; a response that went with its API is no failure. */
    @ParameterizedTest
    @ValueSource(strings = {ROUTE_RESPONSE, INTEGRATION_RESPONSE})
    void aResponseIsFoundByItsIdAloneAndOneThatIsGoneIsDeleted(String kind) {
        StackResource created = provisioned(kind, "{}");
        provisioner.delete(created, REGION);
        assertEquals(List.of(), apiGateway.getRouteResponses(REGION, api, route));
        assertEquals(List.of(), apiGateway.getIntegrationResponses(REGION, api, integration));
        provisioner.delete(created, REGION);
    }

    private String selection(String kind) {
        return ROUTE_RESPONSE.equals(kind)
                ? apiGateway.getRouteResponses(REGION, api, route).getFirst().getModelSelectionExpression()
                : apiGateway.getIntegrationResponses(REGION, api, integration).getFirst()
                        .getTemplateSelectionExpression();
    }

    /** The properties the type requires with {@code more} over them; one that is null there is left out. */
    private JsonNode properties(String kind, String more) {
        boolean ofRoute = ROUTE_RESPONSE.equals(kind);
        ObjectNode properties = (ObjectNode) ProvisionContexts.json(more);
        for (Map.Entry<String, String> required : Map.of("ApiId", api, kind + "Key", "$default",
                ofRoute ? "RouteId" : "IntegrationId", ofRoute ? route : integration).entrySet()) {
            if (!properties.has(required.getKey())) {
                properties.put(required.getKey(), required.getValue());
            }
        }
        properties.properties().removeIf(property -> property.getValue().isNull());
        return properties;
    }

    private StackResource provisioned(String kind, String more) {
        StackResource r = new StackResource();
        r.setLogicalId("Response");
        r.setResourceType("AWS::ApiGatewayV2::" + kind);
        r.setAttributes(new HashMap<>());
        provisioner.provision(r, properties(kind, more), ProvisionContexts.standalone(null, null));
        return r;
    }

    private StackResource updated(StackResource current, String before, String more) {
        String kind = current.getResourceType().substring("AWS::ApiGatewayV2::".length());
        return ProvisionContexts.provisionUpdate(provisioner, current, properties(kind, more),
                ProvisionContexts.standalone(current.getPhysicalId(), properties(kind, before)));
    }
}
