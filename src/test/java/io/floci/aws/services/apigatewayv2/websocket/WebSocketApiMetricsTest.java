package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketMetric;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketStage;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketAuthorizerService.AuthorizerResult;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketIntegrationInvoker.IntegrationResult;
import io.vertx.core.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.ignoreStubs;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * What the events of a WebSocket API stage add to the AWS/ApiGateway metrics the stage publishes: the connects and
 * messages it counts, the errors by who is at fault, and the latency of its integration; and what is not counted.
 */
class WebSocketApiMetricsTest extends WebSocketHandlerFixture {
    private static final WebSocketStage STAGE = new WebSocketStage(ACCOUNT, REGION, "api", "prod");
    private static final long STARTED_AT = 7L;

    @BeforeEach
    void setUp() {
        tasksWait = true;
        metrics = mock(ApiGatewayMetricsActivity.class);
        when(metrics.webSocketIntegrationStarted()).thenReturn(STARTED_AT);
        handler = newHandler();
        held.accountId(ACCOUNT);
        when(request.toWebSocket()).thenReturn(Future.succeededFuture(socket));
        integration.setIntegrationType("AWS_PROXY");
        answering(200, null);
    }

    @Test
    void aConnectCountsOneMessageToTheConnectIntegrationAndItsLatency() {
        routeWithIntegration("$connect");

        upgrade();
        completeTask();

        assertCountedWithLatency(WebSocketMetric.CONNECT_COUNT);
    }

    @Test
    void aConnectTheIntegrationRefusesCountsAsAnIntegrationError() {
        routeWithIntegration("$connect");
        answering(403, null);

        upgrade();
        completeTask();

        verify(response).setStatusCode(403);
        assertCountedWithLatency(WebSocketMetric.CONNECT_COUNT, WebSocketMetric.INTEGRATION_ERROR);
    }

    @Test
    void aConnectIntegrationThatCouldNotBeCalledCountsAsAnExecutionError() {
        routeWithIntegration("$connect");
        failInvocation();

        upgrade();
        completeTask();

        verify(response).setStatusCode(500);
        assertCounted(WebSocketMetric.CONNECT_COUNT, WebSocketMetric.EXECUTION_ERROR);
    }

    @Test
    void aConnectIntegrationThatDoesNotExistCountsAsAnExecutionErrorAndNotAsAConnect() {
        route("$connect").setTarget("integrations/gone");
        when(apiService.getIntegration(REGION, "api", "gone"))
                .thenThrow(new AwsException("NotFoundException", "gone", 404));

        upgrade();

        verify(response).setStatusCode(500);
        assertCounted(WebSocketMetric.EXECUTION_ERROR);
    }

    @Test
    void aMockIntegrationHasNoIntegrationLatency() {
        routeWithIntegration("$connect");
        integration.setIntegrationType("MOCK");

        upgrade();
        completeTask();

        assertCounted(WebSocketMetric.CONNECT_COUNT);
    }

    @Test
    void aConnectWithNoIntegrationCountsNothing() {
        route("$connect");

        upgrade();

        assertCounted();
    }

    @Test
    void aConnectTheAuthorizerDeniesWithA4xxCountsAsAClientError() {
        authorizerDenies(403);

        upgrade();
        completeTask();

        verify(response).setStatusCode(403);
        assertCounted(WebSocketMetric.CLIENT_ERROR);
    }

    @Test
    void aConnectWhoseAuthorizerFailedWith5xxCountsNowhere() {
        authorizerDenies(500);

        upgrade();
        completeTask();

        verify(response).setStatusCode(500);
        assertCounted();
    }

    @Test
    void aConnectWithoutTheRequiredApiKeyCountsAsAClientError() {
        routeWithIntegration("$connect").setApiKeyRequired(true);

        upgrade();

        verify(response).setStatusCode(403);
        assertCounted(WebSocketMetric.CLIENT_ERROR);
    }

    @Test
    void aMessageCountsOnceAndItsIntegrationsLatency() {
        routeWithIntegration("$default");

        message();
        completeTask();

        assertCountedWithLatency(WebSocketMetric.MESSAGE_COUNT);
    }

    @Test
    void aMessageThatTheIntegrationAnswersToTheClientCountsAgain() {
        routeWithIntegration("$default").setRouteResponseSelectionExpression("$default");
        answering(200, "{\"body\":\"reply\"}");

        message();
        completeTask();

        verify(socket).writeTextMessage("reply");
        assertCountedWithLatency(WebSocketMetric.MESSAGE_COUNT, WebSocketMetric.MESSAGE_COUNT);
    }

    @Test
    void aMessageNoRouteTakesCountsAsAMessageAndAsAClientError() {
        message();

        assertCounted(WebSocketMetric.MESSAGE_COUNT, WebSocketMetric.CLIENT_ERROR);
    }

    @Test
    void aMessageWhoseIntegrationFailsWithAFunctionErrorCountsAsAnIntegrationError() {
        routeWithIntegration("$default");
        when(invocation()).thenReturn(new IntegrationResult(200, "private", "Unhandled"));

        message();
        completeTask();

        assertCountedWithLatency(WebSocketMetric.MESSAGE_COUNT, WebSocketMetric.INTEGRATION_ERROR);
    }

    @Test
    void aMessageWhoseIntegrationAnswersWith5xxCountsAsAnIntegrationError() {
        routeWithIntegration("$default");
        answering(502, null);

        message();
        completeTask();

        assertCountedWithLatency(WebSocketMetric.MESSAGE_COUNT, WebSocketMetric.INTEGRATION_ERROR);
    }

    @Test
    void aMessageWhoseIntegrationCouldNotBeCalledCountsAsAnExecutionError() {
        routeWithIntegration("$default");
        failInvocation();

        message();
        completeTask();

        assertCounted(WebSocketMetric.MESSAGE_COUNT, WebSocketMetric.EXECUTION_ERROR);
    }

    @Test
    void aDisconnectCountsItsIntegrationsLatencyAndNotAMessage() {
        routeWithIntegration("$disconnect");

        close();
        completeTask();

        assertCountedWithLatency();
    }

    @Test
    void aDisconnectIntegrationThatCouldNotBeCalledCountsAsAnExecutionError() {
        routeWithIntegration("$disconnect");
        failInvocation();

        close();
        completeTask();

        assertCounted(WebSocketMetric.EXECUTION_ERROR);
    }

    @Test
    void aDisconnectIntegrationThatAnswersWithAnErrorCountsAsAnIntegrationError() {
        routeWithIntegration("$disconnect");
        answering(500, null);

        close();
        completeTask();

        assertCountedWithLatency(WebSocketMetric.INTEGRATION_ERROR);
    }

    @Test
    void aConnectionRecordedWithoutAnAccountCountsNothing() {
        routeWithIntegration("$default");
        held.accountId(null);

        message();
        completeTask();

        assertCounted();
    }

    private void authorizerDenies(int status) {
        authorize(routeWithIntegration("$connect"));
        when(authorization(authorizer)).thenReturn(new AuthorizerResult(false, status, Map.of(), null, 0));
    }

    private void failInvocation() {
        when(invocation()).thenThrow(new IllegalStateException("callback failure"));
    }

    private void assertCountedWithLatency(WebSocketMetric... counted) {
        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        assertCounted(counted);
    }

    /** The stage counted these events, each as often as it is named, and nothing else than what was checked before. */
    private void assertCounted(WebSocketMetric... counted) {
        List<WebSocketMetric> events = List.of(counted);
        for (WebSocketMetric event : events) {
            verify(metrics, times(Collections.frequency(events, event))).webSocketEvent(STAGE, event);
        }
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }
}
