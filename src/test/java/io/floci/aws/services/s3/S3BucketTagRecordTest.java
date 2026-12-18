package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitState;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A tag write fetches the bucket, then takes its monitor and writes it back. A bucket deleted and created again under
 * the name between the two is a different record, and the fetched one must not be written over it, in the caller's
 * account or the account an ARN names.
 */
class S3BucketTagRecordTest {

    private static final String ACCOUNT_A = "000000000001";
    private static final String ACCOUNT_B = "000000000002";

    private final ThreadLocal<String> caller = ThreadLocal.withInitial(() -> ACCOUNT_A);
    private AccountAwareStorageBackend<Bucket> buckets;
    private S3Service service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        RequestContext request = mock(RequestContext.class);
        when(request.getAccountId()).thenAnswer(invocation -> caller.get());
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        buckets = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT_A);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT_A);
        service = new S3Service(buckets, objects, Path.of("s3-tag-record-test"), true, true);
    }

    @Test
    void aTagWriteDoesNotWriteAReplacedBucketOverItsSuccessorInTheCallersAccount() throws Exception {
        service.createBucket("tagged", "us-east-1");
        service.putBucketTagging("tagged", Map.of("team", "old"));
        Bucket old = buckets.get("tagged").orElseThrow();

        Bucket successor = replaceWhileATagWriteWaits(old, () -> service.mergeBucketTaggingForAccount(null, "tagged",
                Map.of("extra", "x")), ACCOUNT_A);

        assertSame(successor, buckets.get("tagged").orElseThrow());
        assertEquals(Map.of(), service.getBucketTagging("tagged"));
    }

    @Test
    void aTagWriteDoesNotWriteAReplacedBucketOverItsSuccessorInTheAccountAnArnNames() throws Exception {
        caller.set(ACCOUNT_B);
        service.createBucket("tagged", "us-east-1");
        service.putBucketTagging("tagged", Map.of("team", "old"));
        Bucket old = buckets.getForAccount(ACCOUNT_B, "tagged").orElseThrow();
        caller.set(ACCOUNT_A);

        Bucket successor = replaceWhileATagWriteWaits(old, () -> service.mergeBucketTaggingForAccount(ACCOUNT_B,
                "tagged", Map.of("extra", "x")), ACCOUNT_B);

        assertSame(successor, buckets.getForAccount(ACCOUNT_B, "tagged").orElseThrow());
        assertEquals(Map.of(), service.getBucketTaggingForAccount(ACCOUNT_B, "tagged"));
    }

    /**
     * Holds the old bucket's monitor, starts the tag write so it has fetched the old bucket and waits on the monitor,
     * deletes the bucket and creates it again as {@code owner}, then lets the write go on; the write must fail.
     */
    private Bucket replaceWhileATagWriteWaits(Bucket old, Runnable tagWrite, String owner)
            throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AtomicReference<Thread> writer = new AtomicReference<>();
            Future<?> write;
            synchronized (old) {
                write = executor.submit(() -> {
                    writer.set(Thread.currentThread());
                    tagWrite.run();
                });
                while (writer.get() == null) {
                    Thread.onSpinWait();
                }
                awaitState(writer.get(), Set.of(Thread.State.BLOCKED), Duration.ofSeconds(5), "the tag write");
                caller.set(owner);
                service.deleteBucket("tagged");
                service.createBucket("tagged", "us-east-1");
                caller.set(ACCOUNT_A);
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> write.get(5, TimeUnit.SECONDS));
            assertEquals("NoSuchBucket", assertInstanceOf(AwsException.class, failure.getCause()).getErrorCode());
            return ACCOUNT_A.equals(owner) ? buckets.get("tagged").orElseThrow()
                    : buckets.getForAccount(owner, "tagged").orElseThrow();
        } finally {
            executor.shutdownNow();
        }
    }
}
