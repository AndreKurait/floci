package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Shared framing and endpoint configuration for merged listener fixtures. */
final class ElbV2MergeTestFixtures {
    private ElbV2MergeTestFixtures() {
    }

    static void endpointConfiguration(EmulatorConfig config, EmulatorConfig.ServicesConfig services) {
        if (config.baseUrl() == null) {
            when(config.baseUrl()).thenReturn("http://localhost:4566");
        }
        if (config.dns() == null) {
            when(config.dns()).thenReturn(mock(EmulatorConfig.DnsConfig.class));
        }
        if (config.docker() == null) {
            when(config.docker()).thenReturn(mock(EmulatorConfig.DockerConfig.class));
        }
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(services.lambda()).thenReturn(lambda);
        EmulatorConfig.IotServiceConfig iot = mock(EmulatorConfig.IotServiceConfig.class);
        when(iot.endpointAddress()).thenReturn(Optional.empty());
        when(services.iot()).thenReturn(iot);
    }

    static void serverFactory(Vertx vertx, HttpServer... primaries) {
        AtomicInteger index = new AtomicInteger();
        AtomicReference<HttpServer> current = new AtomicReference<>();
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenAnswer(invocation -> {
            HttpServerOptions options = invocation.getArgument(0);
            if (options.isSsl() && options.getPort() == 0 && !options.isUseProxyProtocol()) {
                HttpServer backend = mock(HttpServer.class);
                int backendPort = current.get().actualPort();
                when(backend.actualPort()).thenReturn(backendPort);
                when(backend.requestHandler(any())).thenReturn(backend);
                when(backend.listen()).thenReturn(Future.succeededFuture(backend));
                when(backend.close()).thenReturn(Future.succeededFuture());
                return backend;
            }
            HttpServer primary = primaries[Math.min(index.getAndIncrement(), primaries.length - 1)];
            current.set(primary);
            return primary;
        });
    }
}
