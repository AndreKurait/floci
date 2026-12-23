package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The statements an account still runs and the sessions it still holds open go when Organizations closes it: they
 * are cancelled and closed, they write nothing afterwards, and other accounts' statements and sessions go on.
 */
class RedshiftDataServiceAccountPurgeTest {
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String DEFAULT = "000000000000";
    private static final String EAST = "us-east-1";
    private static final String WEST = "us-west-2";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
    private final RedshiftDataExecutor executor = new RedshiftDataExecutor(2, 8, 1);
    private final RedshiftDataSessions sessions = new RedshiftDataSessions();
    private final RedshiftDataService service = serviceOver(executor);

    private RedshiftDataService serviceOver(RedshiftDataExecutor over) {
        return new RedshiftDataService(mock(RedshiftDataResourceResolver.class), factory,
                new RedshiftDataStatementStore(24, Clock.systemUTC()), mapper, null, over, null, null, null,
                new RedshiftDataIdempotencyStore(AccountAwareStorageBackend.inMemory(DEFAULT), Clock.systemUTC()),
                sessions);
    }

    @AfterEach
    void close() {
        sessions.close();
        executor.close();
    }

    private static RedshiftDataSessions.Scope owner(String accountId, String region) {
        return new RedshiftDataSessions.Scope(accountId, region, "caller");
    }

    private static RedshiftDataResourceResolver.DatabaseTarget target(String accountId, String region) {
        return new RedshiftDataResourceResolver.DatabaseTarget(
                "arn:aws:redshift:" + region + ":" + accountId + ":cluster:warehouse", "localhost", 5439, "dev",
                "admin", "password");
    }

    /** A session the account keeps open for a minute between statements, over {@code connection}. */
    private String openSession(String accountId, String region, Connection connection) throws SQLException {
        when(factory.open(any())).thenReturn(connection);
        ObjectNode request = mapper.createObjectNode().put("SessionKeepAliveSeconds", 60);
        RedshiftDataSessions.Reservation reservation = sessions.reserve(owner(accountId, region), request,
                target(accountId, region));
        reservation.admitted("statement-" + accountId + "-" + region);
        reservation.connection(factory);
        reservation.finish();
        return reservation.id();
    }

    /** Ends the session as a request with a keep-alive of zero does, which leaves its record in the history. */
    private void endSession(String accountId, String region, String sessionId) {
        ObjectNode request = mapper.createObjectNode().put("SessionId", sessionId).put("SessionKeepAliveSeconds", 0);
        RedshiftDataSessions.Reservation reservation = sessions.reserve(owner(accountId, region), request,
                target(accountId, region));
        reservation.admitted("statement-end-" + sessionId);
        reservation.finish();
    }

    private boolean isOpen(String accountId, String region, String sessionId) {
        try {
            sessions.find(owner(accountId, region), sessionId);
            return true;
        } catch (AwsException gone) {
            assertEquals("ResourceNotFoundException", gone.getErrorCode());
            return false;
        }
    }

    private Set<String> accountsWithHistory() {
        return sessions.snapshots().stream().map(info -> info.owner().accountId()).collect(Collectors.toSet());
    }

    @Test
    void purgeAccount_openSessions_areClosedInEveryRegionWhileOtherAccountsKeepTheirs() throws Exception {
        Connection closedEast = mock(Connection.class);
        Connection closedWest = mock(Connection.class);
        Connection other = mock(Connection.class);
        Connection standard = mock(Connection.class);
        String closedEastSession = openSession(CLOSED, EAST, closedEast);
        String closedWestSession = openSession(CLOSED, WEST, closedWest);
        String otherSession = openSession(OTHER, EAST, other);
        String defaultSession = openSession(DEFAULT, EAST, standard);

        service.purgeAccount(CLOSED);

        assertFalse(isOpen(CLOSED, EAST, closedEastSession));
        assertFalse(isOpen(CLOSED, WEST, closedWestSession));
        verify(closedEast).close();
        verify(closedWest).close();
        assertTrue(isOpen(OTHER, EAST, otherSession));
        assertTrue(isOpen(DEFAULT, EAST, defaultSession));
        verify(other, never()).close();
        verify(standard, never()).close();
    }

    @Test
    void purgeAccount_sessionHistory_goesWhileOtherAccountsKeepTheirs() throws Exception {
        String closedSession = openSession(CLOSED, EAST, mock(Connection.class));
        String otherSession = openSession(OTHER, EAST, mock(Connection.class));
        endSession(CLOSED, EAST, closedSession);
        endSession(OTHER, EAST, otherSession);
        assertEquals(Set.of(CLOSED, OTHER), accountsWithHistory());

        service.purgeAccount(CLOSED);

        assertEquals(Set.of(OTHER), accountsWithHistory());
    }

    @Test
    void purgeAccount_runningStatement_isCancelledAndWritesNothingAfterwards() throws Exception {
        Blocked closedRun = new Blocked();
        Blocked otherRun = new Blocked();
        RedshiftDataExecution closed = executor.submit(CLOSED, EAST, "closed-run", closedRun);
        RedshiftDataExecution other = executor.submit(OTHER, EAST, "other-run", otherRun);
        assertTrue(closedRun.started.await(5, TimeUnit.SECONDS));
        assertTrue(otherRun.started.await(5, TimeUnit.SECONDS));

        service.purgeAccount(CLOSED);

        await().atMost(Duration.ofSeconds(5)).until(closedRun.cancelled::get);
        assertNull(executor.execution(CLOSED, "closed-run"));
        assertNotNull(executor.execution(OTHER, "other-run"));
        assertFalse(other.isCancellationRequested());
        assertFalse(otherRun.cancelled.get());
        AtomicBoolean closedWrote = new AtomicBoolean();
        AtomicBoolean otherWrote = new AtomicBoolean();
        executor.publish(closed, () -> closedWrote.set(true));
        executor.publish(other, () -> otherWrote.set(true));
        assertFalse(closedWrote.get());
        assertTrue(otherWrote.get());
        otherRun.release.countDown();
    }

    @Test
    void purgeAccount_waitingStatement_neverStarts() throws Exception {
        try (RedshiftDataExecutor single = new RedshiftDataExecutor(1, 8, 1)) {
            RedshiftDataService narrow = serviceOver(single);
            Blocked otherRun = new Blocked();
            Blocked waiting = new Blocked();
            RedshiftDataExecution other = single.submit(OTHER, EAST, "other-run", otherRun);
            assertTrue(otherRun.started.await(5, TimeUnit.SECONDS));
            RedshiftDataExecution closed = single.submit(CLOSED, EAST, "closed-wait", waiting);
            assertFalse(closed.isDone());

            narrow.purgeAccount(CLOSED);

            assertTrue(closed.isDone());
            assertNull(single.execution(CLOSED, "closed-wait"));
            otherRun.release.countDown();
            other.await(Duration.ofSeconds(5));
            assertFalse(waiting.ran.get());
        }
    }

    @Test
    void purgeAccount_sessionThatWillNotClose_failsTheRestStillGoAndARepeatSucceeds() throws Exception {
        Connection stuck = mock(Connection.class);
        doThrow(new SQLException("will not close")).when(stuck).close();
        Connection closedWest = mock(Connection.class);
        Connection other = mock(Connection.class);
        String stuckSession = openSession(CLOSED, EAST, stuck);
        String westSession = openSession(CLOSED, WEST, closedWest);
        String otherSession = openSession(OTHER, EAST, other);

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(CLOSED));

        verify(closedWest).close();
        assertFalse(isOpen(CLOSED, EAST, stuckSession));
        assertFalse(isOpen(CLOSED, WEST, westSession));
        assertTrue(isOpen(OTHER, EAST, otherSession));
        verify(other, never()).close();
        assertDoesNotThrow(() -> service.purgeAccount(CLOSED));
        assertTrue(isOpen(OTHER, EAST, otherSession));
    }

    @Test
    void purgeAccount_unknownAccountAndRepeat_leaveEverythingAlone() throws Exception {
        Connection other = mock(Connection.class);
        String otherSession = openSession(OTHER, EAST, other);
        Blocked otherRun = new Blocked();
        executor.submit(OTHER, EAST, "other-run", otherRun);
        assertTrue(otherRun.started.await(5, TimeUnit.SECONDS));

        service.purgeAccount("333333333333");
        service.purgeAccount(CLOSED);
        service.purgeAccount(CLOSED);

        assertTrue(isOpen(OTHER, EAST, otherSession));
        verify(other, never()).close();
        assertNotNull(executor.execution(OTHER, "other-run"));
        assertFalse(otherRun.cancelled.get());
        otherRun.release.countDown();
    }

    @Test
    void purgeAccount_newAccountWithTheSameId_startsEmptyAndRunsStatements() throws Exception {
        String oldSession = openSession(CLOSED, EAST, mock(Connection.class));
        Blocked oldRun = new Blocked();
        RedshiftDataExecution old = executor.submit(CLOSED, EAST, "old-run", oldRun);
        assertTrue(oldRun.started.await(5, TimeUnit.SECONDS));

        service.purgeAccount(CLOSED);

        assertFalse(old.isValid());
        assertFalse(isOpen(CLOSED, EAST, oldSession));
        assertEquals(List.of(), sessions.snapshots().stream().filter(info -> info.owner().accountId().equals(CLOSED))
                .toList());
        String newSession = openSession(CLOSED, EAST, mock(Connection.class));
        assertNotEquals(oldSession, newSession);
        assertTrue(isOpen(CLOSED, EAST, newSession));
        Blocked newRun = new Blocked();
        RedshiftDataExecution created = executor.submit(CLOSED, EAST, "new-run", newRun);
        assertTrue(newRun.started.await(5, TimeUnit.SECONDS));
        assertTrue(created.isValid());
        AtomicBoolean wrote = new AtomicBoolean();
        executor.publish(created, () -> wrote.set(true));
        assertTrue(wrote.get());
        newRun.release.countDown();
    }

    /** A statement that runs until released, and notes whether it was cancelled meanwhile. */
    private static final class Blocked implements Consumer<RedshiftDataExecution> {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean ran = new AtomicBoolean();

        @Override
        public void accept(RedshiftDataExecution execution) {
            ran.set(true);
            started.countDown();
            try {
                while (!release.await(10, TimeUnit.MILLISECONDS)) {
                    execution.checkCancellation();
                }
            } catch (SQLException cancellation) {
                cancelled.set(true);
            } catch (InterruptedException expected) {
                // The executor closed the worker at the end of the test; keep the interruption for the thread.
                Thread.currentThread().interrupt();
            }
        }
    }
}
