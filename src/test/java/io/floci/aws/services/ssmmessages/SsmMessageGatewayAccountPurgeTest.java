package io.floci.aws.services.ssmmessages;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ssmmessages.SsmMessageGateway.Node;
import io.floci.aws.services.ssmmessages.SsmMessageGateway.SessionRequest;
import io.floci.aws.testing.MutableClock;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class SsmMessageGatewayAccountPurgeTest {
    private static final String REGION = "us-east-1";
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final Node CLOSED_NODE = new Node(CLOSED, REGION, "i-0123456789abcdef0");
    private static final Node OTHER_NODE = new Node(OTHER, REGION, "i-0123456789abcdef0");
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SsmMessageGateway gateway = new SsmMessageGateway(mapper, mock(Vertx.class), new MutableClock());

    @Test
    void purgeAccountClosesTheAccountsControlChannelsAndNoneOfAnotherAccount() {
        ServerWebSocket closedSocket = openControl(CLOSED_NODE);
        ServerWebSocket otherSocket = openControl(OTHER_NODE);
        assertTrue(gateway.isConnected(CLOSED_NODE));

        gateway.purgeAccount(CLOSED);

        assertFalse(gateway.isConnected(CLOSED_NODE));
        assertTrue(gateway.isConnected(OTHER_NODE));
        verify(closedSocket).close();
        verify(otherSocket, never()).close();
    }

    @Test
    void purgeAccountDropsTheControlChannelsSharedWithRunCommand() {
        gateway.registerExternalControl(CLOSED_NODE, UUID.randomUUID(), frame -> Future.succeededFuture());
        gateway.registerExternalControl(OTHER_NODE, UUID.randomUUID(), frame -> Future.succeededFuture());

        gateway.purgeAccount(CLOSED);

        assertFalse(gateway.isConnected(CLOSED_NODE));
        assertTrue(gateway.isConnected(OTHER_NODE));
    }

    @Test
    void purgeAccountRevokesTheControlGrantsIssuedForTheAccountsNodes() {
        String closedGrant = gateway.createControlGrant(CLOSED_NODE);
        String otherGrant = gateway.createControlGrant(OTHER_NODE);

        gateway.purgeAccount(CLOSED);

        ServerWebSocket closedSocket = mock(ServerWebSocket.class);
        gateway.openControl(CLOSED_NODE, closedSocket, gateway.generation());
        present(closedSocket, closedGrant);
        verify(closedSocket).close((short) 1008, "Invalid channel token");
        ServerWebSocket otherSocket = mock(ServerWebSocket.class);
        gateway.openControl(OTHER_NODE, otherSocket, gateway.generation());
        present(otherSocket, otherGrant);
        verify(otherSocket, never()).close(anyShort(), anyString());
        assertTrue(gateway.isConnected(OTHER_NODE));
    }

    @Test
    void purgeAccountEndsTheAccountsSessionsAndDisconnectsTheirDataChannels() {
        gateway.registerExternalControl(CLOSED_NODE, UUID.randomUUID(), frame -> Future.succeededFuture());
        gateway.registerExternalControl(OTHER_NODE, UUID.randomUUID(), frame -> Future.succeededFuture());
        String closedGrant = gateway.startSession(sessionRequest("closed-session", CLOSED_NODE), state -> { });
        String otherGrant = gateway.startSession(sessionRequest("other-session", OTHER_NODE), state -> { });
        ServerWebSocket closedSocket = openData("closed-session", closedGrant);
        ServerWebSocket otherSocket = openData("other-session", otherGrant);

        gateway.purgeAccount(CLOSED);

        assertTrue(gateway.sessionTarget("closed-session").isEmpty());
        assertTrue(gateway.sessionTarget("other-session").isPresent());
        assertTrue(gateway.resumeSession(CLOSED_NODE, "closed-session").isEmpty());
        assertTrue(gateway.resumeSession(OTHER_NODE, "other-session").isPresent());
        verify(closedSocket).close();
        verify(otherSocket, never()).close();
    }

    private ServerWebSocket openControl(Node node) {
        ServerWebSocket socket = mock(ServerWebSocket.class);
        String grant = gateway.createControlGrant(node);
        gateway.openControl(node, socket, gateway.generation());
        present(socket, grant);
        return socket;
    }

    private ServerWebSocket openData(String sessionId, String grant) {
        ServerWebSocket socket = mock(ServerWebSocket.class);
        gateway.openData(sessionId, gateway.sessionTarget(sessionId).orElseThrow(), false, true, socket,
                gateway.generation());
        present(socket, grant);
        return socket;
    }

    private void present(ServerWebSocket socket, String grant) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Handler<String>> opening = ArgumentCaptor.forClass(Handler.class);
        verify(socket).textMessageHandler(opening.capture());
        ObjectNode text = mapper.createObjectNode().put("MessageSchemaVersion", "1.0").put("TokenValue", grant);
        opening.getValue().handle(text.toString());
    }

    private SessionRequest sessionRequest(String sessionId, Node node) {
        return new SessionRequest(sessionId, "arn:aws:ssm:" + REGION + ":" + node.accountId() + ":session/" + sessionId,
                "arn:aws:iam::" + node.accountId() + ":user/operator", node, "SSM-SessionManagerRunShell",
                mapper.createObjectNode(), Map.of());
    }
}
