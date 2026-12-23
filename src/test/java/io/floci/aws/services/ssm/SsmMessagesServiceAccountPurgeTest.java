package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ssm.SsmChannelAuthentication.Caller;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsmMessagesServiceAccountPurgeTest {
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final Caller CLOSED = caller("111111111111");
    private static final Caller OTHER = caller("222222222222");
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Vertx vertx = mock(Vertx.class);
    private final Clock clock = mock(Clock.class);
    private SsmMessagesService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void createService() {
        when(clock.instant()).thenReturn(Instant.parse("2026-01-01T00:00:00Z"));
        when(vertx.executeBlocking(any(Callable.class))).thenReturn(Future.succeededFuture(List.of()));
        service = new SsmMessagesService(mock(SsmCommandService.class), mock(SsmChannelAuthentication.class),
                mapper, vertx, clock);
    }

    @Test
    void purgeAccountInvalidatesTheTokensIssuedToTheAccountAndNoneOfAnotherAccount() {
        String closedToken = create(CLOSED);
        String otherToken = create(OTHER);

        service.purgeAccount(CLOSED.account());

        assertThrows(AwsException.class, () -> service.consumeToken(CLOSED, INSTANCE, closedToken));
        assertDoesNotThrow(() -> service.consumeToken(OTHER, INSTANCE, otherToken));
    }

    @Test
    void purgeAccountClosesTheAccountsOpenControlChannelsAndNoneOfAnotherAccount() {
        ServerWebSocket closedSocket = openChannel(CLOSED);
        ServerWebSocket otherSocket = openChannel(OTHER);

        service.purgeAccount(CLOSED.account());

        verify(closedSocket).close(eq((short) 1001), anyString());
        verify(otherSocket, never()).close(anyShort(), anyString());
    }

    private ServerWebSocket openChannel(Caller caller) {
        ServerWebSocket socket = mock(ServerWebSocket.class);
        String token = create(caller);
        service.open(caller, INSTANCE, socket);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Handler<String>> handshake = ArgumentCaptor.forClass(Handler.class);
        verify(socket).textMessageHandler(handshake.capture());
        ObjectNode opening = mapper.createObjectNode().put("MessageSchemaVersion", "1.0")
                .put("RequestId", UUID.randomUUID().toString()).put("TokenValue", token);
        handshake.getValue().handle(opening.toString());
        verify(socket, never()).close(anyShort(), anyString());
        return socket;
    }

    private String create(Caller caller) {
        ObjectNode request = mapper.createObjectNode().put("MessageSchemaVersion", "1.0")
                .put("RequestId", UUID.randomUUID().toString());
        return service.create(caller, INSTANCE, request);
    }

    private static Caller caller(String account) {
        return new Caller(account, "us-east-1", "access-" + account,
                "arn:aws:iam::" + account + ":user/agent", "192.0.2.1", true);
    }
}
