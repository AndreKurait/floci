package io.floci.aws.services.apigatewayv2.websocket;

import io.vertx.core.Future;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Permanently closing an account closes the WebSocket connections to its APIs and leaves every other account's open. */
class WebSocketConnectionManagerAccountPurgeTest {
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String DEFAULT = "000000000000";

    private final WebSocketConnectionManager manager = new WebSocketConnectionManager();

    private ServerWebSocket connect(String connectionId, String accountId) {
        ConnectionInfo info = new ConnectionInfo(connectionId, "api" + accountId, "prod", "us-east-1", 1L, 1L,
                "127.0.0.1", "test");
        info.accountId(accountId);
        ServerWebSocket socket = mock(ServerWebSocket.class);
        manager.register(connectionId, info, socket);
        return socket;
    }

    @Test
    void purgeAccount_closesItsConnectionsAndKeepsOtherAccountsOpen() {
        ServerWebSocket closed = connect("closed-1", CLOSED);
        ServerWebSocket closedToo = connect("closed-2", CLOSED);
        ServerWebSocket other = connect("other-1", OTHER);
        ServerWebSocket fallback = connect("default-1", DEFAULT);

        manager.purgeAccount(CLOSED);

        verify(closed).close();
        verify(closedToo).close();
        assertFalse(manager.isConnected("closed-1"));
        assertFalse(manager.isConnected("closed-2"));
        assertNull(manager.getConnectionInfo("closed-1"));
        assertThrows(IllegalStateException.class, () -> manager.sendMessage("closed-1", "hello"));
        verify(other, never()).close();
        verify(fallback, never()).close();
        assertTrue(manager.isConnected("other-1"));
        assertTrue(manager.isConnected("default-1"));
        assertNotNull(manager.getConnectionInfo("other-1"));
    }

    @Test
    void purgeAccount_closeIsMarkedAsTheServersSoNoDisconnectRouteRuns() {
        connect("closed-1", CLOSED);
        connect("other-1", OTHER);

        manager.purgeAccount(CLOSED);

        assertTrue(manager.isServerInitiatedClose("closed-1"));
        assertFalse(manager.isServerInitiatedClose("other-1"));
    }

    @Test
    void purgeAccount_connectionWhoseUpgradeIsStillCompleting_isForgottenAndItsSocketClosedOnArrival() {
        ConnectionInfo info = new ConnectionInfo("pending-1", "api", "prod", "us-east-1", 1L, 1L, "127.0.0.1", "test");
        info.accountId(CLOSED);
        manager.register("pending-1", info);
        ServerWebSocket late = mock(ServerWebSocket.class);

        manager.purgeAccount(CLOSED);

        assertNull(manager.getConnectionInfo("pending-1"));
        assertFalse(manager.attachSocket("pending-1", late), "the upgrade finds its connection gone");
        assertFalse(manager.isConnected("pending-1"));
    }

    @Test
    void purgeAccount_connectionThatCannotBeClosed_staysAndFailsThePurgeUntilItCloses() {
        ServerWebSocket stuck = connect("closed-1", CLOSED);
        ServerWebSocket fine = connect("closed-2", CLOSED);
        doThrow(new IllegalStateException("cannot close")).when(stuck).close();

        assertThrows(IllegalStateException.class, () -> manager.purgeAccount(CLOSED));

        verify(fine).close();
        assertFalse(manager.isConnected("closed-2"));
        assertTrue(manager.isConnected("closed-1"), "left for the next purge");
        assertFalse(manager.isServerInitiatedClose("closed-1"));

        doReturn(Future.succeededFuture()).when(stuck).close();
        manager.purgeAccount(CLOSED);
        assertFalse(manager.isConnected("closed-1"));
        verify(fine, times(1)).close();
    }

    @Test
    void purgeAccount_unknownAccountAndRepeat_leaveEverythingAlone() {
        ServerWebSocket closed = connect("closed-1", CLOSED);

        manager.purgeAccount("999999999999");
        assertTrue(manager.isConnected("closed-1"));

        manager.purgeAccount(CLOSED);
        manager.purgeAccount(CLOSED);
        verify(closed, times(1)).close();
    }

    @Test
    void purgeAccount_newAccountWithTheSameId_startsWithoutConnections() {
        connect("closed-1", CLOSED);
        manager.purgeAccount(CLOSED);

        ServerWebSocket reopened = connect("reopened-1", CLOSED);

        assertTrue(manager.isConnected("reopened-1"));
        assertEquals(CLOSED, manager.getConnectionInfo("reopened-1").accountId());
        verify(reopened, never()).close();
        assertFalse(manager.isConnected("closed-1"));
    }
}
