package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.TrustingPostgres;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplifygen3.Gen3PostgRest.Api;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.testing.ParallelLocks;
import io.quarkus.runtime.ShutdownEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Answers;
import org.mockito.InOrder;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Gen3DatabasesTest {

    private final Gen3Branch branch = new Gen3Branch("000000000000", "us-east-1", "shop", "preview", "dev", "arn", "b1",
            "dev", 0, Gen3Branch.READY, null, List.of(), null, null, null, null);
    private final TrustingPostgres postgres = mock(TrustingPostgres.class);
    private final Gen3PostgRest postgRest = mock(Gen3PostgRest.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final Gen3Databases databases = new Gen3Databases(postgres, postgRest, config);

    @BeforeEach
    void startWhereNothingAnswers() throws IOException, SQLException {
        int closed;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        when(postgres.start(any(), any())).thenReturn(new EndpointInfo("127.0.0.1", closed));
    }

    @Test
    void aDatabaseThatStoppedOutsideFlociIsStartedAgain() throws SQLException {
        databases.wake(branch);
        databases.wake(branch);

        verify(postgres, times(2)).start(any(), any());
    }

    @Test
    void theDataApiIsStartedOnceAndAgainWithADatabaseThatStopped() throws IOException, SQLException {
        Api first = new Api(new EndpointInfo("127.0.0.1", 1), "token");
        Api second = new Api(new EndpointInfo("127.0.0.1", 2), "other");
        when(postgres.networkAddress(any())).thenReturn("172.17.0.2");
        when(postgRest.start(branch, "172.17.0.2")).thenReturn(first, second);

        assertEquals(first, databases.api(branch, () -> true));
        assertEquals(first, databases.api(branch, () -> true));
        assertEquals(second, databases.revived(branch, first, () -> true));
        // Another request saw the same failure, after which it was started already.
        assertEquals(second, databases.revived(branch, first, () -> true));

        verify(postgRest, times(2)).start(any(), any());
    }

    @Test
    void aDataApiThatCannotBeRemovedDoesNotKeepTheDatabase() {
        doThrow(new IllegalStateException("in use")).when(postgRest).stop("b1");

        assertThrows(IllegalStateException.class, () -> databases.remove(branch));
        verify(postgres).stop("amplifygen3", "b1", true);
    }

    @Test
    void aDeletedBranchGetsNoContainers() throws IOException, SQLException {
        databases.remove(branch);

        assertThrows(SQLException.class, () -> databases.api(branch, () -> false));
        verify(postgRest).stop("b1");
        verify(postgres, never()).start(any(), any());
        verify(postgRest, never()).start(any(), any());
    }

    @Test
    void noneIsStartedOnceFlociStopsAndTheirDataStays() throws SQLException {
        when(config.storage().mode()).thenReturn("persistent");
        databases.wake(branch);

        databases.onStop(new ShutdownEvent());

        verify(postgres).stop("amplifygen3", "b1", false);
        assertThrows(SQLException.class, () -> databases.wake(branch));
    }

    @Test
    void theyAreOnANetworkOfTheirOwnWhateverTheOneOfTheBuilds() throws SQLException {
        when(config.services().amplify().dockerNetwork()).thenReturn(Optional.of("builds"));

        databases.wake(branch);

        verify(postgres).start(argThat(database -> database.dockerNetwork().isEmpty()), any());
    }

    @Test
    void aResetFailsWhileADatabaseCannotBeRemovedAndGivesUpOnlyWhatNothingCanFind() {
        doThrow(new IllegalStateException("in use")).when(postgres).stop("amplifygen3", "b1", true);
        assertThrows(IllegalStateException.class, () -> databases.removeForReset(branch));

        when(postgres.givesUpForReset("amplifygen3", "b1", false)).thenReturn(true);
        databases.removeForReset(branch);
        verify(postgres).stop("amplifygen3", "b1", true);
    }

    @Test
    void aResetNeverGivesUpADatabaseThisProcessStarted() throws SQLException {
        databases.wake(branch);

        databases.removeForReset(branch);

        verify(postgres).givesUpForReset("amplifygen3", "b1", true);
        verify(postgres).stop("amplifygen3", "b1", true);
    }

    @Test
    void anAccountsPurgeTriesEveryDatabaseBeforeItFails() {
        Gen3BranchStore branches = new Gen3BranchStore(AccountAwareStorageBackend.inMemory("000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"), databases, task -> { });
        branches.put(named("a", Gen3Branch.READY));
        branches.put(named("b", Gen3Branch.FAILED_TO_CREATE));
        branches.put(named("c", Gen3Branch.READY));
        branches.put(named("d", Gen3Branch.CREATING));
        for (String name : List.of("a", "b", "d")) {
            doThrow(new IllegalStateException("no Docker")).when(postgres).stop("amplifygen3", name, true);
            when(postgres.givesUpForReset("amplifygen3", name, false)).thenReturn(true);
        }

        IllegalStateException refused =
                assertThrows(IllegalStateException.class, () -> branches.purgeAccount("000000000000"));

        assertEquals("Could not remove the databases of the Amplify Gen 3 branches [arn:a]", refused.getMessage());
        verify(postgres).stop("amplifygen3", "c", true);
    }

    @Test
    void aCopyThatFailsLeavesNoDatabase() throws SQLException {
        Gen3Branch restored = branch.restored(1, "b2", 0);
        doThrow(new SQLException("no space")).when(postgres).startCopy(any(), any(), any());

        assertThrows(SQLException.class, () -> databases.copy(branch, restored, () -> true));
        verify(postgres).stop("amplifygen3", "b2", true);
        verify(postgres, never()).stop("amplifygen3", "b1", true);
        assertThrows(SQLException.class, () -> databases.copy(branch, restored, () -> false));
        verify(postgres).startCopy(argThat(from -> from.id().equals("b1")), argThat(to -> to.id().equals("b2")), any());
        verify(postgres, never()).start(argThat(database -> database.id().equals("b2")), any());
    }

    @Test
    void aResetRemovesWhatARestoreCopiesFirst() {
        Gen3BranchStore branches = new Gen3BranchStore(AccountAwareStorageBackend.inMemory("000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"), databases, task -> { });
        branches.put(named("a", Gen3Branch.CREATING));
        branches.put(named("c", Gen3Branch.READY));

        branches.removeAll();

        InOrder order = inOrder(postgres);
        order.verify(postgres).stop("amplifygen3", "c", true);
        order.verify(postgres).stop("amplifygen3", "a", true);
    }

    private static Gen3Branch named(String name, String status) {
        return new Gen3Branch("000000000000", "us-east-1", "shop", "preview", name, "arn:" + name, name, name, 0,
                status, null, List.of(), null, null, null, null);
    }
}
