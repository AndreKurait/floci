package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsmSessionServiceAccountPurgeTest {
    private static final String REGION = "us-east-1";
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RegionResolver regions = mock(RegionResolver.class);
    private final Vertx vertx = Vertx.vertx();
    private final IamService iam = mock(IamService.class);
    private final RequestContext request = mock(RequestContext.class);
    private SsmSessionService service;

    @BeforeEach
    void createService() {
        SsmCommandService commands = mock(SsmCommandService.class);
        when(commands.isInstanceRegistered(INSTANCE, REGION)).thenReturn(true);
        when(commands.messageGatewayConnected(INSTANCE, REGION)).thenReturn(true);
        String operator = "arn:aws:iam::" + CLOSED + ":user/operator";
        when(iam.resolveCallerArns(any())).thenReturn(Optional.of(
                new CallerArns(operator, operator, CallerArns.TYPE_USER, "AIDAOPERATOR", "operator")));
        SsmService documents = mock(SsmService.class);
        when(documents.getDocument(any(), any())).thenThrow(new AwsException("InvalidDocument", "Unknown.", 400));
        service = new SsmSessionService(new InMemoryStorageFactory("000000000000"), documents,
                commands, mock(SsmChannelAuthentication.class), regions, iam, request,
                mock(CurrentVertxRequest.class), mapper, vertx, Clock.systemUTC());
    }

    @AfterEach
    void stopVertx() throws Exception {
        service.clear();
        vertx.close().toCompletionStage().toCompletableFuture().get();
    }

    @Test
    void purgeAccountEndsTheAccountsSessionsAndNoneOfAnotherAccount() {
        ObjectNode closedSession = start(CLOSED);
        ObjectNode otherSession = start(OTHER);
        ServerWebSocket closedSocket = attachClient(closedSession);
        ServerWebSocket otherSocket = attachClient(otherSession);

        service.purgeAccount(CLOSED);

        verify(closedSocket, timeout(5000)).close((short) 1001, "The account was closed.");
        verify(otherSocket, after(200).never()).close(anyShort(), anyString());
        as(CLOSED);
        assertFalse(service.ownsLiveSession(REGION, closedSession.path("SessionId").asText()));
        assertFalse(service.holds(closedSession.path("SessionId").asText()));
        as(OTHER);
        assertTrue(service.ownsLiveSession(REGION, otherSession.path("SessionId").asText()));
    }

    @Test
    void purgeAccountDropsTheSessionStartsQueuedForTheAccountsNodes() {
        start(CLOSED);
        start(OTHER);
        assertEquals(1, pending(CLOSED));

        service.purgeAccount(CLOSED);

        assertEquals(0, pending(CLOSED));
        assertEquals(1, pending(OTHER));
    }

    @Test
    void purgeAccountDropsTheTerminationNoticesQueuedForTheAccountsNodes() {
        terminate(CLOSED, start(CLOSED));
        terminate(OTHER, start(OTHER));
        assertEquals(1, pending(CLOSED));

        service.purgeAccount(CLOSED);

        assertEquals(0, pending(CLOSED));
        assertEquals(1, pending(OTHER));
    }

    @Test
    void aCallerWhoseSessionHasEndedStartsNoSession() {
        when(request.getAccessKeyId()).thenReturn("ASIAENDED");
        when(iam.resolveCallerArns("ASIAENDED")).thenReturn(Optional.empty());
        doThrow(new AwsException("ExpiredTokenException", IamEnforcementFilter.EXPIRED_TOKEN, 403)).when(iam)
                .refuseEndedSession("ASIAENDED");

        AwsRefusals.assertRefused("ExpiredTokenException", 403, IamEnforcementFilter.EXPIRED_TOKEN,
                () -> start(OTHER));

        assertEquals(0, pending(OTHER));
    }

    private void as(String account) {
        when(regions.getAccountId()).thenReturn(account);
    }

    private ObjectNode start(String account) {
        as(account);
        return service.start(mapper.createObjectNode().put("Target", INSTANCE), REGION);
    }

    private void terminate(String account, ObjectNode session) {
        as(account);
        service.terminate(mapper.createObjectNode().put("SessionId", session.path("SessionId").asText()), REGION);
    }

    private int pending(String account) {
        return service.pendingControlMessages(account, REGION, INSTANCE, UUID.randomUUID()).size();
    }

    private ServerWebSocket attachClient(ObjectNode session) {
        ServerWebSocket socket = mock(ServerWebSocket.class);
        vertx.getOrCreateContext().runOnContext(ignored ->
                service.openDataChannel(null, session.path("SessionId").asText(), socket));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Handler<String>> handshake = ArgumentCaptor.forClass(Handler.class);
        verify(socket, timeout(5000)).textMessageHandler(handshake.capture());
        ObjectNode opening = mapper.createObjectNode().put("MessageSchemaVersion", "1.0")
                .put("RequestId", UUID.randomUUID().toString()).put("TokenValue", session.path("TokenValue").asText());
        handshake.getValue().handle(opening.toString());
        verify(socket, after(100).never()).close(anyShort(), anyString());
        return socket;
    }
}
