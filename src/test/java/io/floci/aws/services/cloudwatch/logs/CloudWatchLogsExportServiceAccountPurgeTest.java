package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.logs.model.LogExportTask;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3Service.LogExportDestination;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A closed account's export tasks stop with the account; other accounts' tasks keep running. */
@Timeout(10)
class CloudWatchLogsExportServiceAccountPurgeTest {
    private static final String CLOSED = "123456789012";
    private static final String OTHER = "210987654321";
    private static final String REGION = "us-east-1";

    private final AccountAwareStorageBackend<LogExportTask> tasks =
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, CLOSED);
    private final CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final ManualExecutor executor = new ManualExecutor();
    private final LogExportDestination receipt = new LogExportDestination(CLOSED, REGION, "bucket",
            Instant.EPOCH, 1L, "explicit read-only policy");
    private final CloudWatchLogsExportService service = new CloudWatchLogsExportService(tasks, logs, s3,
            mock(IamEnforcementFilter.class), new RegionResolver(REGION, CLOSED),
            Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC), executor);

    CloudWatchLogsExportServiceAccountPurgeTest() {
        when(logs.captureExport(CLOSED, REGION, "group", null, 0, 100)).thenReturn(List.of(
                new LogExportPlan.Event("stream", 50, "message")));
        when(s3.readLogExportDestination(CLOSED, REGION, "bucket")).thenReturn(receipt);
        when(s3.admitLogExportDestination(eq(receipt), anyString(), anyList())).thenReturn(receipt);
    }

    @AfterEach
    void close() {
        service.shutdown();
    }

    @Test
    void purgeAccount_pendingExport_isCancelledSoItsWorkerWritesNothing() {
        String id = create();
        assertEquals("PENDING", status(CLOSED, id));

        service.purgeAccount(CLOSED);

        assertEquals("CANCELLED", status(CLOSED, id));
        executor.runNext();
        verify(s3, never()).writeLogExportObject(any(), anyString(), anyString(), any());
        assertEquals("CANCELLED", status(CLOSED, id));
    }

    @Test
    void purgeAccount_runningExport_endsBeforeItsNextChunk() throws Exception {
        when(logs.captureExport(CLOSED, REGION, "group", null, 0, 100)).thenReturn(List.of(
                new LogExportPlan.Event("stream", 1, "a".repeat(800000)),
                new LogExportPlan.Event("stream", 2, "b".repeat(800000)),
                new LogExportPlan.Event("stream", 3, "c".repeat(800000))));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(s3).writeLogExportObject(any(), anyString(), anyString(), any());
        String id = create();
        CompletableFuture<Void> running = CompletableFuture.runAsync(executor::runNext);
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        try {
            service.purgeAccount(CLOSED);
        } finally {
            release.countDown();
        }
        running.get(5, TimeUnit.SECONDS);

        assertEquals("CANCELLED", status(CLOSED, id));
        verify(s3, times(1)).writeLogExportObject(any(), anyString(), anyString(), any());
    }

    @Test
    void purgeAccount_finishedExport_keepsItsOutcome() {
        String id = create();
        executor.runNext();
        assertEquals("COMPLETED", status(CLOSED, id));

        service.purgeAccount(CLOSED);

        assertEquals("COMPLETED", status(CLOSED, id));
    }

    @Test
    void purgeAccount_otherAccountsExport_isLeftPending() {
        String closedTask = create();
        String otherKey = REGION + "::other-task";
        tasks.putAllAtomicallyForAccount(OTHER, Map.of(otherKey, new LogExportTask(OTHER, REGION, "other-task",
                "name", "group", 0, 100, "bucket", "prefix", 1000, null, "PENDING", "The export is pending.")));

        service.purgeAccount(CLOSED);

        assertEquals("CANCELLED", status(CLOSED, closedTask));
        assertEquals("PENDING", tasks.getForAccount(OTHER, otherKey).orElseThrow().status());
    }

    @Test
    void purgeAccount_calledAgainOrForUnknownAccount_changesNothing() {
        String id = create();

        service.purgeAccount("999999999999");
        assertEquals("PENDING", status(CLOSED, id));

        service.purgeAccount(CLOSED);
        service.purgeAccount(CLOSED);
        assertEquals("CANCELLED", status(CLOSED, id));
    }

    private String create() {
        return service.create("group", null, 0, 100, "bucket", "prefix", "name", REGION, "credential");
    }

    private String status(String accountId, String id) {
        return tasks.getForAccount(accountId, REGION + "::" + id).orElseThrow().status();
    }

    private static final class ManualExecutor extends AbstractExecutorService {
        private final Queue<Runnable> queue = new ArrayDeque<>();
        private boolean stopped;

        void runNext() {
            queue.remove().run();
        }

        @Override
        public void shutdown() {
            stopped = true;
            while (!queue.isEmpty()) {
                queue.remove().run();
            }
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return stopped;
        }

        @Override
        public boolean isTerminated() {
            return stopped && queue.isEmpty();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return isTerminated();
        }

        @Override
        public void execute(Runnable command) {
            if (stopped) {
                throw new IllegalStateException("executor stopped");
            }
            queue.add(command);
        }
    }
}
