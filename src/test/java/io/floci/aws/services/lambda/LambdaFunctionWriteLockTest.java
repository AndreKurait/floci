package io.floci.aws.services.lambda;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Every writer of a function takes the function's write lock, so none of them can store a resource policy statement
 * that a policy change has published but the store has not yet accepted: a persistent store would keep it and a
 * restart would bring it back.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaFunctionWriteLockTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FUNCTION = "guarded";

    enum Writer { UPDATE_CONFIGURATION, PUBLISH_VERSION, TAG, UNTAG, CREATE_ALIAS, PUT_CONCURRENCY }

    private final AtomicBoolean hold = new AtomicBoolean();
    private final AtomicBoolean refuseHeld = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<List<String>> persistedStatementIds = new ArrayList<>();
    private LambdaService service;
    private String functionArn;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, LambdaFunction> functions = new InMemoryStorage<>() {
            @Override
            public void put(String key, LambdaFunction value) {
                if (hold.getAndSet(false)) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS), "the held write was never released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    if (refuseHeld.get()) {
                        throw new IllegalStateException("the function store refused the write");
                    }
                }
                persistedStatementIds.add(value.getPolicies().stream().map(s -> (String) s.get("Sid")).toList());
                super.put(key, value);
            }
        };
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new LambdaService(new LambdaFunctionStore(functions), new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                new RegionResolver(REGION, ACCOUNT), storageFactory);
        functionArn = service.createFunction(REGION, new HashMap<>(Map.of(
                "FunctionName", FUNCTION,
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler",
                "Tags", Map.of("env", "prod")))).getFunctionArn();
        service.publishVersion(REGION, FUNCTION, null);
    }

    private static Map<String, Object> permission(String statementId) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", statementId);
        request.put("Principal", "events.amazonaws.com");
        request.put("Action", "lambda:InvokeFunction");
        return request;
    }

    private List<String> statementIds() {
        return service.policyStatements(ACCOUNT, REGION, FUNCTION).stream()
                .map(statement -> (String) statement.get("Sid")).toList();
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriterWaitsForAPolicyCommitInFlight(Writer writer) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            hold.set(true);
            Future<?> commit = pool.submit(() -> service.addPermission(REGION, FUNCTION, null, permission("second")));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the policy commit never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                switch (writer) {
                    case UPDATE_CONFIGURATION -> service.updateFunctionConfiguration(REGION, FUNCTION,
                            new HashMap<>(Map.of("Description", "changed")));
                    case PUBLISH_VERSION -> service.publishVersion(REGION, FUNCTION, "again");
                    case TAG -> service.tagResource(functionArn, Map.of("owner", "ops"));
                    case UNTAG -> service.untagResource(functionArn, List.of("env"));
                    case CREATE_ALIAS -> service.createAlias(REGION, FUNCTION, "live", "1", null, null);
                    case PUT_CONCURRENCY -> service.putFunctionConcurrency(REGION, FUNCTION, 5);
                }
            });
            awaitBlockedOrDone(thread, write);
            assertFalse(write.isDone(), writer + " ran while a policy commit was in flight");

            release.countDown();
            commit.get(10, TimeUnit.SECONDS);
            write.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertEquals(List.of("second"), statementIds());
        LambdaFunction stored = service.getFunction(REGION, FUNCTION);
        switch (writer) {
            case UPDATE_CONFIGURATION -> assertEquals("changed", stored.getDescription());
            case TAG -> assertEquals(Map.of("env", "prod", "owner", "ops"), stored.getTags());
            case UNTAG -> assertEquals(Map.of(), stored.getTags());
            case PUT_CONCURRENCY -> assertEquals(5, stored.getReservedConcurrentExecutions());
            case CREATE_ALIAS -> assertEquals("live", service.getAlias(REGION, FUNCTION, "live").getName());
            case PUBLISH_VERSION -> assertEquals(List.of("second"), statementIds());
        }
    }

    @Test
    void aRefusedPolicyCommitIsNeverStoredByAConcurrentWriter() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            hold.set(true);
            refuseHeld.set(true);
            Future<?> commit = pool.submit(() -> service.addPermission(REGION, FUNCTION, null, permission("second")));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the policy commit never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> tagging = pool.submit(() -> {
                thread.set(Thread.currentThread());
                service.tagResource(functionArn, Map.of("owner", "ops"));
            });
            awaitBlockedOrDone(thread, tagging);

            release.countDown();
            assertThrows(Exception.class, () -> commit.get(10, TimeUnit.SECONDS));
            tagging.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertTrue(persistedStatementIds.stream().noneMatch(ids -> ids.contains("second")),
                "a statement the store refused was stored by another write: " + persistedStatementIds);
        assertEquals(List.of(), statementIds());
        assertEquals("ops", service.getFunction(REGION, FUNCTION).getTags().get("owner"));
    }
}
