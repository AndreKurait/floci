package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigateway.ExecuteApiResourcePolicy;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Failure;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Result;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A connection is stamped with the time of the clock the handler is given, the one tests set, and not with the
 * system's: shown with a clock set far before and far after it.
 */
class WebSocketConnectionClockTest {

    private static final String REGION = "us-east-1";

    @ParameterizedTest
    @ValueSource(strings = {"2020-01-01T00:00:00Z", "2040-01-01T00:00:00Z"})
    void aConnectionIsStampedWithTheHandlersClock(String now) {
        Instant instant = Instant.parse(now);
        ApiGatewayV2Service apiService = mock(ApiGatewayV2Service.class);
        WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
        ExecuteApiSigV4Authorizer sigV4 = mock(ExecuteApiSigV4Authorizer.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        RoutingContext context = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn("000000000000");
        when(regions.getPartition()).thenReturn("aws");
        Vertx vertx = mock(Vertx.class);
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation -> {
            Promise<Object> result = Promise.promise();
            result.complete(invocation.<Callable<Object>>getArgument(0).call());
            return result.future();
        });
        WebSocketHandler handler = new WebSocketHandler(apiService, connections, mock(RouteSelectionEvaluator.class),
                mock(WebSocketProxyEventBuilder.class), mock(WebSocketIntegrationInvoker.class),
                mock(WebSocketAuthorizerService.class), regions, config, JacksonConfig.jsonMapper(), vertx, sigV4,
                mock(ExecuteApiResourcePolicy.class), Clock.fixed(instant, ZoneOffset.UTC));
        Map<String, Object> routingData = new HashMap<>();
        when(context.put(anyString(), any())).thenAnswer(invocation -> {
            routingData.put(invocation.getArgument(0), invocation.getArgument(1));
            return context;
        });
        when(context.get(anyString())).thenAnswer(invocation -> routingData.get(invocation.getArgument(0)));
        when(context.request()).thenReturn(request);
        when(context.response()).thenReturn(response);
        when(context.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.params()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.method()).thenReturn(HttpMethod.GET);
        when(request.absoluteURI()).thenReturn("http://api.execute-api.us-east-1.amazonaws.com/prod");
        when(request.path()).thenReturn("/prod");
        when(request.toWebSocket()).thenReturn(Promise.<ServerWebSocket>promise().future());
        Api api = new Api();
        api.setProtocolType("WEBSOCKET");
        api.setRouteSelectionExpression("$request.body.action");
        when(apiService.getApi(REGION, "api")).thenReturn(api);
        when(apiService.getStage(REGION, "api", "prod")).thenReturn(new Stage());
        when(sigV4.authorize(any(), anyString(), any(ExecuteApiSigV4Authorizer.Request.class), any()))
                .thenReturn(new Result(Failure.MISSING, "unsigned fixture", null));

        upgrade(handler, context);

        ArgumentCaptor<ConnectionInfo> record = ArgumentCaptor.forClass(ConnectionInfo.class);
        verify(connections).register(anyString(), record.capture());
        assertEquals(instant.toEpochMilli(), record.getValue().getConnectedAt());
    }

    private static void upgrade(WebSocketHandler handler, RoutingContext context) {
        try {
            Method method = WebSocketHandler.class.getDeclaredMethod("processUpgrade", RoutingContext.class,
                    String.class, String.class, String.class, String.class);
            method.setAccessible(true);
            method.invoke(handler, context, "api", "prod", REGION, null);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
