package io.floci.aws.core.common;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class SdkActionCallerTest {

    private static final String ACCOUNT = "111111111111";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/path/Scheduler";
    private static final SdkActionCaller.Caller CALLER = new SdkActionCaller.Caller(ROLE, "session",
            "222222222222");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IamService iam = mock(IamService.class);
    // Quarkus and the JDK test server share the HttpServer simple name.
    private final io.quarkus.vertx.http.HttpServer listener = mock(io.quarkus.vertx.http.HttpServer.class);
    private final TlsProxyServer proxy = mock(TlsProxyServer.class);
    private final SdkActionCaller actions = new SdkActionCaller(iam, listener, proxy, mapper);
    private final AtomicReference<String> target = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            target.set(exchange.getRequestHeaders().getFirst("x-amz-target"));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] answer = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        when(iam.findRole(ACCOUNT, "Scheduler")).thenReturn(Optional.empty());
        // Nothing listens there: with TLS on, only the proxy may connect to the listener itself.
        when(listener.getLocalBaseUri()).thenReturn(URI.create("http://127.0.0.1:1"));
    }

    @AfterEach
    void stopServer() {
        actions.close();
        server.stop(0);
    }

    // Catches: a call sent to the listener past the proxy, which it takes no connection from but the proxy's with TLS
    // on, or a session of the role that outlives the call.
    @Test
    void aCallGoesThroughTheProxyAsASessionOfTheRoleThatEndsWithIt() {
        when(proxy.localApiEndpoint(URI.create("http://127.0.0.1:1")))
                .thenReturn(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));

        assertTrue(actions.call("dynamodb", "putItem", mapper.readTree("{\"TableName\":\"t\"}"), "eu-west-1", CALLER)
                .path("ok").booleanValue());

        assertEquals("DynamoDB_20120810.PutItem", target.get());
        assertTrue(authorization.get().contains("/eu-west-1/dynamodb/aws4_request"), authorization.get());
        InOrder session = inOrder(iam);
        session.verify(iam).registerSession(anyString(), anyString(), anyString(), eq(ROLE), any(), isNull(),
                eq(ACCOUNT), eq("session"), eq("Scheduler:session"));
        session.verify(iam).registerServiceCallSession(anyString(), eq("222222222222"));
        session.verify(iam).unregisterSession(eq(ACCOUNT), anyString());
    }

    // Catches: a call made, or a session of the role opened, before the listener takes one.
    @Test
    void aCallBeforeTheListenerIsReadyIsRefusedWithoutASession() {
        AwsException refused = assertThrows(AwsException.class, () -> actions.call("dynamodb", "putItem",
                mapper.createObjectNode(), "eu-west-1", CALLER));

        assertEquals("ServiceUnavailable", refused.getErrorCode());
        assertEquals(503, refused.getHttpStatus());
        verify(iam, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }
}
